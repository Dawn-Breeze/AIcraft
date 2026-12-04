package dev.aicraft.v1;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Items;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.phys.Vec3;

/** Tick-local combat for nearby threats and explicitly selected hostile mobs. */
final class LocalDefense implements Work {
    private final RobotBody body;
    private final int generation, selected;
    private final float health;
    private final BlockPos origin;
    private final UUID requested;
    private final Set<BlockPos> rejected=new HashSet<>();
    private int ticks, quiet, strikes, hits, defeats, guardTicks, nextMove;
    private boolean shielding, retreat, everRetreated;
    private float damage;
    private String threat="";
    private String phase="guard";
    private UUID target;
    private BlockPos targetPosition, moveTo;
    private Navigation movement;

    LocalDefense(RobotBody body) {
        this(body,null);
    }

    private LocalDefense(RobotBody body,UUID requested) {
        this.body=body;
        this.requested=requested;
        generation=body.generation();
        selected=body.player().getInventory().getSelectedSlot();
        health=body.player().getHealth();
        origin=body.player().blockPosition();
    }

    static void register(Tools tools) {
        tools.register("combat.engage","执行玩家明确要求的近战。entity 是 world.entities 返回的敌对生物 UUID；先到附近 12 格内，再调用。","entity","",
                (body,args)->new LocalDefense(body,UUID.fromString(Tools.string(args,"entity",36))));
    }

    static List<Mob> threats(RobotBody body) {
        var actor=body.player();
        if(actor.isFallFlying() || actor.containerMenu!=actor.inventoryMenu || actor.isUsingItem() && !actor.getUseItem().is(Items.SHIELD))
            return List.of();
        return actor.level().getEntitiesOfClass(Mob.class,actor.getBoundingBox().inflate(12),mob->
                mob instanceof Enemy && mob.isAlive() && (mob.getTarget()==actor
                        && (actor.hasLineOfSight(mob) || actor.distanceToSqr(mob)<=16)
                        || actor.getLastHurtByMob()==mob && actor.tickCount-actor.getLastHurtByMobTimestamp()<=80
                        && actor.distanceToSqr(mob)<=100));
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (!body.online() || !actor.isAlive() || body.generation()!=generation) return Receipt.partial("BODY_CHANGED",progress());
        if (requested!=null && defeats>0) return Receipt.verified(progress());
        var threats=new java.util.ArrayList<>(threats(body));
        Mob order=null;
        if (requested!=null) {
            var entity=actor.level().getEntity(requested);
            if (entity instanceof Mob mob && mob instanceof Enemy && mob.isAlive() && actor.distanceToSqr(mob)<=144) {
                order=mob;
                if (!threats.contains(mob)) threats.add(mob);
            } else return Receipt.blocked("HOSTILE_TARGET_UNAVAILABLE",progress());
            if (actor.containerMenu!=actor.inventoryMenu || actor.isFallFlying())
                return Receipt.blocked("COMBAT_BODY_BUSY",progress());
        }
        ticks++;
        if (threats.isEmpty()) {
            cancelMove();
            releaseShield();
            if (++quiet<12) return null;
            phase="disengaged";
            return Receipt.verified(progress());
        }
        if (ticks>=200) return Receipt.partial("THREAT_PERSISTS",progress());
        quiet=0;
        Mob closest=threats.stream().min(Comparator.comparingDouble(actor::distanceToSqr)).orElseThrow();
        Mob explosive=threats.stream().filter(mob -> mob instanceof Creeper && actor.distanceToSqr(mob)<64)
                .min(Comparator.comparingDouble(actor::distanceToSqr)).orElse(null);
        Mob opponent=explosive!=null ? explosive : order!=null ? order : threats.stream()
                .filter(mob -> mob.getUUID().equals(target)).findFirst().orElse(closest);
        if (!opponent.getUUID().equals(target)) {
            target=opponent.getUUID();
            targetPosition=null;
            rejected.clear();
            cancelMove();
        }
        threat=BuiltInRegistries.ENTITY_TYPE.getKey(opponent.getType()).toString();
        boolean detonate=opponent instanceof Creeper creeper && (creeper.isIgnited() || creeper.getSwellDir()>0);
        boolean creeperDanger=opponent instanceof Creeper && (requested==null || !requested.equals(opponent.getUUID()) || detonate);
        boolean needsRetreat=creeperDanger || actor.getHealth()<=9 || threats.size()>2;
        if (needsRetreat!=retreat) {
            retreat=needsRetreat;
            rejected.clear();
            cancelMove();
        }
        if (retreat) {
            phase="retreat";
            everRetreated=true;
            if (detonate && opponent instanceof Creeper creeper && creeper.getSwelling(1f)>.6f
                    && actor.distanceToSqr(opponent)<12.25 && actor.getOffhandItem().is(Items.SHIELD)) {
                cancelMove();
                guard(opponent,true);
                return null;
            }
            if (movement==null && ticks>=nextMove) startMove(escapeStance(threats,opponent));
            if (movement!=null) {
                releaseShield();
                tickMove();
            } else guard(opponent,detonate);
            return null;
        }
        boolean visible=actor.hasLineOfSight(opponent);
        if (visible && actor.canAttack(opponent) && actor.isWithinEntityInteractionRange(opponent,0)) {
            cancelMove();
            body.lookAt(opponent.getBoundingBox().getCenter());
            if (selectWeapon() || actor.getAttackStrengthScale(.5f)<.95f) {
                guard(opponent,false);
                return null;
            }
            phase="strike";
            strike(opponent);
            return null;
        }
        if (visible && origin.distSqr(opponent.blockPosition())<=144 && origin.distSqr(actor.blockPosition())<=144) {
            if (targetPosition==null || targetPosition.distSqr(opponent.blockPosition())>=4) {
                targetPosition=opponent.blockPosition();
                rejected.clear();
                cancelMove();
            }
            if (movement==null && ticks>=nextMove) startMove(attackStance(opponent));
            if (movement!=null) {
                phase="approach";
                releaseShield();
                tickMove();
                return null;
            }
        }
        cancelMove();
        guard(opponent,false);
        return null;
    }

