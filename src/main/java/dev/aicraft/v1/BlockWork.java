package dev.aicraft.v1;

import java.util.List;

import dev.aicraft.v1.mixin.BlockItemPlacement;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;

final class BlockWork implements Work {
    enum Operation { USE, PLACE }

    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos target, clicked;
    private final Operation operation;
    private final Direction face;
    private final String expected, item;
    private final Navigation navigate;
    private final Map<String, String> desired;
    private final String supportBlock, placedBlock;
    private BlockState before;
    private HandInventory.Temporary swap;
    private UseEvidence pending;
    private Map<String,Object> pendingEvidence;
    private int waitTicks;
    private InteractionHand useHand;
    private net.minecraft.world.item.ItemStack useStack;
    private Receipt observeUse(){
        var state=WorldAccess.state(world,target);
        pendingEvidence.put("observedTicks",++waitTicks);
        if(actor.level()!=world||state==null)return Receipt.partial("EFFECT_UNCONFIRMED",pendingEvidence);
        boolean confirmed=pending.confirm(pendingEvidence);
        if(actor.isUsingItem()&&actor.getUsedItemHand()==useHand&&waitTicks<100)return null;
        boolean changed=!net.minecraft.world.item.ItemStack.matches(useStack,actor.getItemInHand(useHand));
        pendingEvidence.put("stackChanged",changed);
        if(confirmed||changed){
            pendingEvidence.put("interactionConfirmed",true);
            pendingEvidence.put("heldAfter",actor.getItemInHand(useHand).getCount());
            pendingEvidence.put("after",state.toString());
            return Receipt.verified(pendingEvidence);
        }
        return waitTicks<6?null:Receipt.partial("EFFECT_UNCONFIRMED",pendingEvidence);
    }

    BlockWork(RobotBody body, BlockPos target, Operation operation, Direction face, String expected, String item) {
        this(body, target, operation, face, expected, item, Map.of());
    }

    BlockWork(RobotBody body, BlockPos target, Operation operation, Direction face, String expected,
              String item, Map<String, String> desired) {
        this(body,target,operation,face,expected,item,desired,null,null);
    }

    BlockWork(RobotBody body, BlockPos target, Operation operation, Direction face, String expected,
              String item, Map<String, String> desired, String supportBlock, String placedBlock) {
        this.supportBlock = supportBlock;
        this.placedBlock = placedBlock;
        this.desired = Map.copyOf(desired);
        this.body = body; this.target = target; this.operation = operation; this.face = face;
        this.expected = expected; this.item = item;
        actor = body.player(); world = actor.level();
        clicked = operation == Operation.PLACE ? target.relative(face.getOpposite()) : target;
        navigate = new Navigation(body, clicked, Navigation.Mode.TOUCH, supportBlock, face);
        navigate.operationTarget(target);
        if (operation == Operation.PLACE && net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getValue(net.minecraft.resources.Identifier.parse(item)) instanceof BlockItem block
                && !block.getBlock().defaultBlockState().getCollisionShape(world, target).isEmpty())
            navigate.keepClear(target);
    }

