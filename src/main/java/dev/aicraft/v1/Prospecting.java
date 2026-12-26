package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;

/** Searches real chunk contents in small batches and reports actual collected blocks. */
final class Prospecting implements Work {
    static final String DEFERRED="deferredProspect";
    private static final int TICKET_WINDOW=4, LOAD_TIMEOUT=200, APPROACH_DISTANCE=64;
    private static final int LOAD_RETRY_COOLDOWN=1200;
    private static final int MAX_PASSAGE_STEPS=1000, MAX_DIG=3*MAX_PASSAGE_STEPS;
    record Checkpoint(int initial,int elapsed,int excavated,SafeExcavation.PassageStats passage,
                      List<List<Integer>> harvested,int best,int lastGain) {}
    private int best,lastGain,visits,lastAdvance,confirmedSteps;
    private final java.util.HashSet<Long> footprints=new java.util.HashSet<>();
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos center;
    private final String blockId, itemId;
    private final boolean resource;
    private final int targetCount;
    private final Block block;
    private final Item item;
    private final ItemStack expectedDrop;
    private final List<ChunkPos> chunks;
    private final RouteChunkWindow window;
    private final ProspectSearch search;
    private final Runnable save;
    private final RouteBook routes;
    private final int start, end, batchSize, minY, maxY, amount, maxDig, initial, batchTimeout;
    private final boolean automatic, leaves, smallDripleaf, flightAuthorized;
    private final boolean localSearch;
    private boolean needsApproach;
    private Work reposition;
    private BlockPos dryAnchor;
    private int breathingTicks;
    private int repositionAttempts, repositionTicks, knownTargets, pendingCount;
    private String sharedFailure="";
    private final ArrayDeque<BlockPos> approachPoints=new ArrayDeque<>();
    private final List<Map<String,Object>> approachFailures=new ArrayList<>();
    private int approachRadius=1, approachOffset;
    private RouteTravel approachTravel;
    private Object approachRoute,footingRecovery;
    private Object harvestWater, pickupWater;
    private final Set<Integer> unavailable=new LinkedHashSet<>(), truncated=new LinkedHashSet<>();
    private final ArrayDeque<Integer> retries=new ArrayDeque<>();
    private final List<Map<String,Object>> failures=new ArrayList<>();
    private final List<Map<String,Object>> pendingTargets=new ArrayList<>();
    private final List<List<Integer>> harvested=new ArrayList<>();
    private int cursor, poolEnd, scanned, reusedChunks, found, excavated, loadedOnRequest, loadTicks, pickupBaseline, elapsed;
    private BlockPos clusterAnchor;
    private int targetBatches;
    private BlockPos approach, target;
    private RouteBook.Location mineEntrance;
    private boolean miningStarted, entranceSettled, prepared, retrying;
    private WorldAccess.Scan scan;
    private final ArrayDeque<ProspectSearch.Target> candidates=new ArrayDeque<>();
    private ProspectSearch.Target candidate;
    private SafeExcavation mining;
    private final List<Object> seals=new ArrayList<>();
    private BreakWork trimming;
    private SafeExcavation.PassageStats excavation=SafeExcavation.PassageStats.EMPTY;
    private GroundCollection collecting;

    Prospecting(RobotBody body, JsonObject args) {
        this(body,args,null,null,null,() -> {});
    }

