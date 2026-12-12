package dev.aicraft.v1;

import dev.aicraft.v1.mixin.GatewayExit;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Actual entrance blocks and provisional, directional outlets. Never generate a gateway exit during planning. */
final class EndPortals {
    private final ServerPlayer actor;
    private final ServerLevel end;
    private record Region(RouteChunkWindow window,Set<ChunkPos> chunks) {}
    private record ChunkRead(ServerLevel world,ChunkPos pos) {}
    private final Map<ServerLevel,Region> regions=new java.util.LinkedHashMap<>();
    private final java.util.ArrayDeque<ChunkRead> reads=new java.util.ArrayDeque<>();
    private final Map<ServerLevel,Set<BlockPos>> usedPortals=new java.util.HashMap<>();
    private int waited;
    private boolean scanning,done;
    private boolean transitProbe,hubOnly;
    private final Set<ChunkPos> hubStations=new LinkedHashSet<>();

    EndPortals(ServerPlayer actor,RouteBook.Point goal,java.util.Collection<RouteBook.Point> known) {
        this.actor=actor;
        var server=actor.level().getServer();
        end=server.getLevel(Level.END);
        done=end==null;
        if (done) return;
        transitProbe=actor.level()!=end && !goal.dimension().equals("minecraft:the_end");
        if (transitProbe && goal.dimension().equals(WorldAccess.dimension(actor.level()))
                && actor.blockPosition().distSqr(goal.pos())<96*96) { done=true; return; }
        known.stream().filter(p->p.portal()!=null && p.dimension().equals("minecraft:the_end"))
                .sorted(Comparator.comparingDouble(p->p.pos().distSqr(ServerLevel.END_SPAWN_POINT)))
                .limit(12).forEach(p->RouteChunkWindow.area(hubStations,p.portal(),0));
        known.stream().filter(p->p.portal()!=null && (!transitProbe || !p.dimension().equals("minecraft:the_end")))
                .sorted(Comparator.comparingDouble(p->Math.min(p.pos().distSqr(actor.blockPosition()),p.pos().distSqr(goal.pos()))))
                .limit(16).forEach(p->{
                    var world=MachineFiles.level(server,p.dimension());
                    if (world!=null) RouteChunkWindow.area(region(world),p.portal(),0);
                });
        if (transitProbe) return;
        requestHub();
        if (goal.dimension().equals("minecraft:the_end")) RouteChunkWindow.area(region(end),goal.pos(),1);
    }

    private void requestHub() {
        var requested=region(end);
        requested.addAll(hubStations);
        RouteChunkWindow.area(requested,BlockPos.ZERO,1);
        RouteChunkWindow.area(requested,ServerLevel.END_SPAWN_POINT,1);
        // These are search hints for vanilla structures. An active portal can be at any surveyed coordinate.
        for (int i=0;i<20;i++) {
            double angle=i*Math.PI/10;
            var site=BlockPos.containing(96*Math.cos(angle),75,96*Math.sin(angle));
            for (int x:new int[]{-1,1}) for (int z:new int[]{-1,1})
                RouteChunkWindow.area(requested,site.offset(x,0,z),0);
        }
    }

    private Set<ChunkPos> region(ServerLevel world) {
        return regions.computeIfAbsent(world,w->new Region(new RouteChunkWindow(w),new LinkedHashSet<>())).chunks();
    }

    boolean tick(Map<String,RouteBook.Point> points,List<RouteBook.Edge> edges) {
        if (done) return true;
        if (!scanning) {
            boolean ready=true;
            for (var region:regions.values()) ready &= region.window().update(region.chunks(),4);
            if (!ready && ++waited<120) return false;
            // Inspect the character's surroundings without acquiring additional tickets.
            if (!hubOnly) RouteChunkWindow.area(region(actor.level()),actor.blockPosition(),6);
            regions.forEach((world,region)->region.chunks().forEach(chunk->reads.add(new ChunkRead(world,chunk))));
            scanning=true;
        }
        long deadline=System.nanoTime()+2_000_000L;
        for (int i=0;i<(transitProbe?48:8) && !reads.isEmpty();i++) {
            var read=reads.removeFirst();
            scan(read.world(),Set.of(read.pos()),points,edges);
            if (System.nanoTime()>=deadline) break;
        }
        if (!reads.isEmpty()) return false;
        close();
        if (transitProbe && edges.stream().anyMatch(e->e.mode().equals("end"))) {
            regions.clear();
            transitProbe=false;
            hubOnly=true;
            scanning=false;
            waited=0;
            requestHub();
            return false;
        }
        return done=true;
    }

