package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * Reads and edits every vanilla container without opening a menu.
 *
 * <p>Menus only exist for the player client. The server already has the {@link Container} behind every
 * block entity and vehicle, so this work walks into reach and then reads or writes the slots directly.
 * That covers chests (single and double), trapped chests, barrels, shulker boxes, hoppers, droppers,
 * dispensers, crafters, furnaces, blast furnaces, smokers, brewing stands, jukeboxes, campfires,
 * decorated pots, chiseled bookshelves, and the container minecarts and chest boats.
 *
 * <p>Slot indices are zero based. Backpack slots are 0..8 hotbar and 9..35 main inventory, matching the
 * contract the model already knows from 1.1.0.
 */
final class ContainerWork implements Work {
    /** A transfer request; a null side means "pick that slot automatically". */
    record Move(boolean fromPack, JsonElement from, boolean toPack, JsonElement to, int amount, String item,
                JsonObject components,boolean portable) {
        Move(boolean fromPack,JsonElement from,boolean toPack,JsonElement to,int amount,String item,JsonObject components) {
            this(fromPack,from,toPack,to,amount,item,components,false);
        }
    }

    /** Enable or disable crafter grid slots. */
    record SlotState(int[] slots, boolean disabled) {}

    private static final int BACKPACK_SIZE = 36;

    private record Target(Container container, String kind, BlockPos anchor, UUID entity, boolean doubled,
                          CrafterBlockEntity crafter, String error) {
        static Target error(String code) { return new Target(null, null, null, null, false, null, code); }
    }

    record Storage(Container container, List<BoundStorage> parts, Set<BlockPos> blocks, String layout, String error) {
        List<String> identity(boolean bind) {
            return parts.stream().map(part -> {
                var id = bind ? part.aicraft$bindStorage() : part.aicraft$getStorageId();
                return id == null ? null : layout + "/" + id;
            }).toList();
        }
    }

    record SlotTransfer(ItemStack fromBefore, ItemStack toBefore, ItemStack fromAfter, ItemStack toAfter) {}

    private final RobotBody body;
    private final BlockPos position;
    private final UUID entityId;
    private final Move move;
    private final SlotState slots;
    private Navigation navigation;
    private List<BlockEntity> approached;
    static Work waitItem(RobotBody body, BlockPos position, UUID entity, JsonElement slot,
                         String item, JsonObject components, ObservationWait.Settings settings, int minCount) {
        return observeContainer(body,position,entity,settings,(world,target) -> {
            int index;
            try {
                index=resolveSlot(slot,false,target,"slot");
                if (index>=target.container.getContainerSize()) return ObservationWait.Sample.blocked("SLOT_INVALID",Map.of());
            } catch (IllegalArgumentException invalid) {
                return ObservationWait.Sample.blocked("SLOT_INVALID",Map.of("reason",invalid.getMessage()));
            }
            var stack=target.container.getItem(index);
            var observed=ItemFacts.stack(world,stack);
            boolean match=item.equals("minecraft:air") ? stack.isEmpty() :
                    !stack.isEmpty() && stack.getCount()>=minCount && item.equals(WorldAccess.item(stack))
                            && ItemFacts.matches(world,stack,components);
            return ObservationWait.Sample.read(match,observed,Map.of("slot",index,"observed",observed));
        });
    }

    private static final Set<String> PROCESSING_FIELDS=Set.of("remainingBrewTicks","totalBrewTicks",
            "remainingFuelUses","totalFuelUses","remainingBurnTicks","totalBurnTicks","cookProgressTicks","totalCookTicks");

    static Work waitProcessing(RobotBody body,BlockPos position,String field,String operator,int value,
                               ObservationWait.Settings settings) {
        if (!PROCESSING_FIELDS.contains(field)) throw new IllegalArgumentException("UNKNOWN_PROCESSING_FIELD");
        if (!Set.of("eq","gte","lte").contains(operator)) throw new IllegalArgumentException("EXPECTED_EQ_GTE_LTE");
        return observeContainer(body,position,null,settings,(world,target) -> {
            var block=world.getBlockEntity(target.anchor);
            if (!WorldAccess.hasProcessing(block)) return ObservationWait.Sample.blocked("NOT_A_PROCESSING_STATION",Map.of());
            var processing=WorldAccess.processing(block,block.saveWithoutMetadata(world.registryAccess()));
            if (!(processing.get(field) instanceof Number read)) {
                return ObservationWait.Sample.blocked("PROCESSING_FIELD_UNAVAILABLE",Map.of("field",field,"processing",processing));
            }
            int observed=read.intValue();
            boolean match=switch (operator) {
                case "gte" -> observed>=value;
                case "lte" -> observed<=value;
                default -> observed==value;
            };
            return ObservationWait.Sample.read(match,observed,Map.of("field",field,"observed",observed,"processing",processing));
        });
    }

