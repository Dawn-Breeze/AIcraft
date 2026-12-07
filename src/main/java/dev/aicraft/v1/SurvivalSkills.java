package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Server-side, bounded skills. All actions and observations run on the game thread. */
final class SurvivalSkills {
    static void register(Tools tools) {
        tools.register("pack.equip","从机器人背包穿戴指定 item。目标槽由物品的原版装备组件决定。回读实际装备，已装备时直接返回。","item","components",
                (body,args) -> {
                    var id=item(args);
                    var filter=Tools.components(args);
                    return Work.immediate(()->equip(body.player(),id,filter));
                });
        tools.register("pack.count", "统计普通背包中的物品，开启随身扩容时另列 shulker、ender 和可用总数 availableCount。", "item", "components",
                (body, args) -> Work.immediate(() -> count(body.player(), args)));
        tools.register("pack.restock_slot", "从自身背包补快捷栏。slot=0..8，item，target=1..64，支持 components。保留不同物品，按实际缺口补。", "item slot target", "components",
                (body, args) -> Work.immediate(() -> restockSlot(body.player(), args)));
        tools.register("pack.select_tool", "针对已加载的 pos 方块从快捷栏选择合适工具。minDurability 默认1，优先满足掉落要求，再比较基础挖掘速度。", "pos", "minDurability",
                (body, args) -> Work.immediate(() -> selectTool(body.player(), args)));
        tools.register("farm.inspect", "查 pos 单格作物种类、成熟度和补种物。支持小麦、胡萝卜、马铃薯、甜菜根。", "pos", "",
                (body, args) -> Work.immediate(() -> cropInfo(body.player(), Tools.position(args, "pos"))));
        tools.register("farm.harvest_replant", "收割 pos 单格成熟作物并补种。支持小麦、胡萝卜、马铃薯、甜菜根，预留快捷栏或副手种子。回执区分已收割和已补种，掉落另计。", "pos", "",
                (body, args) -> new Harvest(body, Tools.position(args, "pos")));
        tools.register("redstone.set_lever", "设置 pos 拉杆 powered=true/false；已是目标状态时零点击。", "pos powered", "",
                (body, args) -> new Lever(body, Tools.position(args, "pos"), Tools.bool(args, "powered")));
        tools.register("world.wait_block", "只读等待已加载 pos 变成 block；可选 property 和 value 字符串同时提供，如 powered 与 true。stableTicks 要求连续满足，requireChange=true 要先看到方块状态变化。timeoutTicks 1..12000。", "pos block timeoutTicks", "property value stableTicks requireChange",
                SurvivalSkills::waitBlock);
        tools.register("storage.restock", "从 source 仓储容器往 destination 补到 target 件 item，可选 components。坐标数组，支持木桶、单箱、潜影盒，需一个空背包槽。回执区分在途和实送。", "source destination item target", "components",
                StorageRestock::new);
    }
    private static Work.Receipt equip(ServerPlayer actor,String id,JsonObject filter) {
        if(actor.isSpectator() || actor.containerMenu!=actor.inventoryMenu || actor.isUsingItem())
            return Work.Receipt.blocked("BODY_NOT_READY_TO_EQUIP");
        for(var slot:net.minecraft.world.entity.EquipmentSlot.values()) {
            if (slot==net.minecraft.world.entity.EquipmentSlot.MAINHAND || slot==net.minecraft.world.entity.EquipmentSlot.OFFHAND) continue;
            var held=actor.getItemBySlot(slot);
            if(id.equals(WorldAccess.item(held)) && ItemFacts.matches(actor.level(),held,filter))
                return Work.Receipt.verified(Map.of("slot",slot.getName(),"equipped",ItemFacts.stack(actor.level(),held),"changed",false));
        }
        var inv=actor.getInventory();
        for(int i=0;i<36;i++) {
            var stack=inv.getItem(i);
            if(PortableStorage.reserved(stack) || !id.equals(WorldAccess.item(stack)) || !ItemFacts.matches(actor.level(),stack,filter)) continue;
            var equip=stack.get(net.minecraft.core.component.DataComponents.EQUIPPABLE);
            if(equip==null || !actor.canUseSlot(equip.slot())) continue;
            var result=equip.swapWithEquipmentSlot(stack,actor);
            if(!(result instanceof net.minecraft.world.InteractionResult.Success success)) continue;
            if(success.heldItemTransformedTo()!=null) inv.setItem(i,success.heldItemTransformedTo());
            inv.setChanged();
            var after=actor.getItemBySlot(equip.slot());
            if(id.equals(WorldAccess.item(after)) && ItemFacts.matches(actor.level(),after,filter))
                return Work.Receipt.verified(Map.of("slot",equip.slot().getName(),"equipped",ItemFacts.stack(actor.level(),after),"changed",true));
            return Work.Receipt.partial("EFFECT_UNCONFIRMED",Map.of("slot",equip.slot().getName(),"observed",ItemFacts.stack(actor.level(),after)));
        }
        return Work.Receipt.blocked("EQUIPMENT_NOT_AVAILABLE_OR_SLOT_LOCKED");
    }

