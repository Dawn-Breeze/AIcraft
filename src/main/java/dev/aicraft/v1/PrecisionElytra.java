package dev.aicraft.v1;

import dev.aicraft.v1.mixin.FlightGravity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;

/** Continuous terrain-constrained flight using the vanilla glide and rocket updates. */
final class PrecisionElytra implements Work {
    private static final int LOCAL_DISTANCE=96, MAX_DISTANCE=512, LOOKAHEAD=12;
    private static final float[] TURNS={0,-8,8,-22,22,-45,45};
    private static final float[] ELEVATIONS={0,-3,3,-7,7,-15,15,-28,28,-48,48,-70,70,88};
    private record Control(float yaw,float pitch,boolean fire) {}
    private record Forecast(double score,int clearTicks,Vec3 first,boolean touchdown) {}

    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos goal;
    private final int radius, budget;
    private final Vec3 origin;
    private final float initialHealth;
    private final ElytraCorridor corridor;
    private final FlightChunkLease chunks;
    private final int flightDeadline;
    private List<Vec3> course=List.of();
    private BlockPos landing;
    private BlockPos touchdown;
    private Navigation groundApproach;
    private Vec3 predicted;
    private int ticks, departureTick, waypoint=1, used, boostTicks, stalled, airborneTicks, collisionTicks, intermediateGroundContacts;
    private double predictionError;
    private long controlNanos;
    private boolean airborne, flightGear, moved, recovering;
    private boolean loaded;
    private String phase="planning";

