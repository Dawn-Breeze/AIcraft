package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** One takeoff, a moving window of chunks, and the final walk from the actual touchdown. */
final class RollingElytra implements Work {
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos goal;
    private final int rockets;
    private final ElytraTakeoff takeoff;
    private final RouteChunkWindow window;
    private TravelWork active;
    private Navigation walking;
    private BlockPos runway, touchdown;
    private Vec3 aim, departure;
    private Object flightResult;
    private int waited, holdTicks, glideStarts, glidingTicks, spent;
    private boolean holding, wasGliding, walked;

    RollingElytra(RobotBody body, BlockPos goal, int rockets) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        this.goal=goal;
        this.rockets=rockets;
        takeoff=new ElytraTakeoff(body,goal);
        window=new RouteChunkWindow(world);
    }

    @Override public Receipt tick() {
        if (body.player()!=actor || actor.level()!=world) return stop("BODY_CHANGED");
        if (walking!=null) {
            var result=walking.tick();
            if (result==null) return null;
            walked=result.state().equals("verified") && !touchdown.equals(actor.blockPosition());
            return result.state().equals("verified") && goal.equals(actor.blockPosition()) && actor.onGround()
                    ? Receipt.verified(progress()) : stop(result.code());
        }
        if (world.isOutsideBuildHeight(goal) || !world.getWorldBorder().isWithinBounds(goal)) return stop("TARGET_OUTSIDE_WORLD");
        var position=actor.position();
        var delta=Vec3.atBottomCenterOf(runway==null?goal:runway).subtract(position).multiply(1,0,1);
        var heading=delta.normalize();
        var requested=new LinkedHashSet<ChunkPos>();
        RouteChunkWindow.area(requested,goal,2);
        double lookAhead=Math.min(144,delta.horizontalDistance()+24);
        RouteChunkWindow.strip(requested,position.subtract(heading.scale(20)),position.add(heading.scale(lookAhead)),24);
        if (actor.isFallFlying()) {
            var velocity=actor.getDeltaMovement().multiply(1,0,1).normalize();
            RouteChunkWindow.strip(requested,position,position.add(velocity.scale(48)),16);
        }
        boolean ready=window.update(requested,8);
        if (active==null) {
            if (!ready) return ++waited>=200 ? stop("FLIGHT_WINDOW_LOAD_TIMEOUT") : null;
            if (runway==null) runway=runway(actor,goal,heading);
            if (runway==null) return stop("NO_SAFE_LANDING_WITH_GROUND_APPROACH");
            if (!body.flightGear().available(body,8)) return stop("NEED_USABLE_ELYTRA_EQUIPPED");
            String fuel=FlightRockets.shortfall(FlightRockets.stock(actor),rockets-spent,1);
            if (fuel!=null) return stop(fuel);
            String departureStatus=takeoff.tick();
            if (departureStatus==null) return null;
            if (!departureStatus.equals("OK")) return stop(departureStatus);
            departure=actor.position();
            waited=0;
            active=new TravelWork(body,runway,"elytra",2,rockets-spent).rolling(this).finishOnFoot();
        }
        boolean gliding=actor.isFallFlying();
        if (gliding && !wasGliding) glideStarts++;
        if (gliding) glidingTicks++;
        wasGliding=gliding;
        chooseCruise(position,heading,delta.horizontalDistance());
        var result=active.tick();
        if (result==null) return null;
        flightResult=result.evidence();
        if (!result.state().equals("verified")) {
            if (!active.takeoffFailed(result.code())) return stop(result.code());
            spent+=active.rocketsUsed();
            active.cancel();
            active=null;
            runway=null;
            wasGliding=false;
            takeoff.reject(result.code());
            return null;
        }
        touchdown=active.touchdown();
        if (goal.equals(actor.blockPosition()) && actor.onGround()) return Receipt.verified(progress());
        walking=new Navigation(body,goal,Navigation.Mode.FEET,null).traversalOnly();
        return null;
    }

    static BlockPos runway(ServerPlayer actor,BlockPos goal,Vec3 heading) {
        if (!PortalCrossing.safe(actor,goal)) return null;
        var center=Vec3.atBottomCenterOf(goal);
        for (int ahead : new int[]{16,12,8,4,0}) {
            var candidate=BlockPos.containing(center.subtract(heading.scale(ahead)));
            boolean clear=true;
            var from=Vec3.atBottomCenterOf(candidate);
            for (int i=0;i<=ahead;i++) {
                if (!PortalCrossing.safe(actor,BlockPos.containing(from.lerp(center,i/(double)Math.max(1,ahead))))) {
                    clear=false;
                    break;
                }
            }
            if (clear) return candidate;
        }
        return null;
    }

    String launchStatus() {
        if (!actor.onGround() || !PortalCrossing.safe(actor,actor.blockPosition())) return "FLIGHT_START_NOT_STANDABLE";
        if (!body.flightGear().available(body,8))
            return "NEED_USABLE_ELYTRA_EQUIPPED";
        double distance=departure.distanceTo(Vec3.atBottomCenterOf(runway));
        if (distance<12 || distance>TravelWork.MAX_ROLLING_FLIGHT) return "OUTSIDE_OPEN_FLIGHT_RANGE";
        String fuel=FlightRockets.shortfall(FlightRockets.stock(actor),rockets-spent,
                Math.max(1,TravelWork.rocketReserve(distance,runway.getY()-departure.y)));
        if (fuel!=null) return fuel;
        if (!world.noCollision(actor,actor.getBoundingBox().move(0,1,0))) return "TAKEOFF_OVERHEAD_BLOCKED";
        return "OPEN_CORRIDOR_AVAILABLE";
    }

    private void chooseCruise(Vec3 position, Vec3 heading, double distance) {
        var ahead=position.add(heading.scale(Math.min(52,distance)));
        holding=!FlightChunkLease.loadedLine(world,position,ahead);
        holdTicks=holding?holdTicks+1:0;
        if (distance<82 && !holding) {
            aim=null;
            return;
        }
        if (holding) ahead=position.add(heading.yRot(.85f).scale(16));
        // Taper the reference into the existing approach instead of requesting one last climb.
        int y=runway.getY()+(int)Math.min(26,10+Math.max(0,distance-82)*.16);
        for (int i=0;i<=6;i++) {
            var p=BlockPos.containing(position.lerp(ahead,i/6.0));
            var chunk=world.getChunkSource().getChunkNow(p.getX()>>4,p.getZ()>>4);
            if (chunk!=null) y=Math.max(y,chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,p.getX()&15,p.getZ()&15)
                    +(distance<120?11:18));
        }
        aim=new Vec3(ahead.x,Math.min(world.getMaxY()+48,y),ahead.z);
    }

    Vec3 cruiseAim() { return aim; }
    boolean holding() { return holding; }
    int holdTicks() { return holdTicks; }
    int rocketsRemaining() { return rockets-spent-(active==null?0:active.rocketsUsed()); }

    private Receipt stop(String code) { return glideStarts==0 ? Receipt.blocked(code,progress()) : Receipt.partial(code,progress()); }

    @Override public Map<String,Object> progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("mode","rolling");
        result.put("window",window.progress());
        result.put("glideStarts",glideStarts);
        result.put("glidingTicks",glidingTicks);
        result.put("groundApproach",walked);
        result.put("takeoff",takeoff.progress());
        FlightRockets.report(result,actor,rockets,rocketsRemaining());
        if (runway!=null) result.put("runway",WorldAccess.coords(runway));
        if (touchdown!=null) {
            result.put("touchdown",WorldAccess.coords(touchdown));
            result.put("airDistance",(int)departure.subtract(Vec3.atBottomCenterOf(touchdown)).horizontalDistance());
        }
        if (flightResult!=null) result.put("flight",flightResult);
        else if (active!=null) result.put("flight",active.progress());
        return result;
    }

    @Override public boolean yieldForDefense() { return active==null?takeoff.yieldForDefense():walking!=null && walking.yieldForDefense(); }
    @Override public void cancel() {
        if (active!=null) active.cancel();
        if (walking!=null) walking.cancel();
        takeoff.cancel();
        window.close();
    }
}
