package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.Heightmap;

/** Searches real chunk contents in small batches and reports actual collected blocks. */
final class Prospecting implements Work {
    private static final int TICKET_WINDOW=4, LOAD_TIMEOUT=200, APPROACH_DISTANCE=64;
    private static final int MAX_PASSAGE_STEPS=1000, MAX_DIG=3*MAX_PASSAGE_STEPS;
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos center;
    private final String blockId, itemId;
    private final Block block;
    private final Item item;
    private final ItemStack expectedDrop;
    private final List<ChunkPos> chunks;
    private final RouteChunkWindow window;
    private final int start, end, minY, maxY, amount, maxDig, initial, batchTimeout;
    private final boolean needsApproach;
    private final List<Integer> unavailable=new ArrayList<>(), truncated=new ArrayList<>();
    private final List<Map<String,Object>> failures=new ArrayList<>();
    private final List<Map<String,Object>> pendingTargets=new ArrayList<>();
    private final List<List<Integer>> harvested=new ArrayList<>();
    private int cursor, scanned, found, excavated, loadedOnRequest, loadTicks, pickupBaseline, elapsed;
    private BlockPos approach, target;
    private WorldAccess.Scan scan;
    private List<BlockPos> candidates=List.of();
    private int nextCandidate;
    private SafeExcavation mining;
    private SafeExcavation.PassageStats excavation=SafeExcavation.PassageStats.EMPTY;
    private GroundCollection collecting;

