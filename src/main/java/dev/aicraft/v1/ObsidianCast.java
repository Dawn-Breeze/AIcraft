package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

final class ObsidianCast implements Work {
    private static final String LAVA = "minecraft:lava";
    private static final String WATER = "minecraft:water";
    private static final String OBSIDIAN = "minecraft:obsidian";
    private static final String LAVA_BUCKET = "minecraft:lava_bucket";
    private static final String WATER_BUCKET = "minecraft:water_bucket";
    private static final String BUCKET = "minecraft:bucket";
    private static final int TIMEOUT_TICKS = 20 * 60 * 5;
    private static final int SETTLE_TICKS = 40;
    private static final List<Direction> SIDES = List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST);
    private static final List<String> TRACKED_BUCKETS = List.of(LAVA_BUCKET, WATER_BUCKET, BUCKET);

    private enum Stage {
        PREPARE, LAVA_PLACE, VERIFY_LAVA, WATER_PLACE, VERIFY_OBSIDIAN, RECOVER_WATER, VERIFY_RECOVERY
    }

    private record Problem(String code, BlockPos pos, String detail) {}

    private final RobotBody body;
    private final ServerPlayer actor;
    private final net.minecraft.server.level.ServerLevel initialWorld;
    private final BlockPos target;
    private final BlockPos above;
    private final boolean prepareShell;
    private static final String FILL="minecraft:cobblestone";
    private final List<List<Integer>> repaired=new ArrayList<>();
    private BlockPos filling;
    private Navigation sidestep;
    private final Set<BlockPos> triedExits=new HashSet<>();
    private Direction fillFace;
    private final Map<String,Object> facts = new LinkedHashMap<>();
    private Stage stage = Stage.PREPARE;
    private Work current;
    private Receipt finalReceipt;
    private int ticks;
    private int stageTicks;
    private boolean cancelled;
    private boolean changed;
    private boolean baselineCaptured;
    private String baselineTarget;
    private String baselineAbove;
    private Map<String,Integer> baselineBuckets;
    private Map<String,Integer> recoveryBefore;
    private Map<String,Integer> recoveryAfterAction;

    // Reject only explicit casting preparations. Other water use and general builds stay independent.
    static void checkPreparation(RobotBody body,String tool,JsonObject args,String checkpoint) {
        if (checkpoint==null || !(checkpoint.contains("浇铸") || checkpoint.contains("浇筑"))
                || !(checkpoint.contains("黑曜石") || checkpoint.contains("浇铸位") || checkpoint.contains("浇铸池"))) return;
        String item=Warehouse.get(args,"item","");
        boolean water=WATER_BUCKET.equals(item) && Set.of("world.use_item","world.interact").contains(tool);
        boolean mold="world.act".equals(tool) && "place".equals(Warehouse.get(args,"op",""))
                && "minecraft:cobblestone".equals(item)
                && (checkpoint.contains("围出") || checkpoint.contains("浇铸位") || checkpoint.contains("浇铸池"));
        if (!water && !mold) return;
        String key=tool.equals("world.use_item")?"look":"pos";
        if (!args.has(key) || HandInventory.find(body.player(),body.cargoSlot(),
                stack->CraftBatch.usable(stack) && LAVA_BUCKET.equals(WorldAccess.item(stack)))>=0) return;
        var center=Tools.position(args,key);
        for (var p:BlockPos.betweenClosed(center.offset(-2,-2,-2),center.offset(2,2,2))) {
            var state=WorldAccess.state(body.player().level(),p);
            if (state!=null && lavaSource(state)) return;
        }
        throw new IllegalArgumentException("CAST_LAVA_REQUIRED");
    }

    static Work start(RobotBody body, JsonObject args) {
        return new ObsidianCast(body, Tools.position(args, "pos"),args.has("prepareShell") && Tools.bool(args,"prepareShell"));
    }

    private ObsidianCast(RobotBody body, BlockPos target,boolean prepareShell) {
        this.prepareShell=prepareShell;
        this.body = body;
        this.actor = body.player();
        initialWorld=actor.level();
        this.target = target;
        this.above = target.above();
        facts.put("target", WorldAccess.coords(target));
        facts.put("above", WorldAccess.coords(above));
        facts.put("timeoutTicks", TIMEOUT_TICKS);
        facts.put("dimension",WorldAccess.dimension(initialWorld));
    }

    public Receipt tick() {
        if (finalReceipt != null) return finalReceipt;
        if (!body.online() || body.player()!=actor || actor.level()!=initialWorld) {
            cancel();
            return finalReceipt=Receipt.partial("BODY_CHANGED",facts);
        }
        ticks++;
        facts.put("ticks", ticks);
        facts.put("timeoutTicks", TIMEOUT_TICKS);
        facts.put("stage", stage.name());
        if (cancelled) {
            if (current != null) {
                current.cancel();
                current = null;
            }
            return fail("CANCELLED");
        }
        if (ticks > TIMEOUT_TICKS) {
            if (current != null) {
                current.cancel();
                current = null;
            }
            return fail("TIMEOUT");
        }
        return switch (stage) {
            case PREPARE -> prepare();
            case LAVA_PLACE -> placeLava();
            case VERIFY_LAVA -> verifyLava();
            case WATER_PLACE -> placeWater();
            case VERIFY_OBSIDIAN -> verifyObsidian();
            case RECOVER_WATER -> recoverWater();
            case VERIFY_RECOVERY -> verifyRecovery();
        };
    }

    private Receipt prepare() {
        captureBaseline();
        var world = actor.level();
        if(sidestep!=null){
            var result=sidestep.tick();
            if(result==null)return null;
            sidestep.cancel();sidestep=null;
            facts.put("relocation",result.code());
            return null; // Observe again, including any changed support or occupant.
        }
        if(WorldAccess.state(world,above)!=null && world.environmentAttributes().getValue(
                net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES,above))
            return failAt("WATER_EVAPORATES",above,"water cannot be placed");
        var startState=WorldAccess.state(world,target);
        if (startState!=null && (air(startState) || lavaSource(startState))) {
            var needed=missing(air(startState)?List.of(LAVA_BUCKET,WATER_BUCKET):List.of(WATER_BUCKET));
            if (!needed.isEmpty()) {
                facts.put("missing",needed);
                return fail("SUPPLY_MISSING");
            }
        }
        var problem = structureProblem();
        if(current!=null && (problem==null || !"CAST_SHELL_NOT_SOLID".equals(problem.code()) || !problem.pos().equals(filling)))
            return fail("CAST_SHELL_CHANGED");
        if(problem!=null && prepareShell && "CAST_SHELL_NOT_SOLID".equals(problem.code())
                && startState!=null && (air(startState)||lavaSource(startState)) && air(WorldAccess.state(world,above)))
            return fillGap(problem);
        if (problem != null) return problemReceipt(problem);
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!air(waterState))
            return failAt("WATER_CELL_NOT_EMPTY", above, waterState.toString());
        facts.put("shellReady",true);
        if(air(targetState)||lavaSource(targetState)){
            var access=access(body,target,air(targetState));
            facts.put("access",access);
            if(air(targetState)&&access.get("lava").isEmpty())return fail("CAST_NO_LAVA_STANCE");
            if(access.get("water").isEmpty())return fail("CAST_NO_WATER_STANCE");
        }
        if (air(targetState)) {
            facts.put("existingLavaSource", false);
            stage = Stage.LAVA_PLACE;
            return null;
        }
        if (lavaSource(targetState)) {
            facts.put("existingLavaSource", true);
            stage = Stage.WATER_PLACE;
            return null;
        }
        if (OBSIDIAN.equals(WorldAccess.id(targetState)))
            return failAt("TARGET_ALREADY_OBSIDIAN", target, targetState.toString());
        if (LAVA.equals(WorldAccess.id(targetState)))
            return failAt("TARGET_LAVA_NOT_SOURCE", target, targetState.toString());
        return failAt("TARGET_NOT_CASTABLE", target, targetState.toString());
    }

    static Map<String,List<List<Integer>>> access(RobotBody body,BlockPos target,boolean empty){
        var result=new LinkedHashMap<String,List<List<Integer>>>();
        if(empty)result.put("lava",PlayerUse.dryStances(body,target,LAVA_BUCKET).stream().limit(6).map(WorldAccess::coords).toList());
        result.put("water",PlayerUse.dryStances(body,target.above(),WATER_BUCKET).stream().limit(6).map(WorldAccess::coords).toList());
        return result;
    }

    private Receipt moveClear(BlockPos pos){
        var feet=actor.blockPosition();
        facts.put("occupied",WorldAccess.coords(pos));
        if(triedExits.size()>=3)return failAt("SELF_OCCUPIES_TARGET",pos,"no reachable dry exit");
        var cells=shell();
        for(var step:BlockPos.withinManhattan(feet,3)){
            var at=step.immutable();
            if(at.getY()!=feet.getY()||at.equals(feet)||triedExits.contains(at)
                    || at.equals(target)||at.equals(above)||at.above().equals(target)
                    || cells.containsKey(at)||cells.containsKey(at.above())
                    || !SafeExcavation.safeStanding(initialWorld,actor,at)
                    || !WorldGuard.risk(initialWorld,at).isEmpty()||MachineAccess.protectedAt(initialWorld,at)
                    || !SafePlacement.clear(actor,at)||!SafePlacement.clear(actor,at.above()))continue;
            triedExits.add(at);
            sidestep=new Navigation(body,at,Navigation.Mode.FEET,null).dryPassage();
            return null;
        }
        return failAt("SELF_OCCUPIES_TARGET",pos,"no nearby dry exit");
    }

    // The casting cells are never filled here. Only repair empty shell cells, bottom first.
    private Receipt fillGap(Problem problem){
        var pos=problem.pos();
        var partner=AICraft.partner(actor);
        if(current==null && !SafePlacement.clear(actor,pos)){
            if(actor.getBoundingBox().intersects(new AABB(pos).deflate(.001)))return moveClear(pos);
            return failAt("ENTITY_OCCUPIES_TARGET",pos,"occupied");
        }
        if(partner==null || repaired.size()>=9 || repaired.contains(WorldAccess.coords(pos))
                || !SafePlacement.allowed(actor,pos) || !SafePlacement.clear(actor,pos)
                || MachineAccess.near(initialWorld,pos,20))return problemReceipt(problem);
        if(current==null){
            int gaps=0;
            for(var cell:shell().keySet()){
                var state=WorldAccess.state(initialWorld,cell);
                if(state.isAir()){
                    if(!SafePlacement.allowed(actor,cell)||MachineAccess.near(initialWorld,cell,20))
                        return problemReceipt(new Problem("CAST_SHELL_UNSAFE_GAP",cell,state.toString()));
                    gaps++;
                }
            }
            int available=0;
            for(int i=0;i<36;i++){
                var stack=actor.getInventory().getItem(i);
                if(!body.cargoSlot().test(i)&&CraftBatch.usable(stack)&&FILL.equals(WorldAccess.item(stack))&&partner.safeMaterial(stack))
                    available+=stack.getCount();
            }
            if(available<gaps){
                facts.put("missing",Map.of(FILL,gaps-available));
                return fail("CAST_FILL_MISSING");
            }
            filling=pos;
            fillFace=null;
            for(var face:List.of(Direction.UP,Direction.NORTH,Direction.SOUTH,Direction.EAST,Direction.WEST,Direction.DOWN)){
                var anchor=pos.relative(face.getOpposite());
                if(SafePlacement.anchor(actor,anchor,face) && MachineAccess.permitted(initialWorld,anchor,"use")){
                    fillFace=face;break;
                }
            }
            if(fillFace==null)return failAt("CAST_NO_ANCHOR",pos,"air");
            var anchor=pos.relative(fillFace.getOpposite());
            current=new BlockWork(body,pos,BlockWork.Operation.PLACE,fillFace,WorldAccess.id(WorldAccess.state(initialWorld,pos)),
                    FILL,Map.of(),WorldAccess.id(WorldAccess.state(initialWorld,anchor)),FILL).shellPlacement();
        }
        if(!SafePlacement.anchor(actor,pos.relative(fillFace.getOpposite()),fillFace)
                || HandInventory.find(actor,body.cargoSlot(),s->CraftBatch.usable(s)&&FILL.equals(WorldAccess.item(s))&&partner.safeMaterial(s))<0)
            return failAt("CAST_FILL_CHANGED",pos,"check anchor and stock");
        var result=current.tick();
        if(result==null)return null;
        current.cancel();current=null;
        if(!"verified".equals(result.state())){
            changed|="partial".equals(result.state());
            facts.put("cause",result.code());
            return failAt(result.code(),pos,String.valueOf(WorldAccess.state(initialWorld,pos)));
        }
        changed=true;
        repaired.add(WorldAccess.coords(pos));
        facts.put("shellPlaced",List.copyOf(repaired));
        return null; // re-check the entire mold and supplies on the next tick
    }

    private Map<BlockPos,Direction> shell(){
        return shell(target);
    }
    static Map<BlockPos,Direction> shell(BlockPos target){
        var cells=new LinkedHashMap<BlockPos,Direction>();
        cells.put(target.below(),Direction.UP);
        for(var level:List.of(target,target.above()))for(var side:SIDES)cells.put(level.relative(side),side.getOpposite());
        return cells;
    }

    private Receipt placeLava() {
        var problem = structureProblem();
        if (problem != null) return problemReceipt(problem);
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!air(waterState))
            return failAt("WATER_CELL_NOT_EMPTY", above, waterState.toString());
        if (!air(targetState)) return failAt("TARGET_CHANGED", target, targetState.toString());
        var missing = missing(List.of(LAVA_BUCKET, WATER_BUCKET));
        if (!missing.isEmpty()) {
            facts.put("missing", missing);
            return fail("SUPPLY_MISSING");
        }
        if (current == null) {
            current = PlayerUse.at(body, target, LAVA_BUCKET, null, WorldAccess.id(targetState), true);
        }
        return runSub("LAVA_PLACEMENT_FAILED", Stage.VERIFY_LAVA);
    }

    private Receipt verifyLava() {
        var problem = structureProblem();
        if (problem != null) return problemReceipt(problem);
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!lavaSource(targetState))
            return failAt("LAVA_SOURCE_NOT_CONFIRMED", target, targetState.toString());
        if (!air(waterState))
            return failAt("WATER_CELL_NOT_EMPTY", above, waterState.toString());
        facts.put("lavaConfirmed", true);
        stage = Stage.WATER_PLACE;
        stageTicks = 0;
        return null;
    }

    private Receipt placeWater() {
        var problem = structureProblem();
        if (problem != null) return problemReceipt(problem);
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!lavaSource(targetState))
            return failAt("LAVA_SOURCE_LOST", target, targetState.toString());
        if (!air(waterState))
            return failAt("WATER_CELL_NOT_EMPTY", above, waterState.toString());
        var missing = missing(List.of(WATER_BUCKET));
        if (!missing.isEmpty()) {
            facts.put("missing", missing);
            return fail("WATER_BUCKET_MISSING");
        }
        if (current == null) {
            current = PlayerUse.at(body, above, WATER_BUCKET, null, WorldAccess.id(waterState), true);
        }
        return runSub("WATER_PLACEMENT_FAILED", Stage.VERIFY_OBSIDIAN);
    }

    private Receipt verifyObsidian() {
        stageTicks++;
        var problem = structureProblem();
        if (problem != null) return problemReceipt(problem);
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (OBSIDIAN.equals(WorldAccess.id(targetState))) {
            if (waterSource(waterState)) {
                facts.put("obsidianConfirmed", true);
                stage = Stage.RECOVER_WATER;
                stageTicks = 0;
                return null;
            }
            if (waterState.getFluidState().isEmpty())
                return failAt("WATER_MISSING_AFTER_CAST", above, waterState.toString());
            if (stageTicks > SETTLE_TICKS)
                return failAt("WATER_NOT_A_SOURCE", above, waterState.toString());
            return null;
        }
        if (lavaSource(targetState)) {
            if (waterState.getFluidState().isEmpty())
                return failAt("WATER_PLACEMENT_UNCONFIRMED", above, waterState.toString());
            if (stageTicks > SETTLE_TICKS)
                return failAt("OBSIDIAN_FORMATION_TIMEOUT", target, targetState.toString());
            return null;
        }
        return failAt("OBSIDIAN_NOT_FORMED", target, targetState.toString());
    }

    private Receipt recoverWater() {
        var problem = structureProblem();
        if (problem != null) return problemReceipt(problem);
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!OBSIDIAN.equals(WorldAccess.id(targetState)))
            return failAt("OBSIDIAN_LOST", target, targetState.toString());
        if (!waterSource(waterState))
            return failAt("WATER_SOURCE_UNAVAILABLE", above, waterState.toString());
        var missing = missing(List.of(BUCKET));
        if (!missing.isEmpty()) {
            facts.put("missing", missing);
            return fail("EMPTY_BUCKET_MISSING");
        }
        recoveryBefore = relevantInventory();
        if (current == null)
            current = PlayerUse.at(body, above, BUCKET, null, WorldAccess.id(waterState), false);
        return runSub("WATER_RECOVERY_FAILED", Stage.VERIFY_RECOVERY);
    }

    private Receipt verifyRecovery() {
        stageTicks++;
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null)
            return failAt("CAST_AREA_UNLOADED", targetState == null ? target : above, "unloaded");
        if (!OBSIDIAN.equals(WorldAccess.id(targetState)))
            return failAt("OBSIDIAN_LOST", target, targetState.toString());
        if (!air(waterState)) {
            if (!waterState.getFluidState().isEmpty() && stageTicks <= SETTLE_TICKS) return null;
            return failAt("WATER_NOT_COLLECTED", above, waterState.toString());
        }
        if (recoveryBefore == null || recoveryAfterAction == null)
            return fail("WATER_RECOVERY_UNCONFIRMED");
        if (recoveryAfterAction.getOrDefault(WATER_BUCKET, 0) <= recoveryBefore.getOrDefault(WATER_BUCKET, 0)
                || recoveryAfterAction.getOrDefault(BUCKET, 0) >= recoveryBefore.getOrDefault(BUCKET, 0))
            return fail("WATER_RECOVERY_UNCONFIRMED");
        facts.put("recoveryInventoryDelta", inventoryDelta(recoveryBefore, recoveryAfterAction));
        facts.put("waterCollected", true);
        facts.put("block", OBSIDIAN);
        facts.put("generated", Map.of("pos", WorldAccess.coords(target), "block", OBSIDIAN));
        facts.put("stage", "DONE");
        observeAndCompare();
        finalReceipt = Receipt.verified(facts);
        return finalReceipt;
    }

    private Receipt runSub(String failure, Stage next) {
        if (current == null) return fail(failure + "_NO_WORK");
        var receipt = current.tick();
        if (receipt == null) return null;
        facts.put(stage.name() + "Receipt", receipt.evidence());
        facts.put(stage.name() + "Code", receipt.code());
        if ("verified".equals(receipt.state()) && "OK".equals(receipt.code())) {
            if (stage == Stage.RECOVER_WATER) recoveryAfterAction = relevantInventory();
            changed = true;
            current = null;
            stage = next;
            stageTicks = 0;
            return null;
        }
        changed = changed || evidenceChanged(receipt.evidence());
        current.cancel();
        current = null;
        facts.put("cause", receipt.code());
        return fail("EFFECT_UNCONFIRMED".equals(receipt.code())?receipt.code():failure);
    }

    private boolean targetOccupied(){
        var state=WorldAccess.state(initialWorld,target);
        return state==null||!air(state);
    }
    private Receipt fail(String code) {
        if(sidestep!=null){sidestep.cancel();sidestep=null;}
        if (current != null) {
            current.cancel();
            current = null;
        }
        if(Boolean.TRUE.equals(facts.get("shellReady"))&&stage==Stage.LAVA_PLACE&&!targetOccupied())
            suggestSteps();
        facts.put("failure", code);
        facts.put("stage", stage.name());
        facts.put("supplies", MiningFeedback.supplies(body));
        var sideEffect = observeAndCompare();
        finalReceipt = sideEffect ? Receipt.partial(code, facts) : Receipt.blocked(code, facts);
        return finalReceipt;
    }

    private Receipt failAt(String code, BlockPos pos, String state) {
        var problem = new LinkedHashMap<String,Object>();
        problem.put("pos", WorldAccess.coords(pos));
        problem.put("state", state);
        facts.put("problem", problem);
        return fail(code);
    }

    // Read-only suggestions. Never redirect a placement away from the requested block.
    static Map<String,Object> inspect(RobotBody body,BlockPos at){
        var probe=new ObsidianCast(body,at,true);
        var issue=probe.structureProblem();
        var result=new LinkedHashMap<String,Object>();
        result.put("pos",WorldAccess.coords(at));
        result.put("shell",issue==null?"ready":issue.code());
        if(issue==null)result.put("access",access(body,at,air(WorldAccess.state(probe.initialWorld,at))));
        if(issue!=null)result.put("problemPos",WorldAccess.coords(issue.pos()));
        for(var cell:List.of(at,at.above())){
            var state=WorldAccess.state(probe.initialWorld,cell);
            result.put(cell.equals(at)?"targetState":"waterCellState",state==null?"unknown":state.toString());
        }
        return result;
    }

    static Object nearbySite(RobotBody body){
        var probe=new ObsidianCast(body,body.player().blockPosition(),true);
        probe.suggestSite();
        return probe.facts.get("candidate");
    }
    // The extra step lies OUTSIDE the mold. Never build it without a separate authorized placement.
    private void suggestSteps(){
        var steps=new ArrayList<Map<String,Object>>();
        for(var side:SIDES){
            var pos=target.relative(side,2);
            if(!SafePlacement.allowed(actor,pos)||!SafePlacement.clear(actor,pos)
                    ||!SafePlacement.anchor(actor,pos.below(),Direction.UP)
                    ||MachineAccess.near(initialWorld,pos,20))continue;
            boolean clear=true;
            for(int i=1;i<=3;i++){
                var state=WorldAccess.state(initialWorld,pos.above(i));
                if(state==null||!state.isAir())clear=false;
            }
            var top=target.relative(side).above(2);
            if(clear&&SafeExcavation.safeStanding(initialWorld,actor,top))
                steps.add(Map.of("support",WorldAccess.coords(pos.below()),"face","up",
                        "stepFeet",WorldAccess.coords(pos.above()),"rimFeet",WorldAccess.coords(top)));
        }
        if(!steps.isEmpty())facts.put("stepCandidates",steps);
    }

    private void suggestSite(){
        int best=10, probes=0;
        var start=actor.blockPosition();
        for(var cursor:BlockPos.withinManhattan(start,4)){
            var at=cursor.immutable();
            if(at.equals(target)||Math.abs(at.getY()-start.getY())>1)continue;
            var state=WorldAccess.state(initialWorld,at);
            var top=WorldAccess.state(initialWorld,at.above());
            if(state==null||top==null||!air(state)||!air(top)||barrierProblem(at.below(),Direction.UP)!=null)continue;
            if(++probes>24)break;
            var probe=new ObsidianCast(body,at,true);
            var issue=probe.structureProblem();
            if(issue!=null&&!issue.code().equals("CAST_SHELL_NOT_SOLID"))continue;
            int gaps=0;
            boolean usable=true;
            for(var cell:probe.shell().entrySet()){
                var pos=cell.getKey();
                if(barrierProblem(pos,cell.getValue())==null)continue;
                if(!SafePlacement.allowed(actor,pos)||!SafePlacement.clear(actor,pos)
                        ||MachineAccess.near(initialWorld,pos,20)){usable=false;break;}
                gaps++;
            }
            if(usable&&gaps<best){
                best=gaps;
                facts.put("candidate",Map.of("pos",WorldAccess.coords(at),"fillCount",gaps,
                        "material",FILL,"needsRecheck",true));
                if(best==0)return;
            }
        }
    }

    private Receipt problemReceipt(Problem problem) {
        if(stage==Stage.PREPARE && current==null && problem.code().startsWith("CAST_SHELL_")){
            facts.put("role",problem.pos().equals(target.below())?"floor":"wall");
            facts.put("coolingCell",WorldAccess.coords(above));
            suggestSite();
        }
        var detail = new LinkedHashMap<String,Object>();
        detail.put("pos", WorldAccess.coords(problem.pos()));
        detail.put("state", problem.detail());
        facts.put("problem", detail);
        return fail(problem.code());
    }

    private Problem structureProblem() {
        var world = actor.level();
        facts.remove("shellGaps");
        if (WorldAccess.state(world,above)==null)
            return new Problem("CAST_AREA_UNLOADED",above,"unloaded");
        if (world.environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES,above))
            return new Problem("WATER_EVAPORATES",above,"water cannot be placed");
        var cells=shell();
        var positions = new ArrayList<>(List.of(target,above));
        positions.addAll(cells.keySet());
        for (var pos : positions) {
            if (WorldAccess.state(world, pos) == null)
                return new Problem("CAST_AREA_UNLOADED", pos, "unloaded");
        }
        for (var pos : positions) {
            if (!world.getWorldBorder().isWithinBounds(pos))
                return new Problem("OUTSIDE_WORLD_BORDER", pos, "outside");
            var risk = WorldGuard.risk(world, pos);
            if (!world.mayInteract(actor, pos) || !risk.isEmpty())
                return new Problem("PROTECTED_CAST_AREA", pos, risk.toString());
        }
        for (var pos : List.of(target, above)) {
            if (!world.getEntities((Entity)null, new AABB(pos), entity -> true).isEmpty())
                return new Problem("ENTITY_IN_CAST_AREA", pos, "entity");
        }
        Problem first=null,anchored=null;
        var gaps=new ArrayList<List<Integer>>();
        for(var cell:cells.entrySet()){
            var issue=barrierProblem(cell.getKey(),cell.getValue());
            if(issue==null)continue;
            if(!air(WorldAccess.state(world,issue.pos())))return issue;
            if(first==null)first=issue;
            if(prepareShell && current==null && anchored==null && SafePlacement.clear(actor,issue.pos())){
                for(var face:Direction.values()){
                    var anchor=issue.pos().relative(face.getOpposite());
                    if(SafePlacement.anchor(actor,anchor,face)&&MachineAccess.permitted(world,anchor,"use")){
                        anchored=issue;break;
                    }
                }
            }
            if(current!=null&&issue.pos().equals(filling))anchored=issue;
            gaps.add(WorldAccess.coords(issue.pos()));
        }
        if(!gaps.isEmpty())facts.put("shellGaps",gaps);
        return anchored==null?first:anchored;
    }

    private Problem barrierProblem(BlockPos pos, Direction face) {
        var world = actor.level();
        var state = WorldAccess.state(world, pos);
        if (state == null) return new Problem("CAST_AREA_UNLOADED", pos, "unloaded");
        if (!state.getFluidState().isEmpty())
            return new Problem("CAST_SHELL_WET", pos, state.toString());
        if (!state.isCollisionShapeFullBlock(world, pos))
            return new Problem("CAST_SHELL_NOT_SOLID", pos, state.toString());
        if (!state.isFaceSturdy(world, pos, face))
            return new Problem("CAST_SHELL_FACE_UNSUPPORTED", pos, state.toString());
        if (state.ignitedByLava())
            return new Problem("CAST_SHELL_FLAMMABLE", pos, state.toString());
        if (state.hasBlockEntity() || state.getBlock() instanceof net.minecraft.world.level.block.FallingBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlockContainer
                || !SafeExcavation.dry(state))
            return new Problem("UNSAFE_CAST_SHELL",pos,state.toString());
        return null;
    }

    private List<String> missing(List<String> ids) {
        var missing = new ArrayList<String>();
        for (var id : ids) {
            if (HandInventory.find(actor, body.cargoSlot(),
                    stack -> CraftBatch.usable(stack) && id.equals(WorldAccess.item(stack))) < 0)
                missing.add(id);
        }
        return missing;
    }

    private Map<String,Integer> relevantInventory() {
        var all = Progress.inventory(actor);
        var result = new LinkedHashMap<String,Integer>();
        for (var id : TRACKED_BUCKETS) result.put(id, all.getOrDefault(id, 0));
        return result;
    }

    private void captureBaseline() {
        if (baselineCaptured) return;
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        if (targetState == null || waterState == null) return;
        baselineTarget = targetState.toString();
        baselineAbove = waterState.toString();
        baselineBuckets = relevantInventory();
        baselineCaptured = true;
        var before = new LinkedHashMap<String,Object>();
        before.put("target", baselineTarget);
        before.put("above", baselineAbove);
        before.put("buckets", baselineBuckets);
        facts.put("before", before);
    }

    private boolean observeAndCompare() {
        var current = snapshot();
        facts.put("observed", current);
        var sideEffect = changed;
        if (baselineCaptured) {
            sideEffect = sideEffect
                    || !Objects.equals(baselineTarget, current.get("target"))
                    || !Objects.equals(baselineAbove, current.get("above"))
                    || !Objects.equals(baselineBuckets, current.get("buckets"));
        }
        facts.put("changed", sideEffect);
        return sideEffect;
    }

    private Map<String,Object> snapshot() {
        var world = actor.level();
        var targetState = WorldAccess.state(world, target);
        var waterState = WorldAccess.state(world, above);
        var result = new LinkedHashMap<String,Object>();
        result.put("target", targetState == null ? "unloaded" : targetState.toString());
        result.put("above", waterState == null ? "unloaded" : waterState.toString());
        result.put("buckets", relevantInventory());
        return result;
    }

    private static Map<String,Integer> inventoryDelta(Map<String,Integer> before, Map<String,Integer> after) {
        var delta = new TreeMap<String,Integer>();
        before.forEach((key, value) -> delta.put(key, -value));
        after.forEach((key, value) -> delta.merge(key, value, Integer::sum));
        delta.values().removeIf(value -> value == 0);
        return delta;
    }

    private static boolean evidenceChanged(Object evidence) {
        if (!(evidence instanceof Map<?,?> map)) return false;
        if (Boolean.TRUE.equals(map.get("accepted"))) return true;
        return map.get("inventoryDelta") instanceof Map<?,?> delta && !delta.isEmpty();
    }

    private static boolean air(BlockState state) {
        return state.isAir() && state.getFluidState().isEmpty();
    }

    private static boolean lavaSource(BlockState state) {
        return LAVA.equals(WorldAccess.id(state)) && state.getFluidState().isSource();
    }

    private static boolean waterSource(BlockState state) {
        return WATER.equals(WorldAccess.id(state)) && state.getFluidState().isSource();
    }

    public void cancel() {
        cancelled = true;
        if(sidestep!=null)sidestep.cancel();
        if (current != null) current.cancel();
    }

    public Object progress() {
        return facts;
    }

    public List<List<Integer>> recoveryTargets() {
        var targets=new ArrayList<>(List.of(WorldAccess.coords(target),WorldAccess.coords(above)));
        if(prepareShell)for(var cell:shell().keySet())targets.add(WorldAccess.coords(cell));
        return targets;
    }
}
