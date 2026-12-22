package dev.aicraft.v1;

import dev.aicraft.v1.mixin.FlightGravity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Predicts a few vanilla glide steps. The server remains the sole owner of actual movement. */
final class ElytraPilot {
    private static final float[] TURNS = {0, -18, 18, -38, 38, -75, 75};
    private static final float[] FINAL_TURNS = {0, -10, 10, -22, 22};
    private static final float[] PITCHES = {-46, -28, -12, 0, 12, 24, 40};
    private static final float[] CLIMB_PITCHES = {-75, -60, -46, -32, 0};
    private static final float[] PRECISION_TURNS = {0,-4,4,-10,10,-22,22,-38,38,-75,75};
    private static final float[] PRECISION_PITCHES = {-46,-28,-16,-8,-3,0,3,8,16,24,40};
    private static final int HORIZON = 9;
    private static final int LANDING_HORIZON = 14;
    private static final int MAX_GO_AROUNDS = 3;
    private static final int LANDING_DIRECTIONS=16;
    private record LandingKey(BlockPos feet,int direction) {}
    private record LandingApproach(LandingKey key,Vec3 heading,Vec3 entry,boolean viaEntry) {}
    private record LandingSite(BlockPos feet,double score) {}
    private final RobotBody body;
    private final ServerPlayer actor;
    private final BlockPos goal;
    private final List<Vec3> course;
    private int waypoint;
    private BlockPos landing;
    private Vec3 approachHeading;
    private LandingApproach landingApproach;
    private final Set<LandingKey> rejectedApproaches=new HashSet<>();
    private final List<Map<String,Object>> landingAttempts=new ArrayList<>();
    private float yaw, pitch;
    private final float[] candidateYaw=new float[PRECISION_TURNS.length];
    private final float[] candidatePitch=new float[PRECISION_PITCHES.length];
    private int ticks, recoveryTicks, searchAt, missingCourse;
    private int retreatTicks;
    private double lastRange=Double.NaN;
    private BlockPos alternateFeet;
    private double glideMargin;
    private String phase = "cruise";
    private String recovery = "";
    private Vec3 climbDirection;
    private double climbHeight;
    private Vec3 reentry;
    private int goArounds, goAroundStarted;
    private Vec3 cruiseAim, departureAim;
    private double takeoffRise, takeoffDrift;
    private boolean holding;
    private ElytraAirspace air;
    private int precisionTicks, cruiseTicks;
    private final CruiseGlide glidePlan=new CruiseGlide();

    ElytraPilot(RobotBody body, BlockPos goal) {
        this(body,goal,List.of());
    }

    ElytraPilot(RobotBody body, BlockPos goal,List<Vec3> course) {
        this.body = body;
        this.actor = body.player();
        originLevel=actor.level();
        this.goal = goal;
        this.course = List.copyOf(course);
        yaw = actor.getYRot();
        pitch = actor.getXRot();
    }

    void recover(String reason) {
        if (!recovery.isEmpty()) return;
        var alternate=landing!=null&&safe(landing)&&actor.position().y>=landing.getY()
                &&clear(actor.position().add(0,.35,0),Vec3.atBottomCenterOf(landing).add(0,.45,0))?landingApproach:null;
        recovery = reason;
        landing = null;
        landingApproach = null;
        approachHeading = null;
        climbDirection = null;
        reentry = null;
        searchAt = 0;
        if(alternate!=null){
            landing=alternate.key().feet();landingApproach=alternate;approachHeading=alternate.heading();
        }
        phase = "recovery";
    }

    boolean recovering() { return !recovery.isEmpty(); }
    String recoveryReason() { return recovery; }
    void climbFrom(Vec3 start) { departureAim=start.add(0,ElytraTakeoff.CLIMB_HEIGHT,0); }
    void cruiseToward(Vec3 aim,boolean waiting) { cruiseAim=aim; holding=waiting; }

