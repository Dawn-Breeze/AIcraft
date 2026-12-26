package dev.aicraft.v1;

import dev.aicraft.baritone.Baritone;
import dev.aicraft.baritone.api.pathing.goals.Goal;
import dev.aicraft.baritone.api.pathing.goals.GoalBlock;
import dev.aicraft.baritone.api.pathing.goals.GoalComposite;
import dev.aicraft.baritone.api.utils.PathCalculationResult;
import dev.aicraft.baritone.pathing.calc.AStarPathFinder;
import dev.aicraft.baritone.pathing.path.PathExecutor;
import dev.aicraft.baritone.utils.pathing.Favoring;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

final class Navigation implements Work {
    enum Mode { FEET, NEAR, TOP, TOUCH }

    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos target;
    private final BlockPos origin;
    private final Mode mode;
    private final String expectedBlock;
    private final Direction face;
    private Vec3 localHit;
    private final Baritone engine;
    private final int generation;
    private final int radius, vertical;
    private AStarPathFinder search;
    private PathExecutor path;
    private Goal goal;
    private Goal suppliedGoal;
    private BlockPos lastPrefix, blocker, searchStart;
    private BlockState lastTargetState;
    private String issue;
    private int ticks, stable, segments, retries, nodes;
    private BlockHitResult contact;
    private boolean captureSamples;
    private boolean exploreFrontier;
    private boolean traversalOnly;
    private boolean targetSampled;
    private BlockPos keepClear;
    private int waitingAtFrontier;
    private int invalidations;
    private List<BlockPos> samples=List.of();
    private List<ChunkPos> unloadedChunks=List.of();
    private final java.util.Map<BlockPos,BlockState> pathStates=new LinkedHashMap<>();

    Navigation(RobotBody body, BlockPos target, Mode mode, String expectedBlock) {
        this(body, target, mode, expectedBlock, null);
    }

    Navigation(RobotBody body, BlockPos target, Mode mode, String expectedBlock, Direction face) {
        this(body, target, mode, expectedBlock, face, 1, 1);
    }

    Navigation(RobotBody body, BlockPos target, Mode mode, String expectedBlock, Direction face, int radius, int vertical) {
        this.body = body;
        actor = body.player(); world = actor.level(); generation = body.generation();
        this.target = target; this.mode = mode; this.expectedBlock = expectedBlock; this.face = face;
        this.radius = radius; this.vertical = vertical;
        origin = actor.blockPosition().immutable();
        engine = new Baritone(actor, mode == Mode.FEET ? Set.of() : Set.of(target), body,
                pos -> SafeExcavation.safeToOpen(world,actor,pos,WorldAccess.state(world,pos)));
    }

