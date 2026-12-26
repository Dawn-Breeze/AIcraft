package dev.aicraft.v1;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Connected, previously traversed foot cells. Live clearance is checked again on return. */
final class ExcavationPassages {
    private static final int MAX_FOOT_CELLS=4096;
    private static final int RESUME_MIN_DROP=4;
    private static final int RESUME_MAX_CHECKS=32;
    private static final int CHECKPOINT_DROP=8;
    record Connection(BlockPos from,BlockPos to) {}
    private record Checkpoint(BlockPos entrance,BlockPos saved) {}
    private static final class Network {
        final LinkedHashMap<BlockPos,Set<BlockPos>> links=new LinkedHashMap<>();
        final Set<BlockPos> exits=new HashSet<>();
        final Map<ServerPlayer,Checkpoint> checkpoints=new java.util.WeakHashMap<>();
        BlockPos lastMining;
    }
    private final Map<ServerLevel,Network> byWorld=new IdentityHashMap<>();
    private final RouteBook routes;

    ExcavationPassages(RouteBook routes) { this.routes=routes; }

    RouteBook.Location beginMining(ServerPlayer actor) {
        var feet=actor.blockPosition().immutable();
        byWorld.computeIfAbsent(actor.level(),ignored->new Network()).lastMining=feet;
        if (actor.onGround() && verifiedExit(actor,feet)) {
            var entrance=RouteBook.location(actor);
            routes.rememberMine(entrance,entrance);
            return entrance;
        }
        return routes.mineEntrancesNear(actor).stream().findFirst().orElse(null);
    }

    void finishMining(ServerPlayer actor,RouteBook.Location entrance) {
        byWorld.computeIfAbsent(actor.level(),ignored->new Network()).lastMining=actor.blockPosition().immutable();
        if (entrance!=null && entrance.dimension().equals(WorldAccess.dimension(actor.level())))
            routes.rememberMine(entrance,RouteBook.location(actor));
    }

    boolean nearMining(ServerPlayer actor) {
        var network=byWorld.get(actor.level());
        return network!=null && network.lastMining!=null && actor.blockPosition().distSqr(network.lastMining)<=96*96;
    }

    void rememberDugExit(ServerPlayer actor,BlockPos from) {
        var entrance=RouteBook.location(actor);
        routes.rememberMine(entrance,new RouteBook.Location(entrance.dimension(),WorldAccess.coords(from)));
    }

    List<BlockPos> nearbyEntrances(ServerPlayer actor) {
        return routes.mineEntrancesNear(actor).stream().map(RouteBook.Location::pos).toList();
    }

    boolean contains(ServerLevel world,BlockPos feet) {
        var network=byWorld.get(world);
        return network!=null && network.links.containsKey(feet);
    }

    static boolean surface(ServerLevel world,BlockPos feet) {
        return TerrainEnvironment.exposed(world,feet);
    }

    static boolean openExit(ServerLevel world,BlockPos feet) {
        return TerrainEnvironment.openExit(world,feet);
    }

    static boolean verifiedExit(ServerPlayer actor,BlockPos feet) {
        return openExit(actor.level(),feet) && SafeExcavation.safeStanding(actor.level(),actor,feet);
    }

    BlockPos resumePoint(ServerPlayer actor,BlockPos target) {
        if (actor==null || target==null) return null;
        var world=actor.level();
        var feet=actor.blockPosition().immutable();
        int lowest=target.getY();
        int highest=feet.getY()-RESUME_MIN_DROP;
        if (highest<lowest) return null;
        var candidates=new LinkedHashSet<BlockPos>();
        var network=byWorld.get(world);
        if (network!=null)
            for (var pos : network.links.keySet())
                if (resumeCandidate(pos,feet,lowest,highest)) candidates.add(pos.immutable());
        var remembered=routes.mineWorkNear(actor);
        if (remembered!=null)
            for (var pos : remembered)
                if (resumeCandidate(pos,feet,lowest,highest)) candidates.add(pos.immutable());
        double distance=feet.distSqr(target);
        candidates.removeIf(pos -> pos.distSqr(target)>=distance
                || Math.abs(pos.getX()-feet.getX())+Math.abs(pos.getZ()-feet.getZ())>96
                || !world.getWorldBorder().isWithinBounds(pos));
        if (candidates.isEmpty()) return null;
        var ordered=new ArrayList<>(candidates);
        ordered.sort(java.util.Comparator
                .comparingDouble((BlockPos pos)->pos.distSqr(target)+0.1*pos.distSqr(feet))
                .thenComparingInt(BlockPos::getY)
                .thenComparingInt((BlockPos pos)->pos.getX())
                .thenComparingInt((BlockPos pos)->pos.getZ()));
        int checks=0;
        for (var pos : ordered) {
            if (checks++>=RESUME_MAX_CHECKS) break;
            if (WorldAccess.state(world,pos)==null) continue;
            if (SafeExcavation.safeStanding(world,actor,pos)) return pos;
        }
        return null;
    }

    private static boolean resumeCandidate(BlockPos pos,BlockPos feet,int lowest,int highest) {
        return pos!=null && !pos.equals(feet) && pos.getY()>=lowest && pos.getY()<=highest;
    }

