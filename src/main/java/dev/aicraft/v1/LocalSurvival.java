package dev.aicraft.v1;

import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.gamerules.GameRules;

/** Advances vanilla food use while the scheduler holds the current work in place. */
final class LocalSurvival {
    private static final int EAT_AT=14, REGEN_FOOD=18;
    private static final float RECOVER_AT=8, RESUME_AT=12;
    private static final int MEAL_TIMEOUT=65, RECOVERY_STALL=240;
    private record Meal(ServerPlayer actor,int previousSlot,int handSlot,int sourceSlot,ItemStack displaced,int uses,int deadline) {
        void restoreHand() {
            var inventory=actor.getInventory();
            var remaining=inventory.getItem(handSlot);
            if (sourceSlot!=handSlot && inventory.getItem(sourceSlot)==displaced
                    && (remaining.isEmpty() || remaining.is(Items.GOLDEN_CARROT))) {
                inventory.setItem(handSlot,displaced);
                inventory.setItem(sourceSlot,remaining);
                inventory.setChanged();
            }
            if (inventory.getSelectedSlot()==handSlot) inventory.setSelectedSlot(previousSlot);
        }
    }
    private ServerPlayer recovering;
    private float recoveryHealth;
    private int recoveryDeadline, nextAttempt;
    private Meal meal;
    private boolean holding;

    boolean tick(RobotBody body,int tick,BooleanSupplier yieldWork,BiConsumer<String,Map<String,Object>> report) {
        if (body==null || !body.online() || !body.player().isAlive()) {
            reset();
            return false;
        }
        var actor=body.player();
        if (recovering!=null && recovering!=actor) reset();
        if (meal!=null) {
            if (meal.actor()==actor && actor.isUsingItem() && tick<meal.deadline() && safeToStop(actor)) return true;
            boolean ate=meal.actor()==actor && uses(actor)>meal.uses();
            finishMeal();
            nextAttempt=tick+(ate?1:40);
            if (ate) report.accept("gear/ate",state(actor));
        }
        if (recovering!=null && actor.getHealth()>=Math.min(RESUME_AT,actor.getMaxHealth())) {
            recovering=null;
            report.accept("survival/recovered",state(actor));
        }
        int food=actor.getFoodData().getFoodLevel();
        boolean hungry=food<=EAT_AT || food<REGEN_FOOD && actor.getHealth()<actor.getMaxHealth();
        if (!(hungry || recovering!=null || actor.getHealth()<=RECOVER_AT)
                || !safeToStop(actor) || actor.isUsingItem() || actor.containerMenu!=actor.inventoryMenu) {
            holding=false;
            return false;
        }
        int carrot=HandInventory.find(actor,body.cargoSlot(),stack -> stack.is(Items.GOLDEN_CARROT));
        boolean canRegenerate=actor.level().getGameRules().get(GameRules.NATURAL_HEALTH_REGENERATION)
                && (food>=REGEN_FOOD || carrot>=0);
        boolean startRecovery=recovering==null && actor.getHealth()<=RECOVER_AT && canRegenerate && tick>=nextAttempt;
        boolean startMeal=hungry && carrot>=0 && tick>=nextAttempt;
        if (!(recovering!=null || startRecovery || startMeal) || !holding && !yieldWork.getAsBoolean()) {
            holding=false;
            return false;
        }
        holding=true;
        if (recovering!=null) {
            if (actor.getHealth()>recoveryHealth) {
                recoveryHealth=actor.getHealth();
                recoveryDeadline=tick+RECOVERY_STALL;
            }
            if (!canRegenerate || tick>=recoveryDeadline) {
                recovering=null;
                nextAttempt=tick+RECOVERY_STALL;
                report.accept("survival/recovery_deferred",state(actor));
            }
        } else if (startRecovery) {
            recovering=actor;
            recoveryHealth=actor.getHealth();
            recoveryDeadline=tick+RECOVERY_STALL;
            report.accept("survival/recovering",state(actor));
        }
        if (startMeal && tick>=nextAttempt) {
            body.stop();
            int previous=actor.getInventory().getSelectedSlot();
            int slot=HandInventory.hold(actor,carrot,body.cargoSlot());
            if (slot>=0) {
                var pending=new Meal(actor,previous,slot,carrot,actor.getInventory().getItem(carrot),uses(actor),tick+MEAL_TIMEOUT);
                var result=actor.gameMode.useItem(actor,actor.level(),actor.getMainHandItem(),InteractionHand.MAIN_HAND);
                if (result.consumesAction() && actor.isUsingItem() && actor.getUseItem().is(Items.GOLDEN_CARROT)) {
                    meal=pending;
                    return true;
                }
                pending.restoreHand();
            }
            nextAttempt=tick+40;
        }
        if (recovering==null) {
            holding=false;
            return false;
        }
        body.stop();
        return true;
    }

    private void finishMeal() {
        if (meal==null) return;
        var actor=meal.actor();
        if (actor.isUsingItem() && actor.getUseItem().is(Items.GOLDEN_CARROT)) actor.stopUsingItem();
        meal.restoreHand();
        meal=null;
    }

    void yieldToDefense() {
        finishMeal();
        holding=false;
    }

    void reset() {
        yieldToDefense();
        recovering=null;
        nextAttempt=0;
    }

    private static boolean safeToStop(ServerPlayer actor) {
        return actor.onGround() && !actor.isFallFlying() && !actor.isOnFire() && !actor.isInWater()
                && !actor.isInLava() && SafeExcavation.safeStanding(actor.level(),actor,actor.blockPosition());
    }

    private static int uses(ServerPlayer actor) {
        return actor.getStats().getValue(Stats.ITEM_USED.get(Items.GOLDEN_CARROT));
    }

    private static Map<String,Object> state(ServerPlayer actor) {
        return Map.of("health",actor.getHealth(),"food",actor.getFoodData().getFoodLevel(),
                "feet",WorldAccess.coords(actor.blockPosition()));
    }
}