    static Mode mode(String name) { return Mode.valueOf(name.toUpperCase(Locale.ROOT)); }
    BlockHitResult contact() { return contact; }
    Navigation captureSamples() { captureSamples=true; return this; }
    Navigation exploreFrontier() { exploreFrontier=true; return this; }
    private boolean shoreWalk;
    Navigation shoreWalk(){shoreWalk=true;return dryPassage();}
    private boolean dryPassage;
    Navigation dryPassage() { dryPassage=true; return traversalOnly(); }
    private boolean descent;
    private int movementChecks, impossible, wetSteps, steepSteps, protectedSteps, unsafeSteps, canopySteps;
    private boolean dryStep(BlockPos from,BlockPos to){
        if(!SafeExcavation.dry(WorldAccess.state(world,to))||!SafeExcavation.dry(WorldAccess.state(world,to.above()))){
            wetSteps++;return false;
        }
        if(shoreWalk){
            if(Math.abs(from.getX()-to.getX())+Math.abs(from.getZ()-to.getZ())!=1
                    || Math.abs(from.getY()-to.getY())>1||!LavaSurvey.dryLanding(actor,to)){
                unsafeSteps++;return false;
            }
            return true;
        }
        if(!descent)return true;
        if(from.getY()-to.getY()>2||origin.distSqr(to)>24*24){steepSteps++;return false;}
        if(MachineAccess.protectedAt(world,to)){protectedSteps++;return false;}
        if(SafeExcavation.safeStanding(world,actor,to))return true;
        if(!suppliedGoal.isInGoal(to.getX(),to.getY(),to.getZ())&&RespawnDescent.canopy(world,actor,to)){
            canopySteps++;return true;
        }
        unsafeSteps++;return false;
    }
    Navigation descent(){descent=true;return dryPassage();}
    private BlockPos accessTarget;
    private net.minecraft.world.entity.Entity accessEntity;
    private net.minecraft.world.phys.AABB sampledBounds;
    private boolean limited;
    private int candidates,denied,obstructed,outOfReach;
    private int unstandable,placementConflict,rayBlocked;
    Navigation entity(net.minecraft.world.entity.Entity e){
        accessEntity=e;
        sampledBounds=e.getBoundingBox();
        return container(e.blockPosition());
    }
    Navigation container(BlockPos pos){accessTarget=pos;return traversalOnly();}
    Navigation traversalOnly() { traversalOnly=true; return this; }
    /** A goal set is searched together; do not reduce it to the nearest coordinate. */
    Navigation goal(Goal value) { suppliedGoal=value; return this; }
    List<BlockPos> reachableSamples() { return samples; }
    void aimAt(Vec3 local) { localHit=local; }
    private java.util.function.Function<Vec3,BlockHitResult> resolver;
    Navigation contactResolver(java.util.function.Function<Vec3,BlockHitResult> fn){resolver=fn;return this;}
    private BlockHitResult contactFrom(Vec3 eye) {
        if(resolver!=null)return resolver.apply(eye);
        if (localHit==null) return WorldAccess.contact(actor,eye,target,face);
        var point=Vec3.atLowerCornerOf(target).add(localHit);
        var end=point.add(point.subtract(eye).normalize().scale(.002));
        if (eye.distanceTo(point)>actor.blockInteractionRange() || !WorldAccess.loadedRay(world,eye,end)) return null;
        var hit=world.clip(new net.minecraft.world.level.ClipContext(eye,end,net.minecraft.world.level.ClipContext.Block.OUTLINE,
                net.minecraft.world.level.ClipContext.Fluid.NONE,actor));
        return hit.getType()==net.minecraft.world.phys.HitResult.Type.BLOCK && hit.getBlockPos().equals(target) &&
                (face==null || hit.getDirection()==face) && hit.getLocation().distanceToSqr(point)<.003 ? hit : null;
    }

    private List<BlockPos> remaining=List.of();
    private PathExecutor shown;
    private int shownIndex=-1;
    private BlockPos operationTarget;
    void operationTarget(BlockPos pos){operationTarget=pos;}

    @Override public Receipt tick() {
        var receipt=advance();
        if(receipt==null){
            var active=stable==0?path:null;
            int index=active==null?-1:active.getPosition();
            if(active!=shown||shownIndex!=index){
                shown=active;shownIndex=index;
                if(active==null)remaining=List.of();
                else{
                    var positions=active.getPath().positions();
                    int start=Math.clamp(index+1,0,positions.size());
                    remaining=List.copyOf(positions.subList(start,positions.size()));
                }
            }
            var block=operationTarget!=null?operationTarget:accessTarget!=null?accessTarget:
                    suppliedGoal==null&&(mode==Mode.TOUCH||mode==Mode.TOP)?target:null;
            GuideFeed.route(WorldAccess.dimension(world),remaining,accessEntity==null?block:null,accessEntity==null?null:accessEntity.getUUID(),blocker);
        }
        return receipt;
    }