    Map<String, Object> progress() {
        var result=new LinkedHashMap<String,Object>(Map.of("phase", phase, "recovery", recovery, "landing", landing == null ? java.util.List.of() : WorldAccess.coords(landing),
                "waypoint",waypoint,"waypoints",course.size(),"goArounds",goArounds,
                "takeoffRise",takeoffRise,"takeoffDrift",takeoffDrift,
                "verticalDeparture",takeoffRise>=ElytraTakeoff.CLIMB_HEIGHT && takeoffDrift<=1,
                "velocity", java.util.List.of(actor.getDeltaMovement().x, actor.getDeltaMovement().y, actor.getDeltaMovement().z)));
        result.put("controls",List.copyOf(controls));
        result.put("recoveryTicks",recoveryTicks);
        result.put("retreatTicks",retreatTicks);
        result.put("glideMargin",glideMargin);
        if(alternateFeet!=null)result.put("alternate",WorldAccess.coords(alternateFeet));
        result.put("landingAttempts",List.copyOf(landingAttempts));
        result.put("controlMode",air==null?"cruise":"precision");
        result.put("precisionTicks",precisionTicks);
        result.put("cruiseTicks",cruiseTicks);
        result.put("glidePlan",glidePlan.progress());
        result.put("mixedControl",precisionTicks>0 && cruiseTicks>0);
        return result;
    }