    static String item(JsonObject args) {
        String id = Tools.optionalId(args, "item");
        if (id == null || !BuiltInRegistries.ITEM.containsKey(Identifier.parse(id)) || id.equals("minecraft:air"))
            throw new IllegalArgumentException("UNKNOWN_ITEM");
        return id;
    }

    private static Work.Receipt count(ServerPlayer actor, JsonObject args) {
        String id = item(args);
        var components = Tools.components(args);
        int total = 0;
        var slots = new LinkedHashMap<Integer, Integer>();
        for (int i = 0; i < 36; i++) {
            var stack = actor.getInventory().getItem(i);
            if (PortableStorage.reserved(stack) || !id.equals(WorldAccess.item(stack)) || !ItemFacts.matches(actor.level(), stack, components)) continue;
            slots.put(i, stack.getCount());
            total += stack.getCount();
        }
        var portable = PortableStorage.of(actor.getInventory());
        if (portable==null || !portable.configured()) return Work.Receipt.verified(Map.of("item",id,"count",total,"slots",slots));
        var carried = portable.count(actor,id,components);
        return Work.Receipt.verified(Map.of("item",id,"count",total,"slots",slots,"portable",carried,
                "availableCount",total+carried.values().stream().mapToInt(Integer::intValue).sum()));
    }

    private static Work.Receipt restockSlot(ServerPlayer actor, JsonObject args) {
        String id = item(args);
        var filter = Tools.components(args);
        int slot = Tools.integer(args.get("slot"), "slot", 0, 8);
        int target = Tools.integer(args.get("target"), "target", 1, 64);
        var inv = actor.getInventory();
        var dest = inv.getItem(slot);
        if (PortableStorage.reserved(dest) || !dest.isEmpty() && (!id.equals(WorldAccess.item(dest)) || !ItemFacts.matches(actor.level(), dest, filter)))
            return Work.Receipt.blocked("DESTINATION_OCCUPIED");
        int before = dest.getCount();
        for (int i = 0; i < 36 && dest.getCount() < target; i++) {
            var source = inv.getItem(i);
            if (i == slot || source.isEmpty() || PortableStorage.reserved(source) || !id.equals(WorldAccess.item(source)) || !ItemFacts.matches(actor.level(), source, filter)
                    || !dest.isEmpty() && !ItemStack.isSameItemSameComponents(source, dest)) continue;
            int amount = Math.min(source.getCount(), Math.min(target, source.getMaxStackSize()) - dest.getCount());
            if (amount <= 0) continue;
            var taken = inv.removeItem(i, amount);
            if (dest.isEmpty()) inv.setItem(slot, taken);
            else dest.grow(taken.getCount());
            dest = inv.getItem(slot);
            inv.setChanged();
        }
        var evidence = Map.of("item", id, "slot", slot, "before", before, "after", dest.getCount(), "target", target, "moved", dest.getCount() - before);
        if (dest.getCount() >= target) return Work.Receipt.verified(evidence);
        return dest.getCount() > before ? Work.Receipt.partial("SHORTFALL", evidence) : Work.Receipt.blocked("SHORTFALL", evidence);
    }

