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
    record Connection(BlockPos from,BlockPos to) {}
    private static final class Network {
        final LinkedHashMap<BlockPos,Set<BlockPos>> links=new LinkedHashMap<>();
        final Set<BlockPos> exits=new HashSet<>();
    }
    private final Map<ServerLevel,Network> byWorld=new IdentityHashMap<>();

    boolean contains(ServerLevel world,BlockPos feet) {
        var network=byWorld.get(world);
        return network!=null && network.links.containsKey(feet);
    }

    static boolean surface(ServerLevel world,BlockPos feet) {
        return WorldAccess.state(world,feet)!=null && world.canSeeSky(feet.above());
    }

    static boolean openExit(ServerLevel world,BlockPos feet) {
        if (!surface(world,feet)) return false;
        int open=0;
        for (var side : Direction.Plane.HORIZONTAL) {
            // A mined stair can see sky through its opening several steps below the rim.
            var nearby=feet.relative(side,3);
            if (WorldAccess.state(world,nearby)!=null && world.canSeeSky(nearby) && ++open>=2) return true;
        }
        return false;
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
            if (!cell.equals(start) && (loaded ? openExit(world,cell) : network.exits.contains(cell))) {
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
}