    private void strike(Mob opponent) {
        var actor=body.player();
        releaseShield();
        float before=opponent.getHealth()+opponent.getAbsorptionAmount();
        actor.attack(opponent);
        actor.swing(InteractionHand.MAIN_HAND,net.minecraft.world.item.component.SwingAnimation.DEFAULT,true);
        strikes++;
        float dealt=Math.max(0,before-opponent.getHealth()-opponent.getAbsorptionAmount());
        if (dealt>0) {
            hits++;
            damage+=dealt;
        }
        if (!opponent.isAlive() && (requested==null || requested.equals(opponent.getUUID()))) defeats++;
    }

    private void guard(Mob opponent,boolean detonate) {
        var actor=body.player();
        if (!retreat) phase="guard";
        body.stop();
        body.lookAt(opponent.getEyePosition());
        shield();
        if (shielding) {
            guardTicks++;
            if (detonate) phase="explosion_guard";
        }
    }

    private void startMove(BlockPos destination) {
        nextMove=ticks+12;
        if (destination==null) return;
        moveTo=destination;
        movement=new Navigation(body,destination,Navigation.Mode.FEET,null).traversalOnly();
    }

    private void tickMove() {
        var result=movement.tick();
        if (result==null) return;
        if (!result.state().equals("verified")) rejected.add(moveTo);
        cancelMove();
    }