    private static Work.Receipt selectTool(ServerPlayer actor, JsonObject args) {
        var pos = Tools.position(args, "pos");
        var state = WorldAccess.state(actor.level(), pos);
        if (state == null || state.isAir()) return Work.Receipt.blocked("TARGET_UNAVAILABLE");
        int minimum = args.has("minDurability") ? Tools.integer(args.get("minDurability"), "minDurability", 1, 10000) : 1;
        var inv = actor.getInventory();
        int best = -1;
        float speed = 0;
        for (int i = 0; i < 9; i++) {
            var stack = inv.getItem(i);
            if (stack.isEmpty() || stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() < minimum) continue;
            if (state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) continue;
            float candidate = stack.getDestroySpeed(state);
            if (candidate <= 1 || candidate < speed || candidate == speed && i != inv.getSelectedSlot()) continue;
            best = i;
            speed = candidate;
        }
        if (best < 0) return Work.Receipt.blocked("NO_SUITABLE_HOTBAR_TOOL");
        inv.setSelectedSlot(best);
        return Work.Receipt.verified(Map.of("slot", inv.getSelectedSlot(), "item", WorldAccess.item(actor.getMainHandItem()), "speed", speed));
    }

    private static final Map<String,String> SEEDS = Map.of("minecraft:wheat", "minecraft:wheat_seeds",
            "minecraft:carrots", "minecraft:carrot", "minecraft:potatoes", "minecraft:potato", "minecraft:beetroots", "minecraft:beetroot_seeds");

    private static Work.Receipt cropInfo(ServerPlayer actor, BlockPos pos) {
        var state = WorldAccess.state(actor.level(), pos);
        if (state == null) return Work.Receipt.blocked("TARGET_UNLOADED");
        if (!(state.getBlock() instanceof CropBlock crop) || !SEEDS.containsKey(WorldAccess.id(state)))
            return Work.Receipt.blocked("UNSUPPORTED_CROP", Map.of("block", WorldAccess.id(state)));
        return Work.Receipt.verified(Map.of("position", WorldAccess.coords(pos), "crop", WorldAccess.id(state),
                "age", crop.getAge(state), "maxAge", crop.getMaxAge(), "mature", crop.isMaxAge(state), "seed", SEEDS.get(WorldAccess.id(state))));
    }

    private static final class Harvest implements Work {
        private final RobotBody body;
        private final BlockPos pos;
        private final net.minecraft.server.level.ServerLevel world;
        private String cropId, seed;
        private Work step;
        private boolean harvested;
        Harvest(RobotBody body, BlockPos pos) { this.body = body; this.pos = pos; world = body.player().level(); }
        @Override public Receipt tick() {
            if (body.player().level() != world) return failure("DIMENSION_CHANGED");
            var state = WorldAccess.state(world, pos);
            if (state == null) return failure("TARGET_UNLOADED");
            if (!harvested) {
                if (!(state.getBlock() instanceof CropBlock crop) || !crop.isMaxAge(state)) return failure("CROP_NOT_MATURE");
                if (cropId != null && !cropId.equals(WorldAccess.id(state))) return failure("TARGET_CHANGED");
                cropId = WorldAccess.id(state);
                seed = SEEDS.get(cropId);
                if (seed == null) return failure("UNSUPPORTED_CROP");
                if (step == null) {
                    var actor = body.player();
                    boolean ready = seed.equals(WorldAccess.item(actor.getOffhandItem()));
                    for (int i = 0; i < 9; i++) ready |= seed.equals(WorldAccess.item(actor.getInventory().getItem(i)));
                    if (!ready) return failure("SEED_NOT_READY");
                    step = new BreakWork(body, List.of(pos), null, cropId);
                }
            } else if (!state.isAir()) return failure("PLANTING_CELL_OCCUPIED");
            var receipt = step.tick();
            if (receipt == null) return null;
            step.cancel();
            if (!receipt.state().equals("verified")) return failure(receipt.code());
            if (!harvested) {
                harvested = true;
                step = new BlockWork(body, pos, BlockWork.Operation.PLACE, Direction.UP, "minecraft:air", seed);
                return null;
            }
            var after = WorldAccess.state(world, pos);
            if (after == null || !cropId.equals(WorldAccess.id(after))) return failure("PLANT_NOT_VERIFIED");
            return Receipt.verified(Map.of("position", WorldAccess.coords(pos), "crop", cropId, "harvested", true, "replanted", true));
        }
        private Receipt failure(String code) { return harvested ? Receipt.partial(code, progress()) : Receipt.blocked(code, progress()); }
        @Override public Object progress() { return Map.of("position", WorldAccess.coords(pos), "harvested", harvested, "replanted", false); }
        @Override public void cancel() { if (step != null) step.cancel(); }
    }

