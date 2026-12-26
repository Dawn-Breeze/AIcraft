package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** Observations only. Never switch slots, interrupt movement or schedule work. */
final class MiningFeedback {
    BlockState target;
    private int slowTicks;
    private JsonObject warning;

    void reset() {
        target = null;
        slowTicks = 0;
        warning = null;
    }

    private static boolean available(RobotBody body, int slot, ItemStack stack) {
        return !stack.isEmpty() && !body.cargoSlot().test(slot) && !PortableStorage.reserved(stack)
                && (!stack.isDamageableItem() || stack.getDamageValue() < stack.getMaxDamage());
    }

    static JsonObject supplies(RobotBody body) {
        var pickaxes = new JsonObject();
        var buckets = new JsonObject();
        buckets.addProperty("empty", 0);
        buckets.addProperty("water", 0);
        buckets.addProperty("lava", 0);
        for (int slot = 0; slot < 36; slot++) {
            var stack = body.player().getInventory().getItem(slot);
            if (!available(body, slot, stack)) continue;
            String id = WorldAccess.item(stack);
            if (id.endsWith("bucket") && !CraftBatch.usable(stack)) continue;
            if ("minecraft:bucket".equals(id)) {
                buckets.addProperty("empty", buckets.get("empty").getAsInt() + stack.getCount());
            } else if ("minecraft:water_bucket".equals(id)) {
                buckets.addProperty("water", buckets.get("water").getAsInt() + stack.getCount());
            } else if ("minecraft:lava_bucket".equals(id)) {
                buckets.addProperty("lava", buckets.get("lava").getAsInt() + stack.getCount());
            } else if (id.endsWith("_pickaxe")) {
                var row = pickaxes.getAsJsonObject(id);
                if (row == null) {
                    row = new JsonObject();
                    row.addProperty("count", 0);
                    row.addProperty("bestDurability", 0);
                    pickaxes.add(id, row);
                }
                int remaining = stack.isDamageableItem()
                        ? stack.getMaxDamage() - stack.getDamageValue() : Integer.MAX_VALUE;
                row.addProperty("count", row.get("count").getAsInt() + 1);
                row.addProperty("bestDurability", Math.max(row.get("bestDurability").getAsInt(), remaining));
            }
        }
        var result = new JsonObject();
        result.add("pickaxes", pickaxes);
        result.add("buckets", buckets);
        int obsidian=Prospecting.carried(body.player(),net.minecraft.world.item.Items.OBSIDIAN,"minecraft:obsidian");
        result.add("obsidian",AICraft.JSON.toJsonTree(Map.of("current",obsidian,
                "minimalFrameTotal",10,"missingForMinimalFrame",Math.max(0,10-obsidian),
                "canSupplyEmptyMold",buckets.get("water").getAsInt()>0 && buckets.get("lava").getAsInt()>0)));
        return result;
    }

    private static boolean meetsRequirement(BlockState state, ItemStack stack) {
        return !state.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(state);
    }

    private static JsonObject capability(RobotBody body, BlockState state) {
        var held = body.player().getMainHandItem();
        boolean correct = meetsRequirement(state, held);
        int suitable = 0;
        float bestSpeed = correct ? held.getDestroySpeed(state) : 0;
        String better = "";
        for (int slot = 0; slot < 36; slot++) {
            var stack = body.player().getInventory().getItem(slot);
            if (!available(body, slot, stack) || !meetsRequirement(state, stack)) continue;
            float speed = stack.getDestroySpeed(state);
            if (!state.requiresCorrectToolForDrops() && speed <= 1) continue;
            suitable++;
            if (speed > bestSpeed) {
                bestSpeed = speed;
                better = WorldAccess.item(stack);
            }
        }
        var info = new JsonObject();
        info.addProperty("requiresTool", state.requiresCorrectToolForDrops());
        info.addProperty("canHarvest", !state.requiresCorrectToolForDrops() || suitable > 0);
        info.addProperty("suitableToolsAvailable", suitable);
        if (!better.isEmpty()) info.addProperty("betterTool", better);
        return info;
    }

