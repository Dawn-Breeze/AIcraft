package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Observes actual survival inventory without feeding hints or resources into the task. */
final class SurvivalProbe {
    private static final List<Item> MILESTONES = List.of(Items.CRAFTING_TABLE, Items.WOODEN_PICKAXE, Items.COBBLESTONE,
            Items.STONE_PICKAXE, Items.FURNACE, Items.RAW_IRON, Items.IRON_INGOT, Items.IRON_PICKAXE);
    private final Map<String, Long> firstHeldTick = new LinkedHashMap<>();
    private final JsonObject initial;

    SurvivalProbe(ServerPlayer actor) { initial = pack(actor); }

    void observe(long tick, ServerPlayer actor) {
        var inventory = actor.getInventory();
        for (int slot = 0; slot < 36; slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            if (stack.is(ItemTags.LOGS)) milestone("#minecraft:logs", tick);
            if (MILESTONES.contains(stack.getItem())) milestone(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), tick);
        }
    }

    private void milestone(String item, long tick) {
        if (firstHeldTick.putIfAbsent(item, tick) == null)
            AICraft.LOG.info("event=regression_survival_milestone tick={} item={}", tick, item);
    }

    JsonObject report(ServerPlayer actor) {
        var result = new JsonObject();
        result.add("initial", initial);
        result.add("final", pack(actor));
        result.add("firstHeldTick", AICraft.JSON.toJsonTree(firstHeldTick));
        return result;
    }

    static JsonObject pack(ServerPlayer actor) {
        var items = new LinkedHashMap<String, Integer>();
        var inventory = actor.getInventory();
        boolean hasIronPickaxe = false;
        int occupiedSlots = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            occupiedSlots++;
            items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
            if (slot < 36 && stack.is(Items.IRON_PICKAXE)) hasIronPickaxe = true;
        }
        return AICraft.JSON.toJsonTree(Map.of("occupiedSlots", occupiedSlots, "hasIronPickaxe", hasIronPickaxe, "items", items,
                "alive", actor.isAlive(), "health", actor.getHealth(), "hunger", actor.getFoodData().getFoodLevel(),
                "feet", WorldAccess.coords(actor.blockPosition()), "dimension", WorldAccess.dimension(actor.level()),
                "deaths", actor.getStats().getValue(Stats.CUSTOM.get(Stats.DEATHS)))).getAsJsonObject();
    }
}