    @FunctionalInterface
    private interface ContainerProbe { ObservationWait.Sample read(ServerLevel world,Target target); }

    private static Work observeContainer(RobotBody body,BlockPos block,UUID entity,ObservationWait.Settings settings,ContainerProbe probe) {
        return new ObservationWait(body,settings,() -> {
            var actor=body.player();
            var world=actor.level();
            var target=resolve(world,actor,block,entity,false);
            var location=new LinkedHashMap<String,Object>();
            if (block!=null) location.put("position",WorldAccess.coords(block));
            else location.put("entity",entity.toString());
            if (target.error!=null) return ObservationWait.Sample.blocked(target.error,location);
            location.put("position",WorldAccess.coords(target.anchor));
            location.put("kind",target.kind);
            if (hasUnopenedLoot(world,target)) {
                location.put("inventoryKnown",false);
                return ObservationWait.Sample.blocked("UNOPENED_LOOT",location);
            }
            var sample=probe.read(world,target);
            location.putAll(sample.evidence());
            var binding=new LinkedHashMap<String,Object>();
            binding.put("kind",target.kind);
            binding.put("slotCount",target.container.getContainerSize());
            var identity=new ArrayList<Object>(2);
            if (entity!=null) {
                binding.put("entity",entity.toString());
                identity.add(target.container);
            } else {
                binding.put("position",WorldAccess.coords(block));
                identity.add(world.getBlockEntity(block));
                if (target.doubled) {
                    var state=world.getBlockState(block);
                    var other=block.relative(ChestBlock.getConnectedDirection(state));
                    binding.put("otherHalf",WorldAccess.coords(other));
                    binding.put("chestType",state.getValue(ChestBlock.TYPE).getSerializedName());
                    identity.add(world.getBlockEntity(other));
                }
            }
            return new ObservationWait.Sample(sample.match(),sample.value(),location,binding,identity,sample.error());
        });
    }

    private ContainerWork(RobotBody body, BlockPos position, UUID entityId, Move move, SlotState slots) {
        this.body = body;
        this.position = position;
        this.entityId = entityId;
        this.move = move;
        this.slots = slots;
        this.navigation = position == null ? null : MachineAccess.approach(body,position).container(position);
    }

    static Work inspect(RobotBody body, BlockPos position, UUID entityId) {
        return new ContainerWork(body, position, entityId, null, null);
    }

    static Work move(RobotBody body, BlockPos position, UUID entityId, Move move) {
        return new ContainerWork(body, position, entityId, move, null);
    }

    static Work take(RobotBody body, BlockPos position, UUID entityId, JsonElement slot, int amount, String item, JsonObject components) {
        return new ContainerWork(body, position, entityId,
                new Move(false, slot, true, null, amount, item, components,true), null);
    }

    private boolean stash;
    static Work put(RobotBody body, boolean stash, BlockPos position, UUID entityId, JsonElement slot, int amount, String item, JsonObject components) {
        var work=new ContainerWork(body, position, entityId,
                new Move(true, null, false, slot, amount, item, components,true), null);
        work.stash=stash;
        return work;
    }

    static Work configure(RobotBody body, BlockPos position, UUID entityId, int[] slots, boolean disabled) {
        return new ContainerWork(body, position, entityId, null, new SlotState(slots, disabled));
    }

