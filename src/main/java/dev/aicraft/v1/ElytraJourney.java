package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Prepares an explicit direct flight, with short landing relays as a fallback. */
final class ElytraJourney implements Work {
    private final RobotBody body;
    private final BlockPos goal;
    private final int radius, rocketBudget;
    private final Set<BlockPos> tried=new HashSet<>();
    private final List<Map<String,Object>> legs=new ArrayList<>();
    private List<BlockPos> candidates=List.of();
    private TravelWork active;
    private FlightChunkLease corridor;
    private BlockPos intended;
    private boolean finalLeg;
    private boolean corridorReady;
    private int rockets, candidateIndex, steps;
    private int loadingTicks;
    private int movedBeforeFlight;
    private String directStatus="";
    private RollingElytra rolling;
    private ElytraTakeoff takeoff;
    private PrecisionElytra precision;
    private Object precisionEvidence;
    private boolean precisionTried;
    private int precisionWait;

    ElytraJourney(RobotBody body,BlockPos goal,int radius,int rockets) {
        this.body=body;
        this.goal=goal;
        this.radius=radius;
        this.rockets=rockets;
        this.rocketBudget=rockets;
    }
    ElytraJourney continuous() {
        rolling=new RollingElytra(body,goal,rockets);
        return this;
    }
    int rocketsRemaining() {
        if (precision!=null) return rockets-precision.rocketsUsed();
        return rolling==null?rockets-(active==null?0:active.rocketsUsed()):rolling.rocketsRemaining();
    }

    @Override public Receipt tick() {
        var actor=body.player();
        if (!precisionTried && rolling==null) {
            if (PrecisionElytra.inRange(body,goal,rockets) && ++precisionWait<=12
                    && (PrecisionElytra.awaitingFooting(actor) || WorldAccess.state(actor.level(),goal)==null)) return null;
            precisionTried=true;
            precision=PrecisionElytra.local(body,goal,radius,rockets,true);
        }
        if (precision!=null) {
            var result=precision.tick();
            if (result==null) return null;
            boolean launched=precision.launched();
            precisionEvidence=result.evidence();
            rockets-=precision.rocketsUsed();
            precision.cancel();
            precision=null;
            if (result.state().equals("verified")) return Receipt.verified(progress());
            if (launched || !actor.onGround()) return Receipt.partial(result.code(),progress());
        }
        if (rolling==null && steps==0 && active==null) {
            double distance=actor.position().distanceTo(Vec3.atBottomCenterOf(goal));
            if (distance<12 && takeoff==null) return finish("OUTSIDE_OPEN_FLIGHT_RANGE");
            if (distance>TravelWork.MAX_DIRECT_FLIGHT && takeoff==null) continuous();
        }
        if (rolling!=null) return rolling.tick();
        if (active!=null) {
            var result=active.tick();
            if (result==null) return null;
            rockets-=active.rocketsUsed();
            legs.add(Map.of("target",WorldAccess.coords(intended),"result",result.code(),
                    "feet",WorldAccess.coords(actor.blockPosition()),"rockets",active.rocketsUsed(),
                    "flight",result.evidence()));
            boolean retry=takeoff!=null && active.takeoffFailed(result.code());
            active.cancel();
            active=null;
            if (finalLeg && result.state().equals("verified")) return Receipt.verified(progress());
            if (result.code().equals("EFFECT_UNCONFIRMED") || !actor.onGround())
                return Receipt.partial(result.code(),progress());
            if (retry) {
                takeoff.reject(result.code());
                resetCorridor();
                return null;
            }
            if (finalLeg) return Receipt.partial(result.code(),progress());
            takeoff=null;
            resetCorridor();
            return null;
        }
        if (actor.onGround() && body.flightGear().available(body,4)
                && FlightRockets.shortfall(FlightRockets.stock(actor),rockets,1)==null) {
            if (takeoff==null) takeoff=new ElytraTakeoff(body,goal);
            String departureStatus=takeoff.tick();
            if (departureStatus==null) return null;
            if (!departureStatus.equals("OK")) return finish(departureStatus);
        }
        if (corridor!=null && !corridorReady) {
            if (!actor.onGround()) return finish("FLIGHT_START_CHANGED_WHILE_LOADING");
            if (!corridor.startsNear(actor.position())) {
                resetCorridor();
                if (++movedBeforeFlight>2) return finish("FLIGHT_START_CHANGED_WHILE_LOADING");
                return null;
            }
            if (!corridor.tick()) return ++loadingTicks>=240 ? finish("FLIGHT_CORRIDOR_LOAD_TIMEOUT") : null;
            corridorReady=true;
            directStatus="";
        }
        if (steps>=4) return finish("FLIGHT_RELAY_LIMIT");
        if (directStatus.isEmpty()) {
            var direct=flight(goal,radius);
            directStatus=direct.previewFlight();
            double distance=actor.position().distanceTo(Vec3.atBottomCenterOf(goal));
            boolean unknown=Set.of("FLIGHT_TARGET_UNLOADED","FLIGHT_LANDING_UNLOADED","FLIGHT_CORRIDOR_UNLOADED").contains(directStatus);
            if (corridor==null && actor.onGround() && distance>=12 && distance<=TravelWork.MAX_DIRECT_FLIGHT
                    && (unknown || distance>160 && directStatus.equals("OPEN_CORRIDOR_AVAILABLE"))) {
                corridor=new FlightChunkLease(actor.level(),actor.position(),goal);
                if (!corridor.withinLimit()) return finish("FLIGHT_CORRIDOR_CHUNK_BUDGET");
                return null;
            }
            if (directStatus.equals("OPEN_CORRIDOR_AVAILABLE")) {
                start(direct,goal,true);
                return null;
            }
            if (takeoff!=null && Set.of("TAKEOFF_OVERHEAD_BLOCKED","NO_SAFE_TAKEOFF_SITE").contains(directStatus)) {
                takeoff.reject(directStatus);
                resetCorridor();
                return null;
            }
            if (corridorReady) return finish(directStatus);
            if (!Set.of("FLIGHT_TARGET_UNLOADED","FLIGHT_LANDING_UNLOADED","FLIGHT_CORRIDOR_UNLOADED",
                    "FLIGHT_CORRIDOR_BLOCKED","OUTSIDE_OPEN_FLIGHT_RANGE").contains(directStatus)) return finish(directStatus);
            if (!actor.onGround() || actor.blockPosition().distSqr(goal)<12*12) return finish(directStatus);
            candidates=relayCandidates();
        }
        if (candidateIndex>=candidates.size()) return finish("FLIGHT_NO_SAFE_RELAY");
        var waypoint=candidates.get(candidateIndex++);
        var relay=flight(waypoint,2);
        if (relay.previewFlight().equals("OPEN_CORRIDOR_AVAILABLE")) start(relay,waypoint,false);
        return null;
    }