    boolean steer(int rocketTicks,int availableBoostTicks) {
        ticks++;
        var clearance=new ElytraAirspace(actor);
        air=clearance;
        boolean hasFuel=availableBoostTicks>0;
        boolean boostAvailable=hasFuel && rocketTicks==0;
        Vec3 position = actor.position();
        Vec3 target = Vec3.atBottomCenterOf(goal);
        double speed = actor.getDeltaMovement().horizontalDistance();
        double distance = target.subtract(position).horizontalDistance();
        if (!recovering() && departureAim!=null) {
            takeoffRise=position.y-departureAim.y+ElytraTakeoff.CLIMB_HEIGHT;
            takeoffDrift=position.subtract(departureAim).horizontalDistance();
            if (ticks<=24 && position.y<departureAim.y) {
                precisionTicks++;
                return steerDeparture(rocketTicks,availableBoostTicks);
            }
            if (position.y<departureAim.y) recover("TAKEOFF_CLIMB_STALLED");
            departureAim=null;
        }
        if (climbDirection != null && position.y >= climbHeight - 2 && rocketTicks == 0) {
            climbDirection = null;
            searchAt = 0;
        }
        // Count sustained retreat only on an established final. A go-around and
        // its re-entry deliberately fly away from the threshold.
        if(!recovering()&&climbDirection==null&&reentry==null&&landing!=null){
            var offset=Vec3.atBottomCenterOf(landing).subtract(position);
            double range=offset.horizontalDistance();
            retreatTicks=range>lastRange+.03&&offset.dot(approachHeading)>0?retreatTicks+1:0;
            lastRange=range;
            if(retreatTicks>=20)beginGoAround(position,target,hasFuel||rocketTicks>0,"FINAL_RETREAT");
        }else{retreatTicks=0;lastRange=Double.NaN;}
        if(!recovering()&&climbDirection==null&&reentry==null&&ticks%8==0){
            var primary=landing==null?goal:landing;
            glideMargin=margin(primary);
            if(!hasFuel&&rocketTicks<=0&&glideMargin<0&&position.y>actor.level().getMinY()){
                var alternate=chooseLanding(true);
                if(alternate!=null&&margin(alternate.key().feet())>=0){
                    recover("GLIDE_RESERVE_LOW");
                    divert(alternate);
                }
            }
        }
        if (!recovering() && climbDirection == null && reentry == null && missedLanding(position)) {
            beginGoAround(position, target, hasFuel || rocketTicks > 0,"MISSED_LANDING");
        }
        if (climbDirection != null && ticks - goAroundStarted >= 75)
            retryGoAround(position,target,hasFuel || rocketTicks>0,"GO_AROUND_NOT_ESTABLISHED");
        if (climbDirection != null) {
            phase = "go_around";
            precisionTicks++;
            return steerGoAround(rocketTicks,availableBoostTicks,target);
        }
        if (reentry != null) {
            double toEntry=position.subtract(reentry).horizontalDistance();
            if (toEntry > 7 || position.y > reentry.y + 4) {
                phase = "reentry";
                precisionTicks++;
                boolean boost=boostAvailable && rocketTicks==0 && toEntry>24
                        && (speed<.5 || position.y<reentry.y-3) && position.y<reentry.y+4;
                boolean clear=chooseControl(reentry,null,boost?availableBoostTicks:rocketTicks);
                body.look(yaw,pitch);
                if (missingCourse >= 8 || ticks-goAroundStarted >= 170)
                    beginGoAround(position,target,hasFuel || rocketTicks>0,"NO_SAFE_REENTRY");
                return boost && clear && !recovering();
            }
            reentry = null;
        }
        while (waypoint<course.size() && course.get(waypoint).distanceToSqr(position)<25) waypoint++;
        boolean rollingCruise=!recovering() && cruiseAim!=null && landing==null;
        boolean followingCourse=!recovering() && (waypoint<course.size() || rollingCruise);
        double approachDistance = Math.max(24, speed * 28 + Math.max(0, position.y - target.y));
        if (recovering() || landing != null || !followingCourse && distance < approachDistance) {
            if(landing!=null&&(!safe(landing)||position.y<landing.getY()-.15
                    ||recovering()&&ticks%8==0&&margin(landing)<0)){
                if(landingApproach!=null)recordApproach(landingApproach,"LANDING_INVALIDATED");
                landing=null;landingApproach=null;searchAt=ticks;
            }
            if (ticks >= searchAt && landing==null) {
                var available = chooseLanding(recovering() || position.y < goal.getY() - 1);
                landingApproach=available;
                if (available!=null) {
                    approachHeading=available.heading();
                    if(recovering())alternateFeet=available.key().feet();
                    recordApproach(available,recovering()?"divert":"selected");
                    if (available.viaEntry()) {
                        reentry=available.entry();
                        goAroundStarted=ticks;
                    }
                }
                landing = available==null?null:available.key().feet();
                searchAt = ticks + 8;
            }
        }
        Vec3 destination = landing == null ? null : Vec3.atBottomCenterOf(landing);
        double remaining = destination == null ? distance : destination.subtract(position).horizontalDistance();
        phase = recovering() ? "recovery" : destination == null ? "cruise" : remaining <= 8 ? "landing" : "approach";
        Vec3 aim;
        if (destination != null) {
            double along = destination.subtract(position).dot(approachHeading);
            aim = recovering() ? destination : destination.add(approachHeading.scale(14 - along));
        } else if (recovering()) {
            Vec3 heading = horizontalHeading();
            aim = position.add(heading.scale(12)).add(0, -2, 0);
        } else if (rollingCruise) {
            phase=holding?"waiting_for_chunks":"cruise";
            aim=cruiseAim;
        } else if (followingCourse) {
            phase="waypoint";
            aim=course.get(waypoint);
        } else {
            aim = target.add(0, Math.max(7, Math.min(24, distance * .14)), 0);
        }
        // Reuse the same pose, momentum and rocket state when handing off within a leg.
        if (destination==null && !recovering() && !holding && distance>approachDistance) {
            var next=aim.subtract(position);
            var momentum=actor.getDeltaMovement();
            if (clearance.open(position,position.add(next.normalize().scale(Math.min(9,next.length()))))
                    && clearance.open(position,position.add(momentum.scale(5)))) air=null;
        }
        if (air==null) cruiseTicks++;
        else precisionTicks++;
        double boostDistance=aim.subtract(position).horizontalDistance();
        if (air==null && distance>100 && boostDistance>=42 && course.size()<=1
                && !recovering() && !holding && destination==null) {
            float direct=(float)(Math.toDegrees(Math.atan2(aim.z-position.z,aim.x-position.x))-90);
            float turn=Mth.wrapDegrees(direct-yaw);
            double gravity=((FlightGravity)actor).aicraft$flightGravity();
            if (Math.abs(turn)<=18) {
                var control=glidePlan.choose(actor,goal,aim,pitch,gravity,rocketTicks,boostAvailable);
                if (control!=null) {
                    float nextPitch=pitch+Mth.clamp(control.pitch()-pitch,-14f,14f);
                    int power=control.fire()?availableBoostTicks:rocketTicks;
                    // A long forecast is only advisory. Validate the actual rate-limited command each tick.
                    if (Double.isFinite(trajectory(position,actor.getDeltaMovement(),aim,null,direct,nextPitch,gravity,power))) {
                        yaw=direct;
                        pitch=nextPitch;
                        missingCourse=0;
                        body.look(yaw,pitch);
                        return control.fire();
                    }
                }
            }
        }
        glidePlan.reset();
        boolean requestBoost = !recovering() && !holding && boostAvailable && rocketTicks <= 0 && destination == null
                && (boostDistance>14 || followingCourse && boostDistance>6 && aim.y-position.y>4)
                && (speed < .55 || position.y + Math.max(1, boostDistance * .10) < aim.y);
        boolean boostCourse = false;
        if (requestBoost) boostCourse = chooseControl(aim, destination, availableBoostTicks);
        else if (air!=null || ticks % 2 == 1 || rocketTicks > 0) chooseControl(aim, destination, rocketTicks);
        body.look(yaw, pitch);
        if (missingCourse >= 8 && !recovering()) {
            if (landingApproach!=null) beginGoAround(position,target,hasFuel || rocketTicks>0,"NO_SAFE_FINAL_APPROACH");
            else recover("NO_SAFE_FLIGHT_COURSE");
        }
        return requestBoost && boostCourse && !recovering();
    }

