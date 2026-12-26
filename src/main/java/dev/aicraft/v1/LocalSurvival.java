package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import net.minecraft.core.registries.BuiltInRegistries;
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
    private record Meal(ServerPlayer actor,int previousSlot,int handSlot,int sourceSlot,ItemStack displaced,net.minecraft.world.item.Item foodItem,int uses,int deadline) {
        void restoreHand() {
            var inventory=actor.getInventory();
            var remaining=inventory.getItem(handSlot);
            if (sourceSlot!=handSlot && inventory.getItem(sourceSlot)==displaced
                    && (remaining.isEmpty() || remaining.is(foodItem))) {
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
    private WaterWork rescue;
    private int retrySwim, rescueTicks, shoreRetries;
    private boolean catchingBreath;
    private int swimFailures,releaseUntil;
    private final WaterWork.Failures failedSteps=new WaterWork.Failures();
    private net.minecraft.server.level.ServerLevel rescueLevel;
    private boolean afloat;
    boolean stranded(){return afloat;}
    private void clearSwim(){
        swimFailures=releaseUntil=shoreRetries=retrySwim=0;
        afloat=catchingBreath=false;
        failedSteps.clear();
    }

    boolean rescueTick(RobotBody body,int tick,Runnable suspend,BiConsumer<String,Map<String,Object>> report) {
        if (body==null || !body.online() || !body.player().isAlive()) {
            reset();
            return false;
        }
        var actor=body.player();
        if(rescueLevel!=actor.level()){
            if(rescue!=null)rescue.cancel();
            rescue=null;clearSwim();rescueLevel=actor.level();
        }
        if(rescue==null&&!catchingBreath&&!afloat&&swimFailures==0&&!WaterWork.danger(actor))return false;
        if(rescue==null&&safeToStop(actor)){
            if(catchingBreath)body.stop();
            clearSwim();
            return false;
        }
        if (rescue==null && catchingBreath) {
            if (actor.isInWater() && !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER)
                    && actor.getAirSupply()<260 && tick<retrySwim+55) {
                body.input(0,0,false,false,!actor.onGround(),false,false);
                return true;
            }
            catchingBreath=false;
            body.stop();
            if (actor.isInWater() && actor.getAirSupply()>=220 && shoreRetries++<1) {
                rescue=WaterWork.rescue(body,failedSteps);
                rescueTicks=0;
            }
        }
        if (rescue==null) {
            // Breathing at the surface is not a landing. Keep the failed attempts
            // across oxygen cycles, and leave planning free while buoyancy is held.
            if(!WaterWork.danger(actor))return false;
            if(tick<releaseUntil && actor.getAirSupply()>80){
                if(actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER))body.input(0,0,false,false,true,false,false);
                return false;
            }
            if (tick<retrySwim) {
                // Keep floating while waiting for the next local search, including in deep shafts.
                if (!actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER)) return false;
                body.input(0,0,false,false,true,false,false);
                return true;
            }
            shoreRetries=0;
            suspend.run();
            yieldToDefense();
            rescue=WaterWork.rescue(body,failedSteps);
            rescueTicks=0;
            report.accept("survival/water_escape",state(actor));
        }
        var result=rescue.tick();
        if (result==null && ++rescueTicks<240) return true;
        rescue.cancel();
        rescue=null;
        retrySwim=tick+12;
        catchingBreath=actor.isInWater() && !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER);
        String code=result==null?"WATER_ESCAPE_TIMEOUT":result.code();
        boolean stable=safeToStop(actor);
        if(stable)clearSwim();
        else if(++swimFailures>=3){
            releaseUntil=tick+200;swimFailures=0;catchingBreath=false;afloat=true;
            if(!code.equals("WATER_INLET_UNSEALED"))code="WATER_ESCAPE_STALLED";
        }
        var evidence=result!=null && result.evidence() instanceof Map<?,?> m?m:Map.of();
        report.accept("survival/water_result",Map.of("code",code,"body",state(actor),"dry",!actor.isInWater(),"stable",stable,
                "cause",result==null?"WATER_ESCAPE_TIMEOUT":result.code(),"attempt",code.equals("WATER_ESCAPE_STALLED")?3:swimFailures,
                "seal",evidence.containsKey("sealed")?evidence.get("sealed"):evidence.containsKey("inlet")?evidence.get("inlet"):""));
        return true;
    }

    boolean rescuing() { return rescue!=null || catchingBreath; }

    boolean tick(RobotBody body,int tick,BooleanSupplier yieldWork,BiConsumer<String,Map<String,Object>> report) {
        if (body==null || !body.online() || !body.player().isAlive()) {
            reset();
            return false;
        }
        var actor=body.player();
        if (recovering!=null && recovering!=actor) reset();
        if (meal!=null) {
            if (meal.actor()==actor && actor.isUsingItem() && tick<meal.deadline() && safeToStop(actor)) return true;
            var finished=meal;
            int used=finished.actor()==actor?mealUseCount(finished.uses(),uses(actor,finished.foodItem())):0;
            boolean ate=used>0;
            finishMeal();
            nextAttempt=tick+(ate?1:40);
            if (ate) report.accept("gear/ate",gearAte(itemId(finished.foodItem()),used,state(actor)));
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
        int foodSlot=chooseFood(actor,body.cargoSlot());
        boolean canRegenerate=actor.level().getGameRules().get(GameRules.NATURAL_HEALTH_REGENERATION)
                && (food>=REGEN_FOOD || foodSlot>=0);
        boolean startRecovery=recovering==null && actor.getHealth()<=RECOVER_AT && canRegenerate && tick>=nextAttempt;
        boolean startMeal=hungry && foodSlot>=0 && tick>=nextAttempt;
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
            int slot=HandInventory.hold(actor,foodSlot,body.cargoSlot());
            if (slot>=0) {
                var ingredient=actor.getInventory().getItem(slot).getItem();
                var pending=new Meal(actor,previous,slot,foodSlot,actor.getInventory().getItem(foodSlot),ingredient,uses(actor,ingredient),tick+MEAL_TIMEOUT);
                var result=actor.gameMode.useItem(actor,actor.level(),actor.getMainHandItem(),InteractionHand.MAIN_HAND);
                if (result.consumesAction() && actor.isUsingItem() && actor.getUseItem().is(ingredient)) {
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
        if (actor.isUsingItem() && actor.getUseItem().is(meal.foodItem())) actor.stopUsingItem();
        meal.restoreHand();
        meal=null;
    }

    void yieldToDefense() {
        finishMeal();
        holding=false;
    }

    void reset() {
        if (rescue!=null) rescue.cancel();
        rescue=null;
        clearSwim();rescueLevel=null;
        yieldToDefense();
        recovering=null;
        nextAttempt=0;
    }

    private static boolean safeToStop(ServerPlayer actor) {
        return actor.onGround() && !actor.isFallFlying() && !actor.isOnFire() && !actor.isInLava()
                && (actor.isInWater()? !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER)
                    && WaterWork.wading(actor,actor.blockPosition())
                    :SafeExcavation.safeStanding(actor.level(),actor,actor.blockPosition()));
    }

    static boolean edible(ItemStack stack){
        if(!CraftBatch.usable(stack)||stack.is(Items.CHORUS_FRUIT)||stack.is(Items.SUSPICIOUS_STEW))return false;
        var food=stack.get(net.minecraft.core.component.DataComponents.FOOD);
        var use=stack.get(net.minecraft.core.component.DataComponents.CONSUMABLE);
        return food!=null&&food.nutrition()>0&&use!=null&&use.onConsumeEffects().isEmpty();
    }

    static int chooseFood(ServerPlayer actor,java.util.function.IntPredicate cargo) {
        int best=-1;
        double score=-1;
        for(int i=0;i<36;i++){
            var stack=actor.getInventory().getItem(i);
            if(cargo.test(i)||!edible(stack))continue;
            var food=stack.get(net.minecraft.core.component.DataComponents.FOOD);
            double value=Math.min(20-actor.getFoodData().getFoodLevel(),food.nutrition())+food.saturation()*.65;
            if(value>score){score=value;best=i;}
        }
        return best;
    }

    static int foodNutrition(ServerPlayer actor,java.util.function.IntPredicate cargo){
        int total=0;
        for(int slot=0;slot<36;slot++){
            var stack=actor.getInventory().getItem(slot);
            if(!cargo.test(slot)&&edible(stack))total+=stack.getCount()*stack.get(net.minecraft.core.component.DataComponents.FOOD).nutrition();
        }
        return total;
    }

    static int mealUseCount(int before,int after){
        return after-before;
    }

    static Map<String,Object> gearAte(String item,int count,Map<String,Object> actorState){
        var event=new LinkedHashMap<String,Object>(actorState);
        event.put("item",item);
        event.put("count",count);
        return event;
    }

    private static String itemId(net.minecraft.world.item.Item item){
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }

    private static int uses(ServerPlayer actor,net.minecraft.world.item.Item item) {
        return actor.getStats().getValue(Stats.ITEM_USED.get(item));
    }

    private static Map<String,Object> state(ServerPlayer actor) {
        return Map.of("health",actor.getHealth(),"air",actor.getAirSupply(),"food",actor.getFoodData().getFoodLevel(),
                "feet",WorldAccess.coords(actor.blockPosition()));
    }
}
