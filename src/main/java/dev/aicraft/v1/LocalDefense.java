package dev.aicraft.v1;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Items;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Tick-local combat for nearby threats and explicitly selected hostile mobs. */
final class LocalDefense implements Work {
    static final String THREAT_OBSTRUCTED="THREAT_OBSTRUCTED";
    private static final int COVER_CONFIRM_TICKS=20;
    private final RobotBody body;
    private final int generation, selected;
    private final float health;
    private final BlockPos origin;
    private final UUID requested;
    private final Set<UUID> screened;
    private final Set<BlockPos> rejected=new HashSet<>();
    private Set<BlockPos> encounterRejected=Set.of();
    private int ticks, quiet, strikes, hits, defeats, guardTicks, nextMove, coverTicks, creeperRearmUntil;
    private boolean shielding, retreat, everRetreated;
    private float damage, observedHealth;
    private String threat="";
    private String phase="guard";
    private UUID target;
    private BlockPos targetPosition, moveTo;
    private Navigation movement;
    private int stalledRounds;
    private int lastCombatProgress;
    private double bestRange=Double.POSITIVE_INFINITY;
    private String lastMoveIssue="";
    void continuation(int rounds,Set<BlockPos> failed){stalledRounds=rounds;encounterRejected=failed;}

    LocalDefense(RobotBody body,Set<UUID> screened) {
        this(body,null,screened);
    }

    private LocalDefense(RobotBody body,UUID requested,Set<UUID> screened) {
        this.body=body;
        this.requested=requested;
        this.screened=screened;
        generation=body.generation();
        selected=body.player().getInventory().getSelectedSlot();
        health=observedHealth=body.player().getHealth();
        origin=body.player().blockPosition();
    }

    static LocalDefense ordered(RobotBody body,UUID id){return new LocalDefense(body,id,null);}
    boolean defeatedRequested(){return requested!=null&&defeats>0;}
    static void register(Tools tools) {
        FieldActions.register(tools);
        tools.register("combat.engage","执行玩家明确要求的近战。entity 是 world.entities 返回的敌对生物 UUID；先到附近 12 格内，再调用。","entity","",
                (body,args)->new LocalDefense(body,UUID.fromString(Tools.string(args,"entity",36)),null));
    }

    static List<Mob> threats(RobotBody body,Set<UUID> screened) {
        var actor=body.player();
        if(actor.isFallFlying() || actor.containerMenu!=actor.inventoryMenu || actor.isUsingItem() && !actor.getUseItem().is(Items.SHIELD))
            return List.of();
        var threats=actor.level().getEntitiesOfClass(Mob.class,actor.getBoundingBox().inflate(12),mob->
                mob instanceof Enemy && mob.isAlive() && !WorldGuard.protectedMob(mob) && (mob.getTarget()==actor
                        && (actor.hasLineOfSight(mob) || actor.distanceToSqr(mob)<=16)
                        || recentlyAttackedBy(actor,mob) && actor.distanceToSqr(mob)<=100));
        threats=body.threatMonitor().actionable(body,threats);
        if (screened==null || screened.isEmpty()) return threats;
        screened.removeIf(id -> !(actor.level().getEntity(id) instanceof Mob mob) || !mob.isAlive()
                || actor.distanceToSqr(mob)>144 || !behindCover(actor,mob));
        return threats.stream().filter(mob -> !screened.contains(mob.getUUID())).toList();
    }

    private static boolean recentlyAttackedBy(ServerPlayer actor,Mob mob) {
        return actor.getLastHurtByMob()==mob && actor.tickCount-actor.getLastHurtByMobTimestamp()<=80;
    }

    private static boolean behindCover(ServerPlayer actor,Mob mob) {
        if (recentlyAttackedBy(actor,mob) || actor.hasLineOfSight(mob)
                || mob instanceof Creeper creeper && (creeper.isIgnited() || creeper.getSwellDir()>0)) return false;
        return blockedRay(actor,actor.getEyePosition(),mob.getEyePosition())
                && blockedRay(actor,actor.getBoundingBox().getCenter(),mob.getBoundingBox().getCenter());
    }

