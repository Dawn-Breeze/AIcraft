package dev.aicraft.v1;

import dev.aicraft.baritone.Baritone;
import dev.aicraft.baritone.api.pathing.goals.Goal;
import dev.aicraft.baritone.api.utils.PathCalculationResult;
import dev.aicraft.baritone.pathing.calc.AStarPathFinder;
import dev.aicraft.baritone.pathing.movement.CalculationContext;
import dev.aicraft.baritone.utils.pathing.Favoring;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Short-lived encounter evidence shared by work, defense and safety-resume checks. */
final class ThreatMonitor {
    private static final class Encounter {
        Vec3 actor,mob;
        long edits;
        int geometry,lastSeen,nextNative,noPathSince=-1,playerChecked=-1000,nativeMisses;
        boolean nativeBlocked,playerBlocked,isolated;
        AStarPathFinder probe;
        String reason="OBSERVING";
        void cancel() { if (probe!=null) probe.cancel(); probe=null; }
    }
    private final Map<UUID,Encounter> encounters=new HashMap<>();
    private ServerPlayer owner;
    private int generation=-1,nextNativeProbe,lastSlice=-1;

    List<Mob> actionable(RobotBody body,List<Mob> nearby) {
        var actor=body.player();
        int now=actor.tickCount;
        if (owner!=actor || generation!=body.generation()) {
            encounters.values().forEach(Encounter::cancel); encounters.clear();
            owner=actor; generation=body.generation(); nextNativeProbe=now; lastSlice=-1;
        }
        encounters.entrySet().removeIf(entry -> {
            if (now-entry.getValue().lastSeen<=100) return false;
            entry.getValue().cancel(); return true;
        });
        return nearby.stream().filter(mob -> !isolated(body,mob,now)).toList();
    }

    private boolean isolated(RobotBody body,Mob mob,int now) {
        var actor=body.player();
        var record=encounters.computeIfAbsent(mob.getUUID(),id -> new Encounter());
        record.lastSeen=now;
        boolean visible=actor.hasLineOfSight(mob);
        // Ground connectivity is not evidence about projectiles, explosions, teleporting
        // or special navigation. Those threats remain actionable even with no ground path.
        boolean meleePiglin=mob instanceof net.minecraft.world.entity.monster.piglin.Piglin
                && !mob.getMainHandItem().is(net.minecraft.world.item.Items.CROSSBOW)
                && !mob.getOffhandItem().is(net.minecraft.world.item.Items.CROSSBOW);
        boolean ordinaryGround=mob.getNavigation().getClass()==GroundPathNavigation.class
                && (!(mob instanceof RangedAttackMob)||meleePiglin) && !(mob instanceof Creeper) && !(mob instanceof Enderman);
        boolean recentlyHurt=actor.getLastHurtByMob()==mob && now-actor.getLastHurtByMobTimestamp()<=80;
        if (!ordinaryGround || recentlyHurt || actor.hurtTime>0 || visible && actor.distanceToSqr(mob)<=16
                || actor.isWithinEntityInteractionRange(mob,0) && visible) {
            reset(record,actor,mob,body.blockBreaks(),now);
            record.reason="IMMEDIATE_OR_UNMODELLED_THREAT";
            return false;
        }
        int geometry=geometry(actor,mob);
        if (record.actor==null || record.actor.distanceToSqr(actor.position())>.25
                || record.mob.distanceToSqr(mob.position())>.25 || record.edits!=body.blockBreaks() || record.geometry!=geometry) {
            reset(record,actor,mob,body.blockBreaks(),now);
            record.geometry=geometry;
        }
        if (now>=record.nextNative && now>=nextNativeProbe) {
            nextNativeProbe=now+2;
            record.nextNative=now+20;
            // createPath computes only; never changes the mob's target or movement.
            var path=mob.getNavigation().createPath(actor,0);
            // A null result is ambiguous in vanilla (including a completely sealed
            // start). Require repeated stable failures, never one null as proof.
            record.nativeMisses=path==null?record.nativeMisses+1:0;
            record.nativeBlocked=path!=null?!path.canReach():record.nativeMisses>=3;
            if (!record.nativeBlocked) {
                record.noPathSince=-1; record.playerBlocked=false; record.isolated=false; record.cancel();
                record.reason=path==null?"MOB_PATH_UNKNOWN":"MOB_CAN_APPROACH";
                return false;
            }
            if (record.noPathSince<0) record.noPathSince=now;
        }
        if (!record.nativeBlocked) return false;
        if (record.probe==null && now-record.playerChecked>=40) record.probe=playerProbe(body,mob,actor.blockPosition());
        if (record.probe!=null && lastSlice!=now) {
            lastSlice=now;
            if (record.probe.advance(750_000L)) {
                var result=record.probe.calculate(0,0);
                boolean unknown=record.probe.exhaustedNodeBudget() || !record.probe.unloadedChunks().isEmpty()
                        || result.getType()==PathCalculationResult.Type.EXCEPTION || result.getType()==PathCalculationResult.Type.CANCELLATION;
                record.playerBlocked=!unknown && result.getType()!=PathCalculationResult.Type.SUCCESS_TO_GOAL;
                record.reason=unknown?"PLAYER_PATH_UNKNOWN":record.playerBlocked?"LOCALLY_SEPARATED":"PLAYER_CAN_ENGAGE";
                record.playerChecked=now; record.cancel();
            }
        }
        record.isolated=record.nativeBlocked && record.playerBlocked && now-record.playerChecked<=60
                && record.noPathSince>=0 && now-record.noPathSince>=20;
        return record.isolated;
    }

