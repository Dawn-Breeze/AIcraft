package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect;
import net.minecraft.world.item.consume_effects.ConsumeEffect;

final class FoodRisk {
    private FoodRisk() {
    }

    static Map<String, Object> inspect(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return Map.of();
        }

        Consumable consumable = stack.get(DataComponents.CONSUMABLE);
        if (consumable == null || !stack.has(DataComponents.FOOD)) {
            return Map.of();
        }

        List<String> harmfulEffects = new ArrayList<>();
        for (ConsumeEffect consumeEffect : consumable.onConsumeEffects()) {
            if (!(consumeEffect instanceof ApplyStatusEffectsConsumeEffect applied)
                    || applied.probability() <= 0.0F) {
                continue;
            }

            for (MobEffectInstance effectInstance : applied.effects()) {
                if (effectInstance == null
                        || effectInstance.getEffect().value().getCategory() != MobEffectCategory.HARMFUL) {
                    continue;
                }

                var id = BuiltInRegistries.MOB_EFFECT.getKey(effectInstance.getEffect().value());
                if (id != null && !harmfulEffects.contains(id.toString())) {
                    harmfulEffects.add(id.toString());
                }
            }
        }

        if (harmfulEffects.isEmpty()) {
            return Map.of();
        }

        FoodProperties food = stack.get(DataComponents.FOOD);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nutrition", food == null ? 0 : food.nutrition());
        result.put("harmfulEffects", List.copyOf(harmfulEffects));
        result.put("advice", "补充饥饿值请改用安全食物。仅在确有特殊用途时直接使用该物品。");
        return result;
    }
}