    @Override public Receipt tick() {
        var actor = body.player();
        var world = actor.level();
        String mode=slots!=null?"configure":move==null?"read":move.fromPack()?(move.toPack()?"read":"put"):(move.toPack()?"take":"configure");
        if(position!=null&&!MachineAccess.permitted(world,position,mode))return Receipt.blocked("MACHINE_ZONE_FORBIDDEN");
        if(position!=null&&world.isLoaded(position)){
            var parts=SupplyScope.parts(world,position);
            if(parts.stream().allMatch(world::isLoaded)){
                var identities=parts.stream().map(world::getBlockEntity).toList();
                if(approached!=null&&!approached.equals(identities))return Receipt.blocked("CONTAINER_CHANGED");
                approached=identities;
            }
        }
        if(stash && position==null)return Receipt.blocked("STASH_EXPECTS_ITEM_AND_POS");
        if(stash && world.isLoaded(position) && !InventoryRoles.storage(world.getBlockState(position)))
            return InventoryRoles.invalidStash(world.getBlockState(position));
        if (position != null && !MachineAccess.close(actor,position)) {
            var approach = navigation.tick();
            if (approach == null || !approach.state().equals("verified")) return approach;
        }
        if(entityId!=null){
            var e=world.getEntityInAnyDimension(entityId);
            if(e!=null&&e.level()==world&&e instanceof Container){
                if(!MachineAccess.point(world,e.blockPosition(),mode))return Receipt.blocked("MACHINE_ZONE_FORBIDDEN");
                if(!MachineAccess.accessible(actor,actor.blockPosition(),actor.getEyePosition(),e.blockPosition(),e)){
                    if(navigation==null)navigation=new Navigation(body,e.blockPosition(),Navigation.Mode.TOUCH,null).entity(e);
                    var r=navigation.tick();
                    if(r==null||!r.state().equals("verified"))return r;
                }
            }
        }
        var target = resolve(world, actor,position,entityId,true);
        if (target.error != null) return Receipt.blocked(target.error, target.anchor == null ? Map.of() : Map.of("position", WorldAccess.coords(target.anchor)));
        if(entityId!=null&&!MachineAccess.point(world,target.anchor,mode))return Receipt.blocked("MACHINE_ZONE_FORBIDDEN");
        if (hasUnopenedLoot(world,target))
            return Receipt.blocked("UNOPENED_LOOT", Map.of("position",WorldAccess.coords(target.anchor),
                    "dimension",WorldAccess.dimension(world),"kind",target.kind,"inventoryKnown",false));
        if(body.operations!=null){
            var denied=body.operations.container(world,position,mode,move==null?null:move.item());
            if(denied!=null)return Receipt.blocked(denied);
        }
        if(stash&&!InventoryRoles.storage(world.getBlockState(position)))return InventoryRoles.invalidStash(world.getBlockState(position));
        if (slots != null) return configure(world, target);
        if (move == null) return Receipt.verified(snapshot(world, target));
        if(body.operations!=null&&move.item()!=null){
            int prior=0;
            for(int i=0;i<target.container.getContainerSize();i++){
                var stack=target.container.getItem(i);
                if(move.item().equals(WorldAccess.item(stack)))prior+=stack.getCount();
            }
            var before=new LinkedHashMap<String,Object>();
            before.put("item",move.item());before.put("amount",move.amount());
            before.put("position",WorldAccess.coords(target.anchor));before.put("dimension",WorldAccess.dimension(world));
            before.put("container",prior);before.put("held",DeliveryProof.held(actor,move.item()));
            if(target.entity==null&&(mode.equals("put")||mode.equals("take"))){
                var ids=DeliveryProof.identity(world,target.anchor,true);
                if(ids!=null&&!ids.isEmpty())before.put("identity",ids);
            }
            body.operations.intent("inventory."+mode,before);
        }
        var result=move.portable()&&move.from()==null&&move.to()==null&&move.amount()>1&&(move.item()!=null||move.components()!=null)
                ?batch(world,target,actor):transfer(world,target,actor);
        if(body.operations!=null&&!result.code().equals("TRANSFER_NOT_VERIFIED"))body.operations.confirmed();
        return result;
    }

    private static boolean hasUnopenedLoot(ServerLevel world, Target target) {
        if (target.container instanceof net.minecraft.world.entity.vehicle.ContainerEntity vehicle)
            return vehicle.getContainerLootTable() != null;
        if (target.entity != null) return false;
        var be = world.getBlockEntity(target.anchor);
        if (be instanceof net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity loot && loot.getLootTable()!=null) return true;
        if (!target.doubled) return false;
        var other = target.anchor.relative(ChestBlock.getConnectedDirection(world.getBlockState(target.anchor)));
        return world.getBlockEntity(other) instanceof ChestBlockEntity chest && chest.getLootTable()!=null;
    }

    static Storage storage(ServerPlayer actor, BlockPos pos) {
        return storage(actor.level(),pos);
    }

    static Storage storage(ServerLevel world,BlockPos pos) {
        var target = resolve(world, null, pos, null, false);
        String error = target.error;
        if (error == null && !Set.of("minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel").contains(target.kind))
            error = "TRANSFER_STORAGE_UNSUPPORTED";
        if (error == null && hasUnopenedLoot(world, target)) error = "UNOPENED_LOOT";
        if (error != null) return new Storage(null, List.of(), Set.of(), null, error);
        var first = (BoundStorage)world.getBlockEntity(pos);
        var barrel=Warehouse.partner(world,pos);
        if(barrel!=null&&world.getBlockEntity(barrel) instanceof Container otherBarrel)
            return new Storage(target.container,List.of(first,(BoundStorage)otherBarrel),Set.of(pos,barrel),target.kind+"/"+barrel,null);
        if (!target.doubled) return new Storage(target.container, List.of(first), Set.of(pos), target.kind, null);
        var state = world.getBlockState(pos);
        var other = pos.relative(ChestBlock.getConnectedDirection(state));
        var layout = target.kind + "/" + state.getValue(ChestBlock.FACING) + "/" + state.getValue(ChestBlock.TYPE);
        return new Storage(target.container, List.of(first, (BoundStorage)world.getBlockEntity(other)), Set.of(pos, other), layout, null);
    }

    static SlotTransfer prepareTransfer(ItemStack source, ItemStack destination, int amount) {
        var remaining = source.copyWithCount(source.getCount() - amount);
        var merged = (destination.isEmpty() ? source : destination).copyWithCount(destination.getCount() + amount);
        return new SlotTransfer(source.copy(), destination.copy(), remaining, merged);
    }

