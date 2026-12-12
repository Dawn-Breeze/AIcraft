package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Budgeted search for glide-sized openings. A geometric corridor still needs a flyable trajectory. */
final class ElytraCorridor {
    private static final int SEARCH_LIMIT=4200;
    private record Node(BlockPos pos,Node parent,double cost,double rank) {}
    private final Vec3 start, end;
    private final BlockPos root, target;
    private final PriorityQueue<Node> open=new PriorityQueue<>(Comparator.comparingDouble(Node::rank));
    private final Map<BlockPos,Double> costs=new HashMap<>();
    private int visited, directSection;
    private boolean started, done;
    private List<Vec3> course=List.of();

    ElytraCorridor(Vec3 start,BlockPos feet) {
        this.start=start;
        target=feet;
        end=point(feet);
        root=BlockPos.containing(start);
    }

    static Vec3 point(BlockPos feet) { return Vec3.atBottomCenterOf(feet).add(0,.18,0); }

    boolean tick(ElytraAirspace air) {
        if (done) return true;
        long deadline=System.nanoTime()+1_600_000L;
        if (!started) {
            // Sweep short pieces so a long diagonal never scans its whole enclosing cuboid.
            int sections=Math.max(1,(int)Math.ceil(start.distanceTo(end)/4));
            while (directSection<sections) {
                var from=start.lerp(end,(double)directSection/sections);
                var to=start.lerp(end,(double)(directSection+1)/sections);
                if (!air.clear(from,to)) break;
                directSection++;
                if (System.nanoTime()>=deadline) return false;
            }
            started=true;
            if (directSection==sections) {
                if (sections<=24) course=List.of(start,end);
                else {
                    var points=new ArrayList<Vec3>(sections+1);
                    for (int i=0;i<=sections;i++) points.add(start.lerp(end,(double)i/sections));
                    course=List.copyOf(points);
                }
                return done=true;
            }
            if (!air.clear(start,point(root))) return done=true;
            open.add(new Node(root,null,0,root.distSqr(target)));
            costs.put(root,0.0);
        }
        do {
            var node=open.poll();
            if (node==null || ++visited>SEARCH_LIMIT) return done=true;
            if (node.cost()>costs.get(node.pos())) continue;
            if (node.pos().equals(target)) {
                course=route(node);
                return done=true;
            }
            for (int x=-1;x<=1;x++) for (int y=-1;y<=1;y++) for (int z=-1;z<=1;z++) {
                if (x==0 && y==0 && z==0) continue;
                var next=node.pos().offset(x,y,z);
                if (!within(next)) continue;
                double cost=node.cost()+Math.sqrt(x*x+y*y+z*z)+Math.abs(y)*.18;
                if (cost>=costs.getOrDefault(next,Double.POSITIVE_INFINITY) || !air.clear(point(node.pos()),point(next))) continue;
                costs.put(next,cost);
                open.add(new Node(next,node,cost,cost+1.35*Math.sqrt(next.distSqr(target))));
            }
        } while (System.nanoTime()<deadline);
        return false;
    }

    private boolean within(BlockPos pos) {
        return between(pos.getX(),root.getX(),target.getX(),10)
                && between(pos.getY(),root.getY(),target.getY(),8)
                && between(pos.getZ(),root.getZ(),target.getZ(),10);
    }

    private static boolean between(int value,int a,int b,int margin) {
        return value>=Math.min(a,b)-margin && value<=Math.max(a,b)+margin;
    }

    private List<Vec3> route(Node node) {
        var points=new ArrayList<Vec3>();
        for (var step=node;step.parent()!=null;step=step.parent()) points.add(point(step.pos()));
        if (point(root).distanceToSqr(start)>.01) points.add(point(root));
        points.add(start);
        return List.copyOf(points.reversed());
    }

    List<Vec3> course() { return course; }
    int visited() { return visited; }
}
