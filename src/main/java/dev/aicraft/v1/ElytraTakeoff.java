package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;

/** Finds a nearby walkable takeoff under a clear vertical launch column. */
final class ElytraTakeoff {
    private static final int MAX_ATTEMPTS=4, WALK_TIMEOUT=200;
    static final int CLIMB_HEIGHT=12;
    private static final int CLEARANCE_HEIGHT=22;
    private static final int[] HEIGHTS={0,1,-1,2,-2,3,-3,4,-4,5,-5,6,-6,8};
    record Site(BlockPos feet) {}

    private final RobotBody body;
    private final BlockPos start, destination;
    private final Set<BlockPos> rejected=new HashSet<>();
    private final List<Map<String,Object>> failures=new ArrayList<>();
    private Navigation walking;
    private Site site;
    private int attempts, elapsed;

    ElytraTakeoff(RobotBody body,BlockPos destination) {
        this.body=body;
        this.destination=destination;
        start=body.player().blockPosition().immutable();
    }

    String tick() {
        var actor=body.player();
        if (walking!=null) {
            var result=walking.tick();
            if (result==null && ++elapsed<WALK_TIMEOUT) return null;
            walking.cancel();
            walking=null;
            var arrived=actor.onGround() && actor.blockPosition().equals(site.feet())
                    ? at(actor,actor.position()) : null;
            if (result!=null && result.state().equals("verified") && arrived!=null) {
                site=arrived;
                return "OK";
            }
            reject(result==null?"TAKEOFF_WALK_TIMEOUT":result.state().equals("verified")?"TAKEOFF_SITE_CHANGED":result.code());
        }
        if (site!=null && actor.blockPosition().equals(site.feet())) return "OK";
        if (site!=null) site=null;
        if (attempts>=MAX_ATTEMPTS) return "NO_SAFE_TAKEOFF_SITE";
        if (!actor.onGround()) return "FLIGHT_START_NOT_STANDABLE";
        if (!excluded(actor.blockPosition())) site=at(actor,actor.position());
        if (site!=null) {
            attempts++;
            return "OK";
        }
        site=find(actor);
        if (site==null) return "NO_SAFE_TAKEOFF_SITE";
        attempts++;
        elapsed=0;
        walking=new Navigation(body,site.feet(),Navigation.Mode.FEET,null).traversalOnly();
        return null;
    }

    private Site find(ServerPlayer actor) {
        var direction=horizontalHeading(Vec3.atBottomCenterOf(start),destination);
        for (int maxRise : new int[]{2,8}) {
            for (int radius : new int[]{2,4,7,11,16,22}) {
                var columns=new LinkedHashSet<BlockPos>();
                for (int angle=0;angle<360;angle+=45)
                    columns.add(BlockPos.containing(Vec3.atBottomCenterOf(start).add(direction.yRot((float)Math.toRadians(angle)).scale(radius))));
                for (var column : columns) for (int height : HEIGHTS) {
                    int rise=Math.abs(height);
                    if (rise>maxRise || maxRise>2 && rise<=2) continue;
                    var feet=column.above(height);
                    if (feet.equals(actor.blockPosition()) || excluded(feet)) continue;
                    var candidate=at(actor,Vec3.atBottomCenterOf(feet));
                    if (candidate!=null) return candidate;
                }
            }
        }
        return null;
    }

    private boolean excluded(BlockPos feet) {
        return rejected.stream().anyMatch(pos -> pos.distSqr(feet)<=4);
    }

    void reject(String reason) {
        if (site==null) return;
        failures.add(Map.of("feet",WorldAccess.coords(site.feet()),"code",reason));
        rejected.add(site.feet());
        site=null;
    }

    boolean yieldForDefense() {
        if (walking!=null) {
            walking.cancel();
            walking=null;
            site=null;
            attempts--;
        }
        return true;
    }

    void cancel() { if (walking!=null) walking.cancel(); }

    Map<String,Object> progress() {
        return Map.of("from",WorldAccess.coords(start),"feet",site==null?List.of():WorldAccess.coords(site.feet()),
                "approaching",walking!=null,"attempts",attempts,"failedSites",List.copyOf(failures));
    }

    static boolean clearColumn(ServerPlayer actor,Vec3 start) {
        var world=actor.level();
        var feet=BlockPos.containing(start);
        if (world.isOutsideBuildHeight(feet) || !world.getWorldBorder().isWithinBounds(feet)
                || !PortalCrossing.safe(actor,feet)) return false;
        var standing=actor.getDimensions(Pose.STANDING).makeBoundingBox(start);
        if (!world.noCollision(actor,standing.expandTowards(0,1.1,0))) return false;
        var glide=actor.getDimensions(Pose.FALL_FLYING).makeBoundingBox(start.add(0,.55,0));
        var column=glide.inflate(.15,0,.15).expandTowards(0,CLEARANCE_HEIGHT,0);
        return FlightChunkLease.loadedLine(world,new Vec3(column.minX,column.minY,column.minZ),
                new Vec3(column.maxX,column.maxY,column.maxZ)) && world.noCollision(actor,column);
    }

    private static Site at(ServerPlayer actor,Vec3 start) {
        return clearColumn(actor,start)?new Site(BlockPos.containing(start)):null;
    }

    private static Vec3 horizontalHeading(Vec3 start,BlockPos destination) {
        var delta=Vec3.atBottomCenterOf(destination).subtract(start).multiply(1,0,1);
        return delta.lengthSqr()<.01?new Vec3(1,0,0):delta.normalize();
    }

}