    void scan(ServerLevel world,Set<ChunkPos> area,Map<String,RouteBook.Point> points,List<RouteBook.Edge> edges) {
        if (done) return;
        var portals=new java.util.ArrayList<BlockPos>();
        for (var pos:area) {
            var chunk=world.getChunkSource().getChunkNow(pos.x(),pos.z());
            if (chunk==null) continue;
            for (var at:chunk.getBlockEntitiesPos()) {
                var state=chunk.getBlockState(at);
                if (state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)) portals.add(at.immutable());
            }
        }
        portals.sort(Comparator.comparingDouble(actor.blockPosition()::distSqr));
        var used=usedPortals.computeIfAbsent(world,ignored->new LinkedHashSet<>());
        for (var portal:portals) {
            var entity=world.getBlockEntity(portal);
            boolean gateway=entity instanceof TheEndGatewayBlockEntity;
            if (!gateway && used.stream().anyMatch(p -> p.getY()==portal.getY() && p.distSqr(portal)<=8)) continue;
            boolean pearl=gateway && !WorldAccess.standable(world,actor,portal);
            if (gateway && !pearl) pearl=!world.noCollision(actor,actor.getDimensions(net.minecraft.world.entity.Pose.STANDING)
                    .makeBoundingBox(Vec3.atBottomCenterOf(portal)));
            var stand=stand(world,actor,portal,pearl);
            if (stand==null) continue;
            BlockPos landing;
            String dimension;
            if (gateway) {
                if (world!=end) continue;
                landing=((GatewayExit)entity).aicraft$exitPortal();
                if (landing==null) {
                    var heading=new Vec3(portal.getX(),0,portal.getZ());
                    if (heading.length()<1 || heading.length()>128) continue;
                    landing=BlockPos.containing(heading.normalize().scale(1024)).atY(portal.getY());
                }
                dimension=WorldAccess.dimension(end);
            } else if (world==end) {
                var config=actor.getRespawnConfig();
                var spawn=config==null?world.getRespawnData():config.respawnData();
                dimension=spawn.dimension().identifier().toString();
                landing=spawn.pos();
            } else {
                dimension=WorldAccess.dimension(end);
                landing=ServerLevel.END_SPAWN_POINT.below();
            }
            if (!gateway) used.add(portal);
            var entry=entry(world,portal,stand);
            var outlet=arrival(dimension,landing);
            points.putIfAbsent(entry.id(),entry);
            points.putIfAbsent(outlet.id(),outlet);
            edges.add(new RouteBook.Edge(entry.id(),outlet.id(),gateway?(pearl?"gateway_pearl":"gateway"):"end",60,false));
        }
    }

    static BlockPos stand(ServerLevel world,ServerPlayer actor,BlockPos portal,boolean pearl) {
        var aim=Vec3.atCenterOf(portal);
        BlockPos best=null;
        double score=Double.POSITIVE_INFINITY;
        for (var pos:BlockPos.betweenClosed(portal.offset(-4,-3,-4),portal.offset(4,2,4))) {
            if (pos.below().equals(portal) || !PortalCrossing.safe(world,actor,pos)) continue;
            var eye=Vec3.atBottomCenterOf(pos).add(0,actor.getEyeHeight(),0);
            double distance=eye.distanceToSqr(aim);
            if (pearl && (distance>16 || !clear(world,actor,eye,aim))) continue;
            if (!pearl && (pos.distSqr(portal)>5 || Math.abs(pos.getY()-portal.getY())>1)) continue;
            double cost=distance+Math.min(1,Math.sqrt(actor.blockPosition().distSqr(pos))*.01);
            if (cost<score) { score=cost; best=pos.immutable(); }
        }
        return best;
    }

    static boolean clear(ServerLevel world,ServerPlayer actor,Vec3 eye,Vec3 aim) {
        return WorldAccess.loadedRay(world,eye,aim) && world.clip(new ClipContext(eye,aim,ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,actor)).getType()==HitResult.Type.MISS;
    }

    static RouteBook.Point entry(ServerLevel world,BlockPos portal,BlockPos stand) {
        var dim=WorldAccess.dimension(world);
        return new RouteBook.Point(id("@portal/",dim,portal),dim,WorldAccess.coords(stand),WorldAccess.coords(portal),"");
    }
    static RouteBook.Point arrival(String dimension,BlockPos feet) {
        return new RouteBook.Point(id("@arrival/",dimension,feet),dimension,WorldAccess.coords(feet),null,"");
    }
    private static String id(String prefix,String dim,BlockPos pos) {
        return prefix+dim+"/"+pos.getX()+","+pos.getY()+","+pos.getZ();
    }
    void close() { regions.values().forEach(region->region.window().close()); }
}
