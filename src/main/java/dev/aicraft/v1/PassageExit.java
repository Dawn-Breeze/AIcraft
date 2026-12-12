package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/** Retreats along confirmed or walkable passages before opening a new way out. */
final class PassageExit implements Work {
    private static final int MAX_LOCAL_RANGE=240, MAX_LOCAL_ATTEMPTS=6;
    private static final int DIG_BLOCK_BUDGET=1000, DIG_STEP_BUDGET=350, MAX_DIG_TARGETS=4;
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos destination;
    private final RouteChunkWindow window;
    private final List<BlockPos> entrances;
    private final Set<ExcavationPassages.Connection> blocked=new HashSet<>();
    private final Set<BlockPos> tried=new HashSet<>();
    private final Set<BlockPos> triedDigTargets=new LinkedHashSet<>();
    private final List<Map<String,Object>> failures=new ArrayList<>();
    private List<BlockPos> path;
    private Navigation walking;
    private SafeExcavation excavation;
    private BlockPos from, target, reachedExit, digOrigin;
    private boolean local, usedLocal, needsReplan, reconnecting, reconnectAttempted, budgetReached;
    private int index, steps, waited, dug, dugSteps;

    static PassageExit find(RobotBody body,BlockPos destination) {
        var actor=body.player();
        if (TerrainEnvironment.openExit(actor.level(),actor.blockPosition())) return null;
        var passages=body.excavationPassages();
        if (destination!=null && passages.contains(actor.level(),destination)
                && !TerrainEnvironment.exposed(actor.level(),destination)) return null;
        var path=passages.retreat(actor,destination,Set.of());
        var entrances=passages.nearbyEntrances(actor);
        return path.isEmpty() && entrances.isEmpty() && !passages.nearMining(actor)?null
                :new PassageExit(body,destination,path,entrances);
    }

