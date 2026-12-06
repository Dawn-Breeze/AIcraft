package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

/** Holds a narrow flight corridor for one explicit flight, with loading spread across ticks. */
final class FlightChunkLease {
    private static final int CHUNKS_PER_TICK=8;
    private static final int MAX_CHUNKS=144;
    private static final double CORRIDOR_MARGIN=13;
    private static final double ARRIVAL_MANEUVER_MARGIN=22;
    private static final TicketType TICKET=new TicketType(2400,
            TicketType.FLAG_LOADING | TicketType.FLAG_CAN_EXPIRE_IF_UNLOADED);

    private final ServerLevel world;
    private final Vec3 start;
    private final List<ChunkPos> corridor;
    private int requested, loaded;

    FlightChunkLease(ServerLevel world,Vec3 start,BlockPos goal) {
        this.world=world;
        this.start=start;
        var target=Vec3.atBottomCenterOf(goal);
        var chunks=new LinkedHashSet<ChunkPos>();
        var segmentCount=segments(start,target);
        Vec3 previous=start;
        for (int i=1;i<=segmentCount;i++) {
            var next=start.lerp(target,(double)i/segmentCount);
            addFootprint(chunks,previous,next,CORRIDOR_MARGIN);
            previous=next;
        }
        // Reserve turning space near the runway when it fits the existing chunk budget.
        var withManeuverSpace = new LinkedHashSet<>(chunks);
        addFootprint(withManeuverSpace,target,target,ARRIVAL_MANEUVER_MARGIN);
        var ordered=new ArrayList<>(withManeuverSpace.size()<=MAX_CHUNKS?withManeuverSpace:chunks);
        var targetChunk=new ChunkPos(goal.getX()>>4,goal.getZ()>>4);
        ordered.remove(targetChunk);
        ordered.addFirst(targetChunk);
        corridor=List.copyOf(ordered);
    }

    boolean withinLimit() { return corridor.size()<=MAX_CHUNKS; }
    boolean startsNear(Vec3 position) { return position.subtract(start).horizontalDistance()<5; }

    boolean tick() {
        var source=world.getChunkSource();
        for (int i=0;i<CHUNKS_PER_TICK && requested<corridor.size();i++) {
            var chunk=corridor.get(requested);
            source.addTicketWithRadius(TICKET,chunk,0);
            requested++;
        }
        loaded=0;
        for (int i=0;i<requested;i++) {
            var chunk=corridor.get(i);
            if (source.getChunkNow(chunk.x(),chunk.z())!=null) loaded++;
        }
        return loaded==corridor.size();
    }

    Map<String,Integer> progress() {
        return Map.of("loadedChunks",loaded,"requestedChunks",requested,"corridorChunks",corridor.size());
    }

    void release() {
        var source=world.getChunkSource();
        while (requested>0) source.removeTicketWithRadius(TICKET,corridor.get(--requested),0);
    }

    /** Check each short piece of the ray, so diagonals need a strip rather than a bounding rectangle. */
    static boolean loadedLine(ServerLevel world,Vec3 start,Vec3 end) {
        var source=world.getChunkSource();
        int count=segments(start,end);
        Vec3 previous=start;
        for (int i=1;i<=count;i++) {
            var next=start.lerp(end,(double)i/count);
            for (int x=chunk(Math.min(previous.x,next.x)-.6);x<=chunk(Math.max(previous.x,next.x)+.6);x++)
                for (int z=chunk(Math.min(previous.z,next.z)-.6);z<=chunk(Math.max(previous.z,next.z)+.6);z++)
                    if (source.getChunkNow(x,z)==null) return false;
            previous=next;
        }
        return true;
    }

    private static void addFootprint(LinkedHashSet<ChunkPos> chunks,Vec3 start,Vec3 end,double margin) {
        for (int x=chunk(Math.min(start.x,end.x)-margin);x<=chunk(Math.max(start.x,end.x)+margin);x++)
            for (int z=chunk(Math.min(start.z,end.z)-margin);z<=chunk(Math.max(start.z,end.z)+margin);z++)
                chunks.add(new ChunkPos(x,z));
    }

    private static int segments(Vec3 start,Vec3 end) {
        return Math.max(1,(int)Math.ceil(start.subtract(end).horizontalDistance()/8));
    }

    private static int chunk(double value) { return ((int)Math.floor(value))>>4; }
}