    private Receipt advance() {
        if (!body.online() || body.generation() != generation || actor.level() != world || !actor.isAlive()) {
            return finish("BODY_CHANGED");
        }
        if(shoreWalk && !LavaSurvey.dryLanding(actor,target))return finish("NO_DRY_LANDING");
        if(accessEntity!=null){
            if(accessEntity.isRemoved()||accessEntity.level()!=world||world.getEntityInAnyDimension(accessEntity.getUUID())!=accessEntity)
                return finish("ENTITY_CHANGED");
            if(!accessEntity.blockPosition().equals(accessTarget))return finish("ENTITY_MOVED");
            if(!sampledBounds.equals(accessEntity.getBoundingBox())&&ticks%5==0){
                sampledBounds=accessEntity.getBoundingBox();
                if(!invalidate("ENTITY_MOVED"))return finish("ENTITY_MOVED");
            }
        }
        if(accessTarget!=null&&ticks==0&&world.isLoaded(accessTarget))MachineAccess.refreshFor(world,accessTarget);
        if(accessTarget!=null&&world.isLoaded(accessTarget)
                && MachineAccess.accessible(actor,actor.blockPosition(),actor.getEyePosition(),accessTarget,accessEntity))return finish(null);
        if (++ticks > 20 * (descent?25:90)) return finish("NAVIGATION_TIMEOUT");
        if (suppliedGoal==null && (world.isOutsideBuildHeight(target) || !world.getWorldBorder().isWithinBounds(target)))
            return finish("TARGET_OUTSIDE_WORLD");
        if (suppliedGoal==null && actor.blockPosition().distSqr(target) > 256 * 256) return finish("TARGET_OUT_OF_RANGE");
        var state = WorldAccess.state(world, target);
        if (suppliedGoal==null && state==null && !exploreFrontier) return finish("TARGET_UNLOADED");
        engine.traversalOnly(traversalOnly || state==null);
        if (state!=null && expectedBlock!=null && !expectedBlock.equals(WorldAccess.id(state))) return finish("TARGET_CHANGED");
        if (accessTarget==null && resolver==null && state!=null && (mode==Mode.TOUCH || mode==Mode.TOP) && state.isAir()) return finish("TARGET_IS_AIR");
        if (suppliedGoal==null && state!=null && mode==Mode.FEET && state.getFluidState().isEmpty()) {
            var below=WorldAccess.state(world,target.below());
            if (below!=null && below.getCollisionShape(world,target.below()).isEmpty()
                    && state.getCollisionShape(world,target).isEmpty())
                return finish("TARGET_HAS_NO_SUPPORT");
        }
        if (suppliedGoal==null && targetSampled && (geometryChanged(lastTargetState,state,target)
                || mode==Mode.TOUCH && lastTargetState!=state)) {
            if (!invalidate("TARGET_STATE_UPDATED")) return finish("NAVIGATION_STALLED");
            waitingAtFrontier=0;
        }
        lastTargetState=state;
        targetSampled=true;
        var pathing = engine.getPathingBehavior();
        pathing.prepareTick();
        if (waitingAtFrontier!=0) {
            if (unloadedChunks.stream().anyMatch(this::loaded)) {
                waitingAtFrontier=0;
                unloadedChunks=List.of();
                goal=null;
                lastPrefix=null;
                issue="FRONTIER_CHUNK_LOADED";
            } else return ticks-waitingAtFrontier>=20 ? finish("UNLOADED_FRONTIER") : null;
        }
        if ((suppliedGoal!=null || state!=null) && accessTarget==null && atGoal()) {
            engine.stop();
            if (++stable >= 3) return finish(null);
            return null;
        }
        stable = 0;
        if (path != null) {
            if (ticks%3==0 && remainingPathChanged()) {
                return invalidate("PATH_BLOCK_UPDATED") ? null : finish("NAVIGATION_STALLED");
            }
            path.onTick();
            if (path.failed() || path.finished()) {
                issue = path.failed() ? path.failure() : "SEGMENT_ENDED";
                if (path.failed()) blocker = path.failurePosition();
                path = null;
                pathStates.clear();
                if (blocker!=null || overlapsPlacement()) goal=null;
                engine.stop();
                if (++retries > 6) return finish("NAVIGATION_STALLED");
            } else {
                engine.getInputOverrideHandler().apply(path.isSprinting());
            }
            return null;
        }
        if (!actor.onGround() && !actor.isInWater()) return null;
        var feet = pathing.ctx.playerFeet();
        if (search != null && !feet.equals(searchStart)) {
            search.cancel();
            search = null;
            pathing.setSearch(null);
            issue = "START_CHANGED_DURING_SEARCH";
            if (++retries > 6) return finish("NAVIGATION_STALLED");
        }
        if (search == null) {
            if (goal==null) goal=suppliedGoal!=null?suppliedGoal:
                    state==null ? new GoalBlock(mode==Mode.TOP?target.above():target) : makeGoal();
            if (goal == null) return finish(limited?"INTERACTION_SCAN_INCOMPLETE":"NO_INTERACTION_STANCE");
            if (segments >= 12) return finish("SEGMENT_BUDGET");
            pathing.setStart(feet);
            var calculation = pathing.secretInternalGetCalculationContext();
            search = new AStarPathFinder(feet, feet.x, feet.y, feet.z, goal, Partner.avoidDanger(world,new Favoring(null, calculation)), calculation);
            if(dryPassage)search.transitionFilter(this::dryStep);
            search.exploreFrontier(exploreFrontier);
            searchStart = feet;
            pathing.setSearch(search);
        } else if (ticks%4==0 && search.unloadedChunks().stream().anyMatch(this::loaded)) {
            return invalidate("SEARCH_CHUNK_LOADED") ? null : finish("NAVIGATION_STALLED");
        }
        if (!search.advance(2_000_000L)) return null;
        var result = search.calculate(0, 0);
        boolean nodeBudgetReached=search.exhaustedNodeBudget();
        nodes += search.visitedNodes();
        if(descent){movementChecks+=search.movementChecks();impossible+=search.impossibleMoves();}
        if (captureSamples) samples=search.reachableSamples(16);
        var missing=new java.util.LinkedHashSet<>(search.unloadedChunks().stream().filter(chunk->!loaded(chunk)).toList());
        if (suppliedGoal==null && state==null) missing.add(new ChunkPos(target.getX()>>4,target.getZ()>>4));
        unloadedChunks=List.copyOf(missing);
        search = null;
        pathing.setSearch(null);
        var route = result.getPath().orElse(null);
        if (suppliedGoal!=null && nodeBudgetReached && result.getType()!=PathCalculationResult.Type.SUCCESS_TO_GOAL)
            return finish("SEARCH_BUDGET");
        if (suppliedGoal!=null && result.getType()!=PathCalculationResult.Type.SUCCESS_TO_GOAL) {
            if (result.getType()==PathCalculationResult.Type.EXCEPTION) return finish("PATH_SEARCH_ERROR");
            if (result.getType()==PathCalculationResult.Type.CANCELLATION) return finish("SEARCH_BUDGET");
            return finish(unloadedChunks.isEmpty()?"NO_ROUTE":"UNLOADED_FRONTIER");
        }
        if (route == null || route.length() < 2) {
            issue = result.getType().name();
            if (result.getType()!=PathCalculationResult.Type.EXCEPTION && exploreFrontier && !unloadedChunks.isEmpty()) {
                waitingAtFrontier=ticks;
                return null;
            }
            if (result.getType()==PathCalculationResult.Type.EXCEPTION) return finish("PATH_SEARCH_ERROR");
            return finish(nodeBudgetReached ? "SEARCH_BUDGET" : "NO_ROUTE");
        }
        if (result.getType() == PathCalculationResult.Type.SUCCESS_SEGMENT && route.getDest().equals(lastPrefix)) {
            if (exploreFrontier && !unloadedChunks.isEmpty()) {
                waitingAtFrontier=ticks;
                return null;
            }
            return finish("NO_NEW_PREFIX");
        }
        if (dryPassage) {
            for (var step:route.positions()) {
                if (!SafeExcavation.dry(WorldAccess.state(world,step))
                        || !SafeExcavation.dry(WorldAccess.state(world,step.above()))) {
                    blocker=step;
                    return finish("WET_PASSAGE_APPROACH");
                }
            }
        }
        lastPrefix = route.getDest();
        path = new PathExecutor(pathing, route);
        pathStates.clear();
        remainingPathChanged();
        segments++;
        return null;
    }