    static void applyTransfer(net.minecraft.world.entity.player.Inventory inventory, Container container,
                              boolean fromPack, int from, boolean toPack, int to, SlotTransfer transfer) {
        write(inventory, container, fromPack, from, transfer.fromAfter());
        write(inventory, container, toPack, to, transfer.toAfter());
        container.setChanged();
    }

    private static Target resolve(ServerLevel world, ServerPlayer actor,BlockPos position,UUID entityId,boolean requireReach) {
        if (position != null) {
            if(!MachineAccess.permitted(world,position,"read"))return Target.error("MACHINE_ZONE_FORBIDDEN");
            if (!world.isLoaded(position)) return Target.error("TARGET_UNLOADED");
            BlockState state = world.getBlockState(position);
            BlockEntity entity = world.getBlockEntity(position);
            if (!(entity instanceof Container container)) return Target.error("NOT_A_CONTAINER");
            boolean doubled = false;
            if (entity instanceof ChestBlockEntity && state.getBlock() instanceof ChestBlock chest) {
                ChestType type = state.getValue(ChestBlock.TYPE);
                if (type != ChestType.SINGLE) {
                    var other = position.relative(ChestBlock.getConnectedDirection(state));
                    if (WorldAccess.state(world, other) == null) return Target.error("DOUBLE_CHEST_INCOMPLETE");
                    var combined = ChestBlock.getContainer(chest, state, world, position, true);
                    if (!(combined instanceof CompoundContainer)) return Target.error("DOUBLE_CHEST_INCOMPLETE");
                    container = combined;
                    doubled = true;
                }
            }
            var pair=Warehouse.partner(world,position);
            if(pair!=null&&world.getBlockEntity(pair) instanceof Container other){
                if(!Warehouse.safe(other))return Target.error("UNOPENED_LOOT");
                container=new CompoundContainer(container,other);
            }
            CrafterBlockEntity crafter = entity instanceof CrafterBlockEntity found ? found : null;
            return new Target(container, WorldAccess.id(state), position, null, doubled, crafter, null);
        }
        if (entityId != null) {
            Entity found = world.getEntityInAnyDimension(entityId);
            if (found == null) return Target.error("ENTITY_NOT_FOUND");
            if (found.level() != world) return Target.error("ENTITY_WRONG_DIMENSION");
            if(!MachineAccess.point(world,found.blockPosition(),"read"))return Target.error("MACHINE_ZONE_FORBIDDEN");
            if (!(found instanceof Container container)) return Target.error("NOT_A_CONTAINER");
            if (requireReach && !MachineAccess.accessible(actor,actor.blockPosition(),actor.getEyePosition(),found.blockPosition(),found)) return Target.error("ENTITY_OUT_OF_RANGE");
            String kind = BuiltInRegistries.ENTITY_TYPE.getKey(found.getType()).toString();
            return new Target(container, kind, found.blockPosition(), entityId, false, null, null);
        }
        return Target.error("NO_TARGET");
    }

    private Map<String, Object> snapshot(ServerLevel world, Target target) {
        var result = new LinkedHashMap<String, Object>(WorldAccess.inventory(world, target.container));
        result.put("dimension", WorldAccess.dimension(world));
        result.put("gameTime", world.getGameTime());
        if (target.entity == null) {
            var state = world.getBlockState(target.anchor);
            result.put("properties", WorldAccess.properties(state));
            var be = world.getBlockEntity(target.anchor);
            if (WorldAccess.hasProcessing(be))
                result.put("processing", WorldAccess.processing(be, be.saveWithoutMetadata(world.registryAccess())));
        }
        result.put("kind", target.kind);
        result.put("roles", roles(target));
        result.put("doubleChest", target.doubled);
        result.put("slotAddressing", Map.of("indexBase", 0, "rowColumnBase", 1,
                "columns", gridWidth(false, target.container.getContainerSize()), "backpackFirstRowIndex", 9));
        if (target.crafter != null) result.put("disabledSlots", disabledSlots(target.crafter));
        if (target.anchor != null) result.put("position", WorldAccess.coords(target.anchor));
        if (target.entity != null) result.put("entity", target.entity.toString());
        return result;
    }

