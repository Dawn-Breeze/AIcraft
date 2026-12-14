package dev.aicraft.v1;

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
    private final BlockPos target;
    private final String block, item;
    private final String harvestTool;
    private final int budget, walkBudget;
    private final BooleanSupplier room;
    private final boolean toSurface, plant, hanging;
    private boolean skipWalk;
    SafeExcavation dryStart(boolean required) { skipWalk=required; return this; }
    private final ExcavationPassages passages;
    private FluidClearance fluids;
    private final PriorityQueue<Node> open=new PriorityQueue<>(Comparator.comparingInt(Node::estimate)
            .thenComparingInt(n->remaining(n.feet()))
            .thenComparing(Comparator.comparingInt(Node::cost).reversed()));
    private final Map<BlockPos,Integer> costs=new HashMap<>();
    private final Set<BlockPos> visited=new HashSet<>(), rejectedStances=new HashSet<>();
    private final Set<Turn> rejectedTurns=new HashSet<>();
    private BlockPos origin, caveFoot;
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
    }

    @Override public Receipt tick() {
        if (!body.online() || body.player()!=actor || actor.level()!=world) return finish("BODY_CHANGED");
        if (water!=null) return waterTick();
        if (breaking!=null) return breakTick();
        if (walking!=null) return walkTick();
        if (!started) {
            started=true;
            origin=actor.blockPosition().immutable();
            checkpoint=origin;
            bestProgress=remaining(origin);
            visited.add(origin);
            if (toSurface) {
                beginSearch();
                return null;
            }
            var state=WorldAccess.state(world,target);
            if (state==null || !block.equals(WorldAccess.id(state))) return finish("MINERAL_TARGET_CHANGED");
            var hazard=mineralHazard(state);
            if (hazard!=null) { blocker=hazard; return finish("UNSAFE_MINERAL_FACE"); }
            if (!room.getAsBoolean()) return finish("MINERAL_STORAGE_FULL");
            if ((harvestMode()!=HandInventory.Mining.AUTO || harvestTool!=null || state.requiresCorrectToolForDrops()) && HandInventory.selectTool(actor,state,harvestTool,harvestMode(),3,true)<0)
                return finish(harvestTool!=null?"SHEARS_TOOL_UNAVAILABLE":harvestMode()==HandInventory.Mining.SILK_TOUCH?"SILK_TOUCH_TOOL_UNAVAILABLE":"NO_SUITABLE_TOOL");
            // A dry destination alone does not make a distant cave accessible on foot.
            var caveStance=skipWalk || origin.distSqr(target)>24*24 || Math.abs(origin.getY()-target.getY())>10
                    ? null : caveStance();
            if (caveStance==null) beginSearch();
            else if (caveStance.equals(origin)) path=List.of();
            else {
                caveApproach=true;
                caveFoot=origin;
                walking=new Navigation(body,caveStance,Navigation.Mode.FEET,null).dryPassage();
            }
            return null;
        }
        if (tryWaterHarvest()) return null;
        if (path==null) return searchTick();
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
    boolean needsShore() { return water!=null; }

    private Receipt openPickupSpace() {
        var feet=actor.blockPosition();
        var state=WorldAccess.state(world,target);
        if (state==null || !block.equals(WorldAccess.id(state))) return finish("MINERAL_TARGET_CHANGED");
        var hazard=mineralHazard(state);
        if (hazard!=null) { blocker=hazard; return finish("UNSAFE_MINERAL_FACE"); }
        if (!adjacentToTarget(feet) || !safeStanding(world,actor,feet))
            return replan("EXCAVATION_STANCE_CHANGED",false);
        if (!room.getAsBoolean()) return finish("MINERAL_STORAGE_FULL");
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
        if (path!=null && cursor>=path.size()) rejectedStances.add(actor.blockPosition().immutable());
        return replan(result.code(),true);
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
        if (result==null && ++phaseTicks<=(caveApproach?220:100)) return null;
        walking.cancel();
        walking=null;
        if (caveApproach) {
            caveApproach=false;
            if (result!=null && result.state().equals("verified")) {
                checkpoint=actor.blockPosition().immutable();
                if (!checkpoint.equals(origin) && passages.contains(world,checkpoint)) reused++;
                visited.add(checkpoint);
                path=List.of();
            }
            else if (actor.isInWater() || !safeStanding(world,actor,actor.blockPosition()))
                return finish("EXCAVATION_NEEDS_SAFE_START");
            else beginSearch();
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

    private Receipt searchTick() {
        if (!actor.onGround()) {
            body.stop();
            return ++settleTicks>40 ? finish("EXCAVATION_NEEDS_SAFE_START") : null;
        }
        var feet=actor.blockPosition().immutable();
        if (!safeStanding(world,actor,feet) || !footing(feet.below())) return finish("EXCAVATION_NEEDS_SAFE_START");
        if (walked>=walkBudget && !goalReached(feet)) return finish("EXCAVATION_PROGRESS_LIMIT");
        long deadline=System.nanoTime()+2_000_000L;
        if (!feet.equals(segmentOrigin)) {
            segmentOrigin=feet;
            if (fluids==null) fluids=new FluidClearance(world,SEGMENT_STEPS);
            fluids.begin(feet);
            checkpoint=feet;
            visited.add(feet);
            segmentNodes=0;
            nodeLimit=SEGMENT_NODES;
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
                if (goalReached(node.feet)) {
                    acceptSegment(node);
                    return null;
                }
                considerFrontier(node);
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
        if (detour!=null && stagnantSegments<MAX_DETOURS) {
            acceptSegment(detour);
            return null;
        }
        return finish(open.isEmpty()?"NO_SAFE_EXCAVATION_ROUTE":"EXCAVATION_SEARCH_BUDGET");
    }

    private void considerFrontier(Node node) {
        if (node.depth==0 || visited.contains(node.feet)) return;
        int distance=remaining(node.feet);
        if (distance<bestProgress) {
            if (frontier==null || betterFrontier(node,frontier)) frontier=node;
        } else if (distance<=bestProgress+SEGMENT_STEPS && (detour==null || node.estimate<detour.estimate)) {
            detour=node;
        }
    }

    private boolean betterFrontier(Node next,Node previous) {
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

    private void expand(Node node,BlockPos to) {
        var step=step(node.feet,to);
        if (step==null) return;
        for (var ancestor=node; ancestor!=null; ancestor=ancestor.parent) {
            if (to.equals(ancestor.feet) || step.clearance.contains(ancestor.feet.below())
                    || ancestor.via!=null && ancestor.via.clearance.contains(to.below())) return;
        }
        int cost=node.cost+(passages.contains(world,to)?1:2);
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
        if (hanging) {
            if (rejectedStances.contains(feet) || feet.getY()>target.getY() || feet.distSqr(target)>49) return false;
            var eye=net.minecraft.world.phys.Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0);
            return WorldAccess.contact(actor,eye,target)!=null;
        }
        return horizontalDistance(feet)==1 && feet.getY()==target.getY() && !rejectedStances.contains(feet);
    }

    private boolean goalReached(BlockPos feet) {
        if (!toSurface) return adjacentToTarget(feet);
        return feet.equals(target) && (reconnect?safeStanding(world,actor,feet):ExcavationPassages.verifiedExit(actor,feet));
    }

    private int estimate(BlockPos feet) {
        int horizontal=Math.max(0,horizontalDistance(feet)-(toSurface?0:1));
        int vertical=Math.abs(feet.getY()-target.getY()+(hanging?3:0));
        // A stair advances both axes. A solid straight step costs 8 and a stair costs up to 11.
        return 9*Math.max(horizontal,vertical)+3*vertical;
    }

    private int remaining(BlockPos feet) {
        int horizontal=horizontalDistance(feet);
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
            if (!toSurface && pos.equals(target)) return null;
            if (free(pos,state)) continue;
            var hazard=openingHazard(pos,state);
            if (hazard!=null) return reject(to,hazard.position(),hazard.reason());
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
        var feet=actor.blockPosition();
        return !pos.equals(feet.below()) && !pos.equals(feet) && !pos.equals(feet.above())
                && !passages.contains(world,pos.above()) && footing(feet.below())
                && (plant && target.equals(pos)?canHarvestPlant(WorldAccess.state(world,pos)):safeToOpen(pos))
                && (toSurface || !pos.equals(target) || hanging || footing(target.below()));
    }

    private boolean safeToOpen(BlockPos pos) {
        return openingHazard(pos,WorldAccess.state(world,pos))==null;
    }

    private Blocker mineralHazard(BlockState state) {
        if (!plant) {
            var hazard=openingHazard(target,state);
            if (hazard!=null) return hazard;
        } else if (!canHarvestPlant(state)) return blocker(target,state,"UNSAFE_PLANT_HARVEST");
        if (!hanging && !footing(target.below())) return blocker(target.below(),WorldAccess.state(world,target.below()),"NO_STABLE_SUPPORT");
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

    private static Blocker openingHazard(ServerLevel world,ServerPlayer actor,BlockPos pos,BlockState state) {
        if (MachineAccess.near(world,pos,20)||WorldGuard.circuit(state))return blocker(pos,state,"PROTECTED_FACILITY");
        if (!dry(state)) return blocker(pos,state,state==null?"UNLOADED":"FLUID_OR_HAZARD");
        if (state.isAir() || state.hasBlockEntity() || state.getBlock() instanceof FallingBlock
                || !world.getWorldBorder().isWithinBounds(pos) || !world.mayInteract(actor,pos)
                || state.getDestroySpeed(world,pos)<0) return blocker(pos,state,"UNSAFE_TO_BREAK");
        for (var direction : Direction.values()) {
            var adjacent=pos.relative(direction);
            var neighbor=WorldAccess.state(world,adjacent);
            if (!dry(neighbor)) return blocker(adjacent,neighbor,neighbor==null?"UNLOADED":"FLUID_OR_HAZARD");
            if (direction==Direction.UP && neighbor.getBlock() instanceof FallingBlock)
                return blocker(adjacent,neighbor,"FALLING_BLOCK_ABOVE");
        }
        return null;
    }

    private static Blocker blocker(BlockPos pos,BlockState state,String reason) {
        return new Blocker(pos,reason,state==null?"":WorldAccess.id(state));
    }

    private boolean footing(BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return dry(state) && !(state.getBlock() instanceof FallingBlock) && (toSurface || !pos.equals(target))
                && state.isFaceSturdy(world,pos,Direction.UP);
    }

    private boolean free(BlockPos pos,BlockState state) {
        return dry(state) && state.getCollisionShape(world,pos).isEmpty();
    }

    static boolean safeStanding(ServerLevel world,ServerPlayer player,BlockPos feet) {
        var support=WorldAccess.state(world,feet.below());
        return dry(support) && !(support.getBlock() instanceof FallingBlock)
                && dry(WorldAccess.state(world,feet)) && dry(WorldAccess.state(world,feet.above()))
                && WorldAccess.standable(world,player,feet);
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

    int excavated() { return dug; }
    PassageStats passageStats() { return new PassageStats(segments,walked,stairs,reused,reroutes); }
    Set<UUID> drops() { return drops; }
    Map<String,Object> pendingTarget(int cursor,String code) {
        var result=new LinkedHashMap<String,Object>();
        result.put("pos",WorldAccess.coords(target));
        result.put("cursor",cursor);
        result.put("code",code);
        if (checkpoint!=null) result.put("checkpoint",WorldAccess.coords(checkpoint));
        if (blocker!=null) result.put("observedBlocker",blocker.evidence());
        return result;
    }
    private Receipt finish(String code) {
        cancel();
        return dug==0 ? Receipt.blocked(code,progress()) : Receipt.partial(code,progress());
    }
    @Override public Object progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("target",WorldAccess.coords(target));
        result.put("excavated",dug);
        result.put("searchNodes",nodes);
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
        if (water!=null || !actor.onGround() || walking!=null && !walking.yieldForDefense()) return false;
        if (toSurface) {
            if (breaking!=null) breaking.cancel();
            if (walking!=null) walking.cancel();
            breaking=null;
            walking=null;
            beginSearch();
        }
        return true;
    }
    @Override public void cancel() {
        if (water!=null) water.cancel();
        if (breaking!=null) breaking.cancel();
        if (walking!=null) walking.cancel();
        breaking=null;
        walking=null;
    }
}