    private static final class Lever implements Work {
        private final RobotBody body;
        private final BlockPos pos;
        private final boolean powered;
        private final BlockWork use;
        Lever(RobotBody body, BlockPos pos, boolean powered) {
            this.body = body; this.pos = pos; this.powered = powered;
            use = new BlockWork(body, pos, BlockWork.Operation.USE, null, "minecraft:lever", null);
        }
        @Override public Receipt tick() {
            var state = WorldAccess.state(body.player().level(), pos);
            if (state == null || !state.is(Blocks.LEVER)) return Receipt.blocked("EXPECTED_LEVER");
            if (state.getValue(LeverBlock.POWERED) == powered) return result(false);
            var receipt = use.tick();
            if (receipt == null || !receipt.state().equals("verified")) return receipt;
            var after = WorldAccess.state(body.player().level(), pos);
            if (after == null || !after.is(Blocks.LEVER) || after.getValue(LeverBlock.POWERED) != powered)
                return Receipt.blocked("LEVER_STATE_UNCONFIRMED");
            return result(true);
        }
        private Receipt result(boolean changed) { return Receipt.verified(Map.of("position", WorldAccess.coords(pos), "powered", powered, "changed", changed)); }
        @Override public void cancel() { use.cancel(); }
    }

    private static Work waitBlock(RobotBody body, JsonObject args) {
        var pos = Tools.position(args, "pos");
        var id = Identifier.parse(Tools.optionalId(args, "block"));
        if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("UNKNOWN_BLOCK");
        var block = BuiltInRegistries.BLOCK.getValue(id);
        if (args.has("property") != args.has("value")) throw new IllegalArgumentException("EXPECTED_PROPERTY_AND_VALUE");
        var property = args.has("property") ? block.getStateDefinition().getProperty(Tools.string(args, "property", 64)) : null;
        String expected = args.has("value") ? Tools.string(args, "value", 64) : "";
        if (args.has("property") && (property == null || property.getValue(expected).isEmpty()))
            throw new IllegalArgumentException("INVALID_BLOCK_PROPERTY_OR_VALUE");
        var world = body.player().level();
        return new ObservationWait(body,ObservationWait.Settings.from(args),() -> {
            BlockState state=WorldAccess.state(world,pos);
            var position=WorldAccess.coords(pos);
            if (state==null) return ObservationWait.Sample.blocked("TARGET_UNLOADED",Map.of("position",position));
            boolean matches=state.is(block) && (property==null || state.getValue(property).equals(property.getValue(expected).orElseThrow()));
            return ObservationWait.Sample.read(matches,state.toString(),
                    Map.of("position",position,"state",state.toString(),"block",WorldAccess.id(state),"properties",WorldAccess.properties(state)));
        });
    }
}