    private static List<String> roles(Target target) {
        int size = target.container.getContainerSize();
        var roles = new ArrayList<String>(size);
        for (int i = 0; i < size; i++) roles.add("slot");
        switch (target.kind == null ? "" : target.kind) {
            case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> {
                if (size > 0) roles.set(0, "input");
                if (size > 1) roles.set(1, "fuel");
                if (size > 2) roles.set(2, "output");
            }
            case "minecraft:brewing_stand" -> {
                if (size > 0) roles.set(0, "bottle_0");
                if (size > 1) roles.set(1, "bottle_1");
                if (size > 2) roles.set(2, "bottle_2");
                if (size > 3) roles.set(3, "ingredient");
                if (size > 4) roles.set(4, "fuel");
            }
            case "minecraft:crafter" -> {
                for (int i = 0; i < size; i++) {
                    boolean disabled = i < 9 && target.crafter != null && target.crafter.isSlotDisabled(i);
                    roles.set(i, disabled ? "disabled" : "grid");
                }
            }
            case "minecraft:jukebox" -> {
                if (size > 0) roles.set(0, "disc");
            }
            case "minecraft:decorated_pot" -> {
                if (size > 0) roles.set(0, "item");
            }
            default -> { }
        }
        return roles;
    }

    private static List<Integer> disabledSlots(CrafterBlockEntity crafter) {
        var result = new ArrayList<Integer>();
        for (int i = 0; i < Math.min(9, crafter.getContainerSize()); i++) if (crafter.isSlotDisabled(i)) result.add(i);
        return result;
    }

    private Receipt configure(ServerLevel world, Target target) {
        if (target.crafter == null) return Receipt.blocked("NOT_CONFIGURABLE", Map.of("kind", String.valueOf(target.kind)));
        var before = new ArrayList<Boolean>();
        for (int slot : slots.slots()) before.add(target.crafter.isSlotDisabled(slot));
        for (int slot : slots.slots()) target.crafter.setSlotState(slot, !slots.disabled());
        target.crafter.setChanged();
        var entries = new ArrayList<Map<String, Object>>();
        boolean verified = true;
        for (int i = 0; i < slots.slots().length; i++) {
            int slot = slots.slots()[i];
            boolean now = target.crafter.isSlotDisabled(slot);
            if (now != slots.disabled()) verified = false;
            entries.add(Map.of("slot", slot, "before", before.get(i), "after", now));
        }
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("kind", target.kind);
        evidence.put("dimension", WorldAccess.dimension(world));
        evidence.put("disabled", slots.disabled());
        if (target.anchor != null) evidence.put("position", WorldAccess.coords(target.anchor));
        evidence.put("slots", entries);
        evidence.put("disabledSlots", disabledSlots(target.crafter));
        return verified ? Receipt.verified(evidence) : Receipt.blocked("CONFIGURE_NOT_VERIFIED", evidence);
    }

    private Receipt batch(ServerLevel world,Target target,ServerPlayer actor){
        int n=0,writes=0;
        var bags=PortableStorage.bags(actor);
        var from=move.fromPack()?bags:List.of(target.container);
        var to=move.toPack()?bags:List.of(target.container);
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("position",WorldAccess.coords(target.anchor));
        evidence.put("kind",target.kind);
        evidence.put("dimension",WorldAccess.dimension(world));
        if(move.fromPack() && move.item()!=null){
            int count=0;
            for(int i=0;i<target.container.getContainerSize();i++){
                var at=target.container.getItem(i);
                if(!at.isEmpty()&&move.item().equals(WorldAccess.item(at)))count+=at.getCount();
            }
            evidence.put("itemCountBefore",count);
        }
        for(Container src:from)for(int i=0;i<ProjectStock.limit(src)&&n<move.amount();i++){
            var s=src.getItem(i);
            if(s.isEmpty()||PortableStorage.reserved(s)||!MachineAccess.accepts(world,target.anchor,s,move.fromPack())||src==actor.getInventory()&&body.cargoSlot().test(i)
                    ||move.item()!=null&&!move.item().equals(WorldAccess.item(s))||!ItemFacts.matches(world,s,move.components()))continue;
            for(Container dst:to)for(int j=0;j<ProjectStock.limit(dst)&&n<move.amount()&&!src.getItem(i).isEmpty();j++){
                if(dst==actor.getInventory()&&body.cargoSlot().test(j)||dst instanceof CrafterBlockEntity crafter&&crafter.isSlotDisabled(j))continue;
                var present=dst.getItem(j);
                if(!present.isEmpty()&&!ItemStack.isSameItemSameComponents(present,s)||!dst.canPlaceItem(j,s)||!validInput(dst,j,s))continue;
                int cnt=Math.min(move.amount()-n,Math.min(src.getItem(i).getCount(),PortableStorage.capacity(dst,present,s)));
                if(cnt<1)continue;
                var r=shift(actor,new PortableStorage.Slot(src,i,PortableStorage.scope(src)),
                    new PortableStorage.Slot(dst,j,PortableStorage.scope(dst)),cnt,evidence);
                if(body.operations!=null)body.operations.record("inventory.shift",r);
                if(!r.state().equals("verified")){
                    evidence.put("confirmedBeforeFailure",n);
                    evidence.put("unconfirmed",cnt);
                    return Receipt.partial(r.code(),evidence);
                }
                if(body.operations!=null&&move.toPack())body.operations.received(actor,dst,j,cnt);
                n+=cnt;writes++;
            }
        }
        evidence.put("requested",move.amount());evidence.put("moved",n);evidence.put("removed",n);evidence.put("writes",writes);
        return n==move.amount()?Receipt.verified(evidence):n==0?Receipt.blocked("NO_MATCH_OR_CAPACITY",evidence):Receipt.partial("PARTIAL_TRANSFER",evidence);
    }

