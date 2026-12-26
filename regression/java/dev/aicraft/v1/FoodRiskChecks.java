package dev.aicraft.v1;

import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect;
import net.minecraft.world.item.consume_effects.ConsumeEffect;

public final class FoodRiskChecks {
    private static final FoodProperties FOOD = new FoodProperties(5, 0.6F, false);

    private FoodRiskChecks() {
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries=net.minecraft.data.registries.VanillaRegistries.createWorldLookup();
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(e->e.apply());

        checkNonFood();
        checkPlainFood();
        require(!FoodRisk.inspect(new ItemStack(Items.PUFFERFISH)).isEmpty(),"vanilla pufferfish");
        requireEmpty(FoodRisk.inspect(new ItemStack(Items.COD)), "vanilla cod");
        checkHarmlessEffects();
        checkHarmfulEffect();
        checkMixedEffects();
        checkZeroProbabilityHarmfulEffect();
        checkHarmfulConsumableWithoutFood();
    }

    private static void checkNonFood() {
        requireEmpty(FoodRisk.inspect(new ItemStack(Items.STONE)), "non-food");
    }

    private static void checkPlainFood() {
        requireEmpty(FoodRisk.inspect(stack(FOOD)), "plain food");
    }

    private static void checkHarmlessEffects() {
        ApplyStatusEffectsConsumeEffect effect = effect(
                1.0F,
                new MobEffectInstance(MobEffects.REGENERATION, 100, 0));
        requireEmpty(FoodRisk.inspect(stack(FOOD, effect)), "harmless effects");
    }

    private static void checkHarmfulEffect() {
        ApplyStatusEffectsConsumeEffect effect = effect(
                1.0F,
                new MobEffectInstance(MobEffects.POISON, 100, 0));
        Map<String, Object> result = FoodRisk.inspect(stack(FOOD, effect));

        requireEquals(3, result.size(), "harmful result key count");
        requireEquals(5, result.get("nutrition"), "harmful nutrition");
        requireEquals(List.of("minecraft:poison"), result.get("harmfulEffects"), "harmful effect ids");
        require(result.get("advice") instanceof String advice && !advice.isBlank(), "harmful advice");
    }

    private static void checkMixedEffects() {
        ApplyStatusEffectsConsumeEffect effect = effect(
                1.0F,
                new MobEffectInstance(MobEffects.REGENERATION, 100, 0),
                new MobEffectInstance(MobEffects.POISON, 100, 0),
                new MobEffectInstance(MobEffects.WITHER, 100, 0));
        Map<String, Object> result = FoodRisk.inspect(stack(FOOD, effect));

        requireEquals(
                List.of("minecraft:poison", "minecraft:wither"),
                result.get("harmfulEffects"),
                "mixed effect ids");
    }

    private static void checkZeroProbabilityHarmfulEffect() {
        ApplyStatusEffectsConsumeEffect effect = effect(
                0.0F,
                new MobEffectInstance(MobEffects.POISON, 100, 0));
        requireEmpty(FoodRisk.inspect(stack(FOOD, effect)), "zero probability harmful effect");
    }

    private static void checkHarmfulConsumableWithoutFood() {
        ApplyStatusEffectsConsumeEffect effect = effect(
                1.0F,
                new MobEffectInstance(MobEffects.POISON, 100, 0));
        Map<String, Object> result = FoodRisk.inspect(stack(null, effect));

        requireEmpty(result, "non-food consumable");
    }

    private static ItemStack stack(FoodProperties food, ConsumeEffect... effects) {
        ItemStack stack = new ItemStack(Items.STONE);
        if (food != null) {
            stack.set(DataComponents.FOOD, food);
        }
        if (food != null || effects.length > 0) {
            stack.set(
                    DataComponents.CONSUMABLE,
                    new Consumable(
                            1.6F,
                            ItemUseAnimation.EAT,
                            SoundEvents.GENERIC_EAT,
                            true,
                            List.of(effects)));
        }
        return stack;
    }

    private static ApplyStatusEffectsConsumeEffect effect(
            float probability, MobEffectInstance... effectInstances) {
        return new ApplyStatusEffectsConsumeEffect(List.of(effectInstances), probability);
    }

    private static void requireEmpty(Map<String, Object> result, String label) {
        if (!result.isEmpty()) {
            throw new AssertionError(label + ": expected an empty map, got " + result);
        }
    }

    private static void requireEquals(Object expected, Object actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