    private static boolean blockedRay(ServerPlayer actor,Vec3 from,Vec3 to) {
        var level=actor.level();
        return WorldAccess.loadedRay(level,from,to)
                && level.clip(new ClipContext(from,to,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,actor))
                        .getType()==HitResult.Type.BLOCK;
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (!body.online() || !actor.isAlive() || body.generation()!=generation) return Receipt.partial("BODY_CHANGED",progress());
        if (requested!=null && defeats>0) return Receipt.verified(progress());
        var threats=new java.util.ArrayList<>(threats(body,screened));
        Mob order=null;
        if (requested!=null) {
            var entity=actor.level().getEntity(requested);
            if (entity instanceof Mob mob && mob instanceof Enemy && mob.isAlive() && !WorldGuard.protectedMob(mob) && actor.distanceToSqr(mob)<=144) {
                order=mob;
                if (!threats.contains(mob)) threats.add(mob);
            } else return Receipt.blocked("HOSTILE_TARGET_UNAVAILABLE",progress());
            if (actor.containerMenu!=actor.inventoryMenu || actor.isFallFlying())
                return Receipt.blocked("COMBAT_BODY_BUSY",progress());
        }
        ticks++;
        float currentHealth=actor.getHealth();
        boolean unharmed=currentHealth>=observedHealth;
        observedHealth=currentHealth;
        if (threats.isEmpty()) {
            coverTicks=0;
            cancelMove();
            releaseShield();
            if (++quiet<12) return null;
            phase="disengaged";
            return Receipt.verified(progress());
        }
        quiet=0;
        if (screened!=null && unharmed && actor.onGround() && threats.stream().allMatch(mob -> behindCover(actor,mob))) {
            cancelMove();
            releaseShield();
            body.stop();
            phase="sheltered";
            threat=BuiltInRegistries.ENTITY_TYPE.getKey(threats.getFirst().getType()).toString();
            if (++coverTicks<COVER_CONFIRM_TICKS) return null;
            for (var mob : threats) screened.add(mob.getUUID());
            return new Receipt("verified",THREAT_OBSTRUCTED,progress());
        }
        coverTicks=0;
        if (ticks>=200) return Receipt.partial("THREAT_PERSISTS",progress());
        Mob closest=threats.stream().min(Comparator.comparingDouble(actor::distanceToSqr)).orElseThrow();
        Mob explosive=threats.stream().filter(mob -> mob instanceof Creeper && actor.distanceToSqr(mob)<64)
                .min(Comparator.comparingDouble(actor::distanceToSqr)).orElse(null);
        Mob opponent=explosive!=null ? explosive : order!=null ? order : threats.stream()
                .filter(mob -> mob.getUUID().equals(target)).findFirst().orElse(closest);
        if (!opponent.getUUID().equals(target)) {
            target=opponent.getUUID();
            lastCombatProgress=ticks; bestRange=Double.POSITIVE_INFINITY;
            creeperRearmUntil=0;
            targetPosition=null;
            rejected.clear();
            cancelMove();
        }
        threat=BuiltInRegistries.ENTITY_TYPE.getKey(opponent.getType()).toString();
        boolean detonate=opponent instanceof Creeper creeper && (creeper.isIgnited() || creeper.getSwellDir()>0);
        boolean visible=actor.hasLineOfSight(opponent);
        boolean inReach=visible && actor.canAttack(opponent) && actor.isWithinEntityInteractionRange(opponent,0);
        double range=actor.distanceToSqr(opponent);
        if (range<bestRange-.5) { bestRange=range; lastCombatProgress=ticks; }
        boolean creeperDanger=false;
        if (opponent instanceof Creeper creeper) {
            boolean armed=selectWeapon() || usableWeapon(actor.getMainHandItem());
            boolean charged=actor.getAttackStrengthScale(.5f)>=.95f;
            float fuse=creeper.getSwelling(1f);
            boolean opening=inReach && charged && fuse<.35f && ticks>=creeperRearmUntil;
            creeperDanger=creeper.isIgnited() || !armed || actor.getHealth()<14
                    || detonate && !opening || ticks<creeperRearmUntil && actor.distanceToSqr(opponent)<25;
        }
        boolean stalled=ticks-lastCombatProgress>=60;
        boolean exposed=requested==null && !inReach && visible && opponent instanceof net.minecraft.world.entity.monster.RangedAttackMob
                && (recentlyAttackedBy(actor,opponent) || actor.getHealth()<=14);
        boolean needsRetreat=creeperDanger || actor.getHealth()<=9 || threats.size()>2 || stalled
                || exposed || requested==null && threats.size()>=2 && actor.getHealth()<=13;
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
            if (movement==null && ticks>=nextMove) {
                if (stalled) stalledRounds=Math.max(1,stalledRounds);
                var cover=exposed && explosive==null ? coverStance(threats,opponent) : null;
                startMove(cover!=null?cover:escapeStance(threats,opponent));
            }
            if (movement!=null) {
                releaseShield();
                tickMove();
            } else guard(opponent,detonate);
            return null;
        }
        if (inReach) {
            cancelMove();
            body.lookAt(opponent.getBoundingBox().getCenter());
            if (selectWeapon() || actor.getAttackStrengthScale(.5f)<.95f) {
                guard(opponent,false);
                return null;
            }
            phase="strike";
            strike(opponent);
            if (opponent instanceof Creeper && opponent.isAlive()) creeperRearmUntil=ticks+12;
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
            lastCombatProgress=ticks;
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
        if (!result.state().equals("verified")) {
            rejected.add(moveTo); lastMoveIssue=result.code();
            if(screened!=null){
                encounterRejected.add(moveTo.immutable());
                if(encounterRejected.size()>32)encounterRejected.remove(encounterRejected.iterator().next());
            }
        }
        cancelMove();
    }