    @Override public Receipt tick() {
        if(pending!=null)return observeUse();
        var state = WorldAccess.state(world, target);
        if (state == null || actor.level() != world) return Receipt.blocked("TARGET_UNAVAILABLE");
        if (MachineAccess.protectedAt(world,target)||WorldGuard.circuit(state)
                ||operation==Operation.PLACE && MachineAccess.near(world,target,20))
            return Receipt.blocked("FACILITY_PROTECTED",evidence(state));
        if (operation==Operation.USE && state.is(net.minecraft.world.level.block.Blocks.NETHER_PORTAL))
            return Receipt.blocked("USE_ROUTE_CROSS",evidence(state));
        if (before == null) before = state;
        if (state != before || expected != null && !expected.equals(WorldAccess.id(state))) return Receipt.blocked("TARGET_CHANGED", evidence(state));
        if (operation == Operation.PLACE && !state.canBeReplaced()) return Receipt.blocked("PLACE_TARGET_NOT_REPLACEABLE", evidence(state));
        if(operation==Operation.PLACE){
            var support=WorldAccess.state(world,clicked);
            if(support!=null && support.isAir()){
                var detail=evidence(state);
                detail.put("requestedFace",face.getName());
                detail.put("supportBlock",WorldAccess.id(support));
                detail.put("advice","点击的支撑格为空。按 candidates 选支撑面；地面支撑用 up。没有支撑先补支撑或换址。");
                if(RedstoneSkills.faces(body,target).evidence() instanceof Map<?,?> options && options.containsKey("candidates"))
                    detail.put("candidates",options.get("candidates"));
                return Receipt.blocked("PLACE_SUPPORT_IS_AIR",detail);
            }
        }
        if (actor.containerMenu != actor.inventoryMenu) return Receipt.blocked("MENU_BUSY");
        GuideFeed.route(WorldAccess.dimension(world),java.util.List.of(),target,null,null);
        var arrived = navigate.tick();
        if (arrived == null || !arrived.state().equals("verified")) return arrived;
        if (!world.mayInteract(actor, clicked) || !world.mayInteract(actor, target)) return Receipt.blocked("ACTION_DENIED", evidence(state));
        if(requiredHand==InteractionHand.OFF_HAND){
            if(!item.equals(WorldAccess.item(actor.getOffhandItem())))return Receipt.blocked("ITEM_NOT_HELD",evidence(state));
            return apply(requiredHand,state);
        }
        if(operation==Operation.USE && item!=null && !item.equals(WorldAccess.item(actor.getMainHandItem()))
                && (requiredHand==InteractionHand.MAIN_HAND||!item.equals(WorldAccess.item(actor.getOffhandItem())))){
            swap=new HandInventory.Temporary(body,item);
            return swap.ready()?apply(InteractionHand.MAIN_HAND,state):Receipt.blocked("ITEM_NOT_HELD",evidence(state));
        }
        return apply(heldHand(),state);
    }
    private InteractionHand requiredHand;
    private boolean shellPlacement;
    BlockWork shellPlacement(){
        shellPlacement=true;
        navigate.dryPassage();
        return this;
    }
    BlockWork withHand(InteractionHand hand){requiredHand=hand;return this;}
    private Receipt apply(InteractionHand hand,BlockState state){
        if (hand == null) return Receipt.blocked("ITEM_NOT_HELD", evidence(state));
        var hit = navigate.contact();
        var held = actor.getItemInHand(hand);
        if(hand==InteractionHand.MAIN_HAND && body.cargoSlot().test(actor.getInventory().getSelectedSlot()))return Receipt.blocked("CARGO_PROTECTED");
        if(body.operations!=null&&body.operations.cargo(WorldAccess.item(held)))return Receipt.blocked("DELIVERY_CARGO_RESERVED");
        if (PortableStorage.reserved(held)) return Receipt.blocked("PORTABLE_GEAR_PROTECTED",evidence(state));
        int restocked = 0;
        if (operation == Operation.PLACE && held.getMaxStackSize() > 1 && held.getCount() == 1) {
            var inventory = actor.getInventory();
            int slot = hand == InteractionHand.MAIN_HAND ? inventory.getSelectedSlot() : Inventory.SLOT_OFFHAND;
            HandInventory.restock(inventory, slot, held.getMaxStackSize(), source -> true,body.cargoSlot());
            restocked = held.getCount() - 1;
        }
        int quantity = held.getCount();
        var original=held.copy();
        var adjacent=clicked.relative(hit.getDirection());
        var neighbor=WorldAccess.state(world,adjacent);
        if(operation==Operation.USE && !Adventure.safeUse(actor,clicked,state,adjacent,held))return Receipt.blocked("UNSAFE_USE");
        if (operation == Operation.PLACE) {
            var placement = new BlockPlaceContext(actor, hand, held, hit);
            if (!(held.getItem() instanceof BlockItem) || !placement.canPlace() || !placement.getClickedPos().equals(target)) {
                return Receipt.blocked("INVALID_PLACE_CONTACT", evidence(state));
            }
        }
        boolean wasSneaking = actor.isShiftKeyDown();
        float originalYaw = actor.getYRot();
        float originalPitch = actor.getXRot();
        try {
            if (operation == Operation.PLACE) actor.setShiftKeyDown(true);
            BlockState prediction=null;
            if (operation==Operation.PLACE) {
                var block=(BlockItem)held.getItem();
                if (!desired.isEmpty() && !chooseOrientation(block,hand,held,hit)) {
                    return Receipt.blocked("PLACEMENT_PROPERTIES_UNREACHABLE_FROM_FACE",evidence(state));
                }
                prediction=predictedPlacement(block,hand,held,hit);
                if (prediction==null) return Receipt.blocked("PLACEMENT_STATE_REJECTED",evidence(state));
                if(prediction.getBlock() instanceof net.minecraft.world.level.block.AbstractBedBlock){
                    var head=target.relative(prediction.getValue(net.minecraft.world.level.block.AbstractBedBlock.FACING));
                    var other=WorldAccess.state(world,head);
                    if(other==null||!other.isAir()||!world.mayInteract(actor,head)||!WorldGuard.risk(world,head).isEmpty())return Receipt.blocked("BED_HEAD_UNSAFE");
                }
            }
            var trace=operation==Operation.USE?new UseEvidence(actor,original):null;
            var eyes=actor.getEyePosition();
            var above=WorldAccess.state(world,clicked.above());
            var result = RobotBody.use(actor, hit, hand);
            var after = WorldAccess.state(world, target);
            int remaining = actor.getItemInHand(hand).getCount();
            var evidence = evidence(after);
            boolean opened = actor.containerMenu != actor.inventoryMenu;
            if(operation==Operation.USE){
                var point=hit.getLocation();
                evidence.put("useTrace",Map.of("item",WorldAccess.item(original),"hand",hand.name(),
                        "eyes",List.of(eyes.x,eyes.y,eyes.z),"hit",List.of(point.x,point.y,point.z),
                        "face",hit.getDirection().getName(),"above",String.valueOf(above),
                        "result",result.getClass().getSimpleName(),"targetChanged",after!=null&&after!=before));
            }
            evidence.put("consumedAction", result.consumesAction());
            evidence.put("openedMenu", opened);
            evidence.put("heldBefore", quantity);
            evidence.put("heldAfter", remaining);
            if (restocked > 0) evidence.put("restocked", restocked);
            if (operation==Operation.PLACE) {
                evidence.put("predictedBlock",WorldAccess.id(prediction));
                boolean changed=after!=null && after!=before;
                boolean spent=remaining<quantity;
                if (changed && !after.is(prediction.getBlock())) return Receipt.partial("PLACEMENT_BLOCK_MISMATCH",evidence);
                if (changed && !matches(after)) return Receipt.partial("PLACEMENT_PROPERTIES_MISMATCH",evidence);
                if (changed && spent && result.consumesAction()) return Receipt.verified(evidence);
                if (after==before && !spent && !result.consumesAction()) return Receipt.blocked("PLACEMENT_REFUSED",evidence);
                return Receipt.partial("EFFECT_UNCONFIRMED",evidence);
            }
            var neighborAfter=WorldAccess.state(world,adjacent);
            boolean changed=neighbor!=null && neighborAfter!=null && neighbor!=neighborAfter;
            boolean stackChanged=!net.minecraft.world.item.ItemStack.matches(original,actor.getItemInHand(hand));
            if(changed)evidence.put("adjacentChange",Map.of("pos",WorldAccess.coords(adjacent),"before",neighbor.toString(),"after",neighborAfter.toString()));
            evidence.put("stackChanged",stackChanged);
            evidence.put("heldItemAfter",WorldAccess.item(actor.getItemInHand(hand)));
            if(state.getBlock() instanceof net.minecraft.world.level.block.AbstractBedBlock || state.is(net.minecraft.world.level.block.Blocks.RESPAWN_ANCHOR)){
                evidence.put("spawn",Perception.spawn(actor));
                if(actor.isSleeping())actor.stopSleepInBed(true,true);
            }
            boolean triggered=trace!=null&&trace.confirm(evidence);
            if(!result.consumesAction()&&!triggered&&!opened&&!stackChanged&&!changed&&after==before)
                return Receipt.blocked("INTERACTION_REFUSED",evidence);
            boolean verified=result.consumesAction() && (after!=null && after!=before || opened || stackChanged || changed || triggered || Adventure.bound(actor,target,state));
            if(verified&&!actor.isUsingItem())return Receipt.verified(evidence);
            if(!result.consumesAction())return Receipt.partial("EFFECT_UNCONFIRMED",evidence);
            pending=trace;pendingEvidence=evidence;useHand=hand;useStack=original;
            return null;
        } finally {
            actor.setShiftKeyDown(wasSneaking);
            if (oriented()) {
                actor.setYRot(originalYaw);
                actor.setXRot(originalPitch);
            }
            if (actor.containerMenu != actor.inventoryMenu) actor.closeContainer();
        }
    }

