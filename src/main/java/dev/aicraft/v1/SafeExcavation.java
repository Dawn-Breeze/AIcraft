package dev.aicraft.v1;

import dev.aicraft.baritone.Baritone;
import dev.aicraft.baritone.api.pathing.goals.Goal;
import dev.aicraft.baritone.api.utils.PathCalculationResult;
import dev.aicraft.baritone.pathing.calc.AStarPathFinder;
import dev.aicraft.baritone.pathing.movement.CalculationContext;
import dev.aicraft.baritone.utils.pathing.Favoring;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.tags.FluidTags;

/** Opens bounded segments from verified footing and replans from the actual end of each segment. */
final class SafeExcavation implements Work {
    private static final int SEGMENT_STEPS=16, SEGMENT_NODES=1600;
    private static final int MAX_DETOURS=4, MAX_REROUTES=16;
    private static final int[] HEIGHT_CHANGES={0,-1,1};
    private record Step(BlockPos from,BlockPos to,List<BlockPos> clearance) {}
    private record Turn(BlockPos from,BlockPos to) {}
    private record Node(BlockPos feet,Node parent,Step via,int cost,int estimate,int depth) {}
    private record Blocker(BlockPos position,String reason,String block) {
        Map<String,Object> evidence() { return Map.of("pos",WorldAccess.coords(position),"reason",reason,"block",block); }
    }
    record PassageStats(int segments,int steps,int stairs,int reused,int reroutes) {
        static final PassageStats EMPTY=new PassageStats(0,0,0,0,0);
        PassageStats plus(PassageStats other) {
            return new PassageStats(segments+other.segments,steps+other.steps,stairs+other.stairs,
                    reused+other.reused,reroutes+other.reroutes);
        }
    }

    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private BlockPos target;
    private String block;
    private final String item;
    private final String harvestTool;
    private final int budget, walkBudget;
    private final BooleanSupplier room;
    private final boolean toSurface, plant, hanging;
    private boolean skipWalk;
    SafeExcavation dryStart(boolean required) { skipWalk=required; return this; }
    private List<BlockPos> mineralTargets=List.of();
    private AStarPathFinder mineralSearch;
    private Baritone mineralEngine;
    private int mineralSearchNodes;
    private String approachIssue="";
    private boolean retryPassage;
    SafeExcavation targets(List<BlockPos> positions) {
        if (!plant && !toSurface) mineralTargets=positions.stream().distinct().limit(32).toList();
        return this;
    }
    BlockPos target() { return target; }
    private boolean routedMineral() { return !plant && !toSurface; }
    private final ExcavationPassages passages;
    private FluidClearance fluids;
    private final PriorityQueue<Node> open=new PriorityQueue<>(Comparator.comparingInt(Node::estimate)
            .thenComparingInt(n->remaining(n.feet()))
            .thenComparing(Comparator.comparingInt(Node::cost).reversed()));
    private final Map<BlockPos,Integer> costs=new HashMap<>();
    private final Set<BlockPos> visited=new HashSet<>(), rejectedStances=new HashSet<>();
    private final Set<Turn> rejectedTurns=new HashSet<>();
    private BlockPos origin, caveFoot;
    private boolean settlingResume, returningToFoot;
    private BlockPos settledAt, centerTarget;
    private int centerTicks;
    private String footingIssue="";
    private final Set<BlockPos> recoveryAttempts=new HashSet<>();
    private BlockPos checkpoint, segmentOrigin;
    private Node frontier, detour;
    private Blocker blocker;
    private int blockerDistance;
    private List<Step> path;
    private BreakWork breaking;
    private BreakWork wadingHarvest;
    private WaterWork water;
    private Object waterEvidence;
    private BlockPos lastWaterOrigin;
    private int waterAttempts;
    private Navigation walking;
    private int nodes, segmentNodes, dug, cursor, phaseTicks, segments, walked, stairs, reused, reroutes;
    private int stagnantSegments, bestProgress, settleTicks;
    private String lastObstacle="";
    private int tunnelRadius=-1;
    private int contactChecks,rayMisses;
    private BlockPos bucketSource;
    private BlockState sourceState;
    private boolean staged, resuming, alternateSources;
    private BlockPos resumePoint, requestedSource;
    private final Set<BlockPos> triedSources=new HashSet<>();
    private final Set<BlockPos> triedSeals=new HashSet<>();
    private final Map<BlockPos,BlockPos> nearbyFlows=new LinkedHashMap<>();
    private final List<Object> sealResults=new ArrayList<>();
    private Work sealing;
    private int settleFluid;
    private List<BlockPos> alternatives=List.of();
    static Work tunnel(RobotBody body,com.google.gson.JsonObject args) {
        var actor=body.player();var feet=actor.blockPosition();var level=actor.level();
        var destination=Tools.position(args,"pos");
        if(destination.getY()<level.getMinY()+1||destination.getY()>=level.getMaxY()-1
                ||feet.distSqr(destination)>192*192||!level.getWorldBorder().isWithinBounds(destination))
            throw new IllegalArgumentException("目标必须在本维度世界边界内，距机器人不超过 192 格");
        int budget=args.has("maxDig")?Tools.integer(args.get("maxDig"),"maxDig",1,1024):384;
        var task=egress(body,destination,budget,480).reconnect();
        task.tunnelRadius=args.has("radius")?Tools.integer(args.get("radius"),"radius",0,48):16;
        if(args.has("bucketSource")){
            var source=Tools.position(args,"bucketSource");
            if(source.distSqr(destination)>Math.pow(task.tunnelRadius+actor.blockInteractionRange()+3,2))
                throw new IllegalArgumentException("BUCKET_SOURCE_TOO_FAR");
            var state=WorldAccess.state(level,source);
            if(state==null || !(state.is(Blocks.WATER)||state.is(Blocks.LAVA)) || !state.getFluidState().isSource())
                return Work.immediate(()->Receipt.blocked("NOT_A_FLUID_SOURCE"));
            if(!level.getWorldBorder().isWithinBounds(source)||!level.mayInteract(actor,source)||!WorldGuard.risk(level,source).isEmpty())
                return Work.immediate(()->Receipt.blocked("PROTECTED_TARGET"));
            if(HandInventory.find(actor,body.cargoSlot(),s->s.is(net.minecraft.world.item.Items.BUCKET)&&CraftBatch.usable(s))<0)
                return Work.immediate(()->Receipt.blocked("BUCKET_UNAVAILABLE",Map.of("supplies",MiningFeedback.supplies(body))));
            task.bucketSource=source;
            task.requestedSource=source;
            task.alternateSources=state.is(Blocks.LAVA) && args.has("alternateSources") && Tools.bool(args,"alternateSources");
            task.sourceState=state;
        }
        return task;
    }
    private boolean targetBreak, caveApproach, started, editedStep, reconnect;
    private int nodeLimit, extendedSearches;

    SafeExcavation reconnect() {
        reconnect=true;
        return this;
    }
    private Set<UUID> drops=Set.of();

    SafeExcavation(RobotBody body,BlockPos target,String block,String item,int budget,int walkBudget,BooleanSupplier room) {
        this(body,target,block,item,budget,walkBudget,room,null,false);
    }

    SafeExcavation(RobotBody body,BlockPos target,String block,String item,int budget,int walkBudget,BooleanSupplier room,String harvestTool) {
        this(body,target,block,item,budget,walkBudget,room,harvestTool,false);
    }

    static SafeExcavation egress(RobotBody body,BlockPos target,int budget,int walkBudget) {
        return new SafeExcavation(body,target,null,null,budget,walkBudget,() -> true,null,true);
    }