    Prospecting(RobotBody body, JsonObject args) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        center=Tools.position(args,"center");
        if (!world.getWorldBorder().isWithinBounds(center)) throw new IllegalArgumentException("PROSPECT_CENTER_OUTSIDE_WORLD");
        blockId=Tools.optionalId(args,"block");
        var id=Identifier.parse(blockId);
        if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("UNKNOWN_BLOCK");
        block=BuiltInRegistries.BLOCK.getValue(id);
        item=block.asItem();
        if (item==Items.AIR || block.defaultBlockState().hasBlockEntity()) throw new IllegalArgumentException("UNSUPPORTED_PROSPECT_BLOCK");
        expectedDrop=new ItemStack(item);
        itemId=BuiltInRegistries.ITEM.getKey(item).toString();
        minY=Tools.integer(args.get("minY"),"minY",world.getMinY(),world.getMaxY());
        maxY=Tools.integer(args.get("maxY"),"maxY",minY,Math.min(world.getMaxY(),minY+63));
        amount=Tools.integer(args.get("amount"),"amount",1,16);
        maxDig=BiomeLocate.option(args,"maxDig",0,MAX_DIG,MAX_DIG);
        batchTimeout=3600+8*maxDig;
        int radius=BiomeLocate.option(args,"chunkRadius",0,8,4);
        chunks=region(radius);
        start=cursor=BiomeLocate.option(args,"cursor",0,chunks.size(),0);
        end=Math.min(chunks.size(),start+BiomeLocate.option(args,"maxChunks",1,24,12));
        var actorPos=actor.blockPosition();
        boolean inKnownPassage=body.excavationPassages().contains(world,actorPos)
                && Math.abs((actorPos.getX()>>4)-(center.getX()>>4))<=radius+2
                && Math.abs((actorPos.getZ()>>4)-(center.getZ()>>4))<=radius+2
                && SafeExcavation.safeStanding(world,actor,actorPos);
        needsApproach=!inKnownPassage
                && Math.hypot((double)actorPos.getX()-center.getX(),(double)actorPos.getZ()-center.getZ())>APPROACH_DISTANCE;
        window=new RouteChunkWindow(world);
        initial=carried();
    }

    private List<ChunkPos> region(int radius) {
        var positions=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(positions,center,radius);
        int x=center.getX()>>4, z=center.getZ()>>4;
        return positions.stream().filter(world.getWorldBorder()::isWithinBounds)
                .sorted(Comparator.<ChunkPos>comparingInt(pos -> (pos.x()-x)*(pos.x()-x)+(pos.z()-z)*(pos.z()-z))
                        .thenComparingInt(ChunkPos::x).thenComparingInt(ChunkPos::z)).toList();
    }

    @Override public Receipt tick() {
        if (!body.online() || body.player()!=actor || actor.level()!=world) return finish("BODY_CHANGED");
        if (++elapsed>batchTimeout) return finish("PROSPECT_BATCH_TIMEOUT");
        if (needsApproach) return approachTick();
        if (mining!=null) return miningTick();
        if (collecting!=null) return pickupTick();
        if (collected()>=amount) return finish("OK");
        if (nextCandidate<candidates.size()) {
            target=candidates.get(nextCandidate++);
            pickupBaseline=carried();
            var pos=new ChunkPos(target.getX()>>4,target.getZ()>>4);
            window.update(Set.of(pos),1);
            mining=new SafeExcavation(body,target,blockId,itemId,Math.max(0,maxDig-excavated),
                    MAX_PASSAGE_STEPS-excavation.steps(),this::roomForMineral);
            return null;
        }
        if (!candidates.isEmpty()) nextChunk();
        if (cursor>=end) {
            if (!unavailable.isEmpty()) return finish("PROSPECT_CHUNKS_UNAVAILABLE");
            if (cursor<chunks.size()) return finish("PROSPECT_NEXT_BATCH");
            return finish(pendingTargets.isEmpty()?"PROSPECT_REGION_EXHAUSTED":"PROSPECT_TARGETS_PENDING");
        }
        return scanTick();
    }

    private Receipt approachTick() {
        var desired=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(desired,center,1);
        desired.removeIf(pos -> !world.getWorldBorder().isWithinBounds(pos));
        boolean ready=window.update(desired,2);
        if (!ready && ++loadTicks<LOAD_TIMEOUT) return null;
        double best=Double.POSITIVE_INFINITY;
        for (var column : BlockPos.betweenClosed(center.offset(-12,0,-12),center.offset(12,0,12))) {
            if (!world.getWorldBorder().isWithinBounds(column)
                    || world.getChunkSource().getChunkNow(column.getX()>>4,column.getZ()>>4)==null) continue;
            var feet=world.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,column);
            double distance=column.distSqr(center);
            if (distance>=best || !SafeExcavation.safeStanding(world,actor,feet)) continue;
            approach=feet;
            best=distance;
        }
        return finish(approach==null?"PROSPECT_NO_SAFE_SURFACE":"PROSPECT_APPROACH_REQUIRED");
    }

    private Receipt scanTick() {
        var position=chunks.get(cursor);
        var batch=new LinkedHashSet<>(chunks.subList(cursor,Math.min(end,cursor+TICKET_WINDOW)));
        if (scan==null && loadTicks==0 && world.getChunkSource().getChunkNow(position.x(),position.z())==null) {
            loadedOnRequest++;
        }
        window.update(batch,1);
        var chunk=world.getChunkSource().getChunkNow(position.x(),position.z());
        if (chunk==null) {
            if (++loadTicks>=LOAD_TIMEOUT) { unavailable.add(cursor); nextChunk(); }
            return null;
        }
        if (scan==null) {
            var min=new BlockPos(position.getMinBlockX(),minY,position.getMinBlockZ());
            var max=new BlockPos(position.getMaxBlockX(),maxY,position.getMaxBlockZ());
            scan=new WorldAccess.Scan(world,min,max,actor.blockPosition().immutable(),state -> state.is(block),
                    stack -> true,false,false,false,null);
        }
        if (!scan.tick()) return null;
        var report=scan.result();
        if (!Boolean.TRUE.equals(report.get("scanComplete"))) {
            unavailable.add(cursor);
            nextChunk();
            return null;
        }
        scanned++;
        found+=(int)report.get("matched");
        if (Boolean.TRUE.equals(report.get("truncated"))) truncated.add(cursor);
        candidates=scan.positions();
        scan=null;
        if (candidates.isEmpty()) nextChunk();
        return null;
    }

    private Receipt miningTick() {
        var result=mining.tick();
        if (result==null) return null;
        excavated+=mining.excavated();
        excavation=excavation.plus(mining.passageStats());
        var drops=mining.drops();
        if (!result.state().equals("verified")) {
            recordFailure(result.code());
            if (pendingTargets.size()<8 && !result.code().equals("MINERAL_TARGET_CHANGED"))
                pendingTargets.add(mining.pendingTarget(cursor,result.code()));
        }
        mining.cancel();
        mining=null;
        if (!result.state().equals("verified")) {
            return switch (result.code()) {
                case "SILK_TOUCH_TOOL_UNAVAILABLE", "EXCAVATION_BLOCK_BUDGET", "EXCAVATION_PROGRESS_LIMIT", "MINERAL_STORAGE_FULL" -> finish(result.code());
                default -> null;
            };
        }
        if (carried()>pickupBaseline) {
            harvested.add(WorldAccess.coords(target));
            return null;
        }
        if (drops.isEmpty()) {
            recordFailure("MINERAL_DROP_UNOBSERVED");
            return null;
        }
        var args=new JsonObject();
        args.addProperty("item",itemId);
        args.addProperty("count",1);
        args.addProperty("radius",8);
        collecting=new GroundCollection(body,args).traversalOnly().onlyDrops(drops);
        return null;
    }

    private Receipt pickupTick() {
        if (carried()>pickupBaseline) {
            harvested.add(WorldAccess.coords(target));
            collecting.cancel();
            collecting=null;
            return null;
        }
        var result=collecting.tick();
        if (result==null) return null;
        collecting.cancel();
        collecting=null;
        if (carried()>pickupBaseline) harvested.add(WorldAccess.coords(target));
        else recordFailure(result.state().equals("verified")?"MINERAL_NOT_IN_INVENTORY":result.code());
        return null;
    }

    private int carried() {
        int count=0;
        var inv=actor.getInventory();
        for (int slot=0;slot<36;slot++) if (inv.getItem(slot).is(item)) count+=inv.getItem(slot).getCount();
        var portable=PortableStorage.of(inv);
        if (portable!=null && portable.enabled()) count+=portable.count(actor,itemId,null).get("shulker");
        return count;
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

    private void nextChunk() {
        cursor++;
        loadTicks=0;
        candidates=List.of();
        nextCandidate=0;
        scan=null;
        target=null;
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
        result.put("nextCursor",cursor);
        result.put("regionChunks",chunks.size());
        result.put("scannedChunks",scanned);
        result.put("unavailableCursors",List.copyOf(unavailable));
        result.put("truncatedCursors",List.copyOf(truncated));
        result.put("requestedLoads",loadedOnRequest);
        result.put("found",found);
        result.put("collected",collected());
        result.put("requested",amount);
        result.put("excavated",excavated+(mining==null?0:mining.excavated()));
        result.put("maxDig",maxDig);
        result.put("maxPassageSteps",MAX_PASSAGE_STEPS);
        result.put("passage",mining==null?excavation:excavation.plus(mining.passageStats()));
        if (mining!=null) result.put("excavationProgress",mining.progress());
        result.put("harvested",List.copyOf(harvested));
        result.put("failures",List.copyOf(failures));
        if (!pendingTargets.isEmpty()) result.put("pendingTargets",List.copyOf(pendingTargets));
        result.put("tickets",window.progress());
        if (target!=null) result.put("target",WorldAccess.coords(target));
        if (approach!=null) result.put("approach",WorldAccess.coords(approach));
        return result;
    }

    @Override public boolean yieldForDefense() {
        if (mining!=null) return mining.yieldForDefense();
        return collecting==null || collecting.yieldForDefense();
    }
    @Override public void cancel() {
        if (mining!=null) mining.cancel();
        if (collecting!=null) collecting.cancel();
        window.close();
    }
}