    private Receipt transfer(ServerLevel world, Target target, ServerPlayer actor) {
        Container container = target.container;
        int size = container.getContainerSize();
        var inventory = actor.getInventory();
        var expansion = move.portable() ? PortableStorage.of(inventory) : null;
        int from;
        try {
            from = move.from() != null ? resolveSlot(move.from(), move.fromPack(), target, "from")
                    : sourceSlot(world, inventory, container);
        } catch (IllegalArgumentException bad) {
            return Receipt.blocked("SLOT_INVALID", Map.of("from", bad.getMessage()));
        }
        if (from >= (move.fromPack() ? BACKPACK_SIZE : size)) return Receipt.blocked("SLOT_INVALID", Map.of("from", from));
        var sourceSlot = from < 0 ? null : new PortableStorage.Slot(move.fromPack() ? inventory : container,from,move.fromPack() ? "pack" : "world");
        if (expansion != null && move.fromPack() && move.from() == null
                && (sourceSlot == null || sourceSlot.stack().getCount() < move.amount())) {
            var stored = expansion.source(actor,move.item(),move.components(),move.amount());
            if (stored != null) sourceSlot = stored;
        }
        if (sourceSlot == null) {
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("side", move.fromPack() ? "backpack" : target.kind);
            evidence.putAll(automaticBackpackFailure(world, inventory));
            return Receipt.blocked("SOURCE_SLOT_NOT_FOUND", evidence);
        }
        if(sourceSlot.container()==inventory&&body.cargoSlot().test(from))return Receipt.blocked("TRANSFER_CARGO_RESERVED");
        ItemStack source = sourceSlot.stack();
        if (source.isEmpty()) return Receipt.blocked("SOURCE_EMPTY", Map.of("slot", from, "side", move.fromPack() ? "backpack" : target.kind));
        if(!(move.toPack()&&move.fromPack())&&!MachineAccess.accepts(world,target.anchor,source,move.fromPack()))return Receipt.blocked("MACHINE_ZONE_FORBIDDEN");
        if (!move.toPack() && PortableStorage.reserved(source)) return Receipt.blocked("PORTABLE_GEAR_PROTECTED");
        if (move.item != null && !move.item.equals(WorldAccess.item(source))) {
            return Receipt.blocked("SOURCE_ITEM_MISMATCH", Map.of("source", ItemFacts.stack(world, source)));
        }
        if (!ItemFacts.matches(world, source, move.components)) {
            return Receipt.blocked("SOURCE_COMPONENTS_MISMATCH", Map.of("source", ItemFacts.stack(world, source)));
        }
        int to;
        try {
            to = move.to() != null ? resolveSlot(move.to(), move.toPack(), target, "to")
                    : destinationSlot(inventory, container, source, from);
        } catch (IllegalArgumentException bad) {
            return Receipt.blocked("SLOT_INVALID", Map.of("to", bad.getMessage()));
        }
        if (to >= (move.toPack() ? BACKPACK_SIZE : size)) return Receipt.blocked("SLOT_INVALID", Map.of("to", to));
        var destinationSlot = to < 0 ? null : new PortableStorage.Slot(move.toPack() ? inventory : container,to,move.toPack() ? "pack" : "world");
        if (destinationSlot == null && expansion != null && move.toPack() && move.to() == null)
            destinationSlot = expansion.destination(actor,source,move.amount());
        if (destinationSlot == null) return Receipt.blocked("DESTINATION_SLOT_NOT_FOUND", Map.of("side", move.toPack() ? "backpack" : target.kind));
        if(destinationSlot.container()==inventory&&body.cargoSlot().test(to))return Receipt.blocked("TRANSFER_CARGO_RESERVED");
        if (sourceSlot.equals(destinationSlot)) return Receipt.blocked("SLOT_INVALID", Map.of("slot", from));
        if (!move.toPack() && target.crafter != null && target.crafter.isSlotDisabled(to)) {
            return Receipt.blocked("SLOT_DISABLED", Map.of("slot", to, "disabledSlots", disabledSlots(target.crafter)));
        }
        ItemStack destination = destinationSlot.stack();
        if (!destination.isEmpty() && !ItemStack.isSameItemSameComponents(destination, source)) {
            return Receipt.blocked("DESTINATION_OCCUPIED_BY_OTHER_ITEM", Map.of("destination", ItemFacts.stack(world, destination)));
        }
        int capacity = PortableStorage.capacity(destinationSlot.container(),destination,source);
        if (move.amount > source.getCount()) {
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("source", ItemFacts.stack(world, source));
            evidence.put("amount", move.amount());
            evidence.putAll(automaticBackpackFailure(world, inventory));
            return Receipt.blocked("SOURCE_TOO_SMALL", evidence);
        }
        if (move.amount > capacity) {
            return Receipt.blocked("DESTINATION_FULL", Map.of("destination", ItemFacts.stack(world, destination), "capacity", capacity));
        }
        if(!move.toPack()&&!validInput(container,to,source))
            return Receipt.blocked("NO_PROCESSING_RECIPE",Map.of("kind",target.kind,"item",WorldAccess.item(source),"moved",0));
        if (!destinationSlot.container().canPlaceItem(destinationSlot.index(), source)) {
            return Receipt.blocked("DESTINATION_REJECTS_ITEM", Map.of("slot", to, "item", WorldAccess.item(source)));
        }
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("kind", target.kind);
        evidence.put("dimension", WorldAccess.dimension(world));
        if (target.anchor != null) evidence.put("position", WorldAccess.coords(target.anchor));
        if (target.doubled) evidence.put("doubleChest", true);
        if (!move.toPack() && move.fromPack()) {
            int existing=0;
            for (int slot=0;slot<target.container.getContainerSize();slot++) {
                var stack=target.container.getItem(slot);
                if (stack.is(source.getItem())) existing+=stack.getCount();
            }
            evidence.put("itemCountBefore",existing);
        }
        var result=shift(actor,sourceSlot,destinationSlot,move.amount(),evidence);
        if(body.operations!=null){
            body.operations.record("inventory.shift",result);
            if(move.toPack()&&result.state().equals("verified"))body.operations.received(actor,destinationSlot.container(),destinationSlot.index(),move.amount());
        }
        return result;
    }

