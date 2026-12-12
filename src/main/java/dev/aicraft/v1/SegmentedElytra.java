package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Resolves intermediate landing sites one at a time, keeping the flight budget across landings. */
final class SegmentedElytra implements Work {
    private static final int NOMINAL_LEG=1800;
    private static final int[] SIDE_OFFSETS={0,112,-112,224,-224,0,112,-112};
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos goal;
    private final int budget;
    private final RouteChunkWindow window;
    private final Set<BlockPos> tried=new HashSet<>();
    private final List<Map<String,Object>> segments=new ArrayList<>();
    private final List<BlockPos> landings=new ArrayList<>();
    private RollingElytra active;
    private BlockPos target, probe;
    private Set<ChunkPos> chunks;
    private int rockets, attempts, waited;

    SegmentedElytra(RobotBody body,BlockPos goal,int rockets) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        this.goal=goal;
        this.rockets=budget=rockets;
        window=new RouteChunkWindow(world);
    }

    private static int legs(double distance) {
        return distance<=TravelWork.MAX_ROLLING_FLIGHT?1:(int)Math.ceil(distance/NOMINAL_LEG);
    }

    /** Expected open-air expenditure only. Preflight and every relay still require reserve(). */
    static int expected(double distance,double ascent) {
        int legs=legs(distance);
        int cruise=Math.max(1,(int)Math.ceil(distance/legs/350.0));
        int climb=(int)Math.ceil(Math.max(0,ascent/legs-12)/25);
        return Math.min(reserve(distance,ascent),legs*(cruise+climb));
    }

    static int reserve(double distance,double ascent) {
        int legs=legs(distance);
        return legs*Math.max(1,TravelWork.rocketReserve(distance/legs,ascent/legs));
    }

    int rocketsRemaining() { return active==null?rockets:active.rocketsRemaining(); }
    List<BlockPos> landings() { return List.copyOf(landings); }

    @Override public Receipt tick() {
        if (body.player()!=actor || actor.level()!=world) return finish("BODY_CHANGED");
        if (active!=null) return fly();
        var delta=Vec3.atBottomCenterOf(goal).subtract(actor.position());
        if (delta.length()<=TravelWork.MAX_ROLLING_FLIGHT) {
            start(goal);
            return null;
        }
        String fuel=FlightRockets.shortfall(FlightRockets.stock(actor),rockets,reserve(delta.length(),delta.y));
        if (fuel!=null) return finish(fuel);
        if (probe==null && !selectProbe()) return finish("FLIGHT_NO_SAFE_RELAY");
        if (!window.update(chunks,8)) {
            if (++waited>=160) stopProbe();
            return null;
        }
        var relay=findRelay();
        if (relay==null) {
            stopProbe();
            return null;
        }
        tried.add(relay);
        start(relay);
        return null;
    }

    private void start(BlockPos landing) {
        target=landing;
        active=new RollingElytra(body,landing,rockets);
    }

    private Receipt fly() {
        var result=active.tick();
        if (result==null) return null;
        rockets=active.rocketsRemaining();
        active.cancel();
        window.close();
        if (target.equals(goal) && segments.isEmpty()) return result;
        boolean arrived=result.state().equals("verified");
        segments.add(Map.of("destination",WorldAccess.coords(target),"feet",WorldAccess.coords(actor.blockPosition()),
                "code",result.code(),"flight",result.evidence()));
        active=null;
        if (target.equals(goal)) return arrived?Receipt.verified(progress()):finish(result.code());
        stopProbe();
        if (arrived) {
            landings.add(target);
            attempts=0;
            tried.clear();
            return null;
        }
        if (!actor.onGround() || Set.of("TAKEOFF_OVERHEAD_BLOCKED","FLIGHT_ROCKET_BUDGET_SHORT",
                "FLIGHT_ROCKET_STOCK_SHORT","NEED_USABLE_ELYTRA_EQUIPPED").contains(result.code()))
            return finish(result.code());
        return null;
    }

    private boolean selectProbe() {
        if (attempts>=SIDE_OFFSETS.length) return false;
        var start=actor.position();
        var delta=Vec3.atBottomCenterOf(goal).subtract(start);
        var direction=delta.multiply(1,0,1).normalize();
        var side=new Vec3(-direction.z,0,direction.x);
        double along=delta.horizontalDistance()/legs(delta.length());
        if (attempts>=5) along-=220;
        probe=BlockPos.containing(start.add(direction.scale(along)).add(side.scale(SIDE_OFFSETS[attempts++])));
        chunks=new LinkedHashSet<>();
        RouteChunkWindow.area(chunks,probe,2);
        return true;
    }

    private BlockPos findRelay() {
        BlockPos best=null;
        double bestScore=Double.POSITIVE_INFINITY;
        var start=actor.position();
        var destination=Vec3.atBottomCenterOf(goal);
        double total=start.distanceTo(destination);
        int supply=Math.min(rockets,FlightRockets.stock(actor).availableTotal());
        for (int dx=-24;dx<=24;dx+=3) for (int dz=-24;dz<=24;dz+=3) {
            var column=probe.offset(dx,0,dz);
            var chunk=world.getChunkSource().getChunkNow(column.getX()>>4,column.getZ()>>4);
            if (chunk==null) continue;
            int top=chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,column.getX()&15,column.getZ()&15);
            var landing=column.atY(top+1);
            if (!world.getWorldBorder().isWithinBounds(landing) || tried.contains(landing) || !SafeExcavation.safeStanding(world,actor,landing)
                    || !ExcavationPassages.surface(world,landing)) continue;
            var point=Vec3.atBottomCenterOf(landing);
            double length=start.distanceTo(point), remaining=point.distanceTo(destination);
            if (length>TravelWork.MAX_ROLLING_FLIGHT-24 || remaining>total-128
                    || reserve(length,point.y-start.y)+reserve(remaining,destination.y-point.y)>supply) continue;
            var direction=point.subtract(start).multiply(1,0,1).normalize();
            var runway=RollingElytra.runway(actor,landing,direction);
            if (runway==null) continue;
            double score=Math.hypot(dx,dz)-2*Math.sqrt(runway.distSqr(landing));
            if (score<bestScore) {
                best=landing;
                bestScore=score;
            }
        }
        return best;
    }

    private void stopProbe() {
        window.close();
        probe=null;
        waited=0;
    }

    private Receipt finish(String code) {
        return segments.isEmpty()?Receipt.blocked(code,progress()):Receipt.partial(code,progress());
    }

    @Override public Object progress() {
        if (active!=null && segments.isEmpty() && target.equals(goal)) return active.progress();
        var result=new LinkedHashMap<String,Object>();
        result.put("mode","segmented");
        result.put("segments",List.copyOf(segments));
        result.put("landings",landings.stream().map(WorldAccess::coords).toList());
        if (active!=null) result.put("flight",active.progress());
        if (probe!=null) result.put("relayProbe",WorldAccess.coords(probe));
        FlightRockets.report(result,actor,budget,rocketsRemaining());
        return result;
    }

    @Override public void cancel() {
        if (active!=null) active.cancel();
        window.close();
    }
}