    private SafeExcavation(RobotBody body,BlockPos target,String block,String item,int budget,int walkBudget,
                           BooleanSupplier room,String harvestTool,boolean toSurface) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        this.target=target;
        this.block=block;
        this.item=item;
        this.budget=budget;
        this.walkBudget=walkBudget;
        this.room=room;
        this.harvestTool=harvestTool;
        this.toSurface=toSurface;
        hanging="minecraft:spore_blossom".equals(item) || "minecraft:hanging_roots".equals(item);
        plant=hanging || "minecraft:small_dripleaf".equals(item) || "minecraft:big_dripleaf".equals(item);
        passages=body.excavationPassages();
        if (!plant && !toSurface) mineralTargets=List.of(target);
    }

    private List<Step> shownPath;
    private int shownCursor;
    private List<BlockPos> shownSteps=List.of();
    @Override public Receipt tick() {
        var result=advanceExcavation();
        if(result==null&&path!=null&&cursor>=0&&cursor<path.size()){
            if(shownPath!=path||shownCursor!=cursor){
                shownPath=path;shownCursor=cursor;
                shownSteps=path.subList(cursor,path.size()).stream().map(step->step.to().immutable()).toList();
            }
            GuideFeed.excavation(WorldAccess.dimension(world),shownSteps);
        }
        return result;
    }
    private Receipt advanceExcavation() {
        if (!body.online() || body.player()!=actor || actor.level()!=world) return finish("BODY_CHANGED");
        if (bucketSource!=null) {
            if(WorldAccess.state(world,bucketSource)!=sourceState) return finish("TARGET_CHANGED");
            if(!world.mayInteract(actor,bucketSource)||!WorldGuard.risk(world,bucketSource).isEmpty()) return finish("PROTECTED_TARGET");
        }
        if (sealing!=null) {
            var result=sealing.tick();
            if (result==null) return null;
            sealing.cancel();
            sealing=null;
            sealResults.add(Map.of("code",result.code(),"evidence",result.evidence()));
            if (!result.state().equals("verified")) return finish(result.code());
            settleFluid=12;
            beginSearch();
            return null;
        }
        if (settleFluid>0) { settleFluid--; return null; }
        if (water!=null) return waterTick();
        if (breaking!=null) return breakTick();
        if (walking!=null) return walkTick();
        if (centerTarget!=null) return centerOnSupport();
        if (settlingResume) return settleResume();
        if (!started) {
            started=true;
            origin=actor.blockPosition().immutable();
            checkpoint=origin;
            bestProgress=remaining(origin);
            visited.add(origin);
            if (toSurface) {
                if (tunnelRadius>=0 && resumePassage()) return null;
                beginSearch();
                return null;
            }
            var state=WorldAccess.state(world,target);
            if (state==null || !block.equals(WorldAccess.id(state))) return finish("MINERAL_TARGET_CHANGED");
            var hazard=mineralHazard(state);
            blocker=hazard;
            if (!room.getAsBoolean()) return finish("MINERAL_STORAGE_FULL");
            body.miningFeedback.target = state;
            if ((harvestMode()!=HandInventory.Mining.AUTO || harvestTool!=null || state.requiresCorrectToolForDrops()) && HandInventory.selectTool(body,state,harvestTool,harvestMode(),3,true)<0)
                return finish(harvestTool!=null?"SHEARS_TOOL_UNAVAILABLE":harvestMode()==HandInventory.Mining.SILK_TOUCH?"SILK_TOUCH_TOOL_UNAVAILABLE":"NO_SUITABLE_TOOL");
            if (hazard!=null && (!routedMineral() || mineralTargets.stream().noneMatch(this::usableMineral))) {
                if (routedMineral() && canSealFace(body,target) && triedSeals.size()<4
                        && triedSeals.add(hazard.position())) {
                    sealing=FluidPreparation.seal(body,target,hazard.position());
                    if (sealing!=null) { started=false; return null; }
                }
                return finish("UNSAFE_MINERAL_FACE");
            }
            blocker=null;
            if (routedMineral()) {
                if (hazard!=null) mineralTargets.stream().filter(this::usableMineral).findFirst().ifPresent(this::selectMineral);
                bestProgress=remaining(origin);
                if (deep(origin) && chooseMineral(origin,false)==null) {
                    if (!resumePassage()) beginSearch();
                    return null;
                }
                caveApproach=true;
                caveFoot=origin;
                walking=new Navigation(body,target,Navigation.Mode.FEET,null).goal(mineralGoal(false)).dryPassage();
                return null;
            }
            var caveStance=skipWalk ? null : caveStance();
            if (caveStance==null) beginSearch();
            else if (caveStance.equals(origin)) path=List.of();
            else {
                caveApproach=true;
                caveFoot=origin;
                walking=new Navigation(body,caveStance,Navigation.Mode.FEET,null).dryPassage();
            }
            return null;
        }
        if (retryPassage) {
            retryPassage=false;
            caveApproach=true;
            caveFoot=actor.blockPosition().immutable();
            phaseTicks=0;
            walking=new Navigation(body,target,Navigation.Mode.FEET,null).goal(mineralGoal(false)).dryPassage();
            return null;
        }
        if (tryWaterHarvest()) return null;
        if (path==null) {
            if (routedMineral() && segmentOrigin==null) {
                staged=deep(actor.blockPosition()) || localFallback;
                if (staged && !usableMineral(target)) {
                    var next=mineralTargets.stream().filter(this::usableMineral).findFirst();
                    if (next.isEmpty()) {
                        var state=WorldAccess.state(world,target);
                        if (state==null || !block.equals(WorldAccess.id(state))) return finish("MINERAL_TARGET_CHANGED");
                        blocker=mineralHazard(state);
                        return finish("UNSAFE_MINERAL_FACE");
                    }
                    selectMineral(next.get());
                    bestProgress=remaining(actor.blockPosition());
                }
            }
            return routedMineral() && !staged ? mineralSearchTick() : searchTick();
        }
        if (routedMineral()) {
            var nearby=chooseMineral(actor.blockPosition(),false);
            if (nearby!=null && !nearby.equals(target)) {
                selectMineral(nearby);
                path=List.of(); cursor=0;
            }
        }
        if (cursor>=path.size()) {
            if (goalReached(actor.blockPosition()))
                return toSurface?Receipt.verified(progress()):openPickupSpace();
            if (walked>=walkBudget) return finish("EXCAVATION_PROGRESS_LIMIT");
            beginSearch();
            return null;
        }
        var planned=path.get(cursor);
        if (!actor.blockPosition().equals(planned.from) || !actor.onGround()) return replan("EXCAVATION_STANCE_CHANGED",false);
        var step=step(planned.from,planned.to);
        if (step==null) return replan("EXCAVATION_STEP_BECAME_UNSAFE",true);
        for (var pos : step.clearance) {
            var state=WorldAccess.state(world,pos);
            if (free(pos,state)) continue;
            if (dug>=budget) return finish("EXCAVATION_BLOCK_BUDGET");
            beginBreak(pos,WorldAccess.id(state),HandInventory.Mining.AUTO);
            return null;
        }
        if (!safeStanding(world,actor,step.to)) return replan("EXCAVATION_NO_SAFE_FOOTING",true);
        walking=new Navigation(body,step.to,Navigation.Mode.FEET,null).dryPassage();
        phaseTicks=0;
        return null;
    }

    private boolean tryWaterHarvest() {
        var feet=actor.blockPosition();
        if (!plant || hanging || waterAttempts>=3 || feet.distSqr(target)>10*10
                || lastWaterOrigin!=null && feet.distSqr(lastWaterOrigin)<9 || !actor.onGround()
                || !safeStanding(world,actor,feet) || !WaterWork.nearWater(world,target)
                || !canHarvestPlant(WorldAccess.state(world,target)) || !room.getAsBoolean()) return false;
        lastWaterOrigin=feet.immutable();
        waterAttempts++;
        water=new WaterWork(body,target,
                stance -> WaterWork.wading(actor,stance) && stance.distSqr(target)<=16
                        && WorldAccess.contact(actor,DropRecovery.eye(actor,stance),target)!=null,
                () -> {
                    wadingHarvest=new BreakWork(body,List.of(target),harvestTool,block,harvestMode())
                            .stationaryWithGuard(pos -> canHarvestPlant(WorldAccess.state(world,pos)) && room.getAsBoolean()
                                    && WaterWork.wading(actor,actor.blockPosition())).wading();
                    return wadingHarvest;
                });
        return true;
    }

    private Receipt waterTick() {
        var result=water.tick();
        if (result==null) return null;
        waterEvidence=result.evidence();
        water.cancel();
        water=null;
        if (wadingHarvest!=null) {
            var observed=wadingHarvest.matchingDrops(item);
            wadingHarvest=null;
            if (result.state().equals("verified") && !observed.isEmpty()) {
                drops=observed;
                return Receipt.verified(progress());
            }
        }
        if (result.code().equals("WATER_RETREAT_BLOCKED")) return finish(result.code());
        return null;
    }

    Object waterEvidence() { return waterEvidence; }
    @Override public boolean needsShore() { return water!=null; }

    private Receipt openPickupSpace() {
        var feet=actor.blockPosition();
        var state=WorldAccess.state(world,target);
        if (state==null || !block.equals(WorldAccess.id(state))) return finish("MINERAL_TARGET_CHANGED");
        var hazard=mineralHazard(state);
        if (hazard!=null) { blocker=hazard; return finish("UNSAFE_MINERAL_FACE"); }
        if (!adjacentToTarget(feet) || !safeStanding(world,actor,feet))
            return replan("EXCAVATION_STANCE_CHANGED",false);
        if (!room.getAsBoolean()) return finish("MINERAL_STORAGE_FULL");
        if (routedMineral()) {
            if (WorldAccess.contact(actor,actor.getEyePosition(),target)==null || !recoverableDrop(world,actor,feet,target)) {
                rejectedStances.add(feet.immutable());
                return replan("CONTACT_OR_PICKUP_LOST",false);
            }
            beginBreak(target,block,harvestMode());
            return null;
        }
        if (hanging) {
            if (WorldAccess.contact(actor,actor.getEyePosition(),target)==null) {
                rejectedStances.add(feet.immutable());
                return replan("CONTACT_LOST",false);
            }
            beginBreak(target,block,harvestMode());
            return null;
        }
        var ceiling=target.above();
        var above=WorldAccess.state(world,ceiling);
        if (!free(ceiling,above) && natural(above) && !passages.contains(world,ceiling.above()) && safeToOpen(ceiling)) {
            if (dug>=budget) return finish("EXCAVATION_BLOCK_BUDGET");
            beginBreak(ceiling,WorldAccess.id(above),HandInventory.Mining.AUTO);
        } else beginBreak(target,block,harvestMode());
        return null;
    }

    private void beginBreak(BlockPos pos,String expected,HandInventory.Mining mode) {
        targetBreak=!toSurface && pos.equals(target);
        breaking=new BreakWork(body,List.of(pos),targetBreak?harvestTool:null,expected,mode)
                .stationaryWithGuard(this::safeCurrentBreak);
        phaseTicks=0;
    }

    private HandInventory.Mining harvestMode() {
        if (plant || toSurface) return HandInventory.Mining.AUTO;
        if (!item.equals(block)) return HandInventory.Mining.DROPS;
        return ResourceGoal.requiresSilk(block)?HandInventory.Mining.SILK_TOUCH:HandInventory.Mining.AUTO;
    }

    private Receipt breakTick() {
        var current=breaking;
        if (targetBreak && routedMineral()) {
            var state=WorldAccess.state(world,target);
            if(state==null || !block.equals(WorldAccess.id(state)))return finish("MINERAL_TARGET_CHANGED");
            var hazard=mineralHazard(state);
            if(hazard!=null){blocker=hazard;return finish("UNSAFE_MINERAL_FACE");}
        }
        if (targetBreak && !room.getAsBoolean()) return finish("MINERAL_STORAGE_FULL");
        var result=breaking.tick();
        if (result==null) return null;
        breaking.cancel();
        breaking=null;
        if (result.state().equals("verified") && result.evidence() instanceof Map<?,?> evidence
                && Integer.valueOf(1).equals(evidence.get("brokenCount"))) {
            if (targetBreak) {
                drops=current.matchingDrops(item);
                return Receipt.verified(progress());
            }
            dug++;
            editedStep=true;
            return null;
        }
        if (targetBreak && current.missingTool()) return finish("NO_SUITABLE_TOOL");
        if (path!=null && cursor>=path.size()) rejectedStances.add(actor.blockPosition().immutable());
        return replan(result.code(),true);
    }

    private boolean localFallback;
    private boolean deep(BlockPos feet) {
        return target.getY()+SEGMENT_STEPS<feet.getY();
    }

    private boolean resumePassage() {
        if (!deep(origin)) return false;
        resumePoint=passages.resumePoint(actor,target);
        if (resumePoint==null) return false;
        resuming=caveApproach=true;
        caveFoot=origin;
        walking=new Navigation(body,resumePoint,Navigation.Mode.FEET,null).dryPassage();
        return true;
    }

    // Stop dry navigation before starting a search. Residual motion can carry the
    // player into the next cell between search slices, even after a timeout.
    private Receipt settleResume() {
        body.stop();
        var feet=actor.blockPosition().immutable();
        if (!actor.onGround() || !feet.equals(settledAt)) {
            settledAt=actor.onGround()?feet:null;
            if (++settleTicks<=40) return null;
            footingIssue=actor.onGround()?"UNSTABLE_POSITION":"NOT_GROUNDED";
            return finish("EXCAVATION_NEEDS_SAFE_START");
        }
        settlingResume=false;
        if (!safeStanding(world,actor,feet) || !footing(feet.below())) return recoverFoot(feet);
        if (feet.equals(resumePoint) && recoveryAttempts.isEmpty()) reused++;
        caveFoot=feet;
        checkpoint=feet;
        bestProgress=remaining(feet);
        beginSearch();
        return null;
    }

    static boolean adjacentSupport(BlockPos feet,BlockPos supportedFeet) {
        return feet.getY()==supportedFeet.getY() && feet.distManhattan(supportedFeet)==1;
    }

    // A player straddling a ledge can be grounded on the previous block.
    // Step back only while that exact block still supports the player.
    private Receipt centerOnSupport() {
        var feet=actor.blockPosition();
        if (centerTicks++<16 && actor.onGround() && adjacentSupport(feet,centerTarget)
                && actor.getOnPos().above().equals(centerTarget) && dry(WorldAccess.state(world,feet))
                && dry(WorldAccess.state(world,feet.above())) && safeStanding(world,actor,centerTarget)
                && footing(centerTarget.below()) && WorldGuard.risk(world,centerTarget).isEmpty()) {
            body.lookAt(net.minecraft.world.phys.Vec3.atCenterOf(centerTarget));
            body.input(.6f,0,false,true,false,false,false);
            return null;
        }
        body.stop();
        centerTarget=null;
        settlingResume=true;
        settledAt=null;
        beginSearch();
        return null;
    }

    private Receipt recoverFoot(BlockPos feet) {
        var floor=WorldAccess.state(world,feet.below());
        var legs=WorldAccess.state(world,feet);
        var head=WorldAccess.state(world,feet.above());
        footingIssue=floor==null||legs==null||head==null?"UNLOADED":
                !legs.getFluidState().isEmpty()||!head.getFluidState().isEmpty()||!floor.getFluidState().isEmpty()?"FLUID":
                !footing(feet.below())?"UNSAFE_SUPPORT":"OBSTRUCTED_OR_HAZARDOUS";
        if (resumePoint==null || !actor.onGround() || !dry(legs) || !dry(head)
                || recoveryAttempts.size()>=2 || walked>=walkBudget) return finish("EXCAVATION_NEEDS_SAFE_START");
        // Recenter on the current support first, then try a nearby dry route.
        var candidates=new ArrayList<BlockPos>();
        var supported=actor.getOnPos().above().immutable();
        if(adjacentSupport(feet,supported))candidates.add(supported);
        if(checkpoint!=null)candidates.add(checkpoint);
        if(caveFoot!=null)candidates.add(caveFoot);
        for(var d:Direction.Plane.HORIZONTAL)candidates.add(feet.relative(d));
        for(var p:candidates){
            if(p.equals(feet)||p.distSqr(feet)>4||recoveryAttempts.contains(p)
                    ||!safeStanding(world,actor,p)||!footing(p.below())||!WorldGuard.risk(world,p).isEmpty())continue;
            recoveryAttempts.add(p);
            walked++;
            if(p.equals(supported)&&adjacentSupport(feet,p)){
                centerTarget=p;
                centerTicks=0;
                return centerOnSupport();
            }
            returningToFoot=true;
            phaseTicks=0;
            walking=new Navigation(body,p,Navigation.Mode.FEET,null).dryPassage();
            return null;
        }
        return finish("EXCAVATION_NEEDS_SAFE_START");
    }

    private Receipt walkTick() {
        var result=walking.tick();
        if (caveApproach && actor.onGround()) {
            var feet=actor.blockPosition().immutable();
            if (!feet.equals(caveFoot) && safeStanding(world,actor,feet)) {
                passages.confirm(world,caveFoot,feet);
                caveFoot=feet;
            }
        }
        if (result==null && ++phaseTicks<=(caveApproach?1200:100)) return null;
        walking.cancel();
        walking=null;
        if (returningToFoot) {
            returningToFoot=false;
            settlingResume=true;
            settledAt=null;
            phaseTicks=settleTicks=0;
            beginSearch();
            return null;
        }
        if (caveApproach) {
            caveApproach=false;
            if (resuming) {
                resuming=false;
                var feet=actor.blockPosition().immutable();
                if (!feet.equals(resumePoint)) approachIssue=result==null?"RESUME_TIMEOUT":result.code();
                settlingResume=true;
                settledAt=null;
                phaseTicks=settleTicks=0;
                body.stop();
                return null;
            }
            if (result!=null && result.state().equals("verified")) {
                if (routedMineral()) {
                    var chosen=chooseMineral(actor.blockPosition(),false);
                    if (chosen==null) { beginSearch(); return null; }
                    selectMineral(chosen);
                }
                checkpoint=actor.blockPosition().immutable();
                if (!checkpoint.equals(origin) && passages.contains(world,checkpoint)) reused++;
                visited.add(checkpoint);
                path=List.of();
            }
            else if (actor.isInWater() || !safeStanding(world,actor,actor.blockPosition()))
                return finish("EXCAVATION_NEEDS_SAFE_START");
            else {
                approachIssue=result==null?"APPROACH_TIME_BUDGET":result.code();
                // The dry walking pass may run out of work before testing a stair route.
                // Let the guarded search prove a complete path. Never dig on a partial path.
                if (routedMineral() && !Set.of("NO_ROUTE","NO_REACHABLE_ROUTE","NO_NEW_PREFIX","SEARCH_BUDGET",
                        "APPROACH_TIME_BUDGET","NAVIGATION_STALLED","NO_INTERACTION_STANCE").contains(approachIssue))
                    return finish(approachIssue);
                beginSearch();
            }
            return null;
        }
        var step=path.get(cursor);
        if (result==null || !result.state().equals("verified") || !actor.blockPosition().equals(step.to)
                || !safeStanding(world,actor,step.to))
            return replan("EXCAVATION_STEP_UNREACHABLE",true);
        if (!editedStep && passages.contains(world,step.to)) reused++;
        editedStep=false;
        if (step.from.getY()!=step.to.getY()) stairs++;
        walked++;
        checkpoint=step.to;
        visited.add(step.to);
        passages.confirm(world,step.from,step.to);
        cursor++;
        if (cursor>=path.size()) {
            if ((routedMineral() || tunnelRadius>=0) && step.to.getY()<origin.getY()-5)
                passages.checkpoint(actor,origin);
            int progress=remaining(step.to);
            if (progress<bestProgress) {
                bestProgress=progress;
                stagnantSegments=0;
            } else stagnantSegments++;
        }
        return null;
    }

    private BlockPos caveStance() {
        BlockPos nearest=null;
        double distance=Double.POSITIVE_INFINITY;
        if (hanging) {
            for (var p:BlockPos.betweenClosed(target.offset(-3,-6,-3),target.offset(3,0,3))) {
                double d=p.distSqr(origin);
                if (d<distance && safeStanding(world,actor,p) && adjacentToTarget(p)) {
                    distance=d;
                    nearest=p.immutable();
                }
            }
            return nearest;
        }
        for (var direction : Direction.Plane.HORIZONTAL) {
            var feet=target.relative(direction);
            double candidate=feet.distSqr(origin);
            if (candidate>=distance || !safeStanding(world,actor,feet)) continue;
            nearest=feet;
            distance=candidate;
        }
        return nearest;
    }

    private void beginSearch() {
        if (mineralSearch!=null) mineralSearch.cancel();
        mineralSearch=null;
        mineralEngine=null;
        path=null;
        cursor=0;
        segmentOrigin=null;
        settleTicks=0;
        editedStep=false;
    }

    private Receipt replan(String code,boolean excludeStep) {
        if (excludeStep && path!=null && cursor<path.size()) {
            var failed=path.get(cursor);
            rejectedTurns.add(new Turn(failed.from,failed.to));
        }
        lastObstacle=code;
        if (++reroutes>MAX_REROUTES) return finish("EXCAVATION_REROUTE_LIMIT");
        beginSearch();
        return null;
    }

    private boolean usableMineral(BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return state!=null && ResourceGoal.compatible(WorldAccess.id(state),item)
                && safeHarvest(world,actor,pos,state) && !passages.contains(world,pos.above());
    }

    private void selectMineral(BlockPos pos) {
        target=pos;
        var state=WorldAccess.state(world,pos);
        if (state!=null) block=WorldAccess.id(state);
    }

    private BlockPos chooseMineral(BlockPos feet,boolean allowClearance) {
        if (rejectedStances.contains(feet)) return null;
        for (var pos:mineralTargets) {
            if (mineralContact(feet,pos,allowClearance)) return pos;
        }
        return null;
    }

    private boolean mineralContact(BlockPos feet,BlockPos pos,boolean allowClearance) {
        if (rejectedStances.contains(feet) || feet.distSqr(pos)>49 || feet.equals(pos) || feet.below().equals(pos)
                || !usableMineral(pos) || !recoverableDrop(world,actor,feet,pos)) return false;
        var eye=net.minecraft.world.phys.Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0);
        if (WorldAccess.contact(actor,eye,pos)!=null) return true;
        // The restricted path clears this stance before actual contact is rechecked.
        return allowClearance && feet.getY()==pos.getY()
                && Math.abs(feet.getX()-pos.getX())+Math.abs(feet.getZ()-pos.getZ())==1;
    }

    private Goal mineralGoal(boolean allowClearance) {
        return new Goal() {
            public boolean isInGoal(int x,int y,int z) {
                var feet=new BlockPos(x,y,z);
                return (allowClearance || safeStanding(world,actor,feet)) && chooseMineral(feet,allowClearance)!=null;
            }
            public double heuristic(int x,int y,int z) {
                // Lower bound for walking to any contact stance; never price straight-line
                // distance as if all intervening blocks had to be mined.
                double best=Double.POSITIVE_INFINITY;
                for (var pos:mineralTargets) best=Math.min(best,Math.max(0,
                        Math.abs(x-pos.getX())+Math.abs(z-pos.getZ())-8)*2.0);
                return Double.isFinite(best)?best:0;
            }
            public double heuristic() { return 0; }
        };
    }

    private Receipt mineralSearchTick() {
        if (!actor.onGround()) return ++settleTicks>40?finish("EXCAVATION_NEEDS_SAFE_START"):null;
        var feet=actor.blockPosition().immutable();
        if (!safeStanding(world,actor,feet)) return finish("EXCAVATION_NEEDS_SAFE_START");
        if (chooseMineral(feet,false)!=null) {
            selectMineral(chooseMineral(feet,false)); path=List.of(); cursor=0; return null;
        }
        if (walked>=walkBudget) return finish("EXCAVATION_PROGRESS_LIMIT");
        if (mineralSearch==null || !feet.equals(segmentOrigin)) {
            if (mineralSearch!=null) mineralSearch.cancel();
            segmentOrigin=feet;
            mineralEngine=new Baritone(actor,Set.copyOf(mineralTargets),body,pos -> {
                var state=WorldAccess.state(world,pos);
                return natural(state) && safeToOpen(world,actor,pos,state)
                        && !passages.contains(world,pos.above()) && !pos.equals(actor.getOnPos());
            });
            var context=new CalculationContext(mineralEngine);
            var start=mineralEngine.getPlayerContext().playerFeet();
            mineralSearch=new AStarPathFinder(start,start.getX(),start.getY(),start.getZ(),mineralGoal(true),Partner.avoidDanger(world,new Favoring(null,context)),context);
            // Keep Baritone's costs/search, but only admit movements our guarded stair
            // executor supports. No straight-down mining, pillars, parkour or blind falls.
            mineralSearch.movementFilter(move -> Math.abs(move.xOffset)+Math.abs(move.zOffset)==1
                    && Math.abs(move.yOffset)<=1 && !move.dynamicXZ);
            mineralSearch.transitionFilter((from,to) -> Math.abs(from.getY()-to.getY())<=1
                    && Math.abs(from.getX()-to.getX())+Math.abs(from.getZ()-to.getZ())==1 && step(from,to)!=null);
        }
        if (!mineralSearch.advance(2_000_000L)) return null;
        mineralSearchNodes+=mineralSearch.visitedNodes();
        var result=mineralSearch.calculate(0,0);
        boolean exhausted=mineralSearch.exhaustedNodeBudget();
        boolean unloaded=!mineralSearch.unloadedChunks().isEmpty();
        mineralSearch=null;
        if (result.getType()!=PathCalculationResult.Type.SUCCESS_TO_GOAL) {
            // Discard partial Baritone paths. The stair planner proves each segment separately.
            if (result.getType()==PathCalculationResult.Type.EXCEPTION) return finish("PATH_SEARCH_ERROR");
            approachIssue=exhausted||unloaded?"EXCAVATION_SEARCH_BUDGET":"NO_SAFE_EXCAVATION_ROUTE";
            localFallback=true;
            beginSearch();
            return null;
        }
        var route=result.getPath().orElseThrow();
        var chosen=chooseMineral(route.getDest(),true);
        if (chosen==null) return replan("MINERAL_TARGET_CHANGED",false);
        selectMineral(chosen);
        var steps=new ArrayList<Step>();
        var cleared=new HashSet<BlockPos>();
        var supports=new HashSet<BlockPos>();
        var positions=route.positions();
        for (int i=1;i<positions.size();i++) {
            var next=step(positions.get(i-1),positions.get(i));
            if (next==null || cleared.contains(next.to.below()) || next.clearance.stream().anyMatch(supports::contains))
                return finish("NO_SAFE_EXCAVATION_ROUTE");
            supports.add(next.from.below()); supports.add(next.to.below());
            for (var pos:next.clearance) if (!free(pos,WorldAccess.state(world,pos))) cleared.add(pos);
            steps.add(next);
        }
        if (cleared.size()>budget-dug) return finish("EXCAVATION_BLOCK_BUDGET");
        if (steps.size()>walkBudget-walked) return finish("EXCAVATION_PROGRESS_LIMIT");
        path=List.copyOf(steps); cursor=0; segments++;
        return null;
    }

    private Receipt searchTick() {
        if (!actor.onGround()) {
            body.stop();
            if (++settleTicks<=40) return null;
            footingIssue="NOT_GROUNDED";
            return finish("EXCAVATION_NEEDS_SAFE_START");
        }
        var feet=actor.blockPosition().immutable();
        if (!safeStanding(world,actor,feet) || !footing(feet.below())) return recoverFoot(feet);
        if (walked>=walkBudget && !goalReached(feet)) return finish("EXCAVATION_PROGRESS_LIMIT");
        long deadline=System.nanoTime()+2_000_000L;
        if (!feet.equals(segmentOrigin)) {
            if(directAlternative(feet))return Receipt.verified(progress());
            segmentOrigin=feet;
            if (fluids==null) fluids=new FluidClearance(world,SEGMENT_STEPS);
            fluids.begin(feet);
            checkpoint=feet;
            visited.add(feet);
            segmentNodes=0;
            nodeLimit=SEGMENT_NODES;
            nearbyFlows.clear();
            frontier=null;
            detour=null;
            blocker=null;
            blockerDistance=Integer.MAX_VALUE;
            open.clear();
            costs.clear();
            open.add(new Node(feet,null,null,0,estimate(feet),0));
            costs.put(feet,0);
        }
        if (!fluids.tick(world,deadline) || System.nanoTime()>=deadline) return null;
        int checked=0;
        while (!open.isEmpty() && segmentNodes<nodeLimit) {
            var node=open.remove();
            if (node.cost==costs.get(node.feet)) {
                nodes++;
                segmentNodes++;
                if (routedMineral() && node.feet.distSqr(target)<=49) {
                    var choice=chooseMineral(node.feet,true);
                    if (choice!=null) { selectMineral(choice); acceptSegment(node); return null; }
                }
                boolean probe=bucketSource!=null&&horizontalDistance(node.feet)<=tunnelRadius
                        &&Math.abs(node.feet.getY()-target.getY())<=1&&node.feet.distSqr(bucketSource)<=49;
                if(probe)contactChecks++;
                if (goalReached(node.feet)) {
                    acceptSegment(node);
                    return null;
                }
                if(probe)rayMisses++;
                considerFrontier(node);
                // A confirmed half-flight is useful even when a complete deep route is unknown.
                if ((routedMineral() || tunnelRadius>=0) && deep(segmentOrigin) && frontier!=null
                        && segmentOrigin.getY()-frontier.feet.getY()>=8) {
                    acceptSegment(frontier);
                    return null;
                }
                if (node.depth>=SEGMENT_STEPS || node.depth+walked>=walkBudget) {
                    if (frontier!=null && frontier.depth==SEGMENT_STEPS
                            && (!toSurface || reconnect || target.getY()-feet.getY()<=SEGMENT_STEPS
                                || frontier.feet.getY()>feet.getY())) {
                        acceptSegment(frontier);
                        return null;
                    }
                } else {
                    for (var direction : Direction.Plane.HORIZONTAL) {
                        var column=node.feet.relative(direction);
                        for (int dy : HEIGHT_CHANGES) expand(node,column.offset(0,dy,0));
                    }
                }
            }
            if (++checked>=32 || System.nanoTime()>=deadline) return null;
        }
        boolean needsRise=toSurface && !reconnect && target.getY()-feet.getY()>SEGMENT_STEPS
                && frontier!=null && frontier.feet.getY()<=feet.getY();
        if(bucketSource!=null && feet.getY()-target.getY()>4 && detour!=null && detour.feet.getY()<feet.getY()
                && stagnantSegments<MAX_DETOURS && (frontier==null||frontier.feet.getY()>=feet.getY())){
            acceptSegment(detour);
            return null;
        }
        if (frontier!=null && (!needsRise || open.isEmpty() || nodeLimit>=SEGMENT_NODES*4)) {
            acceptSegment(frontier);
            return null;
        }
        // Retain the frontier, visited costs and fluid field across ticks. Spend more
        // only if the initial pass could not advance, keeping the same per-tick limit.
        if (!open.isEmpty() && nodeLimit<SEGMENT_NODES*(toSurface?4:2)) {
            nodeLimit*=2;
            extendedSearches++;
            return null;
        }
        if (triedSeals.size()<4 && safeStanding(world,actor,feet)) {
            for (var flow:nearbyFlows.entrySet()) {
                if (triedSeals.contains(flow.getKey())) continue;
                sealing=FluidPreparation.seal(body,flow.getValue(),flow.getKey());
                if (sealing!=null) { triedSeals.add(flow.getKey()); return null; }
            }
        }
        if (detour!=null && stagnantSegments<MAX_DETOURS) {
            acceptSegment(detour);
            return null;
        }
        return finish(open.isEmpty()?"NO_SAFE_EXCAVATION_ROUTE":"EXCAVATION_SEARCH_BUDGET");
    }

    private void considerFrontier(Node node) {
        if (node.depth==0 || visited.contains(node.feet)) return;
        if(bucketSource!=null && horizontalSourceGap(node.feet)>Math.max(12,horizontalSourceGap(origin)+8)
                && horizontalSourceGap(node.feet)>=horizontalSourceGap(segmentOrigin))return;
        int distance=remaining(node.feet);
        if (distance<bestProgress) {
            if (frontier==null || betterFrontier(node,frontier)) frontier=node;
        } else if (distance<=bestProgress+SEGMENT_STEPS && (detour==null || (bucketSource!=null
                ?betterFrontier(node,detour):node.estimate<detour.estimate))) {
            detour=node;
        }
    }

    private boolean betterFrontier(Node next,Node previous) {
        if(bucketSource!=null){
            // A descent which moves away from the pool is not automatically a better exit.
            int a=remaining(next.feet),b=remaining(previous.feet);
            if(a!=b)return a<b;
            int d=Math.abs(next.feet.getY()-target.getY()),old=Math.abs(previous.feet.getY()-target.getY());
            if(d!=old)return d<old;
        }
        if((tunnelRadius>=0 || routedMineral()) && Math.abs(target.getY()-segmentOrigin.getY())>SEGMENT_STEPS){
            int d=Math.abs(next.feet.getY()-target.getY()),p=Math.abs(previous.feet.getY()-target.getY());
            if(d!=p)return d<p;
        }
        if (toSurface && !reconnect && target.getY()-segmentOrigin.getY()>SEGMENT_STEPS) {
            // Commit to a climb instead of repeatedly moving one cheap horizontal step.
            int nextRise=Math.min(8,next.feet.getY()-segmentOrigin.getY());
            int previousRise=Math.min(8,previous.feet.getY()-segmentOrigin.getY());
            if (nextRise!=previousRise) return nextRise>previousRise;
        }
        return next.estimate<previous.estimate;
    }

    private void acceptSegment(Node node) {
        var steps=new ArrayList<Step>();
        for (var entry=node; entry.via!=null; entry=entry.parent) steps.add(entry.via);
        path=List.copyOf(steps.reversed());
        if (!path.isEmpty()) segments++;
    }

    private Favoring dangerWeights;
    private void expand(Node node,BlockPos to) {
        var step=step(node.feet,to);
        if (step==null) return;
        for (var ancestor=node; ancestor!=null; ancestor=ancestor.parent) {
            if (to.equals(ancestor.feet) || step.clearance.contains(ancestor.feet.below())
                    || ancestor.via!=null && ancestor.via.clearance.contains(to.below())) return;
        }
        int cost=node.cost+(passages.contains(world,to)?1:2);
        if(dangerWeights==null)dangerWeights=Partner.avoidDanger(world,new Favoring());
        cost+=(int)Math.ceil(dangerWeights.calculate(dev.aicraft.baritone.api.utils.BetterBlockPos.longHash(
                to.getX(),to.getY(),to.getZ()))-1);
        int risk=0;
        for (var pos : step.clearance) if (!free(pos,WorldAccess.state(world,pos))) {
            cost+=3;
            risk=Math.max(risk,fluids.cost(pos));
        }
        cost+=risk;
        if (cost>=costs.getOrDefault(to,Integer.MAX_VALUE)) return;
        costs.put(to,cost);
        open.add(new Node(to,node,step,cost,cost+estimate(to),node.depth+1));
    }

    private boolean adjacentToTarget(BlockPos feet) {
        if (routedMineral()) return mineralContact(feet,target,true);
        if (hanging) {
            if (rejectedStances.contains(feet) || feet.getY()>target.getY() || feet.distSqr(target)>49) return false;
            var eye=net.minecraft.world.phys.Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0);
            return WorldAccess.contact(actor,eye,target)!=null;
        }
        return horizontalDistance(feet)==1 && feet.getY()==target.getY() && !rejectedStances.contains(feet);
    }

    private boolean goalReached(BlockPos feet) {
        if(tunnelRadius>=0){
            if(horizontalDistance(feet)>tunnelRadius)return false;
            if (bucketSource==null ? feet.getY()!=target.getY() : Math.abs(feet.getY()-target.getY())>1
                    || feet.distSqr(bucketSource)>49) return false;
            boolean actual=feet.equals(actor.blockPosition());
            if(actual&&!safeStanding(world,actor,feet))return false;
            if(bucketSource==null)return true;
            var eye=actual?actor.getEyePosition():net.minecraft.world.phys.Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0);
            return PlayerUse.sourceContact(actor,bucketSource,eye)!=null;
        }
        if (!toSurface) return adjacentToTarget(feet);
        return feet.equals(target) && (reconnect?safeStanding(world,actor,feet):ExcavationPassages.verifiedExit(actor,feet));
    }

    private int horizontalSourceGap(BlockPos feet) {
        return Math.abs(feet.getX()-bucketSource.getX())+Math.abs(feet.getZ()-bucketSource.getZ());
    }
    private int sourceDistance(BlockPos feet) {
        return Math.max(0,horizontalSourceGap(feet)-2);
    }

    private int estimate(BlockPos feet) {
        if (bucketSource!=null) return sourceDistance(feet)*4+5*Math.abs(feet.getY()-target.getY());
        int horizontal=Math.max(0,horizontalDistance(feet)-(tunnelRadius>=0?tunnelRadius:toSurface?0:1));
        int vertical=Math.abs(feet.getY()-target.getY()+(hanging?3:0));
        // Weight vertical progress for staged digs. Keep the cheaper walking estimate for exit search.
        return tunnelRadius>=0 || routedMineral()?horizontal+vertical*7:Math.max(horizontal,vertical);
    }

    private int remaining(BlockPos feet) {
        if (bucketSource!=null) return sourceDistance(feet)+Math.abs(feet.getY()-target.getY());
        int horizontal=Math.max(0,horizontalDistance(feet)-Math.max(0,tunnelRadius));
        return (toSurface?horizontal:Math.max(0,horizontal-1))+3*Math.abs(feet.getY()-target.getY()+(hanging?3:0));
    }

    private int horizontalDistance(BlockPos p) {
        return Math.abs(p.getX()-target.getX())+Math.abs(p.getZ()-target.getZ());
    }

    private Step step(BlockPos from,BlockPos to) {
        if (rejectedTurns.contains(new Turn(from,to))) return null;
        if (!footing(to.below())) return reject(to,to.below(),"NO_STABLE_SUPPORT");
        int dy=to.getY()-from.getY();
        var clearance=switch (dy) {
            case -1 -> List.of(to.above(2),to.above(),to);
            case 1 -> List.of(from.above(2),to.above(),to);
            default -> List.of(to.above(),to);
        };
        for (var pos : clearance) {
            var state=WorldAccess.state(world,pos);
            if (!toSurface && (pos.equals(target) || mineralTargets.contains(pos))) return null;
            if (free(pos,state)) continue;
            var hazard=openingHazard(pos,state);
            if (hazard!=null) {
                if ((routedMineral() || tunnelRadius>=0) && budget>dug && from.equals(actor.blockPosition())
                        && natural(state) && hazard.reason().equals("FLUID_OR_HAZARD")
                        && !passages.contains(world,pos.above()) && remaining(to)<remaining(from)
                        && !actor.blockActionRestricted(world,pos,actor.gameMode.getGameModeForPlayer()))
                    nearbyFlows.putIfAbsent(hazard.position(),pos);
                return reject(to,hazard.position(),hazard.reason());
            }
            if (passages.contains(world,pos.above())) return reject(to,pos,"EXISTING_PASSAGE_SUPPORT");
            if (!natural(state)) return reject(to,pos,"NON_EXCAVATABLE_MATERIAL");
        }
        return new Step(from,to,clearance);
    }

    private Step reject(BlockPos feet,BlockPos position,String reason) {
        int distance=remaining(feet);
        if (distance<blockerDistance || blocker==null) {
            blockerDistance=distance;
            blocker=blocker(position,WorldAccess.state(world,position),reason);
        }
        return null;
    }

    private boolean safeCurrentBreak(BlockPos pos) {
        if(tunnelRadius>=0&&!WorldGuard.risk(world,pos).isEmpty())return false;
        var feet=actor.blockPosition();
        return !pos.equals(feet.below()) && !pos.equals(feet) && !pos.equals(feet.above())
                && !passages.contains(world,pos.above()) && footing(feet.below())
                && (plant && target.equals(pos)?canHarvestPlant(WorldAccess.state(world,pos)):
                    routedMineral()&&target.equals(pos)?safeHarvest(world,actor,pos,WorldAccess.state(world,pos)):safeToOpen(pos))
                && (toSurface || !pos.equals(target) || hanging || recoverableDrop(world,actor,feet,target,!plant));
    }

    private boolean safeToOpen(BlockPos pos) {
        return openingHazard(pos,WorldAccess.state(world,pos))==null;
    }

    private Blocker mineralHazard(BlockState state) {
        if (!plant) {
            var hazard=openingHazard(world,actor,target,state,true);
            if (hazard!=null) return hazard;
        } else if (!canHarvestPlant(state)) return blocker(target,state,"UNSAFE_PLANT_HARVEST");
        if (plant && !hanging && !footing(target.below())) return blocker(target.below(),WorldAccess.state(world,target.below()),"NO_STABLE_SUPPORT");
        return passages.contains(world,target.above()) ? blocker(target,state,"EXISTING_PASSAGE_SUPPORT") : null;
    }

    private boolean canHarvestPlant(BlockState state) {
        return state!=null && block.equals(WorldAccess.id(state))
                && (state.getFluidState().isEmpty() || state.getFluidState().is(FluidTags.WATER))
                && world.mayInteract(actor,target)
                && !actor.blockActionRestricted(world,target,actor.gameMode.getGameModeForPlayer());
    }

    private Blocker openingHazard(BlockPos pos,BlockState state) {
        return openingHazard(world,actor,pos,state);
    }

    static boolean safeToOpen(ServerLevel world,ServerPlayer actor,BlockPos pos,BlockState state) {
        return openingHazard(world,actor,pos,state)==null
                && !actor.blockActionRestricted(world,pos,actor.gameMode.getGameModeForPlayer());
    }

    static boolean safeHarvest(ServerLevel world,ServerPlayer actor,BlockPos pos,BlockState state) {
        return state!=null && openingHazard(world,actor,pos,state,true)==null
                && !actor.blockActionRestricted(world,pos,actor.gameMode.getGameModeForPlayer());
    }

    private static Blocker openingHazard(ServerLevel world,ServerPlayer actor,BlockPos pos,BlockState state) {
        return openingHazard(world,actor,pos,state,false);
    }

    private static Blocker openingHazard(ServerLevel world,ServerPlayer actor,BlockPos pos,BlockState state,boolean harvest) {
        if (MachineAccess.near(world,pos,20)||WorldGuard.circuit(state))return blocker(pos,state,"PROTECTED_FACILITY");
        if (!dry(state)) return blocker(pos,state,state==null?"UNLOADED":"FLUID_OR_HAZARD");
        // A supported surface layer can be collected from the side. Never tunnel through it.
        if(harvest && state.getBlock() instanceof FallingBlock){
            var support=WorldAccess.state(world,pos.below());
            if(!(state.is(BlockTags.SAND)||state.is(Blocks.GRAVEL))||!stableSupport(world,pos.below(),support)
                    ||!support.isFaceSturdy(world,pos.below(),Direction.UP))
                return blocker(pos,state,"UNSTABLE_HARVEST");
        }
        if (state.isAir() || state.hasBlockEntity() || !harvest && state.getBlock() instanceof FallingBlock
                || !world.getWorldBorder().isWithinBounds(pos) || !world.mayInteract(actor,pos)
                || state.getDestroySpeed(world,pos)<0) return blocker(pos,state,"UNSAFE_TO_BREAK");
        Blocker waterFace=null;
        for (var direction : Direction.values()) {
            var adjacent=pos.relative(direction);
            var neighbor=WorldAccess.state(world,adjacent);
            if (neighbor==null) return blocker(adjacent,null,"UNLOADED");
            if (harvest && neighbor.getFluidState().is(FluidTags.LAVA)) return blocker(adjacent,neighbor,"EXPOSED_LAVA");
            if (harvest && neighbor.is(Blocks.WATER) && direction!=Direction.DOWN) {
                waterFace=blocker(adjacent,neighbor,"WATER_NOT_CONTAINED");
                continue;
            }
            if (!dry(neighbor)) return blocker(adjacent,neighbor,"FLUID_OR_HAZARD");
            if (direction==Direction.UP && neighbor.getBlock() instanceof FallingBlock)
                return blocker(adjacent,neighbor,"FALLING_BLOCK_ABOVE");
        }
        // Only a harvested cell may fill. Never create an outlet into the access passage.
        if (waterFace!=null) {
            if (state.getBlock() instanceof FallingBlock || !WorldGuard.risk(world,pos).isEmpty()) return waterFace;
            for (var side:Direction.values()) {
                if (side==Direction.UP) continue;
                var p=pos.relative(side);
                var wall=WorldAccess.state(world,p);
                if (wall==null) return waterFace;
                if (side!=Direction.DOWN && wall.is(Blocks.WATER)) continue;
                if (wall.getBlock() instanceof FallingBlock || !wall.isFaceSturdy(world,p,side.getOpposite())
                        || wall.getBlock() instanceof net.minecraft.world.level.block.LiquidBlockContainer)
                    return waterFace;
            }
        }
        return null;
    }

    static boolean canSealFace(RobotBody body,BlockPos target) {
        var actor=body.player();
        var world=actor.level();
        var state=WorldAccess.state(world,target);
        if (state==null) return false;
        var hazard=openingHazard(world,actor,target,state,true);
        return hazard!=null && (state.is(Blocks.OBSIDIAN) || WorldAccess.id(state).endsWith("_ore")
                || state.is(Blocks.ANCIENT_DEBRIS)) && !actor.getOnPos().equals(target)
                && !body.excavationPassages().contains(world,target.above())
                && !actor.blockActionRestricted(world,target,actor.gameMode.getGameModeForPlayer())
                && safeStanding(world,actor,actor.blockPosition())
                && WorldAccess.contact(actor,actor.getEyePosition(),target)!=null
                && FluidPreparation.seal(body,target,hazard.position())!=null;
    }

    // Recheck the actual face before spending another approach on a previously rejected site.
    static Map<String,Object> fluidObstacle(ServerPlayer actor,BlockPos target,int cursor) {
        var world=actor.level();
        var state=WorldAccess.state(world,target);
        if (state==null || state.isAir()) return Map.of();
        var hazard=openingHazard(world,actor,target,state,true);
        if (hazard==null) return Map.of();
        var prep=FluidPreparation.plan(actor,target,hazard.position());
        if (prep.isEmpty()) return Map.of();
        return Map.of("pos",WorldAccess.coords(target),"cursor",cursor,"code","UNSAFE_MINERAL_FACE",
                "observedBlocker",hazard.evidence(),"preparation",prep);
    }

    private static Blocker blocker(BlockPos pos,BlockState state,String reason) {
        return new Blocker(pos,reason,state==null?"":WorldAccess.id(state));
    }

    private static boolean stableSupport(ServerLevel world,BlockPos pos,BlockState state){
        if(!dry(state))return false;
        if(!(state.getBlock() instanceof FallingBlock))return true;
        // Sand and gravel can support a stance only if their full column has solid footing.
        for(int i=0;i<16;i++){
            if(!state.is(BlockTags.SAND)&&!state.is(Blocks.GRAVEL))return false;
            pos=pos.below();state=WorldAccess.state(world,pos);
            if(!dry(state)||!state.isFaceSturdy(world,pos,Direction.UP))return false;
            if(!(state.getBlock() instanceof FallingBlock))return true;
        }
        return false;
    }
    private boolean footing(BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return stableSupport(world,pos,state) && (toSurface || !pos.equals(target))
                && state.isFaceSturdy(world,pos,Direction.UP);
    }

    private boolean free(BlockPos pos,BlockState state) {
        return dry(state) && state.getCollisionShape(world,pos).isEmpty();
    }

    static boolean safeStanding(ServerLevel world,ServerPlayer player,BlockPos feet) {
        var support=WorldAccess.state(world,feet.below());
        return stableSupport(world,feet.below(),support)
                && dry(WorldAccess.state(world,feet)) && dry(WorldAccess.state(world,feet.above()))
                && WorldAccess.standable(world,player,feet);
    }

    /** Unsupported wall/ceiling ore is valid only with a nearby dry landing for its drops. */
    static boolean recoverableDrop(ServerLevel world,ServerPlayer actor,BlockPos feet,BlockPos mineral) {
        return recoverableDrop(world,actor,feet,mineral,true);
    }

    private static boolean recoverableDrop(ServerLevel world,ServerPlayer actor,BlockPos feet,BlockPos mineral,boolean mineralWork) {
        // Flowing drops must be reachable from the dry lip, without entering the pool.
        if (mineralWork) for (var side:Direction.values()) {
            var neighbor=WorldAccess.state(world,mineral.relative(side));
            if (neighbor==null) return false;
            if (neighbor.is(Blocks.WATER)) {
                return feet.getY()==mineral.getY()+1 && feet.distSqr(mineral)==2
                        && safeStanding(world,actor,feet);
            }
        }
        var below=WorldAccess.state(world,mineral.below());
        if (stableSupport(world,mineral.below(),below) && below.isFaceSturdy(world,mineral.below(),Direction.UP)) return true;
        for (int depth=1;depth<=8;depth++) {
            var pos=mineral.below(depth);
            var state=WorldAccess.state(world,pos);
            if (!dry(state) || state.getBlock() instanceof FallingBlock) return false;
            if (!state.getCollisionShape(world,pos).isEmpty()) {
                var landing=pos.above();
                return state.isFaceSturdy(world,pos,Direction.UP) && Math.abs(feet.getY()-landing.getY())<=1
                        && feet.distSqr(landing)<=16 && !feet.below().equals(mineral);
            }
        }
        return false;
    }

    static boolean dry(BlockState state) {
        return state!=null && state.getFluidState().isEmpty() && !state.is(Blocks.FIRE) && !state.is(Blocks.SOUL_FIRE)
                && !state.is(Blocks.MAGMA_BLOCK) && !state.is(Blocks.CACTUS) && !state.is(Blocks.CAMPFIRE)
                && !state.is(Blocks.SOUL_CAMPFIRE) && !state.is(Blocks.POWDER_SNOW) && !state.is(Blocks.POINTED_DRIPSTONE)
                && !state.is(Blocks.SWEET_BERRY_BUSH) && !state.is(Blocks.WITHER_ROSE) && !state.is(Blocks.COBWEB)
                && !state.is(Blocks.NETHER_PORTAL) && !state.is(Blocks.END_PORTAL) && !state.is(Blocks.END_GATEWAY);
    }

    static boolean natural(BlockState state) {
        return state!=null && (state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
                || state.is(BlockTags.DIRT) || state.is(BlockTags.BADLANDS_TERRACOTTA) || state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.CLAY) || state.is(Blocks.CALCITE)
                || state.is(Blocks.DRIPSTONE_BLOCK) || state.is(Blocks.SOUL_SOIL) || state.is(Blocks.TUFF));
    }

    List<Object> seals() { return List.copyOf(sealResults); }
    int excavated() { return dug; }
    PassageStats passageStats() { return new PassageStats(segments,walked,stairs,reused,reroutes); }
    Set<UUID> drops() { return drops; }
    Map<String,Object> pendingTarget(int cursor,String code) {
        var result=new LinkedHashMap<String,Object>();
        result.put("pos",WorldAccess.coords(target));
        result.put("cursor",cursor);
        result.put("code",code);
        if (checkpoint!=null) result.put("checkpoint",WorldAccess.coords(checkpoint));
        if (!sealResults.isEmpty()) result.put("seals",List.copyOf(sealResults));
        if (blocker!=null) {
            result.put("observedBlocker",blocker.evidence());
            var prep=FluidPreparation.plan(actor,target,blocker.position());
            if (!prep.isEmpty()) result.put("preparation",prep);
        }
        return result;
    }
    // Only switch at a real, safe stance. Hypothetical search nodes cannot commit a source.
    private boolean directAlternative(BlockPos feet){
        if(!alternateSources||!nearPool(feet)||horizontalDistance(feet)>tunnelRadius
                ||Math.abs(feet.getY()-target.getY())>1||!safeStanding(world,actor,feet))return false;
        if(goalReached(feet))return true;
        for(var candidate:LavaAccess.alternatives(actor,requestedSource)){
            if(triedSources.contains(candidate)||horizontalDistance(candidate)>tunnelRadius+2
                    ||feet.distSqr(candidate)>49||!world.mayInteract(actor,candidate)
                    ||!WorldGuard.risk(world,candidate).isEmpty())continue;
            if(PlayerUse.sourceContact(actor,candidate,actor.getEyePosition())==null)continue;
            bucketSource=candidate;
            sourceState=WorldAccess.state(world,candidate);
            return true;
        }
        return false;
    }

    private int sourceGap(BlockPos feet) {
        return Math.abs(feet.getY()-bucketSource.getY());
    }
    private boolean nearPool(BlockPos feet) {
        return sourceGap(feet)<=4 && sourceDistance(feet)<=8;
    }
    private Receipt finish(String code) {
        if (bucketSource!=null && sourceState.is(Blocks.LAVA) && actor.level()==world &&
                Set.of("NO_SAFE_EXCAVATION_ROUTE","EXCAVATION_SEARCH_BUDGET","EXCAVATION_REROUTE_LIMIT").contains(code)) {
            if(nearPool(actor.blockPosition())) LavaAccess.failed(actor,bucketSource);
            triedSources.add(bucketSource);
            alternatives=LavaAccess.alternatives(actor,requestedSource).stream()
                    .filter(p->!triedSources.contains(p) && horizontalDistance(p)<=tunnelRadius+2)
                    .filter(p->world.mayInteract(actor,p) && WorldGuard.risk(world,p).isEmpty()).toList();
            // Distant adjacent sources share the blocked approach. Only retry at working depth.
            if (nearPool(actor.blockPosition()) && alternateSources && triedSources.size()<3 && dug<budget && walked<walkBudget
                    && !alternatives.isEmpty() && safeStanding(world,actor,actor.blockPosition())) {
                bucketSource=alternatives.getFirst();
                sourceState=WorldAccess.state(world,bucketSource);
                lastObstacle=code;
                stagnantSegments=0;
                rejectedTurns.clear();
                bestProgress=remaining(actor.blockPosition());
                beginSearch();
                return null;
            }
        }
        cancel();
        return dug==0 && sealResults.isEmpty() ? Receipt.blocked(code,progress()) : Receipt.partial(code,progress());
    }
    @Override public Object progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("target",WorldAccess.coords(target));
        result.put("excavated",dug);
        if (staged) result.put("staged",true);
        if (resumePoint!=null) {
            result.put("resumePoint",WorldAccess.coords(resumePoint));
            if(caveFoot!=null)result.put("lastSafeFeet",WorldAccess.coords(caveFoot));
            if(actor.onGround())result.put("supportBlock",WorldAccess.coords(actor.getOnPos()));
            if(!recoveryAttempts.isEmpty())result.put("footingRetries",recoveryAttempts.size());
        }
        if(!footingIssue.isEmpty())result.put("footingIssue",footingIssue);
        if (!sealResults.isEmpty()) result.put("seals",List.copyOf(sealResults));
        if (sealing!=null) result.put("sealing",sealing.progress());
        if(tunnelRadius>=0){result.put("feet",WorldAccess.coords(actor.blockPosition()));result.put("radius",tunnelRadius);}
        if(bucketSource!=null){
            result.put("bucketSource",WorldAccess.coords(bucketSource));
            result.put("requestedSource",WorldAccess.coords(requestedSource));
            result.put("verticalGap",Math.abs(actor.getBlockY()-target.getY()));
            result.put("approachBlocked",!triedSources.isEmpty()&&!nearPool(actor.blockPosition()));
            result.put("sourceHeightGap",sourceGap(actor.blockPosition()));
            result.put("sourceHorizontalGap",horizontalSourceGap(actor.blockPosition()));

            if (!triedSources.isEmpty()) {
                result.put("failedSources",triedSources.stream().map(WorldAccess::coords).toList());
                result.put("alternatives",alternatives.stream().filter(p->!p.equals(bucketSource)).map(WorldAccess::coords).toList());
            }
            boolean reachable=WorldAccess.state(world,bucketSource)==sourceState && goalReached(actor.blockPosition());
            result.put("sourceInReach",reachable);
            result.put("contactChecks",contactChecks);
            result.put("rayMisses",rayMisses);
            if(reachable){
                result.put("sourceBlock",WorldAccess.id(sourceState));
                var hit=PlayerUse.sourceContact(actor,bucketSource,actor.getEyePosition());
                if(hit!=null){
                    result.put("availableFace",hit.getDirection().getName());
                    result.put("stance",WorldAccess.coords(actor.blockPosition()));
                }
            }
        }
        result.put("searchNodes",nodes+mineralSearchNodes+(mineralSearch==null?0:mineralSearch.visitedNodes()));
        if (routedMineral()) result.put("targetBatch",mineralTargets.stream().map(WorldAccess::coords).toList());
        if (!approachIssue.isEmpty()) result.put("approachIssue",approachIssue);
        result.put("extendedSearches",extendedSearches);
        result.put("passage",passageStats());
        if (origin!=null) result.put("entry",WorldAccess.coords(origin));
        if (checkpoint!=null) result.put("checkpoint",WorldAccess.coords(checkpoint));
        if (!lastObstacle.isEmpty()) result.put("lastObstacle",lastObstacle);
        if (water!=null) result.put("water",water.progress());
        else if (waterEvidence!=null) result.put("water",waterEvidence);
        return result;
    }
    @Override public boolean yieldForDefense() {
        if (sealing!=null || water!=null || !actor.onGround() || walking!=null && !walking.yieldForDefense()) return false;
        if (toSurface || routedMineral()) {
            if (breaking!=null) breaking.cancel();
            if (walking!=null) walking.cancel();
            breaking=null;
            walking=null;
            beginSearch();
            caveApproach=false;
            resuming=false;
            if(centerTarget!=null)body.stop();
            centerTarget=null;
            returningToFoot=settlingResume=false;
            retryPassage=routedMineral() && !deep(actor.blockPosition());
        }
        return true;
    }
    @Override public void cancel() {
        if(centerTarget!=null)body.stop();
        centerTarget=null;
        if (mineralSearch!=null) mineralSearch.cancel();
        mineralSearch=null;
        if (sealing!=null) sealing.cancel();
        if (water!=null) water.cancel();
        if (breaking!=null) breaking.cancel();
        if (walking!=null) walking.cancel();
        breaking=null;
        walking=null;
    }
}