    private boolean steerDeparture(int rocketTicks,int availableBoostTicks) {
        phase="takeoff";
        pitch=-90;
        var position=actor.position();
        var velocity=actor.getDeltaMovement();
        double gravity=((FlightGravity)actor).aicraft$flightGravity();
        boolean ignite=availableBoostTicks>0 && rocketTicks==0;
        boolean powered=ignite && Double.isFinite(trajectory(position,velocity,departureAim,null,yaw,pitch,gravity,availableBoostTicks));
        if (powered || Double.isFinite(trajectory(position,velocity,departureAim,null,yaw,pitch,gravity,rocketTicks)))
            missingCourse=0;
        else missingCourse+=2;
        body.look(yaw,pitch);
        if (missingCourse>=8) recover("NO_SAFE_TAKEOFF_COURSE");
        return powered && !recovering();
    }

    private boolean missedLanding(Vec3 position) {
        if (landing == null) return false;
        double along = Vec3.atBottomCenterOf(landing).subtract(position).dot(approachHeading);
        return position.y < landing.getY() - .18 || along < -10 && position.y > landing.getY() + 2;
    }

    private void beginGoAround(Vec3 position,Vec3 target,boolean hasThrust,String reason) {
        if (landingApproach!=null) {
            rejectedApproaches.add(landingApproach.key());
            recordApproach(landingApproach,reason);
        }
        if (!hasThrust || goArounds >= MAX_GO_AROUNDS) {
            recover(hasThrust ? "GO_AROUND_LIMIT" : "GO_AROUND_NO_THRUST");
            return;
        }
        goArounds++;
        goAroundStarted = ticks;
        reentry=null;
        missingCourse=0;
        landing = null;
        landingApproach=null;
        approachHeading = null;
        searchAt = 0;
        waypoint = course.size();
        var outward = position.subtract(target).multiply(1,0,1).normalize();
        if (outward.lengthSqr() == 0) outward = horizontalHeading();
        var side = new Vec3(-outward.z,0,outward.x);
        boolean flip=climbDirection==null?side.dot(horizontalHeading())<0:side.dot(climbDirection)>0;
        if (flip) side = side.scale(-1);
        // Clear the platform's side before turning back above it.
        climbDirection = outward.add(side).normalize();
        climbHeight = Math.max(position.y + 9,target.y + 13);
    }

    private void retryGoAround(Vec3 position,Vec3 target,boolean hasThrust,String reason) {
        if (hasThrust && goArounds<MAX_GO_AROUNDS) beginGoAround(position,target,true,reason);
        else recover(reason);
    }

    private void recordApproach(LandingApproach approach,String result) {
        if (landingAttempts.size()>=12) return;
        var speed=actor.getDeltaMovement();
        var entry=approach.entry();
        landingAttempts.add(Map.of("feet",WorldAccess.coords(approach.key().feet()),"direction",approach.key().direction(),
                "entry",List.of(entry.x,entry.y,entry.z),"position",WorldAccess.coords(actor.blockPosition()),
                "horizontalSpeed",speed.horizontalDistance(),"verticalSpeed",speed.y,"result",result));
    }