    static Receipt shift(ServerPlayer actor,PortableStorage.Slot from,PortableStorage.Slot to,int amount,Map<String,Object> evidence) {
        var transfer = prepareTransfer(from.stack(),to.stack(),amount);
        from.write(transfer.fromAfter());
        to.write(transfer.toAfter());
        from.container().setChanged();
        if (from.container()!=to.container()) to.container().setChanged();
        var sourceBefore = transfer.fromBefore();
        var destinationBefore = transfer.toBefore();
        int moved = count(to.stack(),sourceBefore)-destinationBefore.getCount();
        int removed = sourceBefore.getCount()-count(from.stack(),sourceBefore);
        evidence.put("from",from.evidence(actor,sourceBefore));
        evidence.put("to",to.evidence(actor,destinationBefore));
        evidence.put("moved", moved);
        evidence.put("removed", removed);
        evidence.put("requested", amount);
        return moved == amount && removed == amount
                ? Receipt.verified(evidence) : Receipt.blocked("TRANSFER_NOT_VERIFIED", evidence);
    }

    /** Zero based index, or a one based {row,column} address on the container's actual grid. */
    private static int resolveSlot(JsonElement value, boolean pack, Target target, String name) {
        int size = target.container.getContainerSize();
        if (!pack && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String role = value.getAsString();
            var names = roles(target);
            int index = names.indexOf(role);
            if (index < 0 || names.lastIndexOf(role) != index)
                throw new IllegalArgumentException("SLOT_ROLE_UNKNOWN_OR_AMBIGUOUS " + role);
            return index;
        }
        if (value.isJsonNull()) throw new IllegalArgumentException("SLOT_REQUIRED " + name);
        if (value.isJsonObject()) {
            var address = value.getAsJsonObject();
            if (address.keySet().equals(Set.of("ordinal"))) {
                return intValue(address.get("ordinal"), name + ".ordinal", 1, pack ? BACKPACK_SIZE : size) - 1;
            }
            if (!address.keySet().equals(Set.of("row", "column"))) throw new IllegalArgumentException("SLOT_EXPECTED_ROW_COLUMN " + name);
            int total = pack ? 27 : size;
            int width = gridWidth(pack, size);
            int rows = (total + width - 1) / width;
            int row = intValue(address.get("row"), name + ".row", 1, rows);
            int column = intValue(address.get("column"), name + ".column", 1, width);
            return (row - 1) * width + column - 1 + (pack ? 9 : 0);
        }
        return intValue(value, name, 0, (pack ? BACKPACK_SIZE : size) - 1);
    }

    private static int gridWidth(boolean pack, int size) {
        if (pack) return 9;
        return size == 9 ? 3 : Math.min(9, Math.max(size, 1));
    }

