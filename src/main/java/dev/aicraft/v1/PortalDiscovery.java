package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;

/** Bounded read-ahead for existing Nether doors. Predicted connections live only in this trip. */
final class PortalDiscovery {
    private static final int MAX_WAIT = 160;
    private static final int MAX_SWEEP = 320;
    private final ServerPlayer actor;
    private final ServerLevel source, opposite;
    private final RouteBook.Point goal;
    private final List<BlockPos> entrances;
    private final Map<String, RouteBook.Point> points = new LinkedHashMap<>();
    private final List<RouteBook.Edge> edges = new ArrayList<>();
    private final RouteChunkWindow oppositeWindow, sourceWindow;
    private Set<ChunkPos> requested;
    private List<BlockPos> outgoing = List.of();
    private int phase, waited;

    PortalDiscovery(ServerPlayer actor, RouteBook.Point goal) {
        this.actor = actor;
        this.goal = goal;
        source = actor.level();
        opposite = source.dimension().equals(Level.OVERWORLD) ? source.getServer().getLevel(Level.NETHER)
                : source.dimension().equals(Level.NETHER) ? source.getServer().getLevel(Level.OVERWORLD) : null;
        sourceWindow = new RouteChunkWindow(source);
        oppositeWindow = opposite == null ? null : new RouteChunkWindow(opposite);
        var current = actor.blockPosition();
        var around = new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(around, current, 5);
        entrances = opposite == null || !Set.of(WorldAccess.dimension(source), WorldAccess.dimension(opposite)).contains(goal.dimension())
                || goal.dimension().equals(WorldAccess.dimension(source)) && current.distSqr(goal.pos()) < 224 * 224
                ? List.of() : doors(source, around).stream()
                .filter(pos -> pos.distSqr(current) <= 96 * 96 && Math.abs(pos.getY() - current.getY()) <= 40)
                .sorted(Comparator.comparingDouble(current::distSqr)).limit(4).toList();
        requested = regions(entrances, source, opposite);
    }

    boolean tick() {
        if (entrances.isEmpty() || phase == 3) return true;
        if (phase == 0) {
            if (!ready(oppositeWindow)) return false;
            pair(source, opposite, entrances, requested);
            if (edges.isEmpty() || goal.dimension().equals(WorldAccess.dimension(opposite))) return done();
            var inNether = points.get(edges.getFirst().to()).pos();
            var heading = Vec3.atBottomCenterOf(project(source, opposite, goal.pos()))
                    .subtract(Vec3.atBottomCenterOf(inNether)).multiply(1, 0, 1);
            double length = Math.min(MAX_SWEEP, heading.horizontalDistance());
            var from = Vec3.atBottomCenterOf(inNether);
            requested = new LinkedHashSet<>();
            RouteChunkWindow.strip(requested, from, from.add(heading.normalize().scale(length)), 20);
            phase = 1;
            waited = 0;
            return false;
        }
        if (phase == 1) {
            if (!ready(oppositeWindow)) return false;
            var projectedGoal = project(source, opposite, goal.pos());
            var entries = edges.stream().map(edge -> points.get(edge.to()).portal()).toList();
            outgoing = doors(opposite, requested).stream().filter(pos -> !entries.contains(pos))
                    .filter(pos -> entries.stream().anyMatch(entry -> Math.abs(entry.getY() - pos.getY()) <= 24))
                    .sorted(Comparator.comparingDouble(projectedGoal::distSqr)).limit(4).toList();
            if (outgoing.isEmpty()) return done();
            requested = regions(outgoing, opposite, source);
            phase = 2;
            waited = 0;
            return false;
        }
        if (!ready(sourceWindow)) return false;
        pair(opposite, source, outgoing, requested);
        return done();
    }

    private boolean ready(RouteChunkWindow window) { return window.update(requested, 8) || ++waited >= MAX_WAIT; }

    private boolean done() { phase = 3; close(); return true; }

    private void pair(ServerLevel from, ServerLevel to, List<BlockPos> candidates, Set<ChunkPos> area) {
        var observed = doors(to, area);
        int radius = to.dimension().equals(Level.NETHER) ? 16 : 128;
        for (var entry : candidates) {
            var expected = project(from, to, entry);
            var exit = observed.stream().filter(p -> Math.abs(p.getX() - expected.getX()) <= radius
                            && Math.abs(p.getZ() - expected.getZ()) <= radius)
                    .min(Comparator.<BlockPos>comparingDouble(expected::distSqr).thenComparingInt(BlockPos::getY)).orElse(null);
            if (exit == null) continue;
            var start = point(from, entry);
            var end = point(to, exit);
            if (start == null || end == null) continue;
            points.put(start.id(), start);
            points.put(end.id(), end);
            edges.add(new RouteBook.Edge(start.id(), end.id(), "nether", 120, false));
        }
    }

    private RouteBook.Point point(ServerLevel world, BlockPos portal) {
        var feet = PortalCrossing.approachStand(world, actor, portal);
        if (feet == null) return null;
        String dimension = WorldAccess.dimension(world);
        String id = "@portal/" + dimension + "/" + portal.getX() + "," + portal.getY() + "," + portal.getZ();
        return new RouteBook.Point(id, dimension, WorldAccess.coords(feet), WorldAccess.coords(portal), "");
    }

    private static Set<ChunkPos> regions(List<BlockPos> candidates, ServerLevel from, ServerLevel to) {
        var result = new LinkedHashSet<ChunkPos>();
        if (to != null) for (var portal : candidates)
            RouteChunkWindow.area(result, project(from, to, portal), to.dimension().equals(Level.NETHER) ? 1 : 2);
        return result;
    }

    private static BlockPos project(ServerLevel from, ServerLevel to, BlockPos portal) {
        double scale = DimensionType.getTeleportationScale(from.dimensionType(), to.dimensionType());
        return to.getWorldBorder().clampToBounds((portal.getX() + .5) * scale, portal.getY(), (portal.getZ() + .5) * scale);
    }

    private static List<BlockPos> doors(ServerLevel world, Set<ChunkPos> chunks) {
        var found = new LinkedHashSet<BlockPos>();
        for (var chunk : chunks) {
            if (world.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) continue;
            world.getPoiManager().getInChunk(type -> type.is(PoiTypes.NETHER_PORTAL), chunk, PoiManager.Occupancy.ANY)
                    .map(record -> record.getPos()).filter(pos -> {
                        var state = WorldAccess.state(world, pos);
                        return state != null && state.is(Blocks.NETHER_PORTAL);
                    }).map(pos -> PortalCrossing.canonical(world, pos)).forEach(found::add);
        }
        return List.copyOf(found);
    }

    Map<String, RouteBook.Point> points() { return points; }
    List<RouteBook.Edge> edges() { return edges; }
    void close() { sourceWindow.close(); if (oppositeWindow != null) oppositeWindow.close(); }
}