    // Look sideways as well as away. Running straight down an open lane keeps the shooter in sight.
    private BlockPos coverStance(List<Mob> threats,Mob shooter){
        var actor=body.player();var origin=actor.blockPosition();
        for(int radius:new int[]{3,5})for(int k=0;k<12;k++){
            double angle=k*Math.PI/6;
            var feet=origin.offset((int)Math.round(Math.cos(angle)*radius),0,(int)Math.round(Math.sin(angle)*radius));
            if(!actor.level().hasChunkAt(feet)||!MachineAccess.path(actor.level(),feet)||!safeStance(feet)
                    ||!SafeExcavation.dry(WorldAccess.state(actor.level(),feet)))continue;
            var center=Vec3.atBottomCenterOf(feet);
            if(threats.stream().anyMatch(m->m.position().distanceToSqr(center)<16))continue;
            if(blockedRay(actor,center.add(0,actor.getEyeHeight(),0),shooter.getEyePosition())
                    &&blockedRay(actor,center.add(0,.9,0),shooter.getBoundingBox().getCenter()))return feet;
        }
        return null;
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
            if (score<=separation+1 || !actor.level().hasChunkAt(feet) || !MachineAccess.path(actor.level(),feet) || !safeStance(feet)) continue;
            separation=score;
            best=feet;
        }
        if(best==null && stalledRounds>0){
            // Change the search envelope when narrow terrain blocked several consecutive exits.
            double bestScore=Double.NEGATIVE_INFINITY;
            var origin=actor.blockPosition();
            for(int radius=3;radius<=Math.min(12,5+stalledRounds*2);radius+=3)
                for(int k=0;k<12;k++)for(int dy=-2;dy<=2;dy++){
                    double angle=(k+stalledRounds*.27)*Math.PI/6;
                    var pos=origin.offset((int)Math.round(Math.cos(angle)*radius),dy,(int)Math.round(Math.sin(angle)*radius));
                    if(!actor.level().hasChunkAt(pos)||!MachineAccess.path(actor.level(),pos)||!safeStance(pos))continue;
                    double score=threats.stream().mapToDouble(m->m.position().distanceToSqr(Vec3.atBottomCenterOf(pos))).min().orElse(0);
                    if(score>bestScore && score>separation){best=pos;bestScore=score;}
                }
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
        return !rejected.contains(feet) && !encounterRejected.contains(feet) && support!=null
                && !support.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                && !support.is(net.minecraft.world.level.block.Blocks.CAMPFIRE)
                && !support.is(net.minecraft.world.level.block.Blocks.SOUL_CAMPFIRE)
                && WorldAccess.standable(actor.level(),actor,feet);
    }
    private boolean selectWeapon() {
        var inventory=body.player().getInventory();
        for (var tag : List.of(ItemTags.SWORDS,ItemTags.AXES)) {
            var held=inventory.getSelectedItem();
            if (held.is(tag) && usableWeapon(held)) return false;
            for (int i=0;i<36;i++) {
                var stack=inventory.getItem(i);
                if (stack.is(tag) && usableWeapon(stack) && HandInventory.hold(body.player(),i,body.cargoSlot())>=0) return true;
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
        if (!actor.isUsingItem() && actor.getOffhandItem().isEmpty()) {
            int slot=HandInventory.find(actor,body.cargoSlot(),stack -> stack.is(Items.SHIELD)
                    && (!stack.isDamageableItem() || stack.getMaxDamage()-stack.getDamageValue()>1));
            if (slot>=0) {
                actor.setItemSlot(net.minecraft.world.entity.EquipmentSlot.OFFHAND,actor.getInventory().removeItem(slot,1));
                actor.getInventory().setChanged();
            }
        }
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
        return Map.ofEntries(Map.entry("threat",threat),Map.entry("phase",phase),Map.entry("strikes",strikes),
                Map.entry("hits",hits),Map.entry("damage",damage),Map.entry("defeats",defeats),
                Map.entry("guardTicks",guardTicks),Map.entry("coverTicks",coverTicks),Map.entry("retreated",everRetreated),
                Map.entry("ticksWithoutCombatProgress",ticks-lastCombatProgress),Map.entry("lastMoveIssue",lastMoveIssue),
                Map.entry("threatAssessment",body.threatMonitor().evidence()),
                Map.entry("healthLost",Math.max(0,health-body.player().getHealth())),
                Map.entry("feet",WorldAccess.coords(body.player().blockPosition())));
    }
}