    private static void reset(Encounter r,ServerPlayer actor,Mob mob,long edits,int now) {
        r.cancel(); r.actor=actor.position(); r.mob=mob.position(); r.edits=edits;
        r.nextNative=now; r.noPathSince=-1; r.playerChecked=-1000; r.nativeMisses=0;
        r.nativeBlocked=false; r.playerBlocked=false; r.isolated=false; r.reason="OBSERVING";
    }

    private static AStarPathFinder playerProbe(RobotBody body,Mob mob,BlockPos origin) {
        var actor=body.player();
        var engine=new Baritone(actor,java.util.Set.of(),body,pos -> false);
        engine.traversalOnly(true);
        var context=new CalculationContext(engine);
        Goal goal=new Goal() {
            public boolean isInGoal(int x,int y,int z) {
                var feet=new BlockPos(x,y,z);
                if (!SafeExcavation.safeStanding(actor.level(),actor,feet)) return false;
                var eye=Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0);
                if (mob.getBoundingBox().distanceToSqr(eye)>actor.entityInteractionRange()*actor.entityInteractionRange()
                        || !WorldAccess.loadedRay(actor.level(),eye,mob.getEyePosition())) return false;
                return actor.level().clip(new ClipContext(eye,mob.getEyePosition(),ClipContext.Block.COLLIDER,
                        ClipContext.Fluid.NONE,actor)).getType()==HitResult.Type.MISS;
            }
            public double heuristic(int x,int y,int z) { return 0; }
            public double heuristic() { return 0; }
        };
        var feet=engine.getPlayerContext().playerFeet();
        var probe=new AStarPathFinder(feet,feet.getX(),feet.getY(),feet.getZ(),goal,new Favoring(null,context),context);
        // This is a local engagement probe, not a claim that the entire world is
        // disconnected. Its evidence expires and native approach is checked every second.
        probe.transitionFilter((from,to) -> Math.abs(to.getY()-origin.getY())<=6
                && Math.abs(to.getX()-origin.getX())<=12 && Math.abs(to.getZ()-origin.getZ())<=12);
        return probe;
    }

    private static int geometry(ServerPlayer actor,Mob mob) {
        int hash=1;
        for (var center:List.of(actor.blockPosition(),mob.blockPosition()))
            for (var pos:BlockPos.betweenClosed(center.offset(-1,-1,-1),center.offset(1,2,1))) {
                var state=WorldAccess.state(actor.level(),pos);
                hash=31*hash+(state==null?0:state.hashCode());
            }
        return hash;
    }

    List<Map<String,Object>> evidence() {
        return encounters.entrySet().stream().limit(16).map(entry -> {
            var r=entry.getValue();
            return Map.<String,Object>of("entity",entry.getKey().toString(),"reason",r.reason,"isolated",r.isolated,
                    "mobPathBlocked",r.nativeBlocked,"localPlayerPathBlocked",r.playerBlocked,
                    "mobPosition",r.mob==null?List.of():List.of(r.mob.x,r.mob.y,r.mob.z));
        }).toList();
    }
}