    private static int intValue(JsonElement value, String name, int min, int max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("SLOT_EXPECTED_NUMBER " + name);
        }
        return Tools.integer(value, name, min, max);
    }

    private static ItemStack read(net.minecraft.world.entity.player.Inventory inventory, Container container, boolean pack, int slot) {
        return pack ? inventory.getItem(slot) : container.getItem(slot);
    }

    private static void write(net.minecraft.world.entity.player.Inventory inventory, Container container, boolean pack, int slot, ItemStack stack) {
        if (pack) inventory.setItem(slot, stack);
        else container.setItem(slot, stack);
    }

    private static int count(ItemStack stack, ItemStack reference) {
        return ItemStack.isSameItemSameComponents(stack, reference) ? stack.getCount() : 0;
    }

    static Map<String, Object> automaticBackpackFailure(String item, int requested, int[] matchingCounts) {
        int availableCount = 0;
        int largestStackCount = 0;
        int matchingStacks = 0;
        for (int count : matchingCounts) {
            if (count <= 0) continue;
            availableCount += count;
            matchingStacks++;
            if (count > largestStackCount) largestStackCount = count;
        }
        boolean singleStackSufficient = requested <= largestStackCount;
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("item", item);
        evidence.put("requested", requested);
        evidence.put("availableCount", availableCount);
        evidence.put("missingCount", Math.max(0, requested - availableCount));
        evidence.put("matchingStacks", matchingStacks);
        evidence.put("largestStackCount", largestStackCount);
        evidence.put("singleStackSufficient", singleStackSufficient);
        evidence.put("distributedAcrossStacks", matchingStacks > 1 && !singleStackSufficient);
        evidence.put("availableScope",
                "backpack[0..35], matching, unreserved; excludes target container, offhand, and portable storage");
        return evidence;
    }

    private Map<String, Object> automaticBackpackFailure(ServerLevel world,
            net.minecraft.world.entity.player.Inventory inventory) {
        if (!move.fromPack() || move.from() != null || move.item() == null) return Map.of();
        var matchingCounts = new int[BACKPACK_SIZE];
        for (int i = 0; i < BACKPACK_SIZE; i++) {
            var stack = inventory.getItem(i);
            if (stack.isEmpty() || body.cargoSlot().test(i) || PortableStorage.reserved(stack)
                    || !move.item().equals(WorldAccess.item(stack))
                    || !ItemFacts.matches(world, stack, move.components())) continue;
            matchingCounts[i] = stack.getCount();
        }
        return automaticBackpackFailure(move.item(), move.amount(), matchingCounts);
    }

    private int sourceSlot(ServerLevel world, net.minecraft.world.entity.player.Inventory inventory, Container container) {
        boolean pack = move.fromPack();
        int limit = pack ? BACKPACK_SIZE : container.getContainerSize();
        for (int i = 0; i < limit; i++) {
            var stack = read(inventory, container, pack, i);
            if (stack.isEmpty() || pack && PortableStorage.reserved(stack) || move.item != null && !move.item.equals(WorldAccess.item(stack))) continue;
            if (ItemFacts.matches(world, stack, move.components)) return i;
        }
        return -1;
    }

    // Vanilla furnace input accepts arbitrary stacks. Validate against the live recipe manager.
    private boolean validInput(Container container,int slot,ItemStack stack){
        if(slot!=0||!(container instanceof AbstractFurnaceBlockEntity))return true;
        var level=body.player().level();
        var input=new net.minecraft.world.item.crafting.SingleRecipeInput(stack);
        for(var h:level.recipeAccess().getRecipes()){
            if(!(h.value() instanceof net.minecraft.world.item.crafting.AbstractCookingRecipe r))continue;
            if(container instanceof BlastFurnaceBlockEntity ? r instanceof net.minecraft.world.item.crafting.BlastingRecipe :
                    container instanceof SmokerBlockEntity ? r instanceof net.minecraft.world.item.crafting.SmokingRecipe :
                    r instanceof net.minecraft.world.item.crafting.SmeltingRecipe)
                if(r.matches(input,level))return true;
        }
        return false;
    }

    private int destinationSlot(net.minecraft.world.entity.player.Inventory inventory, Container container,
                                ItemStack source, int from) {
        boolean pack = move.toPack();
        int limit = pack ? BACKPACK_SIZE : container.getContainerSize();
        int maxStack = pack ? source.getMaxStackSize() : Math.min(source.getMaxStackSize(), container.getMaxStackSize(source));
        int firstEmpty = -1;
        for (int i = 0; i < limit; i++) {
            if (pack == move.fromPack() && i == from) continue;
            if (!pack && (container instanceof CrafterBlockEntity crafter && crafter.isSlotDisabled(i)
                    || !container.canPlaceItem(i, source)||!validInput(container,i,source))) continue;
            var stack = read(inventory, container, pack, i);
            if (maxStack - stack.getCount() < move.amount) continue;
            if (ItemStack.isSameItemSameComponents(stack, source)) return i;
            if (stack.isEmpty()) {
                if (!pack) return i;
                if (firstEmpty < 0) firstEmpty = i;
            }
        }
        return firstEmpty;
    }

    @Override public boolean yieldForDefense() { return navigation!=null && navigation.yieldForDefense(); }
    @Override public void cancel() {
        if (navigation != null) navigation.cancel();
    }
}