    private boolean chooseOrientation(BlockItem block, InteractionHand hand, net.minecraft.world.item.ItemStack held,
                                      net.minecraft.world.phys.BlockHitResult hit) {
        if (matches(predictedPlacement(block, hand, held, hit))) return true;
        // Sixteen yaw sectors cover rotation properties as well as cardinal facing.
        for (int sector = 0; sector < 16; sector++) {
            actor.setYRot(sector * 22.5f);
            for (float pitch : new float[]{0, -90, 90}) {
                actor.setXRot(pitch);
                if (matches(predictedPlacement(block, hand, held, hit))) return true;
            }
        }
        return false;
    }

    private BlockState predictedPlacement(BlockItem block, InteractionHand hand, net.minecraft.world.item.ItemStack held,
                                          net.minecraft.world.phys.BlockHitResult hit) {
        var context = block.updatePlacementContext(new BlockPlaceContext(actor, hand, held, hit));
        if (context == null || !context.canPlace() || !target.equals(context.getClickedPos())) return null;
        return ((BlockItemPlacement) block).aicraft$placementState(context);
    }

    private boolean matches(BlockState state) {
        return state != null && (placedBlock == null || placedBlock.equals(WorldAccess.id(state)))
                && WorldAccess.properties(state).entrySet().containsAll(desired.entrySet());
    }
    private boolean oriented() { return placedBlock != null || !desired.isEmpty(); }

