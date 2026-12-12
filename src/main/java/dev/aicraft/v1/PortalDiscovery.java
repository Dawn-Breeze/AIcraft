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
    private List<BlockPos> entrances;
    private final BlockPos current;
    private final Set<ChunkPos> around=new LinkedHashSet<>();
    private boolean scanRespawn;
    private final Map<String, RouteBook.Point> points = new LinkedHashMap<>();
    private final List<RouteBook.Edge> edges = new ArrayList<>();
    private final RouteChunkWindow oppositeWindow, sourceWindow;
    private Set<ChunkPos> requested;
    private List<BlockPos> outgoing = List.of();
    private final Set<ChunkPos> destinationArea=new LinkedHashSet<>();
    private List<BlockPos> projectedExits=List.of();
    private List<BlockPos> arrivals=List.of();
    private int phase, waited;
    private final EndPortals endPortals;

    PortalDiscovery(ServerPlayer actor, RouteBook.Point goal,java.util.Collection<RouteBook.Point> known) {
        this.actor = actor;
        endPortals=new EndPortals(actor,goal,known);
        this.goal = goal;
        var spawn=actor.getRespawnConfig()==null?actor.level().getRespawnData():actor.getRespawnConfig().respawnData();
        scanRespawn=actor.level().dimension()==Level.END && (spawn.dimension()==Level.OVERWORLD && goal.dimension().equals("minecraft:the_nether")
                || spawn.dimension()==Level.NETHER && goal.dimension().equals("minecraft:overworld"));
        source=scanRespawn?actor.level().getServer().getLevel(spawn.dimension()):actor.level();
        opposite = source.dimension().equals(Level.OVERWORLD) ? source.getServer().getLevel(Level.NETHER)
                : source.dimension().equals(Level.NETHER) ? source.getServer().getLevel(Level.OVERWORLD) : null;
        sourceWindow = new RouteChunkWindow(source);
        oppositeWindow = opposite == null ? null : new RouteChunkWindow(opposite);
        current=scanRespawn?spawn.pos():actor.blockPosition();
        RouteChunkWindow.area(around,current,scanRespawn?2:5);
        boolean endViaOtherDimension=goal.dimension().equals("minecraft:the_end");
        boolean needsNether=opposite!=null && (endViaOtherDimension || goal.dimension().equals(WorldAccess.dimension(opposite))
                || goal.dimension().equals(WorldAccess.dimension(source)) && current.distSqr(goal.pos())>=224*224);
        entrances=needsNether && !scanRespawn?nearbyDoors():List.of();
        if (!entrances.isEmpty() && goal.dimension().equals(WorldAccess.dimension(source)))
            RouteChunkWindow.area(destinationArea,goal.pos(),2);
        requested = regions(entrances, source, opposite);
    }

    private List<BlockPos> nearbyDoors() {
        return doors(source,around).stream().filter(pos->pos.distSqr(current)<=96*96 && Math.abs(pos.getY()-current.getY())<=40)
                .sorted(Comparator.comparingDouble(current::distSqr)).limit(4).toList();
    }

    boolean tick() {
        return netherTick() && endPortals.tick(points,edges);
    }

    private boolean netherTick() {
        if (scanRespawn) {
            if (!sourceWindow.update(around,4) && ++waited<MAX_WAIT) return false;
            scanRespawn=false;
            waited=0;
            entrances=nearbyDoors();
            requested=regions(entrances,source,opposite);
            if (entrances.isEmpty()) return done();
        }
        if (entrances.isEmpty() || phase == 3) return true;
        if (phase == 0) {
            boolean loaded=oppositeWindow.update(requested,8);
            if (!destinationArea.isEmpty()) loaded &= sourceWindow.update(destinationArea,4);
            if (!loaded && ++waited<MAX_WAIT) return false;
            pair(source, opposite, entrances, requested);
            arrivals=edges.stream().filter(e->e.mode().equals("nether")).map(e->points.get(e.to()).portal()).distinct().toList();
            endPortals.scan(opposite,requested,points,edges);
            if (goal.dimension().equals("minecraft:the_end")) {
                return done();
            }
            if (arrivals.isEmpty() || goal.dimension().equals(WorldAccess.dimension(opposite))) return done();
            // A door at the destination is only a hint. Verify the opposite-to-source direction separately.
            projectedExits=doors(source,destinationArea).stream().sorted(Comparator.comparingDouble(goal.pos()::distSqr))
                    .limit(4).map(p->project(source,opposite,p)).toList();
            var projected=project(source,opposite,goal.pos());
            var target=Vec3.atBottomCenterOf(projected);
            requested=new LinkedHashSet<>();
            RouteChunkWindow.area(requested,projected,2);
            for (var pos:projectedExits) RouteChunkWindow.area(requested,pos,1);
            var sweeps=new ArrayList<List<ChunkPos>>();
            for (var entry:arrivals) {
                var from=Vec3.atBottomCenterOf(entry);
                var heading=target.subtract(from).multiply(1,0,1);
                var strip=new LinkedHashSet<ChunkPos>();
                RouteChunkWindow.strip(strip,from,from.add(heading.normalize().scale(Math.min(MAX_SWEEP,heading.length()))),20);
                sweeps.add(List.copyOf(strip));
            }
            // Share the ticket cap across all entrances, including off-axis ones.
            int longest=sweeps.stream().mapToInt(List::size).max().orElse(0);
            for (int i=0;i<longest && requested.size()<192;i++) {
                for (var sweep:sweeps) if (i<sweep.size() && requested.size()<192) requested.add(sweep.get(i));
            }
            phase = 1;
            waited = 0;
            return false;
        }
        if (phase == 1) {
            if (!ready(oppositeWindow)) return false;
            var projectedGoal = project(source, opposite, goal.pos());
            outgoing = doors(opposite, requested).stream().filter(pos -> !arrivals.contains(pos))
                    .sorted(Comparator.comparingDouble(pos -> projectedExits.stream().mapToDouble(pos::distSqr)
                            .min().orElse(projectedGoal.distSqr(pos)))).limit(6).toList();
            if (outgoing.isEmpty()) return done();
            requested = regions(outgoing, opposite, source);
            requested.addAll(destinationArea);
            phase = 2;
            waited = 0;
            return false;
        }
        if (!ready(sourceWindow)) return false;
        pair(opposite, source, outgoing, requested);
        return done();
    }

    private boolean ready(RouteChunkWindow window) { return window.update(requested, 8) || ++waited >= MAX_WAIT; }

    private boolean done() {
        phase=3;
        sourceWindow.close();
        if (oppositeWindow!=null) oppositeWindow.close();
        return true;
    }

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
    void close() { endPortals.close(); sourceWindow.close(); if (oppositeWindow != null) oppositeWindow.close(); }
}