    private boolean steerGoAround(int rocketTicks,int availableBoostTicks,Vec3 target) {
        var position = actor.position();
        var velocity = actor.getDeltaMovement();
        var ahead = position.add(climbDirection.scale(7));
        var aim = new Vec3(ahead.x,climbHeight,ahead.z);
        float escapeYaw = (float)(Math.toDegrees(Math.atan2(climbDirection.z,climbDirection.x)) - 90);
        if (rocketTicks == 0) {
            float turn = Mth.wrapDegrees(escapeYaw - yaw);
            float nextYaw = yaw + Mth.clamp(turn,-26f,26f);
            float nextPitch = pitch + Mth.clamp(-62f - pitch,-14f,14f);
            double gravity = ((FlightGravity)actor).aicraft$flightGravity();
            boolean ready = availableBoostTicks>0 && Math.abs(turn) <= 26 && nextPitch <= -42;
            // Establish the climbing attitude before evaluating the rocket trajectory.
            if (Double.isFinite(trajectory(position,velocity,aim,null,nextYaw,nextPitch,gravity,ready?availableBoostTicks:0))) {
                yaw = nextYaw;
                pitch = nextPitch;
                missingCourse = 0;
                body.look(yaw,pitch);
                return ready;
            }
        }
        chooseControl(aim,null,rocketTicks);
        body.look(yaw,pitch);
        if (missingCourse >= 16) retryGoAround(position,target,availableBoostTicks>0 || rocketTicks>0,"NO_SAFE_GO_AROUND");
        return false;
    }

    private final net.minecraft.server.level.ServerLevel originLevel;
    private final List<Map<String,Object>> controls=new ArrayList<>();
    private int stableGround;
    boolean controls(net.minecraft.server.level.ServerPlayer p){return actor==p&&actor.level()==originLevel;}
    String cleanupTick() {
        if (!body.online() || !actor.isAlive()) return "BODY_UNAVAILABLE";
        recoveryTicks++;
        if(actor.isInWater())return "WATER_HANDOFF";
        if(actor.onGround()){
            body.stop();
            if(actor.getDeltaMovement().horizontalDistance()>.12||actor.isFallFlying())stableGround=0;
            else if(++stableGround>=3)return "LANDED";
            return null;
        }
        stableGround=0;
        if(!actor.isFallFlying())actor.tryToStartFallFlying();
        if(actor.isFallFlying())steer(FlightRockets.attachedTicks(actor),0);
        return null;
    }

    private Vec3 horizontalHeading() {
        Vec3 velocity = actor.getDeltaMovement().multiply(1, 0, 1);
        return velocity.horizontalDistance() > .12 ? velocity.normalize() : actor.getLookAngle().multiply(1, 0, 1).normalize();
    }

