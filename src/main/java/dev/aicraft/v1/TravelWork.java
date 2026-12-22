package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class TravelWork implements Work {
    static final int MAX_DIRECT_FLIGHT=512;
    static final int MAX_ROLLING_FLIGHT=2048;
    private record Shot(Vec3 direction, Vec3 landing, double error) {}
    private final RobotBody body;
    private final ServerPlayer actor;
    private final BlockPos target;
    private final Vec3 destination, origin;
    private final String method;
    private final int radius, maxRockets;
    private final float health;
    private Shot shot;
    private ThrownEnderpearl pearl;
    private int ticks, rockets, shulkerRestocked;
    private boolean launched, airborne, finishOnFoot, flightGearHeld, groundDeparture;
    private BlockPos touchdown;
    private int landingSettleTicks;
    private ElytraPilot pilot;
    private Navigation approach;
    private List<Vec3> flightCourse=List.of();
    private RollingElytra rolling;

    static void register(Tools tools) {
        tools.register("travel.assess","评估到 pos（站立脚位）的步行、末影珍珠和鞘翅。radius 为 1..8（默认3），maxRockets 可限制本段烟花用量。回执分别报告飞行预算、背包库存和随身潜影盒库存。","pos","radius maxRockets",
                (body,args) -> {
                    var assessment=new TravelWork(body,args,"assess");
                    return Work.immediate(assessment::assess);
                });
        tools.register("travel.go","前往 pos（站立脚位），method=auto|walk|pearl|elytra。显式 elytra 可滚动加载航道并连续飞行，核验落点。maxPearls 为 0..4，radius 为 1..8。默认按需使用随身烟花并从常驻潜影盒补充，只有要限制用量时才传 maxRockets。","pos method","radius maxRockets maxPearls allowElytra",TravelWork::create);
    }
    private static Work create(RobotBody body,JsonObject args) {
        String method=Tools.string(args,"method",12);
        if (method.equals("auto")) return MixedNavigation.create(body,args,Navigation.Mode.FEET,null,1,1);
        if (!Set.of("walk","pearl","elytra").contains(method)) throw new IllegalArgumentException("EXPECTED_WALK_PEARL_ELYTRA");
        var travel=new TravelWork(body,args,method);
        if (method.equals("elytra")) return new ElytraJourney(body,travel.target,travel.radius,travel.maxRockets);
        return method.equals("walk") ? new Navigation(body,travel.target,Navigation.Mode.FEET,null).exploreFrontier() : travel;
    }
    private TravelWork(RobotBody body,JsonObject args,String method) {
        this(body,Tools.position(args,"pos"),method,
                args.has("radius") ? Tools.integer(args.get("radius"),"radius",1,8) : 3,
                FlightRockets.budget(body.player(),args));
    }
    TravelWork(RobotBody body,BlockPos target,String method,int radius,int maxRockets) {
        this.body=body;
        actor=body.player();
        this.method=method;
        this.target=target;
        destination=Vec3.atBottomCenterOf(target);
        origin=actor.position();
        health=actor.getHealth();
        this.radius=radius;
        this.maxRockets=maxRockets;
    }
    private Receipt assess() {
        String pearlStatus=pearlStatus();
        String flightStatus=flightStatus();
        var result=new LinkedHashMap<String,Object>();
        result.put("target",WorldAccess.coords(target));
        result.put("distance",Math.sqrt(origin.distanceToSqr(destination)));
        result.put("walk","PATH_SEARCH_ON_EXECUTION");
        result.put("estimatedRockets",SegmentedElytra.expected(origin.distanceTo(destination),destination.y-origin.y));
        result.put("reservedRockets",SegmentedElytra.reserve(origin.distanceTo(destination),destination.y-origin.y));
        result.put("pearl",pearlStatus);
        if (shot!=null) result.put("predictedPearlLanding",xyz(shot.landing));
        if (!flightStatus.equals("OPEN_CORRIDOR_AVAILABLE") && precisionCandidate())
            flightStatus="PRECISION_CORRIDOR_CANDIDATE";
        result.put("elytra",flightStatus);
        if (!flightCourse.isEmpty()) result.put("flightCourse",flightCourse.stream().map(TravelWork::xyz).toList());
        result.put("usablePearls",quantity(Items.ENDER_PEARL));
        result.put("usableRockets",FlightRockets.stock(actor).availableTotal());
        FlightRockets.report(result,actor,maxRockets,maxRockets);
        return Receipt.verified(result);
    }
    boolean precisionCandidate() {
        return PrecisionElytra.eligible(body,target,maxRockets,false)
                && FlightRockets.stock(actor).availableTotal()>0;
    }

    private String pearlStatus() {
        if (!actor.onGround() || actor.getHealth()<=6) return "NEED_STABLE_FOOTING_AND_HEALTH";
        if (quantity(Items.ENDER_PEARL)==0) return "NEED_PEARL";
        if (!WorldAccess.standable(actor.level(),actor,target)) return "TARGET_NOT_STANDABLE";
        double distance=origin.distanceTo(destination);
        if (distance<4 || distance>48) return "OUTSIDE_PEARL_RANGE";
        shot=findShot(actor.getEyePosition().add(0,-.1,0),actor.getDeltaMovement());
        return shot==null ? "NO_PREDICTED_LANDING" : "PREDICTED_LANDING_AVAILABLE";
    }
    private String flightStatus() {
        return flightStatus(origin,actor.getEyePosition(),actor.onGround());
    }
    private String flightStatus(Vec3 start,Vec3 eye,boolean grounded) {
        flightCourse=List.of();
        if (!body.flightGear().available(body,4))
            return "NEED_USABLE_ELYTRA_EQUIPPED";
        var world=actor.level();
        if (world.isOutsideBuildHeight(target) || !world.getWorldBorder().isWithinBounds(target)) return "TARGET_OUTSIDE_WORLD";
        double distance=start.distanceTo(destination);
        if (distance<12 || distance>MAX_DIRECT_FLIGHT) return "OUTSIDE_OPEN_FLIGHT_RANGE";
        double ascent=target.getY()-start.y;
        var stock=FlightRockets.stock(actor);
        boolean boost=maxRockets>0 && stock.availableTotal()>0;
        int minimum=Math.max(grounded?1:0,distance>160?rocketReserve(distance,ascent):0);
        String fuel=FlightRockets.shortfall(stock,maxRockets,minimum);
        if (fuel!=null) return fuel;
        if (!boost && start.y-destination.y<distance*.18) return "NEED_MORE_GLIDE_HEIGHT_OR_ROCKETS";
        if (world.getChunkSource().getChunkNow(target.getX()>>4,target.getZ()>>4)==null) return "FLIGHT_TARGET_UNLOADED";
        if (!WorldAccess.standable(world,actor,target)) return "TARGET_NOT_STANDABLE";
        var cruise=destination.add(0,Math.max(5, Math.min(14,ascent+8)),0);
        if (grounded && !clear(eye,eye.add(0,1.5,0))) return "TAKEOFF_OVERHEAD_BLOCKED";
        if (grounded && !ElytraTakeoff.clearColumn(actor,start)) return "NO_SAFE_TAKEOFF_SITE";
        if (!FlightChunkLease.loadedLine(world,cruise,destination.add(0,1,0))) return "FLIGHT_LANDING_UNLOADED";
        if (!clear(cruise,destination.add(0,1,0))) return "LANDING_APPROACH_OBSTRUCTED";
        var lower=start.add(0,.35,0);
        var heading=destination.subtract(start).multiply(1,0,1).normalize();
        if (distance>160 || ascent>18) {
            double lead=Math.min(42,destination.subtract(start).horizontalDistance()/3);
            var approach=destination.subtract(heading.scale(lead)).add(0,9,0);
            if (clear(eye,approach) && clear(lower,approach.add(0,-.6,0))
                    && clear(approach,destination.add(0,.4,0))) {
                flightCourse=List.of(approach);
                return "OPEN_CORRIDOR_AVAILABLE";
            }
        }
        if (clear(eye,cruise) && clear(lower,cruise.add(0,-.6,0))) {
            if (distance>160 || ascent>18) flightCourse=List.of(cruise);
            return "OPEN_CORRIDOR_AVAILABLE";
        }
        var departure=start.add(0,ElytraTakeoff.CLIMB_HEIGHT,0);
        if (grounded && boost && clear(departure.add(0,.5,0),cruise) && clear(departure,cruise.add(0,-.6,0))) {
            flightCourse=List.of(cruise);
            return "OPEN_CORRIDOR_AVAILABLE";
        }
        boolean directLoaded=FlightChunkLease.loadedLine(world,eye,cruise)
                && FlightChunkLease.loadedLine(world,lower,cruise.add(0,-.6,0));
        if (!boost || distance>160) return directLoaded?"FLIGHT_CORRIDOR_BLOCKED":"FLIGHT_CORRIDOR_UNLOADED";
        var side=new Vec3(-heading.z,0,heading.x);
        var mid=start.lerp(cruise,.48);
        for (int height:new int[]{0,6,12}) for (int offset:new int[]{0,6,-6,12,-12}) {
            if (offset==0 && height==0) continue;
            var via=mid.add(side.scale(offset)).add(0,height,0);
            if (clear(eye,via) && clear(lower,via.add(0,-.6,0))
                    && clear(via,cruise) && clear(via.add(0,-.6,0),cruise.add(0,-.6,0))) {
                flightCourse=List.of(via,cruise);
                return "OPEN_CORRIDOR_AVAILABLE";
            }
        }
        return directLoaded?"FLIGHT_CORRIDOR_BLOCKED":"FLIGHT_CORRIDOR_UNLOADED";
    }
    String preview(BlockPos from) {
        var start=Vec3.atBottomCenterOf(from);
        var eye=start.add(0,actor.getEyeHeight(),0);
        if (method.equals("elytra")) return flightStatus(start,eye,true);
        if (actor.getHealth()<=6 || quantity(Items.ENDER_PEARL)==0) return "NEED_PEARL_AND_HEALTH";
        double distance=start.distanceTo(destination);
        if (distance<4 || distance>48) return "OUTSIDE_PEARL_RANGE";
        return findShot(eye.add(0,-.1,0),Vec3.ZERO)==null ? "NO_PREDICTED_LANDING" : "PREDICTED_LANDING_AVAILABLE";
    }
    String previewFlight() { return flightStatus(); }
    TravelWork finishOnFoot() { finishOnFoot=true; return this; }
    TravelWork rolling(RollingElytra value) { rolling=value; return this; }
    static int rocketReserve(double distance,double ascent) {
        // Keep short hops possible. Longer legs include a recovery allowance and periodic climbs.
        int level=distance<=160?1:distance<=220?2:2+(int)Math.ceil((distance-120)/300);
        return level+(int)Math.ceil(Math.max(0,ascent-12)/25);
    }
    private Shot findShot(Vec3 start,Vec3 motion) {
        var delta=destination.subtract(start);
        double yaw=Math.atan2(delta.z,delta.x);
        Shot best=null;
        for (int pitch=-65;pitch<=70;pitch+=2) {
            double v=Math.toRadians(pitch);
            Vec3 direction=new Vec3(Math.cos(yaw)*Math.cos(v),Math.sin(v),Math.sin(yaw)*Math.cos(v));
            Vec3 at=start, velocity=direction.scale(1.5).add(motion.x,0,motion.z);
            for (int t=0;t<75;t++) {
                velocity=velocity.add(0,-.03,0).scale(.99);
                Vec3 next=at.add(velocity);
                if (!WorldAccess.loadedRay(actor.level(),at,next)) break;
                var hit=actor.level().clip(new ClipContext(at,next,ClipContext.Block.COLLIDER,ClipContext.Fluid.ANY,actor));
                if (hit.getType()!=net.minecraft.world.phys.HitResult.Type.MISS) {
                    var landing=hit.getBlockPos().above();
                    double error=hit.getLocation().distanceTo(destination);
                    if (hit.getDirection()==net.minecraft.core.Direction.UP && error<=radius
                            && (best==null || error<best.error) && WorldAccess.standable(actor.level(),actor,landing))
                        best=new Shot(direction,hit.getLocation(),error);
                    break;
                }
                at=next;
            }
        }
        return best;
    }
    private boolean clear(Vec3 start, Vec3 end) {
        return FlightChunkLease.loadedLine(actor.level(),start,end) &&
                actor.level().clip(new ClipContext(start,end,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,actor))
                        .getType()==net.minecraft.world.phys.HitResult.Type.MISS;
    }
    @Override public Receipt tick() {
        ticks++;
        if (actor.containerMenu!=actor.inventoryMenu) return failure("MENU_BUSY");
        if (method.equals("pearl")) return pearlTick();
        if (approach!=null) {
            var receipt=approach.tick();
            if (receipt==null) return null;
            return receipt.state().equals("verified") && arrived() ? Receipt.verified(progress()) : failure("LANDED_OUTSIDE_TARGET");
        }
        return flightTick();
    }
    private Receipt pearlTick() {
        if (!launched) {
            String ready=pearlStatus();
            if (shot==null) return failure(ready);
            body.lookAt(actor.getEyePosition().add(shot.direction));
            var nearby=new AABB(actor.blockPosition()).inflate(4);
            var old=actor.level().getEntitiesOfClass(ThrownEnderpearl.class,nearby,p->p.getOwner()==actor);
            if (!use(Items.ENDER_PEARL)) return failure("PEARL_USE_FAILED");
            launched=true;
            pearl=actor.level().getEntitiesOfClass(ThrownEnderpearl.class,nearby,p->p.getOwner()==actor && !old.contains(p))
                    .stream().findFirst().orElse(null);
            return null;
        }
        if (pearl!=null && pearl.isRemoved() && actor.position().distanceTo(origin)>2) {
            if (!actor.onGround() && ticks<120) return null;
            return arrived() ? Receipt.verified(progress()) : failure("PEARL_LANDED_OUTSIDE_TARGET");
        }
        return ticks>=120 ? failure("EFFECT_UNCONFIRMED") : null;
    }
    private Receipt flightTick() {
        if (ticks==1) {
            String ready=rolling==null ? flightStatus() : rolling.launchStatus();
            if (!ready.equals("OPEN_CORRIDOR_AVAILABLE")) return failure(ready);
            groundDeparture=actor.onGround();
            if (groundDeparture && rolling!=null && !ElytraTakeoff.clearColumn(actor,actor.position()))
                return failure("NO_SAFE_TAKEOFF_SITE");
            if (actor.onGround() && !supplyRockets()) return failure("FLIGHT_ROCKET_HOTBAR_UNAVAILABLE");
            if (!body.flightGear().prepare(body,rolling==null?4:8)) return failure("NEED_USABLE_ELYTRA_EQUIPPED");
            flightGearHeld=true;
            if (actor.onGround()) {
                var heading=destination.subtract(actor.position());
                float yaw=(float)(Math.toDegrees(Math.atan2(heading.z,heading.x))-90);
                body.look(yaw,-90);
                body.input(0,0,false,false,true,false,false);
            }
        }
        if (actor.onGround() && airborne) {
            if (touchdown == null) touchdown = actor.blockPosition();
            body.stop();
            if (actor.getDeltaMovement().horizontalDistance() > .12) {
                return ++landingSettleTicks <= 24 ? null : failure("LANDING_NOT_STABLE");
            }
            releaseFlightGear();
            if (!PortalCrossing.safe(actor,actor.blockPosition())) return failure("LANDING_NOT_STANDABLE");
            if (arrived()) return Receipt.verified(progress());
            if (finishOnFoot && actor.position().distanceTo(destination)<=32) {
                approach=new Navigation(body,target,Navigation.Mode.FEET,null);
                return null;
            }
            return failure("LANDED_OUTSIDE_TARGET");
        }
        if (landingSettleTicks > 0 && !actor.onGround()) {
            landingSettleTicks = 0;
            if (!actor.isFallFlying()) actor.tryToStartFallFlying();
        }
        if (!actor.onGround() && !actor.isFallFlying() && !actor.isInWater()) actor.tryToStartFallFlying();
        if (!actor.isFallFlying()) {
            if (airborne) return failure("GLIDE_INTERRUPTED");
            return ticks>=25 ? failure("GLIDE_NOT_ACTIVE") : null;
        }
        if (!airborne) {
            body.stop();
            pilot=new ElytraPilot(body,target,flightCourse);
            if (groundDeparture) pilot.climbFrom(origin);
        }
        if (rolling!=null) pilot.cruiseToward(rolling.cruiseAim(),rolling.holding());
        airborne=true;
        launched=true;
        if (ticks>=flightDeadline()) pilot.recover("FLIGHT_TIMEOUT");
        if (rolling!=null && rolling.holdTicks()>100) pilot.recover("FLIGHT_WINDOW_LOAD_TIMEOUT");
        int rocketTicks=FlightRockets.attachedTicks(actor);
        var rocket=rockets<maxRockets && supplyRockets()?FlightRockets.shortestPlain(actor):null;
        boolean boost=pilot.steer(rocketTicks,rocket==null?0:rocket.longestBoost());
        if (boost && rocket!=null && rocket.fire(actor)) rockets++;
        return ticks>=flightDeadline()+240 ? failure("EFFECT_UNCONFIRMED") : null;
    }
    private boolean supplyRockets() {
        var supply=FlightRockets.ready(actor,maxRockets-rockets);
        shulkerRestocked+=supply.restockedFromShulker();
        return supply.ready();
    }
    private int flightDeadline() { return Math.max(480,(int)(origin.distanceTo(destination)*2.5)); }
    private boolean arrived() { return actor.onGround() && actor.position().distanceTo(destination)<=radius; }
    int quantity(Item item) {
        int count=actor.getOffhandItem().is(item) ? actor.getOffhandItem().getCount() : 0;
        for (int i=0;i<9;i++) if (actor.getInventory().getItem(i).is(item)) count+=actor.getInventory().getItem(i).getCount();
        return count;
    }
    private boolean use(Item item) {
        if (actor.getOffhandItem().is(item))
            return actor.gameMode.useItem(actor,actor.level(),actor.getOffhandItem(),InteractionHand.OFF_HAND).consumesAction();
        int selected=actor.getInventory().getSelectedSlot();
        for (int slot=0;slot<9;slot++) if (actor.getInventory().getItem(slot).is(item)) {
            actor.getInventory().setSelectedSlot(slot);
            try { return actor.gameMode.useItem(actor,actor.level(),actor.getMainHandItem(),InteractionHand.MAIN_HAND).consumesAction(); }
            finally { actor.getInventory().setSelectedSlot(selected); }
        }
        return false;
    }
    private Receipt failure(String reason) { return launched ? Receipt.partial(reason,progress()) : Receipt.blocked(reason,progress()); }
    private static java.util.List<Double> xyz(Vec3 p) { return java.util.List.of(p.x,p.y,p.z); }
    @Override public Object progress() {
        var result=new LinkedHashMap<String,Object>();
        result.put("method",method);
        result.put("position",xyz(actor.position()));
        result.put("target",WorldAccess.coords(target));
        result.put("distance",actor.position().distanceTo(destination));
        result.put("healthLost",Math.max(0,health-actor.getHealth()));
        result.put("rocketsUsed",rockets);
        if (method.equals("elytra") || method.equals("assess")) {
            FlightRockets.report(result,actor,maxRockets,maxRockets-rockets);
            result.put("estimatedRockets",SegmentedElytra.expected(origin.distanceTo(destination),destination.y-origin.y));
            result.put("reservedRockets",rocketReserve(origin.distanceTo(destination),destination.y-origin.y));
            result.put("rocketsRestockedFromShulker",shulkerRestocked);
        }
        result.put("grounded",actor.onGround());
        result.put("launched",launched);
        if (touchdown != null) result.put("touchdown",WorldAccess.coords(touchdown));
        if (pilot!=null) result.put("flight",pilot.progress());
        if (approach!=null) result.put("groundApproach",true);
        return result;
    }
    private void releaseFlightGear() {
        if (!flightGearHeld) return;
        flightGearHeld=false;
        if (body.player()==actor) body.flightGear().finish();
    }

    @Override public void cancel() {
        if (approach!=null) approach.cancel();
        if (flightGearHeld && body.player()==actor) body.handoff(pilot,"FLIGHT_INTERRUPTED");
        releaseFlightGear();
        body.stop();
    }
    @Override public boolean yieldForDefense() {
        if (approach==null) return false;
        return approach.yieldForDefense();
    }
    boolean launched() { return launched; }
    boolean takeoffFailed(String code) {
        if (!actor.onGround() || actor.position().distanceToSqr(origin)>24*24) return false;
        if (Set.of("FLIGHT_START_NOT_STANDABLE","TAKEOFF_OVERHEAD_BLOCKED","NO_SAFE_TAKEOFF_SITE","GLIDE_NOT_ACTIVE").contains(code))
            return true;
        return pilot!=null && Set.of("NO_SAFE_TAKEOFF_COURSE","TAKEOFF_CLIMB_STALLED","NO_SAFE_FLIGHT_COURSE").contains(pilot.recoveryReason());
    }
    int rocketsUsed() { return rockets; }
    BlockPos touchdown() { return touchdown; }
}
