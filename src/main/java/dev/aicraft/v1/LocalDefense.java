package dev.aicraft.v1;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Items;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.phys.Vec3;

/** Tick-local, limited to hostile mobs threatening this body. */
final class LocalDefense implements Work {
    private final RobotBody body;
    private final int generation, selected;
    private final float health;
    private int ticks, quiet, strikes;
    private boolean shielding, retreat;
    private String threat="";
    private Navigation escape;

    LocalDefense(RobotBody body) {
        this.body=body;
        generation=body.generation();
        selected=body.player().getInventory().getSelectedSlot();
        health=body.player().getHealth();
    }

    static List<Mob> threats(RobotBody body) {
        var actor=body.player();
        if(actor.isFallFlying() || actor.containerMenu!=actor.inventoryMenu || actor.isUsingItem() && !actor.getUseItem().is(Items.SHIELD))
            return List.of();
        return actor.level().getEntitiesOfClass(Mob.class,actor.getBoundingBox().inflate(9),mob->
                mob instanceof Enemy && mob.isAlive() && actor.hasLineOfSight(mob) &&
                (mob.getTarget()==actor || actor.getLastHurtByMob()==mob && actor.distanceToSqr(mob)<25));
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (!body.online() || !actor.isAlive() || body.generation()!=generation) return Receipt.partial("BODY_CHANGED",progress());
        var threats=threats(body);
        ticks++;
        if(threats.isEmpty()) {
            cancelMove();
            releaseShield();
            return ++quiet>=12 ? Receipt.verified(progress()) : null;
        }
        if (ticks>=200) return Receipt.partial("THREAT_PERSISTS",progress());
        quiet=0;
        var closest=threats.stream().min(Comparator.comparingDouble(actor::distanceToSqr)).orElseThrow();
        threat=BuiltInRegistries.ENTITY_TYPE.getKey(closest.getType()).toString();
        retreat=retreat || actor.getHealth()<=9 || threats.size()>2 || threat.equals("minecraft:creeper");
        if(retreat) {
            if (escape==null) {
                var away=actor.position().subtract(closest.position()).multiply(1,0,1).normalize();
                escape=findEscape(away);
            }
            releaseShield();
            if (escape!=null && escape.tick()!=null) cancelMove();
            if(escape==null) { body.lookAt(closest.getEyePosition()); shield(); }
            return null;
        }
        body.stop();
        body.lookAt(closest.getEyePosition());
        if(actor.canAttack(closest) && actor.isWithinEntityInteractionRange(closest,0) && actor.getAttackStrengthScale(.5f)>=.95f) {
            if (strikes==0 && selectWeapon()) return null;
            releaseShield();
            actor.attack(closest);
            actor.swing(InteractionHand.MAIN_HAND,net.minecraft.world.item.component.SwingAnimation.DEFAULT,true);
            strikes++;
        } else shield();
        return null;
    }
    private Navigation findEscape(Vec3 away) {
        var actor=body.player();
        for(int distance:new int[]{6,4,2}) for (double side:new double[]{0,2,-2}) {
            var feet=BlockPos.containing(actor.position().add(away.scale(distance)).add(-away.z*side,0,away.x*side));
            if(!feet.equals(actor.blockPosition()) && WorldAccess.standable(actor.level(),actor,feet))
                return new Navigation(body,feet,Navigation.Mode.FEET,null);
        }
        return null;
    }
    private boolean selectWeapon() {
        var inventory=body.player().getInventory();
        var held=inventory.getSelectedItem();
        if (held.is(ItemTags.SWORDS) || held.is(ItemTags.AXES)) return false;
        for (int i=0;i<9;i++) {
            var stack=inventory.getItem(i);
            if (stack.is(ItemTags.AXES) || stack.is(ItemTags.SWORDS)) {
                inventory.setSelectedSlot(i);
                return true;
            }
        }
        return false;
    }
    private void shield() {
        var actor=body.player();
        if (!actor.isUsingItem() && actor.getOffhandItem().is(Items.SHIELD)) {
            actor.startUsingItem(InteractionHand.OFF_HAND);
            shielding=actor.isUsingItem();
        }
    }
    private void releaseShield() {
        var actor=body.player();
        if (shielding && actor.isUsingItem() && actor.getUseItem().is(Items.SHIELD)) actor.stopUsingItem();
        shielding=false;
    }
    private void cancelMove() { if (escape!=null) escape.cancel(); escape=null; }
    @Override public void cancel() {
        releaseShield(); cancelMove(); body.stop();
        if(body.generation()==generation) body.player().getInventory().setSelectedSlot(selected);
    }
    @Override public Object progress() {
        return Map.of("threat",threat,"strikes",strikes,"retreated",retreat,
                "healthLost",Math.max(0,health-body.player().getHealth()),"feet",WorldAccess.coords(body.player().blockPosition()));
    }
}