    private TravelWork flight(BlockPos target,int radius) {
        return new TravelWork(body,target,"elytra",radius,rockets).finishOnFoot();
    }

    private void resetCorridor() {
        if (corridor!=null) corridor.release();
        corridor=null;
        corridorReady=false;
        loadingTicks=0;
        candidates=List.of();
        candidateIndex=0;
        directStatus="";
    }

    private void start(TravelWork flight,BlockPos target,boolean end) {
        active=flight;
        intended=target;
        finalLeg=end;
        tried.add(target);
        steps++;
    }

    private List<BlockPos> relayCandidates() {
        var actor=body.player();
        var world=actor.level();
        var feet=actor.blockPosition();
        var forward=Vec3.atCenterOf(goal).subtract(actor.position()).multiply(1,0,1).normalize();
        var side=new Vec3(-forward.z,0,forward.x);
        var result=new java.util.LinkedHashSet<BlockPos>();
        for (int length:new int[]{112,80,56,32,18}) for (int offset:new int[]{0,12,-12}) {
            var column=BlockPos.containing(actor.position().add(forward.scale(length)).add(side.scale(offset)));
            var chunk=world.getChunkSource().getChunkNow(column.getX()>>4,column.getZ()>>4);
            if (chunk==null) continue;
            int y=chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,column.getX()&15,column.getZ()&15)+1;
            var landing=column.atY(y);
            if (!tried.contains(landing) && feet.distSqr(landing)<=160*160
                    && Math.sqrt(feet.distSqr(goal))-Math.sqrt(landing.distSqr(goal))>=10
                    && PortalCrossing.safe(actor,landing)) result.add(landing);
        }
        return List.copyOf(result);
    }
    private Receipt finish(String code) { return legs.isEmpty()?Receipt.blocked(code,progress()):Receipt.partial(code,progress()); }
    @Override public Object progress() {
        if (rolling!=null) return rolling.progress();
        var actor=body.player();
        var result=new LinkedHashMap<String,Object>();
        result.put("target",WorldAccess.coords(goal));
        result.put("dimension",WorldAccess.dimension(actor.level()));
        result.put("feet",WorldAccess.coords(actor.blockPosition()));
        result.put("flightStatus",directStatus);
        result.put("rocketsRemaining",rocketsRemaining());
        FlightRockets.report(result,actor,rocketBudget,rocketsRemaining());
        result.put("legs",List.copyOf(legs));
        if (precision!=null) result.put("precisionFlight",precision.progress());
        else if (precisionEvidence!=null) result.put("precisionFlight",precisionEvidence);
        if (takeoff!=null) result.put("takeoff",takeoff.progress());
        if (corridor!=null) {
            result.put("preparation",corridorReady?"ready":"loading");
            result.put("corridor",corridor.progress());
        }
        if (active!=null) result.put("flight",active.progress());
        return result;
    }
    @Override public boolean yieldForDefense() {
        if (precision!=null) return precision.yieldForDefense();
        if (rolling!=null) return rolling.yieldForDefense();
        if (active!=null) return active.yieldForDefense();
        return takeoff==null || takeoff.yieldForDefense();
    }
    @Override public void cancel() {
        if (precision!=null) precision.cancel();
        if (active!=null) active.cancel();
        if (corridor!=null) corridor.release();
        if (rolling!=null) rolling.cancel();
        if (takeoff!=null) takeoff.cancel();
    }
}