    private InteractionHand heldHand() {
        if(shellPlacement){
            var partner=AICraft.partner(actor);
            if(partner==null)return null;
            int slot=HandInventory.find(actor,body.cargoSlot(),s->CraftBatch.usable(s)&&item.equals(WorldAccess.item(s))&&partner.safeMaterial(s));
            return slot>=0 && HandInventory.hold(actor,slot,body.cargoSlot())>=0 ? InteractionHand.MAIN_HAND : null;
        }
        if (item == null || item.equals(WorldAccess.item(actor.getMainHandItem())) && !PortableStorage.reserved(actor.getMainHandItem())) return InteractionHand.MAIN_HAND;
        if (item.equals(WorldAccess.item(actor.getOffhandItem())) && !PortableStorage.reserved(actor.getOffhandItem())) return InteractionHand.OFF_HAND;
        var inventory = actor.getInventory();
        for (int slot = 0; slot < 9; slot++) {
            if (body.cargoSlot().test(slot) || PortableStorage.reserved(inventory.getItem(slot)) || !item.equals(WorldAccess.item(inventory.getItem(slot)))) continue;
            inventory.setSelectedSlot(slot);
            return InteractionHand.MAIN_HAND;
        }
        if (operation == Operation.PLACE) {
            for (int slot = 9; slot < 36; slot++) {
                var stack = inventory.getItem(slot);
                if (!PortableStorage.reserved(stack) && item.equals(WorldAccess.item(stack)) && HandInventory.hold(actor, slot,body.cargoSlot()) >= 0)
                    return InteractionHand.MAIN_HAND;
            }
        }
        return null;
    }

    private Map<String, Object> evidence(BlockState after) {
        var result = new LinkedHashMap<String, Object>();
        result.put("target", WorldAccess.coords(target)); result.put("clicked", WorldAccess.coords(clicked));
        result.put("dimension", WorldAccess.dimension(world));
        if (supportBlock != null) result.put("supportBlock",supportBlock);
        if (placedBlock != null) result.put("requestedBlock",placedBlock);
        var contact = navigate.contact();
        if (contact != null) result.put("face", contact.getDirection().getName());
        if (before != null) result.put("before", before.toString());
        if (!desired.isEmpty()) result.put("requestedProperties", desired);
        if (after != null) {
            result.put("targetBlock", WorldAccess.id(after));
            result.put("after", after.toString());
            result.put("actualProperties", WorldAccess.properties(after));
        }
        return result;
    }

    @Override public void cancel() {
        if(pending!=null&&actor.isUsingItem()&&actor.getUsedItemHand()==useHand)actor.stopUsingItem();
        if(swap!=null){swap.close();swap=null;}
        navigate.cancel();
    }
    @Override public boolean yieldForDefense() { return navigate.yieldForDefense(); }
    @Override public java.util.List<java.util.List<Integer>> recoveryTargets() {
        return operation == Operation.PLACE ? java.util.List.of(WorldAccess.coords(target),WorldAccess.coords(clicked))
                : java.util.List.of(WorldAccess.coords(target));
    }
    @Override public Object progress() { return evidence(WorldAccess.state(world, target)); }
}