    Prospecting(RobotBody body,JsonObject args,JsonObject goal,Checkpoint checkpoint,RouteBook routes,Runnable save) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        center=Tools.position(args,"center");
        if (!world.getWorldBorder().isWithinBounds(center)) throw new IllegalArgumentException("PROSPECT_CENTER_OUTSIDE_WORLD");
        blockId=Tools.optionalId(args,"block");
        var id=Identifier.parse(blockId);
        if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("UNKNOWN_BLOCK");
        block=BuiltInRegistries.BLOCK.getValue(id);
        leaves=block.defaultBlockState().is(BlockTags.LEAVES);
        smallDripleaf=block==Blocks.SMALL_DRIPLEAF;
        resource=args.has("drop");
        String drop=Tools.optionalId(args,"drop");
        if(resource && !blockId.equals(drop) && !ResourceGoal.compatible(blockId,drop))
            throw new IllegalArgumentException("INCOMPATIBLE_RESOURCE_DROP");
        item=resource?BuiltInRegistries.ITEM.getValue(Identifier.parse(drop)):block.asItem();
        if (item==Items.AIR || block.defaultBlockState().hasBlockEntity()) throw new IllegalArgumentException("UNSUPPORTED_PROSPECT_BLOCK");
        expectedDrop=new ItemStack(item);
        itemId=BuiltInRegistries.ITEM.getKey(item).toString();
        minY=Tools.integer(args.get("minY"),"minY",world.getMinY(),world.getMaxY());
        maxY=Tools.integer(args.get("maxY"),"maxY",minY,world.getMaxY());
        targetCount=args.has("target")?Tools.integer(args.get("target"),"target",1,256):0;
        amount=targetCount>0?Math.max(0,targetCount-(checkpoint==null?carried():checkpoint.initial())):
                Tools.integer(args.get("amount"),"amount",1,256);
        maxDig=BiomeLocate.option(args,"maxDig",0,MAX_DIG,MAX_DIG);
        batchTimeout=3600+(block==Blocks.OBSIDIAN || minY<actor.getBlockY()-32?28:8)*maxDig;
        int radius=BiomeLocate.option(args,"chunkRadius",0,8,4);
        automatic=goal!=null;
        this.routes=routes;
        flightAuthorized=goal!=null && goal.has("instruction") && PlannerArguments.automaticRocketsAllowed(goal);
        this.save=save;
        search=new ProspectSearch(automatic?goal:new JsonObject(),WorldAccess.dimension(world),resource?blockId+"->"+itemId:blockId,minY,maxY);
        var actorPos=actor.blockPosition();
        // A biome sample can be tens of blocks from the actual cave. Keep the search
        // bounds, but enter them from the current working face when already nearby.
        boolean nearby=Math.abs((actorPos.getX()>>4)-(center.getX()>>4))<=radius+2
                && Math.abs((actorPos.getZ()>>4)-(center.getZ()>>4))<=radius+2;
        boolean inPassage=nearby && body.excavationPassages().contains(world,actorPos)
                && SafeExcavation.safeStanding(world,actor,actorPos);
        localSearch=automatic && nearby && (inPassage || body.excavationPassages().nearMining(actor)
                || !TerrainEnvironment.exposed(world,actorPos));
        chunks=region(radius);
        int requestedCursor=BiomeLocate.option(args,"cursor",0,chunks.size(),0);
        start=cursor=automatic?0:requestedCursor;
        batchSize=BiomeLocate.option(args,"maxChunks",1,24,12);
        end=automatic?chunks.size():Math.min(chunks.size(),start+batchSize);
        poolEnd=Math.min(end,cursor+TICKET_WINDOW);
        needsApproach=!localSearch && !inPassage
                && Math.hypot((double)actorPos.getX()-center.getX(),(double)actorPos.getZ()-center.getZ())>APPROACH_DISTANCE;
        window=new RouteChunkWindow(world);
        initial=checkpoint==null?carried():checkpoint.initial();
        if (checkpoint!=null) {
            elapsed=checkpoint.elapsed();
            best=checkpoint.best();lastGain=checkpoint.lastGain();
            excavated=checkpoint.excavated();
            excavation=checkpoint.passage();
            harvested.addAll(checkpoint.harvested());
        }
    }

    private List<ChunkPos> region(int radius) {
        var positions=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(positions,center,radius);
        var anchor=localSearch?actor.blockPosition():center;
        int x=anchor.getX()>>4, z=anchor.getZ()>>4;
        return positions.stream().filter(world.getWorldBorder()::isWithinBounds)
                .sorted(Comparator.<ChunkPos>comparingInt(pos -> (pos.x()-x)*(pos.x()-x)+(pos.z()-z)*(pos.z()-z))
                        .thenComparingInt(ChunkPos::x).thenComparingInt(ChunkPos::z)).toList();
    }

    @Override public Receipt tick() {
        if (!body.online() || body.player()!=actor || actor.level()!=world && approachTravel==null) return finish("BODY_CHANGED");
        if (++elapsed>batchTimeout) return finish("PROSPECT_BATCH_TIMEOUT");
        if (targetCount>0 && needsApproach && approachTravel==null && carried()>=targetCount) return finish("OK");
        if(elapsed==1 && amount>0 && collected()<amount && block.defaultBlockState().requiresCorrectToolForDrops() && !leaves){
            var mode=ResourceGoal.requiresSilk(blockId)&&itemId.equals(blockId)?HandInventory.Mining.SILK_TOUCH:
                    itemId.equals(blockId)?HandInventory.Mining.AUTO:HandInventory.Mining.DROPS;
            if(HandInventory.selectTool(body,block.defaultBlockState(),null,mode,3,true)<0)
                return finish(mode==HandInventory.Mining.SILK_TOUCH?"SILK_TOUCH_TOOL_UNAVAILABLE":"NO_SUITABLE_TOOL");
        }
        if (needsApproach) return approachTick();
        if(elapsed%20==1){
            int have=collected();
            if(have>best){best=have;lastGain=elapsed;visits=0;footprints.clear();}
            if(!footprints.add(actor.blockPosition().asLong()))visits++;
            int steps=excavation.steps()+(mining==null?0:mining.passageStats().steps());
            if (steps>confirmedSteps) { confirmedSteps=steps; lastAdvance=elapsed; }
            int idle=elapsed-Math.max(lastGain,lastAdvance);
            int limit=block.defaultBlockState().is(BlockTags.LOGS)||leaves?600:4800;
            if(have<amount && !needsShore() && actor.onGround() && (idle>limit || visits>=80 && idle>2400)
                    && yieldForDefense())return finish("PROGRESS_STALLED");
        }
        if (breathingTicks>0) {
            if (actor.isInWater() && !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER)
                    && actor.getAirSupply()<260 && --breathingTicks>0) {
                body.input(0,0,false,false,!actor.onGround(),false,false);
                return null;
            }
            breathingTicks=0;
            body.stop();
            return restoreFooting();
        }
        if (reposition!=null) return repositionTick();
        if (mining!=null) return miningTick();
        if (trimming!=null) return trimmingTick();
        if (collecting!=null) return pickupTick();
        if (targetCount>0?carried()>=targetCount:collected()>=amount) return finish("OK");
        if (cursor<end && prepared) {
            // Finish a small cross-chunk candidate window before committing to a mineral.
            if (!retrying && cursor+1<poolEnd) {
                cursor++; prepared=false; scan=null; loadTicks=0;
                return null;
            }
            return candidates.isEmpty()?advance():startTarget();
        }
        if (cursor>=end) {
            if (!unavailable.isEmpty()) return finish("PROSPECT_CHUNKS_UNAVAILABLE");
            if (cursor<chunks.size()) return finish("PROSPECT_NEXT_BATCH");
            return finish(pendingTargets.isEmpty()?"PROSPECT_REGION_EXHAUSTED":"PROSPECT_TARGETS_PENDING");
        }
        return scanTick();
    }

    private Receipt restoreFooting() {
        sharedFailure="EXCAVATION_NEEDS_SAFE_START";
        if (++repositionAttempts>3) return finish(sharedFailure);
        var feet=actor.blockPosition();
        if (actor.isInWater() && repositionAttempts>1 && dryAnchor!=null && actor.getAirSupply()>=220
                && !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) && feet.distSqr(dryAnchor)<=48*48
                && SafeExcavation.safeStanding(world,actor,dryAnchor))
            reposition=new Navigation(body,dryAnchor,Navigation.Mode.FEET,null).traversalOnly();
        else if (actor.isInWater()) reposition=WaterWork.rescue(body);
        else {
            BlockPos best=null;
            double distance=Double.MAX_VALUE;
            for (var pos:BlockPos.betweenClosed(feet.offset(-4,-2,-4),feet.offset(4,2,4))) {
                double d=feet.distSqr(pos);
                if (d>=distance || d==0 || !SafeExcavation.safeStanding(world,actor,pos)) continue;
                best=pos.immutable();
                distance=d;
            }
            if (best==null) return finish(sharedFailure);
            reposition=new Navigation(body,best,Navigation.Mode.FEET,null).dryPassage();
        }
        repositionTicks=0;
        return null;
    }

    private Receipt repositionTick() {
        var result=reposition.tick();
        if (result==null && ++repositionTicks<240) return null;
        if (result!=null) footingRecovery=Map.of("code",result.code(),"feet",WorldAccess.coords(actor.blockPosition()),
                "dry",!actor.isInWater(),"air",actor.getAirSupply(),"attempt",repositionAttempts);
        reposition.cancel();
        reposition=null;
        if (result!=null && result.code().equals("WATER_INLET_UNSEALED")) return finish(result.code());
        if (actor.isInWater() && !actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) && repositionAttempts<3) {
            breathingTicks=55;
            return null;
        }
        if (!actor.onGround() || actor.isInWater() || !SafeExcavation.safeStanding(world,actor,actor.blockPosition()))
            return finish(sharedFailure);
        sharedFailure="";
        return null;
    }

    private Receipt startTarget() {
        var ordered=candidates.stream().sorted(Comparator
                .comparingInt((ProspectSearch.Target t) -> t.drops().isEmpty()?1:0)
                .thenComparingDouble(t -> actor.blockPosition().distSqr(t.pos()))).toList();
        candidates.clear(); candidates.addAll(ordered);
        // An already exposed, touchable target beats travelling towards a stale choice.
        for (var known:ordered) if (known.drops().isEmpty() && directlyHarvestable(known.pos())) {
            candidates.remove(known); candidates.addFirst(known); break;
        }
        var first=candidates.getFirst().pos();
        var pos=new ChunkPos(first.getX()>>4,first.getZ()>>4);
        var held=new LinkedHashSet<ChunkPos>();
        for (var known:candidates) held.add(new ChunkPos(known.pos().getX()>>4,known.pos().getZ()>>4));
        held.add(pos);
        if (!window.update(held,1)) {
            if (++loadTicks>=LOAD_TIMEOUT) {
                candidate=candidates.removeFirst(); target=candidate.pos();
                search.loadFailed(pos,world.getGameTime());
                updateTarget(candidate.failed(body,"PROSPECT_CHUNKS_UNAVAILABLE"));
                loadTicks=0;
            }
            return null;
        }
        loadTicks=0;
        search.loaded(pos);
        unavailable.remove(cursor);
        if (!leaves && candidates.getFirst().drops().isEmpty()
                && !SafeExcavation.safeStanding(world,actor,actor.blockPosition())) return restoreFooting();
        candidate=candidates.removeFirst();
        target=candidate.pos();
        pickupBaseline=carried();
        if (!candidate.drops().isEmpty()) {
            collect(candidate.drops());
            return null;
        }
        var state=WorldAccess.state(world,target);
        if (state==null || !matches(state)) {
            updateTarget(null);
            return null;
        }
        if (smallDripleaf && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF)==DoubleBlockHalf.UPPER) {
            var lower=WorldAccess.state(world,target.below());
            if (lower==null || !lower.is(block)) { updateTarget(null); return null; }
            target=target.below();
        }
        if (block==Blocks.BIG_DRIPLEAF) {
            for (var lower=WorldAccess.state(world,target.below());lower!=null && lower.is(Blocks.BIG_DRIPLEAF_STEM);
                 lower=WorldAccess.state(world,target.below())) {
                target=target.below();
                state=lower;
            }
        }
        if (!roomForMineral()) return finish("MINERAL_STORAGE_FULL");
        boolean timber=state.is(BlockTags.LOGS);
        boolean direct=timber || directlyHarvestable(target);
        if(direct&&!leaves){
            if(!WorldGuard.risk(world,target).isEmpty() || target.equals(actor.getOnPos()))
                return harvestFailure("PROTECTED_OR_SUPPORT",Map.of("pos",candidate.position()));
            var mode=ResourceGoal.requiresSilk(blockId)&&itemId.equals(blockId)?HandInventory.Mining.SILK_TOUCH:
                    itemId.equals(blockId)?HandInventory.Mining.AUTO:HandInventory.Mining.DROPS;
            trimming=new BreakWork(body,List.of(target),null,WorldAccess.id(state),mode).trackDrops();
            if(!timber)trimming.stationaryWithGuard(this::directlyHarvestable);
            return null;
        }
        if (leaves) {
            String shears="minecraft:shears";
            boolean hasShears=HandInventory.selectTool(body,state,shears,HandInventory.Mining.AUTO,3,true)>=0;
            trimming=new BreakWork(body,List.of(target),hasShears?shears:null,blockId,
                    hasShears?HandInventory.Mining.AUTO:HandInventory.Mining.SILK_TOUCH).trackDrops();
            return null;
        }
        if (!miningStarted) {
            mineEntrance=body.excavationPassages().beginMining(actor);
            miningStarted=true;
        }
        dryAnchor=actor.blockPosition().immutable();
        mining=new SafeExcavation(body,target,WorldAccess.id(state),itemId,Math.max(0,maxDig-excavated),
                MAX_PASSAGE_STEPS-excavation.steps(),this::roomForMineral,smallDripleaf || block==Blocks.HANGING_ROOTS?"minecraft:shears":null)
                .targets(mineralBatch()).dryStart(repositionAttempts>0);
        return null;
    }

    private boolean directlyHarvestable(BlockPos pos) {
        if (leaves || smallDripleaf || block==Blocks.HANGING_ROOTS || block==Blocks.BIG_DRIPLEAF) return false;
        var state=WorldAccess.state(world,pos);
        return state!=null && matches(state) && !state.hasBlockEntity() && !pos.equals(actor.getOnPos())
                && SafeExcavation.safeHarvest(world,actor,pos,state) && WorldGuard.risk(world,pos).isEmpty()
                && !body.excavationPassages().contains(world,pos.above())
                && SafeExcavation.recoverableDrop(world,actor,actor.blockPosition(),pos)
                && WorldAccess.contact(actor,actor.getEyePosition(),pos,null)!=null;
    }

    private List<BlockPos> mineralBatch() {
        var batch=new LinkedHashSet<BlockPos>();
        batch.add(target);
        // Keep a nearby vein in the working set without forcing its internal order.
        // Other nearby candidates still compete through the same route-cost search.
        if (clusterAnchor!=null) candidates.stream().filter(t -> t.drops().isEmpty() && clusterAnchor.distSqr(t.pos())<=16*16)
                .limit(16).forEach(t -> batch.add(t.pos()));
        candidates.stream().filter(t -> t.drops().isEmpty()).limit(31).forEach(t -> batch.add(t.pos()));
        targetBatches++;
        return batch.stream().limit(32).toList();
    }

    private Receipt approachTick() {
        if (approachTravel!=null) {
            var result=approachTravel.tick();
            if (result==null) return null;
            approachRoute=result.evidence();
            approachTravel.cancel();
            approachTravel=null;
            if (result.state().equals("verified") && actor.level()==world) {
                needsApproach=false;
                lastGain=elapsed;
                loadTicks=0;
                return null;
            }
            approachFailures.add(Map.of("pos",WorldAccess.coords(approach),"code",result.code()));
            if (approachFailures.size()>=3 || actor.level()!=world) return finish("PROSPECT_APPROACH_UNREACHABLE");
        }
        if (approachPoints.isEmpty()) {
            if (approachRadius>3) return finish(approachFailures.isEmpty()?"PROSPECT_NO_SAFE_SURFACE":"PROSPECT_APPROACH_UNREACHABLE");
            prepareApproaches();
            if (approachPoints.isEmpty()) return null;
        }
        approach=approachPoints.removeFirst();
        if (routes==null) return finish("PROSPECT_APPROACH_REQUIRED");
        int rockets=flightAuthorized?FlightRockets.stock(actor).availableTotal():0;
        var destination=new RouteBook.Point("@destination",WorldAccess.dimension(world),WorldAccess.coords(approach),null,"");
        approachTravel=new RouteTravel(routes,body,destination,0).withRockets(rockets);
        return null;
    }

    private void prepareApproaches() {
        var desired=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(desired,center,approachRadius);
        desired.removeIf(pos -> !world.getWorldBorder().isWithinBounds(pos));
        // Scan each ring once, holding at most nine tickets even for a remote empty column.
        if(approachRadius>1)desired.removeIf(c->Math.max(Math.abs(c.x()-(center.getX()>>4)),
                Math.abs(c.z()-(center.getZ()>>4)))!=approachRadius);
        var page=new LinkedHashSet<>(desired.stream().skip(approachOffset).limit(9).toList());
        if (!window.update(page,4) && ++loadTicks<LOAD_TIMEOUT) return;
        int reach=approachRadius*16+15;
        int stride=approachRadius==1?1:2;
        var stands=new ArrayList<BlockPos>();
        for (int dx=-reach;dx<=reach;dx+=stride) for (int dz=-reach;dz<=reach;dz+=stride) {
            var column=center.offset(dx,0,dz);
            if (!page.contains(new ChunkPos(column.getX()>>4,column.getZ()>>4)) || !world.getWorldBorder().isWithinBounds(column)) continue;
            var top=TerrainEnvironment.surfaceY(world,column);
            if (top==null) continue;
            var feet=column.atY(top);
            if (SafeExcavation.safeStanding(world,actor,feet) && TerrainEnvironment.exposed(world,feet)) stands.add(feet);
        }
        stands.sort(Comparator.comparingDouble(feet -> center.distSqr(feet.atY(center.getY()))));
        for (var feet : stands) {
            var coordinates=WorldAccess.coords(feet);
            if (approachPoints.stream().anyMatch(other -> other.distSqr(feet)<12*12)
                    || approachFailures.stream().anyMatch(other -> coordinates.equals(other.get("pos")))) continue;
            approachPoints.add(feet);
            if (approachPoints.size()>=3) break;
        }
        approachOffset+=page.size();
        if(approachOffset>=desired.size()){approachRadius++;approachOffset=0;}
        loadTicks=0;
    }

    private String bandKey(ChunkPos pos){
        return WorldAccess.dimension(world)+"/"+pos.x()+"/"+pos.z()+"/"+blockId+"/"+itemId+"/"+minY+"/"+maxY;
    }
    private boolean stillEmpty(ChunkPos pos){
        var saved=body.emptyBands.get(bandKey(pos));
        long now=world.getGameTime();
        if(saved==null||now<saved||now-saved>1200)return false;
        var chunk=world.getChunkSource().getChunkNow(pos.x(),pos.z());
        if(chunk==null)return false;
        for(int y=minY>>4;y<=(maxY>>4);y++){
            if(chunk.getSection(world.getSectionIndexFromSectionY(y)).maybeHas(this::matches))return false;
        }
        return true;
    }

    private Receipt scanTick() {
        var position=chunks.get(cursor);
        if (scan==null && loadTicks==0) {
            var covered=search.get(position);
            if(covered.hits()==0 && !covered.truncated() && !stillEmpty(position))
                covered=ProspectSearch.Coverage.UNKNOWN;
            else if(!covered.scanned()&&stillEmpty(position)){
                reusedChunks++;
                prepare(new ProspectSearch.Coverage(0,false,0,0,List.of()));
                return null;
            }
            if (covered.scanned()) {
                reusedChunks++;
                if (covered.truncated()) truncated.add(cursor);
                prepare(covered);
                return null;
            }
            if (coolingDown(position)) return deferUnavailable();
        }
        var batch=new LinkedHashSet<ChunkPos>();
        batch.add(position);
        int boundary=start+((cursor-start)/batchSize+1)*batchSize;
        if (!retrying) for (int index=cursor+1;index<Math.min(Math.min(end,boundary),cursor+TICKET_WINDOW);index++) {
            var following=chunks.get(index);
            if (!search.get(following).scanned() && !coolingDown(following)) batch.add(following);
        }
        if (scan==null && loadTicks==0 && world.getChunkSource().getChunkNow(position.x(),position.z())==null) {
            loadedOnRequest++;
        }
        window.update(batch,1);
        var chunk=world.getChunkSource().getChunkNow(position.x(),position.z());
        if (chunk==null) {
            if (++loadTicks>=LOAD_TIMEOUT) return unavailable(position);
            return null;
        }
        if (scan==null) {
            var min=new BlockPos(position.getMinBlockX(),minY,position.getMinBlockZ());
            var max=new BlockPos(position.getMaxBlockX(),maxY,position.getMaxBlockZ());
            scan=new WorldAccess.Scan(world,min,max,actor.blockPosition().immutable(),this::matches,
                    stack -> true,false,false,false,null);
        }
        if (!scan.tick()) return null;
        var report=scan.result();
        if (!Boolean.TRUE.equals(report.get("scanComplete"))) return unavailable(position);
        scanned++;
        int hits=(int)report.get("matched");
        found+=hits;
        boolean clipped=Boolean.TRUE.equals(report.get("truncated"));
        if (clipped) truncated.add(cursor);
        var key=bandKey(position);
        body.emptyBands.remove(key);
        if(hits==0&&!clipped){
            body.emptyBands.put(key,world.getGameTime());
            if(body.emptyBands.size()>512)body.emptyBands.pollFirstEntry();
        }
        search.scanned(position,hits,clipped,scan.positions());
        unavailable.remove(cursor);
        scan=null;
        prepare(search.get(position));
        return null;
    }

    private void prepare(ProspectSearch.Coverage coverage) {
        knownTargets+=coverage.targets().size();
        var feet=actor.blockPosition();
        var ordered=coverage.targets().stream().sorted(Comparator
                .comparingInt((ProspectSearch.Target t) -> t.drops().isEmpty()?1:0)
                .thenComparingDouble(t -> feet.distSqr(t.pos())+4*Math.abs(feet.getY()-t.pos().getY()))).toList();
        for (var known : ordered) {
            if (known.drops().isEmpty() && MachineAccess.near(world,known.pos(),20))continue;
            boolean sealable=false;
            boolean checkFace="UNSAFE_MINERAL_FACE".equals(known.failure()) && known.drops().isEmpty()
                    && !smallDripleaf && block!=Blocks.BIG_DRIPLEAF && block!=Blocks.HANGING_ROOTS && block!=Blocks.SPORE_BLOSSOM;
            if (checkFace) {
                var state=WorldAccess.state(world,known.pos());
                if (state!=null && matches(state)) {
                    var statePos=known.pos();
                    var pending=SafeExcavation.fluidObstacle(actor,statePos,cursor);
                    sealable=!pending.isEmpty() && pending.get("preparation") instanceof Map<?,?> prep
                            && prep.containsKey("seal") && SafeExcavation.canSealFace(body,statePos);
                    if (!pending.isEmpty() && !sealable) {
                        pendingCount++;
                        if (pendingTargets.size()<8) pendingTargets.add(pending);
                        continue;
                    }
                }
            }
            if (known.attempts()>=2 && (sealable || known.retryable(body) || checkFace && SafeExcavation.safeHarvest(world,actor,known.pos(),WorldAccess.state(world,known.pos())))) {
                var reset=new ProspectSearch.Target(known.pos());
                if (!known.drops().isEmpty()) reset=new ProspectSearch.Target(known.position(),0,"",known.drops());
                search.changeTarget(new ChunkPos(known.pos().getX()>>4,known.pos().getZ()>>4),known,reset);
                known=reset;
            }
            if (known.attempts()<2) candidates.addLast(known);
            else {
                pendingCount++;
                if (pendingTargets.size()<8) pendingTargets.add(Map.of("pos",known.position(),"cursor",cursor,"code",known.failure()));
            }
        }
        prepared=true;
    }

    private Receipt unavailable(ChunkPos pos) {
        unavailable.add(cursor);
        search.loadFailed(pos,world.getGameTime());
        if (automatic && !retrying) retries.addLast(cursor);
        loadTicks=0; scan=null; prepared=true;
        return null;
    }

    private boolean coolingDown(ChunkPos pos) {
        var coverage=search.get(pos);
        return coverage.loadFailures()>=2 && world.getGameTime()-coverage.lastLoadFailure()<LOAD_RETRY_COOLDOWN
                && world.getChunkSource().getChunkNow(pos.x(),pos.z())==null;
    }

    private Receipt deferUnavailable() {
        unavailable.add(cursor);
        loadTicks=0; scan=null; prepared=true;
        return null;
    }

    private Receipt miningTick() {
        var result=mining.tick();
        if (!target.equals(mining.target())) {
            var selected=candidates.stream().filter(t -> t.pos().equals(mining.target())).findFirst().orElse(null);
            if (selected!=null) {
                candidates.remove(selected); candidates.addLast(candidate);
                candidate=selected; target=selected.pos();
            }
        }
        if (result==null) return null;
        excavated+=mining.excavated();
        for(var seal:mining.seals()) if (seals.size()<12) seals.add(seal);
        excavation=excavation.plus(mining.passageStats());
        var drops=mining.drops();
        if (mining.waterEvidence()!=null) harvestWater=mining.waterEvidence();
        var pending=mining.pendingTarget(cursor,result.code());
        mining.cancel();
        mining=null;
        if (!result.state().equals("verified")) {
            return harvestFailure(result.code(),pending);
        }
        return harvestDrops(drops);
    }

    private Receipt trimmingTick() {
        var result=trimming.tick();
        if (result==null) return null;
        boolean missingTool=trimming.missingTool();
        var drops=trimming.matchingDrops(itemId);
        trimming.cancel();
        trimming=null;
        if (result.state().equals("verified") && result.evidence() instanceof Map<?,?> evidence
                && Integer.valueOf(0).equals(evidence.get("brokenCount"))) {
            updateTarget(null);
            return null;
        }
        if (!result.state().equals("verified")) {
            var state=WorldAccess.state(world,target);
            if (state!=null && !matches(state)) { updateTarget(null); return null; }
            if (leaves && state!=null && HandInventory.selectTool(body,state,"minecraft:shears",HandInventory.Mining.AUTO,3,true)<0
                    && HandInventory.selectTool(body,state,null,HandInventory.Mining.SILK_TOUCH,3,true)<0)
                return harvestFailure("LEAF_HARVEST_TOOL_UNAVAILABLE",Map.of("pos",candidate.position(),"cursor",cursor));
            if(missingTool)return harvestFailure("NO_SUITABLE_TOOL",Map.of("pos",candidate.position(),"cursor",cursor,"code","NO_SUITABLE_TOOL"));
            return harvestFailure(result.code(),Map.of("pos",candidate.position(),"cursor",cursor,"code",result.code()));
        }
        return harvestDrops(drops);
    }

    private Receipt harvestFailure(String code,Map<String,Object> pending) {
        recordFailure(code);
        if (code.equals("MINERAL_TARGET_CHANGED")) { updateTarget(null); return null; }
        if (code.equals("EXCAVATION_NEEDS_SAFE_START")) {
            // Save before rescue so resuming a suspended task cannot repeat the same approach.
            updateTarget(candidate.failed(body,code));
            if (candidate.attempts()<2) candidates.addFirst(candidate);
            else {
                pendingCount++;
                if (pendingTargets.size()<8) pendingTargets.add(pending);
            }
            save.run();
            return restoreFooting();
        }
        pendingCount++;
        if (pendingTargets.size()<8) pendingTargets.add(pending);
        return switch (code) {
            case "DIVE_AIR_BUDGET", "WATER_RETREAT_BLOCKED", "DIVE_AIR_RESERVE_REACHED", "WATER_APPROACH_NEEDS_SHORE",
                 "NO_SUITABLE_TOOL", "SILK_TOUCH_TOOL_UNAVAILABLE", "SHEARS_TOOL_UNAVAILABLE", "LEAF_HARVEST_TOOL_UNAVAILABLE", "EXCAVATION_BLOCK_BUDGET",
                 "EXCAVATION_PROGRESS_LIMIT", "MINERAL_STORAGE_FULL" -> finish(code);
            case "EXCAVATION_SEARCH_BUDGET", "SEARCH_BUDGET" -> {
                // Unknown is not unreachable. Do not blacklist the ore or rerun the
                // same batch once for every member after a shared search budget ends.
                sharedFailure=code;
                yield finish(code);
            }
            default -> {
                updateTarget(candidate.failed(body,code));
                yield null;
            }
        };
    }

    private Receipt harvestDrops(Set<UUID> drops) {
        if (carried()>pickupBaseline) {
            recordHarvest();
            return null;
        }
        if (drops.isEmpty()) {
            recordFailure("MINERAL_DROP_UNOBSERVED");
            updateTarget(null);
            return null;
        }
        var dropped=new ProspectSearch.Target(candidate.position(),candidate.attempts(),"",List.copyOf(drops));
        updateTarget(dropped);
        save.run();
        collect(dropped.drops());
        return null;
    }

    private void collect(List<UUID> drops) {
        var args=new JsonObject();
        args.addProperty("item",itemId);
        args.addProperty("count",1);
        args.addProperty("radius",leaves || block==Blocks.BIG_DRIPLEAF?16:8);
        collecting=new GroundCollection(body,args,Vec3.atCenterOf(target))
                .limitOpening(maxDig-excavated).onlyDrops(Set.copyOf(drops));
    }

    private Receipt pickupTick() {
        if (carried()>pickupBaseline && !collecting.needsShore()) {
            recordHarvest();
            closeCollection();
            return null;
        }
        var result=collecting.tick();
        if (result==null) return null;
        closeCollection();
        if (carried()>pickupBaseline) recordHarvest();
        else if (result.code().equals("NO_MATCHING_GROUND_ITEM")) {
            recordFailure(result.code());
            updateTarget(null);
        } else return harvestFailure(result.state().equals("verified")?"MINERAL_NOT_IN_INVENTORY":result.code(),
                Map.of("pos",candidate.position(),"cursor",cursor,"code",result.code()));
        return null;
    }

    private void closeCollection() {
        excavated+=collecting.openedCount();
        var evidence=collecting.progress().get("water");
        if (evidence!=null) pickupWater=evidence;
        collecting.cancel();
        collecting=null;
    }

    private void recordHarvest() {
        clusterAnchor=target;
        harvested.add(WorldAccess.coords(target));
        updateTarget(null);
    }

    private void updateTarget(ProspectSearch.Target updated) {
        search.changeTarget(new ChunkPos(candidate.pos().getX()>>4,candidate.pos().getZ()>>4),candidate,updated);
        candidate=updated;
    }

    private int carried() { return carried(actor,item,itemId); }

    static int carried(ServerPlayer actor,Item item,String itemId) {
        int count=0;
        var inv=actor.getInventory();
        for (int slot=0;slot<36;slot++) if (inv.getItem(slot).is(item)) count+=inv.getItem(slot).getCount();
        var portable=PortableStorage.of(inv);
        if (portable!=null && portable.enabled()) count+=portable.count(actor,itemId,null).get("shulker");
        return count;
    }

    private boolean matches(net.minecraft.world.level.block.state.BlockState state) {
        return state.is(block) || resource && !itemId.equals(blockId) && ResourceGoal.compatible(WorldAccess.id(state),itemId);
    }
    private int collected() { return Math.max(0,carried()-initial); }

    private boolean roomForMineral() {
        var inv=actor.getInventory();
        if (PortableStorage.destination(inv,"pack",expectedDrop,1,36)!=null) return true;
        var portable=PortableStorage.of(inv);
        return portable!=null && portable.destination(actor,expectedDrop,1)!=null;
    }

    private void recordFailure(String code) {
        if (failures.size()<8) failures.add(Map.of("pos",WorldAccess.coords(target),"code",code));
    }

    private Receipt advance() {
        cursor=retrying?end:cursor+1;
        if (cursor>=end && !retries.isEmpty()) {
            retrying=true;
            cursor=retries.removeFirst();
        }
        poolEnd=Math.min(end,cursor+TICKET_WINDOW);
        loadTicks=0;
        candidates.clear();
        candidate=null;
        prepared=false;
        scan=null;
        target=null;
        return null;
    }

    private Receipt finish(String code) {
        cancel();
        if (code.equals("OK")) return Receipt.verified(progress());
        return collected()>0 || scanned>0 || approach!=null ? Receipt.partial(code,progress()) : Receipt.blocked(code,progress());
    }

    @Override public Map<String,Object> progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("dimension",WorldAccess.dimension(world));
        result.put("center",WorldAccess.coords(center));
        result.put("position",WorldAccess.coords(actor.blockPosition()));
        result.put("block",blockId);
        result.put("item",itemId);
        result.put("minY",minY);
        result.put("maxY",maxY);
        result.put("cursor",start);
        result.put("nextCursor",retrying?end:cursor);
        result.put("regionChunks",chunks.size());
        result.put("scannedChunks",scanned);
        result.put("reusedChunks",reusedChunks);
        result.put("unavailableCursors",List.copyOf(unavailable));
        result.put("truncatedCursors",List.copyOf(truncated));
        result.put("requestedLoads",loadedOnRequest);
        result.put("found",found);
        result.put("newTargets",found);
        result.put("knownTargets",knownTargets);
        result.put("targetBatches",targetBatches);
        if (clusterAnchor!=null) result.put("clusterAnchor",WorldAccess.coords(clusterAnchor));
        result.put("pendingCount",pendingCount+candidates.size());
        if (!sharedFailure.isEmpty()) result.put("primaryFailure",sharedFailure);
        result.put("localSearch",localSearch);
        result.put("collected",collected());
        result.put("requested",amount);
        if(targetCount>0){result.put("targetCount",targetCount);result.put("initialCount",initial);result.put("currentCount",carried());result.put("remaining",Math.max(0,targetCount-carried()));}
        result.put("excavated",excavated+(mining==null?0:mining.excavated())+(collecting==null?0:collecting.openedCount()));
        result.put("maxDig",maxDig);
        result.put("maxPassageSteps",MAX_PASSAGE_STEPS);
        result.put("passage",mining==null?excavation:excavation.plus(mining.passageStats()));
        if (!seals.isEmpty()) result.put("seals",List.copyOf(seals));
        if (mining!=null) result.put("excavationProgress",mining.progress());
        result.put("ticksWithoutGain",elapsed-lastGain);result.put("repeatedFooting",visits);
        result.put("harvested",List.copyOf(harvested));
        result.put("failures",List.copyOf(failures));
        if (!pendingTargets.isEmpty()) result.put("pendingTargets",List.copyOf(pendingTargets));
        result.put("tickets",window.progress());
        if (!approachFailures.isEmpty()) result.put("approachFailures",List.copyOf(approachFailures));
        if (footingRecovery!=null) result.put("footingRecovery",footingRecovery);
        if (harvestWater!=null) result.put("harvestWater",harvestWater);
        if (pickupWater!=null) result.put("pickupWater",pickupWater);
        if (approachTravel!=null) result.put("approachRoute",approachTravel.progress());
        else if (approachRoute!=null) result.put("approachRoute",approachRoute);
        if (target!=null) result.put("target",WorldAccess.coords(target));
        if (approach!=null) result.put("approach",WorldAccess.coords(approach));
        if (mineEntrance!=null) result.put("mineEntrance",mineEntrance);
        return result;
    }

    @Override public boolean yieldForDefense() {
        if (reposition!=null) return reposition.yieldForDefense();
        if (approachTravel!=null) return approachTravel.yieldForDefense();
        if (mining!=null) return mining.yieldForDefense();
        if (trimming!=null) return trimming.yieldForDefense();
        return collecting==null || collecting.yieldForDefense();
    }

    @Override public boolean needsShore() { return reposition instanceof WaterWork || mining!=null && mining.needsShore() || collecting!=null && collecting.needsShore(); }

    @Override public boolean allowsTransit(String dimension) {
        return approachTravel!=null && approachTravel.allowsTransit(dimension);
    }

    Checkpoint checkpoint() {
        return new Checkpoint(initial,elapsed,excavated+(mining==null?0:mining.excavated())+(collecting==null?0:collecting.openedCount()),
                mining==null?excavation:excavation.plus(mining.passageStats()),List.copyOf(harvested),best,lastGain);
    }

    void park() {
        if (collecting!=null && carried()>pickupBaseline) recordHarvest();
    }

    @Override public void cancel() {
        if (reposition!=null) reposition.cancel();
        if (approachTravel!=null) approachTravel.cancel();
        if (mining!=null) mining.cancel();
        if (trimming!=null) trimming.cancel();
        if (collecting!=null) collecting.cancel();
        window.close();
        if (!entranceSettled && miningStarted && body.player()==actor && actor.level()==world) {
            entranceSettled=true;
            body.excavationPassages().finishMining(actor,mineEntrance);
        }
    }
}
