package dev.aicraft.v1;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

/** Temporary loading tickets, shared by overlapping route probes and flight windows. */
final class RouteChunkWindow {
    private static final TicketType TICKET = new TicketType(6000,
            TicketType.FLAG_LOADING | TicketType.FLAG_CAN_EXPIRE_IF_UNLOADED);
    private static final Map<ServerLevel, Map<ChunkPos, Integer>> OWNERS = new WeakHashMap<>();
    private final ServerLevel world;
    private final Set<ChunkPos> held = new LinkedHashSet<>();
    private int peak, added, released, updates;

    RouteChunkWindow(ServerLevel world) { this.world = world; }

    boolean update(Set<ChunkPos> desired, int perTick) {
        var source = world.getChunkSource();
        for (var it = held.iterator(); it.hasNext();) {
            var chunk = it.next();
            if (desired.contains(chunk)) continue;
            release(chunk);
            it.remove();
        }
        int addedNow = 0;
        for (var chunk : desired) {
            if (addedNow >= perTick) break;
            if (!held.add(chunk)) continue;
            if (OWNERS.computeIfAbsent(world, ignored -> new HashMap<>()).merge(chunk, 1, Integer::sum) == 1)
                source.addTicketWithRadius(TICKET, chunk, 0);
            addedNow++;
            added++;
        }
        if (addedNow > 0) updates++;
        peak = Math.max(peak, held.size());
        return held.size() == desired.size()
                && desired.stream().allMatch(chunk -> source.getChunkNow(chunk.x(), chunk.z()) != null);
    }

    void close() {
        for (var chunk : held) release(chunk);
        held.clear();
    }

    private void release(ChunkPos chunk) {
        var owners = OWNERS.get(world);
        if (owners.compute(chunk, (key, count) -> count == 1 ? null : count - 1) == null)
            world.getChunkSource().removeTicketWithRadius(TICKET, chunk, 0);
        if (owners.isEmpty()) OWNERS.remove(world);
        released++;
    }

    Map<String, Integer> progress() { return Map.of("active", held.size(), "peak", peak, "added", added,
            "released", released, "updates", updates); }

    static void area(Set<ChunkPos> chunks, BlockPos center, int radius) {
        int cx = center.getX() >> 4, cz = center.getZ() >> 4;
        for (int x = cx - radius; x <= cx + radius; x++)
            for (int z = cz - radius; z <= cz + radius; z++) chunks.add(new ChunkPos(x, z));
    }

    static void strip(Set<ChunkPos> chunks, Vec3 from, Vec3 to, double margin) {
        int steps = Math.max(1, (int)Math.ceil(to.subtract(from).horizontalDistance() / 8));
        for (int i = 0; i <= steps; i++) {
            var p = from.lerp(to, (double)i / steps);
            for (int x = floorChunk(p.x - margin); x <= floorChunk(p.x + margin); x++)
                for (int z = floorChunk(p.z - margin); z <= floorChunk(p.z + margin); z++) chunks.add(new ChunkPos(x, z));
        }
    }

    private static int floorChunk(double value) { return ((int)Math.floor(value)) >> 4; }
}