    private double margin(BlockPos feet){
        var velocity=actor.getDeltaMovement();
        var offset=Vec3.atBottomCenterOf(feet).subtract(actor.position());
        var horizontal=offset.multiply(1,0,1);
        double closing=velocity.dot(horizontal.normalize());
        double usableHeight=-offset.y+Math.min(0,velocity.y)*3;
        return Math.max(4,usableHeight*5.5+Math.max(0,closing)*8)-horizontal.length()-Math.max(0,-closing)*6;
    }
    private void divert(LandingApproach alternate){
        landingApproach=alternate;
        landing=alternateFeet=alternate.key().feet();
        approachHeading=alternate.heading();
        recordApproach(alternate,"divert");
    }
    private LandingApproach chooseLanding(boolean local) {
        Vec3 position = actor.position();
        Vec3 ahead = position.add(horizontalHeading().scale(Math.min(7, actor.getDeltaMovement().horizontalDistance() * 8)));
        BlockPos center = local ? BlockPos.containing(ahead) : goal;
        int baseY = local ? Math.min(center.getY(), actor.level().getMaxY() - 1) : Math.min(goal.getY() + 2, (int) Math.floor(position.y + .4));
        var sites=new ArrayList<LandingSite>();
        int radius = local ? 8 : 5;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx*dx + dz*dz > radius*radius) continue;
                for (int dy = 0; dy <= (local ? 20 : 6); dy++) {
                    var candidate = new BlockPos(center.getX()+dx, baseY-dy, center.getZ()+dz);
                    Vec3 spot = Vec3.atBottomCenterOf(candidate);
                    Vec3 delta = spot.subtract(position);
                    double distance = delta.horizontalDistance();
                    double drop = -delta.y;
                    if (drop < -.35 || distance > Math.max(4, drop * 5.5 + actor.getDeltaMovement().horizontalDistance() * 8)) continue;
                    double score = local ? spot.distanceToSqr(ahead) : candidate.distSqr(goal) * 3 + distance * .25;
                    if ((!local||margin(candidate)>=0)&&safe(candidate)) sites.add(new LandingSite(candidate,score));
                }
            }
        }
        if(local){
            // Sample loaded surface columns beyond the local downward scan. Avoid
            // synchronous generation and reject sites behind an unaffordable turn.
            var level=actor.level();
            var heading=horizontalHeading();
            for(int ring:new int[]{8,16,24,32,48,64})for(int i=0;i<16;i++){
                double angle=i*Math.PI/8;
                var column=BlockPos.containing(position.add(Math.cos(angle)*ring,0,Math.sin(angle)*ring));
                var chunk=level.getChunkSource().getChunkNow(column.getX()>>4,column.getZ()>>4);
                if(chunk==null)continue;
                int y=chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,column.getX()&15,column.getZ()&15)+1;
                var feet=new BlockPos(column.getX(),y,column.getZ());
                if(y>position.y+.15||y<=level.getMinY()||margin(feet)<0||!safe(feet))continue;
                double turn=1-heading.dot(Vec3.atBottomCenterOf(feet).subtract(position).multiply(1,0,1).normalize());
                sites.add(new LandingSite(feet,ring*ring+turn*100+(position.y-y)*2));
            }
        }
        sites.sort(Comparator.comparingDouble(LandingSite::score));
        for (var site : sites.stream().limit(local?24:18).toList()) {
            var spot=Vec3.atBottomCenterOf(site.feet());
            var inbound=spot.subtract(position).multiply(1,0,1);
            if (inbound.horizontalDistance()<3) inbound=horizontalHeading();
            int direction=Math.floorMod((int)Math.round(Math.atan2(inbound.z,inbound.x)*LANDING_DIRECTIONS/(2*Math.PI)),LANDING_DIRECTIONS);
            if (local && clear(position.add(0,.35,0),spot.add(0,.45,0)))
                return new LandingApproach(new LandingKey(site.feet(),direction),inbound.normalize(),spot,false);
            for (int offset : new int[]{0,-1,1,-2,2,-4,4,8}) {
                if (local) break;
                int axis=Math.floorMod(direction+offset,LANDING_DIRECTIONS);
                var key=new LandingKey(site.feet(),axis);
                if (rejectedApproaches.contains(key)) continue;
                double angle=axis*(2*Math.PI/LANDING_DIRECTIONS);
                var heading=new Vec3(Math.cos(angle),0,Math.sin(angle));
                var entry=spot.subtract(heading.scale(24)).add(0,6,0);
                if (!approachClear(entry,spot)) continue;
                boolean direct=Math.abs(offset)<=1 && position.y>=spot.y+.5
                        && clear(position.add(0,.35,0),spot.add(0,.45,0));
                if (direct || clear(position.add(0,.35,0),entry.add(0,.35,0)))
                    return new LandingApproach(key,heading,entry,!direct);
            }
        }
        return null;
    }

    private boolean approachClear(Vec3 entry,Vec3 spot) {
        if (!clear(spot.add(0,.4,0),spot.add(0,12,0))) return false;
        var next=spot.add(0,.2,0);
        var prior=entry;
        Vec3 origin=actor.position();
        for (int i=1;i<=8;i++) {
            var point=entry.lerp(next,i/8.0);
            if (!sweep(origin,prior,point)) return false;
            prior=point;
        }
        return true;
    }

    private boolean safe(BlockPos feet) {
        var level = actor.level();
        var support = WorldAccess.state(level, feet.below());
        if (support == null || support.is(Blocks.MAGMA_BLOCK) || support.is(Blocks.CACTUS) || support.is(Blocks.CAMPFIRE)
                || support.is(Blocks.SOUL_CAMPFIRE) || !WorldAccess.standable(level, actor, feet)) return false;
        var lower = WorldAccess.state(level, feet);
        var upper = WorldAccess.state(level, feet.above());
        return lower != null && upper != null && lower.isAir() && upper.isAir()
                && level.noCollision(actor, actor.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.atBottomCenterOf(feet)));
    }

    private boolean chooseControl(Vec3 aim, Vec3 destination, int rocketTicks) {
        Vec3 position = actor.position();
        Vec3 velocity = actor.getDeltaMovement();
        Vec3 vector = aim.subtract(position);
        float targetYaw = vector.horizontalDistance() < .5 ? yaw : (float) (Math.toDegrees(Math.atan2(vector.z, vector.x)) - 90);
        double gravity = ((FlightGravity)actor).aicraft$flightGravity();
        double best = Double.POSITIVE_INFINITY;
        float chosenYaw = yaw;
        float chosenPitch = pitch;
        float[] pitches = climbDirection != null ? CLIMB_PITCHES : air!=null ? PRECISION_PITCHES : PITCHES;
        float[] turns=air!=null ? PRECISION_TURNS : destination!=null && !recovering() ? FINAL_TURNS : TURNS;
        int yawCount=0, pitchCount=0;
        for (float turn:turns)
            yawCount=appendAngle(candidateYaw,yawCount,yaw+Mth.clamp(Mth.wrapDegrees(targetYaw+turn-yaw),-26f,26f));
        for (float candidate:pitches)
            pitchCount=appendAngle(candidatePitch,pitchCount,pitch+Mth.clamp(candidate-pitch,-14f,14f));
        for (int y=0;y<yawCount;y++) {
            float nextYaw=candidateYaw[y];
            for (int p=0;p<pitchCount;p++) {
                float nextPitch=candidatePitch[p];
                double score = trajectory(position, velocity, aim, destination, nextYaw, nextPitch, gravity, rocketTicks);
                if (score < best) {
                    best = score;
                    chosenYaw = nextYaw;
                    chosenPitch = nextPitch;
                }
            }
        }
        if (ticks%10==0 || !Double.isFinite(best)){
            if(controls.size()>=24)controls.removeFirst();
            controls.add(Map.of("tick",ticks,"phase",phase,"aim",List.of(aim.x,aim.y,aim.z),
                    "velocity",List.of(velocity.x,velocity.y,velocity.z),"position",List.of(position.x,position.y,position.z),
                    "score",Double.isFinite(best)?best:"NO_CLEAR_TRAJECTORY","boostTicks",rocketTicks));
        }
        if (!Double.isFinite(best)) {
            missingCourse += 2;
            // Keep steering from the real momentum rather than turning toward the last blocked ray.
            Vec3 escape = horizontalHeading();
            float heading = (float) (Math.toDegrees(Math.atan2(escape.z, escape.x)) - 90);
            yaw += Mth.clamp(Mth.wrapDegrees(heading - yaw + 23), -20f, 20f);
            pitch = Math.max(-20, pitch - 10);
            return false;
        }
        missingCourse = 0;
        yaw = chosenYaw;
        pitch = chosenPitch;
        return true;
    }

    // Rate limiting maps several controls to the same angle. Forecast each distinct trajectory once.
    private static int appendAngle(float[] angles,int count,float value) {
        for (int i=0;i<count;i++) if (angles[i]==value) return count;
        angles[count]=value;
        return count+1;
    }

    private double trajectory(Vec3 position, Vec3 velocity, Vec3 aim, Vec3 destination,
                              float nextYaw, float nextPitch, double gravity, int rocketTicks) {
        Vec3 origin = position;
        Vec3 direction = Vec3.directionFromRotation(nextPitch, nextYaw);
        int horizon = destination == null ? HORIZON : LANDING_HORIZON;
        for (int step = 0; step < horizon; step++) {
            if (step < rocketTicks) velocity = velocity.scale(.5).add(direction.scale(.85));
            velocity = glide(velocity, direction, nextPitch, gravity);
            Vec3 next = position.add(velocity);
            if (destination != null && position.y >= destination.y && next.y <= destination.y) {
                double fraction = (position.y - destination.y) / Math.max(.0001, position.y - next.y);
                Vec3 touch = position.lerp(next, fraction);
                if (canTouchDown(touch,destination,velocity)
                        && sweep(origin, position, touch.add(0,.02,0))) {
                    // Score both contact and estimated roll-out on the verified runway.
                    var roll=velocity.multiply(1,0,1).scale(1.8);
                    double miss=touch.subtract(destination).horizontalDistance();
                    double stopped=touch.add(roll).subtract(destination).horizontalDistance();
                    return -25 + miss*1.5 + stopped*1.6 + velocity.horizontalDistance()*5;
                }
            }
            if (!sweep(origin, position, next) || air!=null && step<3 && !air.clearMovement(position,next))
                return Double.POSITIVE_INFINITY;
            position = next;
        }
        Vec3 error = aim.subtract(position);
        double score = destination == null || recovering()
                ? error.horizontalDistance() + Math.abs(error.y) * 1.8
                : approachError(position,velocity,destination,approachHeading);
        return score + Math.abs(Mth.wrapDegrees(nextYaw-yaw)) * .016;
    }

    static double approachError(Vec3 position,Vec3 velocity,Vec3 destination,Vec3 approachHeading) {
        var offset = destination.subtract(position);
        double along = offset.dot(approachHeading);
        double crossTrack = offset.multiply(1,0,1).subtract(approachHeading.scale(along)).length();
        double desiredHeight = destination.y + Math.max(0,along) * .22;
        double closing=velocity.dot(approachHeading);
        double late = Math.max(0,-along);
        double overshoot=Math.max(0,closing*3-Math.max(0,along));
        double speed = velocity.horizontalDistance();
        double desiredSpeed = Mth.clamp(.52 + along * .025, .52, 1.2);
        return crossTrack * 4 + Math.abs(position.y - desiredHeight) * 5 + late * 4 + overshoot*2
                + Math.max(0,speed - desiredSpeed) * 5
                + Math.max(0,-closing)*Math.min(8,Math.max(0,along));
    }

    private boolean canTouchDown(Vec3 touch,Vec3 destination,Vec3 velocity) {
        if (velocity.y <= -.46 || touch.subtract(destination).horizontalDistance() > 10) return false;
        var floor = BlockPos.containing(touch.x,destination.y,touch.z);
        if (!safe(floor)) return false;
        var forward = velocity.multiply(1,0,1);
        if (forward.horizontalDistance() <= .38) return true;
        // A faster touchdown needs support along the remaining ground motion.
        for (int tick = 1; tick <= 3; tick++) {
            var runway = touch.add(forward.scale(tick));
            if (!safe(BlockPos.containing(runway.x,destination.y,runway.z))) return false;
        }
        return true;
    }

    private boolean sweep(Vec3 origin, Vec3 from, Vec3 to) {
        if (air!=null) return air.clear(from,to);
        var level = actor.level();
        var start = actor.getBoundingBox().move(from.subtract(origin));
        var swept = start.expandTowards(to.subtract(from));
        return to.y > level.getMinY() - 1 && WorldAccess.loadedRay(level, from, to) &&
                WorldAccess.loadedRay(level, new Vec3(swept.minX,swept.minY,swept.minZ), new Vec3(swept.maxX,swept.maxY,swept.maxZ))
                && level.noCollision(actor, swept.deflate(.018));
    }

    private boolean clear(Vec3 start, Vec3 end) {
        var level = actor.level();
        return WorldAccess.loadedRay(level, start, end) && level.clip(new ClipContext(start, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, actor)).getType() == HitResult.Type.MISS;
    }

    static Vec3 glide(Vec3 velocity, Vec3 look, float pitch, double gravity) {
        double horizontalLook = look.horizontalDistance();
        double horizontalSpeed = velocity.horizontalDistance();
        double lift = horizontalLook * horizontalLook;
        Vec3 v = velocity.add(0, gravity * (lift * .75 - 1), 0);
        if (horizontalLook > 0) {
            double x = look.x / horizontalLook;
            double z = look.z / horizontalLook;
            if (v.y < 0) {
                double slip = -v.y * .1 * lift;
                v = v.add(x * slip, slip, z * slip);
            }
            if (pitch < 0) {
                double climb = horizontalSpeed * look.y * .04;
                v = v.add(-x * climb, climb * 3.2, -z * climb);
            }
            v = v.add((x * horizontalSpeed - v.x) * .1, 0, (z * horizontalSpeed - v.z) * .1);
        }
        return v.multiply(.99,.98,.99);
    }
}