    static boolean inRange(RobotBody body,BlockPos goal,int budget) {
        var actor=body.player();
        double distance=actor.position().distanceToSqr(Vec3.atBottomCenterOf(goal));
        if (distance<16 || distance>MAX_DISTANCE*MAX_DISTANCE || budget<=0 || !body.flightGear().available(body,4))
            return false;
        // Sky visibility is not a reliable ceiling test above the Nether roof.
        if (distance>LOCAL_DISTANCE*LOCAL_DISTANCE && actor.level().dimension()==net.minecraft.world.level.Level.NETHER
                && actor.getY()>=128 && goal.getY()>=128) {
            var feet=actor.blockPosition();
            var chunk=actor.level().getChunkSource().getChunkNow(feet.getX()>>4,feet.getZ()>>4);
            if (chunk!=null && chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                    feet.getX()&15,feet.getZ()&15)<actor.getY()) return false;
        }
        return distance<=LOCAL_DISTANCE*LOCAL_DISTANCE || (!actor.level().canSeeSky(actor.blockPosition())
                && (WorldAccess.state(actor.level(),goal)==null || !actor.level().canSeeSky(goal)));
    }

    static boolean awaitingFooting(ServerPlayer actor) {
        return !actor.onGround() && !actor.isFallFlying() && Math.abs(actor.getDeltaMovement().y)<.18;
    }

    static PrecisionElytra local(RobotBody body,BlockPos goal,int radius,int budget,boolean explicit) {
        return eligible(body,goal,budget,explicit)?new PrecisionElytra(body,goal,radius,budget):null;
    }

    static boolean eligible(RobotBody body,BlockPos goal,int budget,boolean explicit) {
        var actor=body.player();
        if (!inRange(body,goal,budget) || !actor.onGround()) return false;
        boolean distant=actor.position().distanceTo(Vec3.atBottomCenterOf(goal))>LOCAL_DISTANCE;
        boolean targetLoaded=WorldAccess.state(actor.level(),goal)!=null;
        if (targetLoaded && !PortalCrossing.safe(actor,goal) || !targetLoaded && !distant) return false;
        if (!explicit && actor.level().canSeeSky(actor.blockPosition()) && actor.level().canSeeSky(goal)) return false;
        return new ElytraAirspace(actor).standingJump(actor.position(),jumpHeight(actor));
    }

    private PrecisionElytra(RobotBody body,BlockPos goal,int radius,int budget) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        this.goal=goal;
        this.radius=radius;
        this.budget=budget;
        origin=actor.position();
        initialHealth=actor.getHealth();
        landing=goal;
        corridor=new ElytraCorridor(origin.add(0,jumpHeight(actor),0),goal);
        double distance=origin.distanceTo(Vec3.atBottomCenterOf(goal));
        chunks=distance>LOCAL_DISTANCE?new FlightChunkLease(world,origin,goal):null;
        flightDeadline=Math.max(200,(int)Math.ceil(distance*3));
    }

    private static double jumpHeight(ServerPlayer actor) {
        return actor.getAttributeValue(Attributes.JUMP_STRENGTH)+actor.getJumpBoostPower();
    }

    @Override public Receipt tick() {
        if (!body.online() || body.player()!=actor || actor.level()!=world || !actor.isAlive()) return finish("BODY_CHANGED");
        ticks++;
        if (groundApproach!=null) {
            var arrived=groundApproach.tick();
            return arrived==null?null:finish(arrived.state().equals("verified")?"OK":arrived.code());
        }
        var air=new ElytraAirspace(actor);
        if (departureTick==0) return depart(air);
        if (airborne && actor.onGround()) {
            if (touchdown==null) {
                touchdown=actor.blockPosition();
                if (actor.horizontalCollision) collisionTicks++;
            }
            predicted=null;
            boostTicks=0;
            body.stop();
            if (actor.getDeltaMovement().horizontalDistance()>.12 && ticks-departureTick<flightDeadline+60) return null;
            releaseGear();
            if (recovering || !PortalCrossing.safe(actor,actor.blockPosition())) return finish("PRECISION_TOUCHDOWN_OUTSIDE_GOAL");
            double distance=actor.position().distanceToSqr(Vec3.atBottomCenterOf(goal));
            if (distance<=radius*radius && (radius>1 || actor.blockPosition().equals(goal))) return finish("OK");
            if (distance>12*12) return finish("PRECISION_TOUCHDOWN_OUTSIDE_GOAL");
            groundApproach=new Navigation(body,goal,Navigation.Mode.FEET,null).traversalOnly();
            phase="ground_approach";
            return null;
        }
        if (touchdown!=null) {
            intermediateGroundContacts++;
            touchdown=null;
        }
        if (!actor.onGround() && !actor.isFallFlying()) actor.tryToStartFallFlying();
        if (!actor.isFallFlying()) return ticks-departureTick<24?null:finish("GLIDE_NOT_ACTIVE");
        if (!airborne) body.stop();
        airborne=true;
        airborneTicks++;
        if (actor.horizontalCollision || actor.verticalCollision) collisionTicks++;
        moved|=actor.position().distanceToSqr(origin)>1;
        if (predicted!=null) predictionError=Math.max(predictionError,actor.position().distanceTo(predicted));
        boostTicks=FlightRockets.attachedTicks(actor);
        advance(air);
        var rocket=boostTicks==0 && used<budget?FlightRockets.shortestPlain(actor):null;
        if (rocket==null && boostTicks==0 && used<budget && FlightRockets.readyCount(actor)==0) {
            FlightRockets.ready(actor,budget-used);
            rocket=FlightRockets.shortestPlain(actor);
        }
        var control=choose(air,rocket);
        if ((stalled>=6 || airborneTicks>=flightDeadline) && !recovering) {
            divert(air);
            control=choose(air,null);
        }
        if (control==null) {
            if (airborneTicks>=flightDeadline+30) return finish("PRECISION_RECOVERY_UNCONFIRMED");
            return null;
        }
        body.look(control.yaw(),control.pitch());
        if (control.fire() && rocket!=null && rocket.fire(actor)) used++;
        if (airborneTicks>=flightDeadline+60) return finish("PRECISION_RECOVERY_UNCONFIRMED");
        return null;
    }

    private Receipt depart(ElytraAirspace air) {
        if (!actor.onGround() || actor.position().distanceToSqr(origin)>.25) return finish("PRECISION_START_CHANGED");
        if (chunks!=null && !loaded) {
            phase="loading_corridor";
            if (!chunks.withinLimit()) return finish("FLIGHT_CORRIDOR_CHUNK_BUDGET");
            if (!chunks.tick()) return ticks>=240?finish("FLIGHT_CORRIDOR_LOAD_TIMEOUT"):null;
            loaded=true;
            if (world.canSeeSky(goal) || !PortalCrossing.safe(actor,goal)) return finish("NO_PRECISION_LANDING");
            phase="planning";
        }
        if (!corridor.tick(air)) return null;
        course=corridor.course();
        if (course.isEmpty()) return finish("NO_PRECISION_CORRIDOR");
        if (!air.standingJump(actor.position(),jumpHeight(actor))) return finish("NO_SAFE_TAKEOFF_SITE");
        if (FlightRockets.shortestPlain(actor)==null && FlightRockets.readyCount(actor)==0)
            FlightRockets.ready(actor,budget);
        if (FlightRockets.shortestPlain(actor)==null) return finish("NO_PLAIN_LAUNCH_ROCKET");
        if (!body.flightGear().prepare(body,4)) return finish("NEED_USABLE_ELYTRA_EQUIPPED");
        flightGear=true;
        phase="launch";
        departureTick=ticks;
        body.look(yaw(course.get(1).subtract(origin)),0);
        body.input(0,0,false,false,true,false,false);
        return null;
    }

    private void advance(ElytraAirspace air) {
        waypoint=visibleWaypoint(air,actor.position(),waypoint);
    }

    private int visibleWaypoint(ElytraAirspace air,Vec3 feet,int current) {
        int next=current;
        for (int i=current+1;i<Math.min(course.size(),current+12);i++) {
            var point=course.get(i);
            if (point.distanceToSqr(feet)>36 || !air.clear(feet,point)) break;
            next=i;
        }
        return next;
    }

    private Control choose(ElytraAirspace air,FlightRockets.PlainRocket rocket) {
        long started=System.nanoTime();
        var position=actor.position();
        var guide=course.get(waypoint);
        var destination=Vec3.atBottomCenterOf(landing);
        boolean finalApproach=waypoint==course.size()-1 && destination.distanceToSqr(position)<81;
        if (!recovering) phase=finalApproach?"approach":"corridor";
        var velocity=actor.getDeltaMovement();
        float toward=yaw(guide.subtract(position));
        Control best=null;
        Forecast winner=new Forecast(Double.POSITIVE_INFINITY,0,null,false);
        for (float turn : TURNS) for (float pitch : ELEVATIONS) {
            var control=new Control(toward+turn,pitch,false);
            var result=forecast(air,position,velocity,guide,destination,finalApproach,control,boostTicks,LOOKAHEAD);
            if (result.score()<winner.score()) { winner=result; best=control; }
            if (rocket!=null && !finalApproach && velocity.horizontalDistance()<.62 && !recovering && Math.abs(turn)<=22) {
                control=new Control(toward+turn,pitch,true);
                result=forecast(air,position,velocity,guide,destination,false,control,rocket.longestBoost(),rocket.longestBoost());
                if (result.score()<winner.score()) { winner=result; best=control; }
            }
        }
        predicted=winner.first();
        stalled=winner.clearTicks()>=4 || winner.touchdown()?0:stalled+1;
        controlNanos+=System.nanoTime()-started;
        return best;
    }

    private Forecast forecast(ElytraAirspace air,Vec3 position,Vec3 velocity,Vec3 guide,Vec3 destination,
                              boolean finalApproach,Control input,int thrust,int horizon) {
        var start=position;
        float pitch=input.pitch();
        var direction=Vec3.directionFromRotation(pitch,input.yaw());
        int cursor=waypoint;
        Vec3 first=null;
        int steps=0;
        double gravity=((FlightGravity)actor).aicraft$flightGravity();
        for (;steps<horizon;steps++) {
            if (course.size()>2 && steps>=3 && steps%3==0) {
                int advanced=visibleWaypoint(air,position,cursor);
                if (advanced>cursor || cursor>waypoint) {
                    cursor=advanced;
                    var offset=course.get(cursor).subtract(position);
                    pitch=(float)Mth.clamp(-Math.toDegrees(Math.atan2(offset.y-velocity.y*2,
                            Math.max(1,offset.horizontalDistance())))-3,-55,55);
                    direction=Vec3.directionFromRotation(pitch,yaw(offset));
                }
            }
            // World entities tick before RobotBody advances the embedded player at END_SERVER_TICK.
            if (steps<thrust) velocity=velocity.scale(.5).add(direction.scale(.85));
            velocity=ElytraPilot.glide(velocity,direction,pitch,gravity);
            var next=position.add(velocity);
            if (steps==0) first=next;
            if (next.y<destination.y && position.y>=destination.y && velocity.y>=-.46) {
                var touch=position.lerp(next,(position.y-destination.y)/(position.y-next.y));
                double remaining=touchdownError(air,position,touch,next,velocity);
                if (Double.isFinite(remaining))
                    return new Forecast(-60+steps*.1+remaining*5,steps+1,first,true);
            }
            if (!air.clear(position,next) || steps<3 && !air.clearMovement(position,next)) break;
            position=next;
        }
        if (steps==0 || input.fire() && steps<horizon) return new Forecast(Double.POSITIVE_INFINITY,0,null,false);
        var corridorDirection=guide.subtract(start).normalize();
        var delta=position.subtract(start);
        double progress=delta.dot(corridorDirection);
        double overshoot=Math.max(0,progress-start.distanceTo(guide));
        double sideError=delta.subtract(corridorDirection.scale(progress)).length();
        double score=2.8*sideError+2.5*overshoot-progress+Math.max(0,LOOKAHEAD-steps)*7;
        if (cursor>waypoint) score-=2*(cursor-waypoint);
        if (finalApproach) score+=position.distanceTo(destination)*2+Math.max(0,velocity.horizontalDistance()-.5)*3;
        if (input.fire()) score+=6;
        return new Forecast(score,steps,first,false);
    }

    private double touchdownError(ElytraAirspace air,Vec3 from,Vec3 touch,Vec3 next,Vec3 velocity) {
        var destination=Vec3.atBottomCenterOf(landing);
        var contact=new Vec3(next.x,destination.y,next.z);
        var rest=contact.add(velocity.x*1.2,0,velocity.z*1.2);
        if (rest.distanceToSqr(destination)>36 || !air.clear(from,touch.add(0,.002,0))
                || !air.clearMovement(from,contact.add(0,.002,0))
                || !air.standing(contact,rest)) return Double.POSITIVE_INFINITY;
        for (int i=0;i<=3;i++) {
            var feet=BlockPos.containing(contact.lerp(rest,i/3.0).add(0,.01,0));
            if (!PortalCrossing.safe(actor,feet)) return Double.POSITIVE_INFINITY;
        }
        return rest.distanceTo(destination);
    }

    private void divert(ElytraAirspace air) {
        phase="recovery";
        recovering=true;
        var position=actor.position();
        var center=actor.blockPosition();
        double best=Double.POSITIVE_INFINITY;
        var floor=landing;
        for (var pos : BlockPos.betweenClosed(center.offset(-5,-8,-5),center.offset(5,0,5))) {
            var end=ElytraCorridor.point(pos);
            double distance=position.distanceToSqr(end);
            if (distance>=best || !PortalCrossing.safe(actor,pos) || !air.clear(position,end)) continue;
            best=distance;
            floor=pos.immutable();
        }
        landing=floor;
        course=List.of(position,ElytraCorridor.point(landing));
        waypoint=1;
    }

    private static float yaw(Vec3 direction) { return (float)(Math.toDegrees(Math.atan2(direction.z,direction.x))-90); }

    int rocketsUsed() { return used; }
    BlockPos touchdown() { return touchdown; }
    boolean launched() { return airborne || moved; }

    private Receipt finish(String code) {
        if (code.equals("OK")) return Receipt.verified(progress());
        return launched()?Receipt.partial(code,progress()):Receipt.blocked(code,progress());
    }

    @Override public Object progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("mode","precision");
        result.put("phase",phase);
        result.put("target",WorldAccess.coords(goal));
        result.put("feet",WorldAccess.coords(actor.blockPosition()));
        result.put("grounded",actor.onGround());
        result.put("airborneTicks",airborneTicks);
        result.put("collisionTicks",collisionTicks);
        result.put("intermediateGroundContacts",intermediateGroundContacts);
        result.put("healthLost",Math.max(0,initialHealth-actor.getHealth()));
        if (touchdown!=null) result.put("touchdown",WorldAccess.coords(touchdown));
        result.put("corridorPoints",course.size());
        result.put("corridorNodes",corridor.visited());
        if (chunks!=null) result.put("chunks",chunks.progress());
        result.put("activeBoostTicks",boostTicks);
        result.put("maxPredictionError",predictionError);
        result.put("controlMeanMicros",controlNanos/(1000L*Math.max(1,airborneTicks)));
        result.put("rocketsUsed",used);
        FlightRockets.report(result,actor,budget,budget-used);
        return result;
    }

    @Override public boolean yieldForDefense() {
        return groundApproach==null?departureTick==0:groundApproach.yieldForDefense();
    }

    private void releaseGear() {
        if (!flightGear) return;
        flightGear=false;
        if (body.player()==actor) body.flightGear().finish();
    }

    @Override public void cancel() {
        if (groundApproach!=null) groundApproach.cancel();
        if (flightGear && body.player()==actor) body.handoff(null,"PRECISION_INTERRUPTED");
        if (chunks!=null) chunks.release();
        releaseGear();
        body.stop();
    }
}