    private boolean loaded(ChunkPos chunk) {
        return world.getChunkSource().getChunkNow(chunk.x(),chunk.z())!=null;
    }

    private boolean invalidate(String reason) {
        cancel();
        contact=null;
        goal=null;
        lastPrefix=null;
        blocker=null;
        issue=reason;
        return ++invalidations<=16;
    }

    private boolean remainingPathChanged() {
        var positions=path.getPath().positions();
        var next=new LinkedHashMap<BlockPos,BlockState>();
        int start=Math.clamp(path.getPosition(),0,positions.size());
        for (int i=start;i<Math.min(positions.size(),start+5);i++) {
            var pos=positions.get(i);
            for (var offset : List.of(pos.below(),pos,pos.above())) {
                var state=WorldAccess.state(world,offset);
                next.put(offset,state);
                if (!pathStates.containsKey(offset)) continue;
                var previous=pathStates.get(offset);
                // A door kept in the same position is still handled by Baritone's current movement.
                if (previous!=null && state!=null && previous.is(state.getBlock())
                        && state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) continue;
                if (geometryChanged(previous,state,offset)) return true;
            }
        }
        pathStates.clear();
        pathStates.putAll(next);
        return false;
    }

    private boolean geometryChanged(BlockState before,BlockState after,BlockPos pos) {
        if (before==after) return false;
        if (before==null || after==null || !before.is(after.getBlock()) || before.getFluidState()!=after.getFluidState()) return true;
        return !before.getCollisionShape(world,pos).toAabbs().equals(after.getCollisionShape(world,pos).toAabbs());
    }

    void keepClear(BlockPos position) { keepClear = position; }