    void observe(RobotBody body, BlockState state, float step) {
        if (warning != null || step <= 0) return;
        var held = body.player().getMainHandItem();
        boolean correct = meetsRequirement(state, held);
        // Count inefficient ticks across blocks within one job, including navigation.
        if (correct && (step > 1f / 40 || held.getDestroySpeed(state) > 1)) return;
        if (++slowTicks < 40) return;
        warning = capability(body, state);
        warning.addProperty("held", WorldAccess.item(held));
        warning.addProperty("block", WorldAccess.id(state));
        warning.addProperty("heldMeetsRequirement", correct);
        warning.addProperty("estimatedTicks", (int)Math.ceil(1.0 / step));
    }

    void report(JsonObject goal, JsonObject call) {
        if (target != null) call.addProperty("harvestBlock", WorldAccess.id(target));
        if (warning == null) return;
        warning.add("job", call.get("job"));
        call.add("slowMining", warning);
        goal.add("slowMining", warning);
    }

    private static JsonObject snapshot(RobotBody body) {
        var result = new JsonObject();
        for (int slot = 0; slot < 36; slot++) {
            var stack = body.player().getInventory().getItem(slot);
            if (!available(body, slot, stack) || !stack.isDamageableItem() && !stack.has(DataComponents.TOOL)) continue;
            String id = WorldAccess.item(stack);
            var row = result.getAsJsonObject(id);
            if (row == null) {
                row = new JsonObject();
                row.addProperty("count", 0);
                row.addProperty("low", 0);
                result.add(id, row);
            }
            row.addProperty("count", row.get("count").getAsInt() + 1);
            if (stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= Math.max(3, stack.getMaxDamage() / 10))
                row.addProperty("low", row.get("low").getAsInt() + 1);
        }
        return result;
    }

    static JsonArray changes(JsonObject previous, JsonObject current) {
        var changes = new JsonArray();
        var ids = new TreeSet<>(current.keySet());
        if (previous != null) ids.addAll(previous.keySet());
        for (String id : ids) {
            var now = current.getAsJsonObject(id);
            var old = previous == null ? null : previous.getAsJsonObject(id);
            if (Objects.equals(old, now) || previous == null && now.get("low").getAsInt() == 0) continue;
            var change = new JsonObject();
            change.addProperty("item", id);
            if (previous != null) change.addProperty("previous", old == null ? 0 : old.get("count").getAsInt());
            change.addProperty("current", now == null ? 0 : now.get("count").getAsInt());
            change.addProperty("lowDurabilityCount", now == null ? 0 : now.get("low").getAsInt());
            changes.add(change);
        }
        return changes;
    }

    static JsonObject describe(RobotBody body, JsonObject context, JsonObject scene) {
        var current = snapshot(body);
        var changes = changes(context.getAsJsonObject("toolBaseline"), current);
        context.remove("toolBaseline");
        if (!changes.isEmpty()) scene.add("equipmentChanges", changes);
        if (context.has("slowMining")) scene.add("slowMining", context.remove("slowMining"));
        var targets = new LinkedHashSet<String>();
        if (context.get("lastResult") instanceof JsonObject last) {
            targets.add(Warehouse.get(last, "harvestBlock", ""));
            if (last.get("args") instanceof JsonObject args) {
                if (args.get("block") instanceof JsonPrimitive block) targets.add(block.getAsString());
                if ("resource.gather".equals(Warehouse.get(last, "tool", ""))) targets.add(Warehouse.get(args, "item", ""));
                if (args.get("targets") instanceof JsonObject items) targets.addAll(items.keySet());
            }
        }
        for (String key : List.of("stageObjective", TaskPlan.FIELD)) {
            if (context.get(key) instanceof JsonObject goal && goal.get("items") instanceof JsonObject items)
                targets.addAll(items.keySet());
        }
        var tools = new JsonObject();
        for (String name : targets) {
            var id = Identifier.tryParse(name);
            if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) continue;
            var state = BuiltInRegistries.BLOCK.getValue(id).defaultBlockState();
            if (state.requiresCorrectToolForDrops()) tools.add(id.toString(), capability(body, state));
            if (tools.size() >= 6) break;
        }
        if (!tools.isEmpty()) scene.add("harvestTools", tools);
        return current;
    }
}
