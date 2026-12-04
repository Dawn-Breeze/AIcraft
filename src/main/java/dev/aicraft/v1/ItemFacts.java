package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

final class ItemFacts {
    private static final Map<String, DataComponentType<?>> COMPONENTS = Map.ofEntries(
            Map.entry("potion_contents", DataComponents.POTION_CONTENTS),
            Map.entry("stored_enchantments", DataComponents.STORED_ENCHANTMENTS),
            Map.entry("enchantments", DataComponents.ENCHANTMENTS),
            Map.entry("custom_name", DataComponents.CUSTOM_NAME),
            Map.entry("dyed_color", DataComponents.DYED_COLOR),
            Map.entry("damage", DataComponents.DAMAGE),
            Map.entry("max_damage", DataComponents.MAX_DAMAGE),
            Map.entry("fireworks", DataComponents.FIREWORKS),
            Map.entry("firework_explosion", DataComponents.FIREWORK_EXPLOSION),
            Map.entry("map_id", DataComponents.MAP_ID),
            Map.entry("banner_patterns", DataComponents.BANNER_PATTERNS),
            Map.entry("trim", DataComponents.TRIM),
            Map.entry("ominous_bottle_amplifier", DataComponents.OMINOUS_BOTTLE_AMPLIFIER),
            Map.entry("block_state", DataComponents.BLOCK_STATE),
            Map.entry("instrument", DataComponents.INSTRUMENT));

    static Map<String, Object> stack(ServerLevel world, ItemStack stack) {
        var result = new LinkedHashMap<String, Object>();
        result.put("item", WorldAccess.item(stack));
        result.put("count", stack.getCount());
        if (!stack.isEmpty()) {
            var components = new JsonObject();
            var ops = RegistryOps.create(JsonOps.INSTANCE, world.registryAccess());
            COMPONENTS.forEach((key, type) -> {
                var value = encode(ops, stack, type);
                if (value != null && value.toString().length() <= 450) components.add(key, value);
            });
            if (!components.isEmpty()) result.put("components", components);
            var box=BoxedItems.contents(stack);
            if (box!=null) result.put("boxedContents",box);
        }
        return result;
    }

    static void checkFields(JsonObject components) {
        if (components.toString().length() > 1800 || components.keySet().stream().anyMatch(key -> type(key) == null && !key.equals(BoxedItems.FILTER))) {
            throw new IllegalArgumentException("UNKNOWN_OR_OVERSIZED_ITEM_COMPONENT_FILTER");
        }
        if (components.has(BoxedItems.FILTER)) {
            var box=SkillBook.object(components,BoxedItems.FILTER);
            Tools.string(box,"item",128);
            Tools.bool(box,"full");
        }
    }

    static boolean matches(ServerLevel world, ItemStack stack, JsonObject components) {
        if (components == null || components.isEmpty()) return true;
        var ops = RegistryOps.create(JsonOps.INSTANCE, world.registryAccess());
        return components.entrySet().stream().allMatch(entry -> entry.getKey().equals(BoxedItems.FILTER)
                ? BoxedItems.matches(stack,entry.getValue().getAsJsonObject())
                : entry.getValue().equals(encode(ops, stack, type(entry.getKey()))));
    }

    private static DataComponentType<?> type(String key) {
        return COMPONENTS.get(key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key);
    }

    private static <T> JsonElement encode(RegistryOps<JsonElement> ops, ItemStack stack, DataComponentType<T> type) {
        T value = stack.get(type);
        return value == null ? null : type.codecOrThrow().encodeStart(ops, value).result().orElse(null);
    }
}
