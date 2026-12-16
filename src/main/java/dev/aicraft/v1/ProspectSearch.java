package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/** Per-task coverage, shared by overlapping search boxes with the same block and height band. */
final class ProspectSearch {
    static final String FIELD="prospectSearch";
    private static final int MAX_BANDS=6, MAX_CHUNKS=1024;
    record Target(List<Integer> position,int attempts,String failure,List<UUID> drops,
                  List<Integer> failedFrom,long failedAt,long terrainStamp) {
        Target(List<Integer> position,int attempts,String failure,List<UUID> drops) {
            this(position,attempts,failure,drops,null,0,0);
        }
        Target(BlockPos pos) { this(WorldAccess.coords(pos),0,"",List.of()); }
        BlockPos pos() { return new BlockPos(position.get(0),position.get(1),position.get(2)); }
        boolean retryable(RobotBody body) {
            return failedFrom==null || body.player().blockPosition().distSqr(new BlockPos(failedFrom.get(0),failedFrom.get(1),failedFrom.get(2)))>=9
                    || body.blockBreaks()!=terrainStamp || body.player().level().getGameTime()-failedAt>=200;
        }
        Target failed(RobotBody body,String code) {
            return new Target(position,attempts+1,code,drops,WorldAccess.coords(body.player().blockPosition()),
                    body.player().level().getGameTime(),body.blockBreaks());
        }
    }
    record Coverage(int hits,boolean truncated,int loadFailures,long lastLoadFailure,List<Target> targets) {
        static final Coverage UNKNOWN=new Coverage(-1,false,0,0,List.of());
        boolean scanned() { return hits>=0; }
    }

    private final JsonObject chunks;

    ProspectSearch(JsonObject goal,String dimension,String block,int minY,int maxY) {
        var bands=goal.getAsJsonObject(FIELD);
        if (bands==null) {
            bands=new JsonObject();
            goal.add(FIELD,bands);
        }
        String key=dimension+"/"+block+"/"+minY+"/"+maxY;
        var previous=bands.remove(key);
        chunks=previous==null?new JsonObject():previous.getAsJsonObject();
        bands.add(key,chunks);
        if (bands.size()>MAX_BANDS) bands.remove(bands.keySet().iterator().next());
    }

    Coverage get(ChunkPos pos) {
        var data=chunks.get(key(pos));
        return data==null?Coverage.UNKNOWN:AICraft.JSON.fromJson(data,Coverage.class);
    }

    void scanned(ChunkPos pos,int hits,boolean truncated,List<BlockPos> positions) {
        put(pos,new Coverage(hits,truncated,0,0,positions.stream().map(Target::new).toList()));
    }

    void loadFailed(ChunkPos pos,long gameTime) {
        var old=get(pos);
        put(pos,new Coverage(old.hits,old.truncated,old.loadFailures+1,gameTime,old.targets));
    }

    void loaded(ChunkPos pos) {
        var old=get(pos);
        if (old.loadFailures>0) put(pos,new Coverage(old.hits,old.truncated,0,0,old.targets));
    }

    void changeTarget(ChunkPos pos,Target old,Target updated) {
        var coverage=get(pos);
        var targets=new ArrayList<>(coverage.targets);
        int index=targets.indexOf(old);
        if (index<0) return;
        if (updated==null) targets.remove(index);
        else targets.set(index,updated);
        put(pos,new Coverage(coverage.hits,coverage.truncated,coverage.loadFailures,coverage.lastLoadFailure,List.copyOf(targets)));
    }

    private void put(ChunkPos pos,Coverage coverage) {
        String key=key(pos);
        chunks.remove(key);
        chunks.add(key,AICraft.JSON.toJsonTree(coverage));
        if (chunks.size()>MAX_CHUNKS) chunks.remove(chunks.keySet().iterator().next());
    }

    private static String key(ChunkPos pos) { return pos.x()+":"+pos.z(); }
}