    void checkpoint(ServerPlayer actor,BlockPos entrance) {
        if (actor==null || entrance==null) return;
        var world=actor.level();
        var feet=actor.blockPosition().immutable();
        if (!actor.onGround() || entrance.getY()-feet.getY()<CHECKPOINT_DROP) return;
        var network=byWorld.computeIfAbsent(world,ignored->new Network());
        var previous=network.checkpoints.get(actor);
        boolean same=previous!=null && previous.entrance().equals(entrance);
        if (same && previous.saved().getY()-feet.getY()<CHECKPOINT_DROP) return;
        boolean loaded=WorldAccess.state(world,entrance)!=null;
        if (!same && !loaded) return;
        if (!SafeExcavation.safeStanding(world,actor,feet)) return;
        if (loaded && !verifiedExit(actor,entrance)) return;
        var from=new RouteBook.Location(WorldAccess.dimension(world),WorldAccess.coords(entrance));
        routes.rememberMine(from,RouteBook.location(actor));
        network.checkpoints.put(actor,new Checkpoint(entrance,feet));
    }

    void confirm(ServerLevel world,BlockPos from,BlockPos to) {
        if (Math.abs(from.getX()-to.getX())+Math.abs(from.getZ()-to.getZ())!=1
                || Math.abs(from.getY()-to.getY())>1) return;
        var network=byWorld.computeIfAbsent(world,ignored->new Network());
        touch(network,world,from.immutable()).add(to.immutable());
        touch(network,world,to.immutable()).add(from.immutable());
        while (network.links.size()>MAX_FOOT_CELLS) {
            var removed=network.links.pollFirstEntry();
            network.exits.remove(removed.getKey());
            for (var peer : removed.getValue()) network.links.get(peer).remove(removed.getKey());
        }
    }

    private Set<BlockPos> touch(Network network,ServerLevel world,BlockPos feet) {
        var edges=network.links.computeIfAbsent(feet,ignored->new LinkedHashSet<>());
        network.links.putLast(feet,edges);
        if (openExit(world,feet)) network.exits.add(feet);
        else network.exits.remove(feet);
        return edges;
    }

    List<BlockPos> retreat(ServerPlayer actor,BlockPos destination,Set<Connection> blocked) {
        var world=actor.level();
        var network=byWorld.get(world);
        var start=actor.blockPosition().immutable();
        if (network==null || network.exits.isEmpty() || openExit(world,start)
                || destination!=null && !surface(world,destination) && network.links.containsKey(destination)) return List.of();
        var queue=new ArrayDeque<BlockPos>();
        var parent=new HashMap<BlockPos,BlockPos>();
        queue.add(start);
        parent.put(start,start);
        while (!queue.isEmpty()) {
            var cell=queue.removeFirst();
            boolean loaded=WorldAccess.state(world,cell)!=null;
            if (!cell.equals(start) && (loaded ? verifiedExit(actor,cell) : network.exits.contains(cell))) {
                var path=new ArrayList<BlockPos>();
                for (var step=cell; !step.equals(start); step=parent.get(step)) path.add(step);
                return List.copyOf(path.reversed());
            }
            var next=network.links.get(cell);
            if (next==null && cell.equals(start)) {
                next=new LinkedHashSet<>();
                for (var side : Direction.Plane.HORIZONTAL)
                    for (int dy : new int[]{0,1,-1}) {
                        var nearby=cell.relative(side).above(dy);
                        if (network.links.containsKey(nearby)) next.add(nearby);
                    }
            }
            if (next==null) continue;
            for (var peer : next) {
                if (parent.containsKey(peer) || blocked.contains(new Connection(cell,peer))
                        || blocked.contains(new Connection(peer,cell))) continue;
                if (WorldAccess.state(world,peer)!=null && !SafeExcavation.safeStanding(world,actor,peer)) continue;
                parent.put(peer,cell);
                queue.addLast(peer);
            }
        }
        return List.of();
    }

    List<BlockPos> reconnectPoints(ServerPlayer actor,Set<Connection> blocked,Set<BlockPos> tried) {
        var world=actor.level();
        var network=byWorld.get(world);
        if (network==null || network.exits.isEmpty()) return List.of();
        var queue=new ArrayDeque<BlockPos>();
        var connected=new HashSet<BlockPos>();
        for (var exit : network.exits) {
            if (WorldAccess.state(world,exit)!=null && !verifiedExit(actor,exit)) continue;
            connected.add(exit);
            queue.addLast(exit);
        }
        while (!queue.isEmpty()) {
            var cell=queue.removeFirst();
            for (var next : network.links.get(cell)) {
                if (connected.contains(next) || blocked.contains(new Connection(cell,next))
                        || blocked.contains(new Connection(next,cell))) continue;
                if (WorldAccess.state(world,next)!=null && !SafeExcavation.safeStanding(world,actor,next)) continue;
                connected.add(next);
                queue.addLast(next);
            }
        }
        var feet=actor.blockPosition();
        return connected.stream().filter(pos -> !pos.equals(feet) && !tried.contains(pos) && feet.distSqr(pos)<=64*64
                        && SafeExcavation.safeStanding(world,actor,pos))
                .sorted(java.util.Comparator.comparingDouble(feet::distSqr)).limit(4).toList();
    }
}