    private BlockPos escapeStance(List<Mob> threats,Mob closest) {
        var actor=body.player();
        var away=actor.position().subtract(closest.position()).multiply(1,0,1).normalize();
        BlockPos best=null;
        double separation=threats.stream().mapToDouble(actor::distanceToSqr).min().orElse(0);
        for (int distance : new int[]{6,4,2}) for (int side : new int[]{0,2,-2}) for (int dy : new int[]{0,1,-1}) {
            var feet=BlockPos.containing(actor.position().add(away.scale(distance)).add(-away.z*side,dy,away.x*side));
            var center=Vec3.atBottomCenterOf(feet);
            double score=threats.stream().mapToDouble(mob -> mob.position().distanceToSqr(center)).min().orElse(0);
            if (score<=separation+1 || !safeStance(feet)) continue;
            separation=score;
            best=feet;
        }
        return best;
    }

    private BlockPos attackStance(Mob mob) {
        var actor=body.player();
        var center=mob.blockPosition();
        BlockPos best=null;
        double score=Double.POSITIVE_INFINITY;
        for (var p : BlockPos.betweenClosed(center.offset(-2,-1,-2),center.offset(2,1,2))) {
            if (p.equals(center) || origin.distSqr(p)>144 || p.equals(actor.blockPosition())) continue;
            var feet=Vec3.atBottomCenterOf(p);
            var eye=feet.add(0,actor.getEyeHeight(),0);
            if (mob.getBoundingBox().distanceToSqr(eye)>actor.entityInteractionRange()*actor.entityInteractionRange()) continue;
            double cost=actor.blockPosition().distSqr(p);
            if (cost>=score || !safeStance(p) || !WorldAccess.loadedRay(actor.level(),eye,mob.getEyePosition())) continue;
            var ray=actor.level().clip(new net.minecraft.world.level.ClipContext(eye,mob.getEyePosition(),
                    net.minecraft.world.level.ClipContext.Block.COLLIDER,net.minecraft.world.level.ClipContext.Fluid.NONE,actor));
            if (ray.getType()!=net.minecraft.world.phys.HitResult.Type.MISS) continue;
            score=cost;
            best=p.immutable();
        }
        return best;
    }

    private boolean safeStance(BlockPos feet) {
        var actor=body.player();
        var support=WorldAccess.state(actor.level(),feet.below());
        return !rejected.contains(feet) && support!=null
                && !support.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                && !support.is(net.minecraft.world.level.block.Blocks.CAMPFIRE)
                && !support.is(net.minecraft.world.level.block.Blocks.SOUL_CAMPFIRE)
                && WorldAccess.standable(actor.level(),actor,feet);
    }
    private boolean selectWeapon() {
        var inventory=body.player().getInventory();
        var held=inventory.getSelectedItem();
        if (usableWeapon(held)) return false;
        for (var tag : List.of(ItemTags.SWORDS,ItemTags.AXES)) {
            for (int i=0;i<9;i++) {
                var stack=inventory.getItem(i);
                if (stack.is(tag) && usableWeapon(stack)) {
                    inventory.setSelectedSlot(i);
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean usableWeapon(net.minecraft.world.item.ItemStack item) {
        return (item.is(ItemTags.SWORDS) || item.is(ItemTags.AXES))
                && (!item.isDamageableItem() || item.getMaxDamage()-item.getDamageValue()>1);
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
    private void cancelMove() { if (movement!=null) movement.cancel(); movement=null; }
    @Override public List<String> recoveryEntities() { return requested==null?List.of():List.of(requested.toString()); }
    @Override public void cancel() {
        releaseShield(); cancelMove(); body.stop();
        if(body.generation()==generation) body.player().getInventory().setSelectedSlot(selected);
    }
    @Override public Object progress() {
        return Map.of("threat",threat,"phase",phase,"strikes",strikes,"hits",hits,"damage",damage,"defeats",defeats,
                "guardTicks",guardTicks,"retreated",everRetreated,"healthLost",Math.max(0,health-body.player().getHealth()),
                "feet",WorldAccess.coords(body.player().blockPosition()));
    }
}