    private boolean clearsPlacement(BlockPos feet) {
        return !feet.equals(keepClear) && !feet.above().equals(keepClear);
    }

    private boolean overlapsPlacement() {
        return keepClear != null && actor.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(keepClear));
    }

    private boolean atGoal() {
        if (!actor.onGround() && !(mode == Mode.FEET && actor.isInWater())) return false;
        if (suppliedGoal!=null) {
            var feet=engine.getPlayerContext().playerFeet();
            return SafeExcavation.safeStanding(world,actor,feet) && suppliedGoal.isInGoal(feet.getX(),feet.getY(),feet.getZ());
        }
        return switch (mode) {
            case FEET -> engine.getPlayerContext().playerFeet().equals(target);
            case NEAR -> near(actor.blockPosition())&&MachineAccess.stance(world,actor.blockPosition(),target);
            case TOP -> actor.getOnPos().equals(target);
            case TOUCH -> {
                if (overlapsPlacement()||!MachineAccess.stance(world,actor.blockPosition(),target)) yield false;
                contact = contactFrom(actor.getEyePosition());
                if (contact != null) body.lookAt(contact.getLocation());
                yield contact != null;
            }
        };
    }

    private Goal makeGoal() {
        if (suppliedGoal!=null) return suppliedGoal;
        if (mode == Mode.FEET || mode == Mode.TOP) return new GoalBlock(mode == Mode.TOP ? target.above() : target);
        var positions = stances();
        if(positions.isEmpty()&&limited&&MachineAccess.extend(world,accessTarget==null?target:accessTarget))positions=stances();
        return positions.isEmpty() ? null : new GoalComposite(positions.stream().map(GoalBlock::new).toArray(Goal[]::new));
    }

    List<BlockPos> stances() {
        if (mode==Mode.FEET || mode==Mode.TOP) {
            var point=mode==Mode.TOP?target.above():target;
            return WorldAccess.standable(world,actor,point)?List.of(point):List.of();
        }
        var positions = new ArrayList<BlockPos>();
        var anchor=accessTarget==null?target:accessTarget;
        limited=MachineAccess.refreshFor(world,anchor);
        candidates=denied=obstructed=outOfReach=unstandable=placementConflict=rayBlocked=0;
        int reach = mode == Mode.NEAR ? radius : 4, height = mode == Mode.NEAR ? vertical : 3;
        if(accessTarget!=null){
            double range=accessEntity==null?actor.blockInteractionRange()+2:
                    actor.entityInteractionRange()+Math.max(accessEntity.getBbWidth(),accessEntity.getBbHeight());
            limited|=range>16;
            reach=Math.min(16,(int)Math.ceil(range));
            height=reach+2;
        }
        for (var pos : BlockPos.betweenClosed(anchor.offset(-reach, -height, -reach), anchor.offset(reach, height, reach))) {
            if(!world.isLoaded(pos)){limited=true;continue;}
            if(accessTarget!=null){
                double range=accessEntity==null?actor.blockInteractionRange()+1:actor.entityInteractionRange();
                var bounds=accessEntity==null?new net.minecraft.world.phys.AABB(anchor):accessEntity.getBoundingBox();
                if(!MachineAccess.inRange(bounds,Vec3.atBottomCenterOf(pos).add(0,actor.getEyeHeight(),0),range+1)){
                    outOfReach++;continue;
                }
            }
            if(!MachineAccess.stance(world,pos,anchor)){denied++;continue;}
            if(accessTarget!=null){
                double floor=MachineAccess.surface(world,pos);
                if(!Double.isFinite(floor)){
                    if(!WorldAccess.standable(world,actor,pos)){obstructed++;continue;}
                    floor=pos.getY();
                }
                var eye=Vec3.atBottomCenterOf(pos).add(0,actor.getEyeHeight()+floor-pos.getY(),0);
                if(MachineAccess.accessible(actor,pos,eye,anchor,accessEntity))positions.add(pos.immutable());
                else outOfReach++;
                continue;
            }
            if (!clearsPlacement(pos) || overlapsPlacement() && pos.equals(actor.blockPosition())) {
                if (mode == Mode.TOUCH) placementConflict++;
                continue;
            }
            if (!(WorldAccess.standable(world, actor, pos)||MachineAccess.protectedAt(world,target)&&Double.isFinite(MachineAccess.surface(world,pos)))) {
                if (mode == Mode.TOUCH) unstandable++;
                continue;
            }
            if (mode == Mode.NEAR) {
                if (near(pos)) positions.add(pos.immutable());
                continue;
            }
            double floor=MachineAccess.protectedAt(world,target)?MachineAccess.surface(world,pos):pos.getY();
            if(!Double.isFinite(floor)){
                if(mode==Mode.TOUCH)unstandable++;
                continue;
            }
            var eye = Vec3.atBottomCenterOf(pos).add(0, actor.getEyeHeight()+floor-pos.getY(), 0);
            if(contactFrom(eye)!=null)positions.add(pos.immutable());
            else if(mode==Mode.TOUCH)rayBlocked++;
        }
        candidates=positions.size();
        positions.sort(Comparator.comparingDouble(actor.blockPosition()::distSqr));
        return positions;
    }

    private boolean near(BlockPos feet) {
        int distance = Math.abs(feet.getX() - target.getX()) + Math.abs(feet.getZ() - target.getZ());
        return distance > 0 && distance <= radius && Math.abs(feet.getY() - target.getY()) <= vertical;
    }

    private Receipt finish(String failure) {
        cancel();
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("target", WorldAccess.coords(accessTarget==null?target:accessTarget));
        evidence.put("dimension", WorldAccess.dimension(world));
        evidence.put("mode", mode.name().toLowerCase(Locale.ROOT));
        var stateAtTarget = WorldAccess.state(world, target);
        if (stateAtTarget != null) evidence.put("targetBlock", WorldAccess.id(stateAtTarget));
        evidence.put("fromFeet", WorldAccess.coords(origin));
        if (mode == Mode.NEAR) {
            evidence.put("radius", radius);
            evidence.put("vertical", vertical);
        }
        evidence.put("feet", WorldAccess.coords(actor.blockPosition()));
        evidence.put("blocksMoved",Math.sqrt(actor.blockPosition().distSqr(origin)));
        if (actor.onGround()) {
            var support = actor.getOnPos();
            var state = WorldAccess.state(actor.level(), support);
            if (state != null) evidence.put("support", List.of(WorldAccess.coords(support), WorldAccess.id(state)));
        }
        if(accessEntity!=null)evidence.put("entity",accessEntity.getStringUUID());
        if(accessTarget!=null||mode==Mode.TOUCH){
            var stanceEvidence=new LinkedHashMap<String,Object>();
            stanceEvidence.put("candidates",candidates);
            stanceEvidence.put("restricted",denied);
            stanceEvidence.put("obstructed",obstructed);
            stanceEvidence.put("outOfReach",outOfReach);
            stanceEvidence.put("incomplete",limited);
            if(accessTarget==null&&mode==Mode.TOUCH){
                stanceEvidence.put("unstandable",unstandable);
                stanceEvidence.put("placementConflict",placementConflict);
                stanceEvidence.put("rayBlocked",rayBlocked);
            }
            evidence.put("stances",stanceEvidence);
        }
        evidence.put("segments", segments);
        evidence.put("nodes", nodes);
        if(descent&&failure!=null)evidence.put("descentSearch",java.util.Map.of("moves",movementChecks,
                "impossible",impossible,"wetOrHazard",wetSteps,"dropOrRange",steepSteps,"protected",protectedSteps,
                "unsafe",unsafeSteps,"canopy",canopySteps,"unloadedChunks",unloadedChunks.size()));
        if (lastPrefix != null) evidence.put("prefixEnd", WorldAccess.coords(lastPrefix));
        if (blocker != null) evidence.put("blocker", WorldAccess.coords(blocker));
        if (issue != null) evidence.put("lastPathIssue", issue);
        if (!unloadedChunks.isEmpty()) evidence.put("unloadedChunks",unloadedChunks.stream()
                .map(chunk->List.of(chunk.x(),chunk.z())).toList());
        if (contact != null) evidence.put("face", contact.getDirection().getName());
        if (failure == null) return Receipt.verified(evidence);
        return !actor.blockPosition().equals(origin)
                ? Receipt.partial(failure, evidence) : Receipt.blocked(failure, evidence);
    }

    @Override public void cancel() {
        if (search != null) search.cancel();
        search = null;
        path=null;
        pathStates.clear();
        engine.getPathingBehavior().setSearch(null);
        engine.stop();
    }
    @Override public boolean yieldForDefense() {
        cancel();
        path=null; goal=null; blocker=null; lastPrefix=null;
        stable=0; retries=0; segments=0; ticks=0; waitingAtFrontier=0; invalidations=0;
        return true;
    }
}