    private PassageExit(RobotBody body,BlockPos destination,List<BlockPos> path,List<BlockPos> entrances) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        this.destination=destination;
        this.path=path;
        this.entrances=entrances;
        window=new RouteChunkWindow(world);
    }

    @Override public Receipt tick() {
        if (body.player()!=actor || actor.level()!=world) return Receipt.blocked("BODY_CHANGED",progress());
        if (excavation!=null || digOrigin!=null) return excavateExit();
        if (needsReplan) {
            replan();
            needsReplan=false;
        }
        if (target==null) {
            if (actor.onGround() && ExcavationPassages.verifiedExit(actor,actor.blockPosition())) {
                reachedExit=actor.blockPosition().immutable();
                return Receipt.verified(progress());
            }
            local=index>=path.size();
            target=local?localTarget():path.get(index);
            if (target==null) {
                digOrigin=actor.blockPosition().immutable();
                return excavateExit();
            }
            from=actor.blockPosition().immutable();
        }
        if (walking==null) {
            var chunks=new LinkedHashSet<ChunkPos>();
            if (local) RouteChunkWindow.area(chunks,target,0);
            else for (int i=index;i<Math.min(index+12,path.size());i++) RouteChunkWindow.area(chunks,path.get(i),0);
            if (!window.update(chunks,4)) return ++waited<120?null:reject("PASSAGE_EXIT_CHUNK_TIMEOUT");
            if (!SafeExcavation.safeStanding(world,actor,target)
                    || local && entrances.contains(target) && !ExcavationPassages.verifiedExit(actor,target))
                return reject("PASSAGE_EXIT_STANCE_CHANGED");
            if (local) usedLocal=true;
            walking=new Navigation(body,target,Navigation.Mode.FEET,null).traversalOnly();
            waited=0;
        }
        var result=walking.tick();
        if (result==null && ++waited<(local?1800:120)) return null;
        walking.cancel();
        walking=null;
        if (result==null || !result.state().equals("verified")) return reject(result==null?"PASSAGE_EXIT_WALK_TIMEOUT":result.code());
        if (local) {
            tried.add(target);
            replan();
        } else {
            index++;
            steps++;
        }
        target=null;
        waited=0;
        return null;
    }

    private BlockPos localTarget() {
        if (tried.size()>=MAX_LOCAL_ATTEMPTS) return null;
        var feet=actor.blockPosition();
        var nearby=body.excavationPassages().reconnectPoints(actor,blocked,tried);
        if (!nearby.isEmpty() && feet.distSqr(nearby.getFirst())<=32*32) return nearby.getFirst();
        for (var entrance : entrances)
            if (!tried.contains(entrance) && !feet.equals(entrance) && feet.distSqr(entrance)<=MAX_LOCAL_RANGE*MAX_LOCAL_RANGE)
                return entrance;
        return nearby.isEmpty()?null:nearby.getFirst();
    }

    private Receipt reject(String code) {
        budgetReached|=code.equals("SEARCH_BUDGET");
        if (failures.size()<12) failures.add(Map.of("target",WorldAccess.coords(target),"code",code));
        if (local) tried.add(target);
        else blocked.add(new ExcavationPassages.Connection(from,target));
        target=null;
        waited=0;
        replan();
        return null;
    }

    private void replan() {
        path=blocked.size()>8?List.of():body.excavationPassages().retreat(actor,destination,blocked);
        index=0;
    }

    private Receipt excavateExit() {
        var feet=actor.blockPosition();
        if (actor.onGround() && ExcavationPassages.verifiedExit(actor,feet)) {
            reachedExit=feet.immutable();
            if (dug>0 || excavation!=null && excavation.excavated()>0)
                body.excavationPassages().rememberDugExit(actor,digOrigin);
            return Receipt.verified(progress());
        }
        if (excavation==null) {
            if (!actor.onGround()) return ++waited<40?null:failed();
            if (dug>=DIG_BLOCK_BUDGET || dugSteps>=DIG_STEP_BUDGET || triedDigTargets.size()>=MAX_DIG_TARGETS)
                return failed();
            // A short dry connection to a verified return path can avoid an entire new staircase.
            if (!reconnectAttempted && blocked.size()<=8) {
                reconnectAttempted=true;
                target=body.excavationPassages().reconnectPoints(actor,blocked,Set.of()).stream()
                        .filter(p -> feet.distSqr(p)<=32*32).findFirst().orElse(null);
                reconnecting=target!=null;
            }
            if (!reconnecting) target=digTarget(feet);
            if (target==null) return failed();
            waited=0;
            if (reconnecting) excavation=SafeExcavation.egress(body,target,Math.min(120,DIG_BLOCK_BUDGET-dug),
                    Math.min(48,DIG_STEP_BUDGET-dugSteps)).reconnect();
            else {
                triedDigTargets.add(target);
                excavation=SafeExcavation.egress(body,target,DIG_BLOCK_BUDGET-dug,DIG_STEP_BUDGET-dugSteps);
            }
        }
        var chunks=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(chunks,feet,0);
        RouteChunkWindow.area(chunks,target,0);
        var result=window.update(chunks,2)?excavation.tick()
                :++waited<120?null:Receipt.blocked("PASSAGE_EXIT_CHUNK_TIMEOUT");
        if (result==null) return null;
        dug+=excavation.excavated();
        dugSteps+=excavation.passageStats().steps();
        excavation.cancel();
        excavation=null;
        budgetReached|=result.code().equals("EXCAVATION_SEARCH_BUDGET");
        if (reconnecting) {
            reconnecting=false;
            replan();
            if (!path.isEmpty()) digOrigin=null;
        }
        if (!result.state().equals("verified") && failures.size()<16)
            failures.add(Map.of("target",WorldAccess.coords(target),"code",result.code(),"excavation",result.evidence()));
        target=null;
        waited=0;
        return null;
    }

    private BlockPos digTarget(BlockPos feet) {
        var candidates=new LinkedHashSet<BlockPos>();
        for (var entrance : entrances) {
            if (entrance.distSqr(feet)<=128*128 && ExcavationPassages.verifiedExit(actor,entrance)) candidates.add(entrance);
        }
        for (int dx=-20;dx<=20;dx+=5) {
            for (int dz=-20;dz<=20;dz+=5) {
                var column=feet.offset(dx,0,dz);
                var top=TerrainEnvironment.surfaceY(world,column);
                if (top==null) continue;
                var exit=column.atY(top);
                if (ExcavationPassages.verifiedExit(actor,exit)) candidates.add(exit);
            }
        }
        return candidates.stream().filter(pos -> triedDigTargets.stream().noneMatch(old ->
                        Math.abs(old.getX()-pos.getX())+Math.abs(old.getZ()-pos.getZ())<8))
                .min(Comparator.comparingInt(pos -> Math.max(0,pos.getY()-feet.getY())
                        +Math.abs(pos.getX()-feet.getX())+Math.abs(pos.getZ()-feet.getZ())))
                .orElse(null);
    }

    private Receipt failed() {
        String code=budgetReached?"PASSAGE_EXIT_SEARCH_BUDGET":"PASSAGE_EXIT_BLOCKED";
        return steps==0 && !usedLocal && dug==0 && dugSteps==0 ? Receipt.blocked(code,progress())
                : Receipt.partial(code,progress());
    }

    @Override public boolean yieldForDefense() {
        if (excavation!=null) return excavation.yieldForDefense();
        if (walking!=null) {
            walking.cancel();
            walking=null;
        }
        target=null;
        waited=0;
        needsReplan=true;
        return true;
    }

    @Override public Map<String,Object> progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("steps",steps);
        result.put("excavationSteps",dugSteps+(excavation==null?0:excavation.passageStats().steps()));
        result.put("searchBudgetReached",budgetReached);
        result.put("reconnectAttempted",reconnectAttempted);
        result.put("remaining",path.size()-index);
        result.put("feet",WorldAccess.coords(actor.blockPosition()));
        result.put("method",digOrigin!=null?"safe_excavation":usedLocal?"local_navigation":"confirmed_passage");
        if (reachedExit!=null) result.put("entrance",WorldAccess.coords(reachedExit));
        if (target!=null) result.put("target",WorldAccess.coords(target));
        if (!entrances.isEmpty()) result.put("knownEntrances",entrances.stream().map(WorldAccess::coords).toList());
        result.put("reroutes",blocked.size());
        result.put("failedTargets",List.copyOf(failures));
        if (digOrigin!=null) {
            result.put("excavated",dug+(excavation==null?0:excavation.excavated()));
            result.put("excavationTargets",triedDigTargets.stream().map(WorldAccess::coords).toList());
        }
        result.put("tickets",window.progress());
        return result;
    }

    @Override public void cancel() {
        if (excavation!=null) excavation.cancel();
        if (walking!=null) walking.cancel();
        window.close();
        body.stop();
    }
}
