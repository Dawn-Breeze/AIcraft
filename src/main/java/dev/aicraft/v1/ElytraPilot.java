package dev.aicraft.v1;

import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Predicts a few vanilla glide steps. The server remains the sole owner of actual movement. */
final class ElytraPilot {
    private static final float[] TURNS = {0, -18, 18, -38, 38, -75, 75};
    private static final float[] PITCHES = {-28, -12, 0, 12, 24, 40};
    private static final int HORIZON = 9;
    private final RobotBody body;
    private final ServerPlayer actor;
    private final BlockPos goal;
    private final List<Vec3> course;
    private int waypoint;
    private BlockPos landing;
    private float yaw, pitch;
    private int ticks, recoveryTicks, searchAt, missingCourse;
    private String phase = "cruise";
    private String recovery = "";

    ElytraPilot(RobotBody body, BlockPos goal) {
        this(body,goal,List.of());
    }

    ElytraPilot(RobotBody body, BlockPos goal,List<Vec3> course) {
        this.body = body;
        this.actor = body.player();
        this.goal = goal;
        this.course = List.copyOf(course);
        yaw = actor.getYRot();
        pitch = actor.getXRot();
    }

    void recover(String reason) {
        if (!recovery.isEmpty()) return;
        recovery = reason;
        landing = null;
        searchAt = 0;
        phase = "recovery";
    }

    boolean recovering() { return !recovery.isEmpty(); }

    Map<String, Object> progress() {
        return Map.of("phase", phase, "recovery", recovery, "landing", landing == null ? java.util.List.of() : WorldAccess.coords(landing),
                "waypoint",waypoint,"waypoints",course.size(),
                "velocity", java.util.List.of(actor.getDeltaMovement().x, actor.getDeltaMovement().y, actor.getDeltaMovement().z));
    }

    boolean steer(int rocketTicks, boolean boostAvailable) {
        ticks++;
        Vec3 position = actor.position();
        Vec3 target = Vec3.atBottomCenterOf(goal);
        double speed = actor.getDeltaMovement().horizontalDistance();
        double distance = target.subtract(position).horizontalDistance();
        while (waypoint<course.size() && course.get(waypoint).distanceToSqr(position)<25) waypoint++;
        boolean followingCourse=!recovering() && waypoint<course.size();
        if (recovering() || landing != null || !followingCourse && distance < Math.max(16, speed * 19)) {
            if (ticks >= searchAt && (landing == null || !safe(landing) || position.y < landing.getY() - .15)) {
                landing = chooseLanding(recovering() || position.y < goal.getY() - 1);
                searchAt = ticks + 8;
            }
        }
        Vec3 destination = landing == null ? null : Vec3.atBottomCenterOf(landing);
        double remaining = destination == null ? distance : destination.subtract(position).horizontalDistance();
        phase = recovering() ? "recovery" : destination == null ? "cruise" : remaining <= 8 ? "landing" : "approach";
        Vec3 aim;
        if (destination != null) {
            double slopeHeight = Math.min(10, remaining * .26);
            aim = destination.add(0, slopeHeight, 0);
        } else if (recovering()) {
            Vec3 heading = horizontalHeading();
            aim = position.add(heading.scale(12)).add(0, -2, 0);
        } else if (followingCourse) {
            phase="waypoint";
            aim=course.get(waypoint);
        } else {
            aim = target.add(0, Math.max(7, Math.min(24, distance * .18)), 0);
        }
        double boostDistance=aim.subtract(position).horizontalDistance();
        boolean requestBoost = !recovering() && boostAvailable && rocketTicks <= 0 && destination == null
                && (boostDistance>14 || followingCourse && boostDistance>6 && aim.y-position.y>4)
                && (speed < .55 || position.y + Math.max(1, boostDistance * .10) < aim.y);
        boolean boostCourse = false;
        if (requestBoost) boostCourse = chooseControl(aim, destination, 18);
        else if (ticks % 2 == 1 || rocketTicks > 0) chooseControl(aim, destination, rocketTicks);
        body.look(yaw, pitch);
        if (missingCourse >= 8 && !recovering()) recover("NO_SAFE_FLIGHT_COURSE");
        return requestBoost && boostCourse && !recovering();
    }

    String cleanupTick() {
        if (!body.online() || !actor.isAlive()) return "BODY_UNAVAILABLE";
        if (actor.onGround()) return "LANDED";
        if (!actor.isFallFlying() && ++recoveryTicks >= 120) return "LANDING_UNCONFIRMED";
        if (!actor.isFallFlying()) return null;
        recoveryTicks++;
        steer(0, false);
        if (recoveryTicks == 180 || recoveryTicks == 210) {
            BlockPos below = BlockPos.containing(actor.position());
            for (int offset = 0; offset <= 2; offset++) {
                BlockPos feet = below.below(offset);
                if (safe(feet) && clear(actor.position().add(0, .15, 0), Vec3.atBottomCenterOf(feet).add(0, .15, 0))) {
                    actor.stopFallFlying();
                    break;
                }
            }
        }
        return recoveryTicks >= 240 ? "LANDING_UNCONFIRMED" : null;
    }

    private Vec3 horizontalHeading() {
        Vec3 velocity = actor.getDeltaMovement().multiply(1, 0, 1);
        return velocity.horizontalDistance() > .12 ? velocity.normalize() : actor.getLookAngle().multiply(1, 0, 1).normalize();
    }

    private BlockPos chooseLanding(boolean local) {
        Vec3 position = actor.position();
        Vec3 ahead = position.add(horizontalHeading().scale(Math.min(7, actor.getDeltaMovement().horizontalDistance() * 8)));
        BlockPos center = local ? BlockPos.containing(ahead) : goal;
        int baseY = local ? Math.min(center.getY(), actor.level().getMaxY() - 1) : Math.min(goal.getY() + 2, (int) Math.floor(position.y + .4));
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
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
                    if (score >= bestScore || !safe(candidate)) continue;
                    if (!clear(position.add(0, .35, 0), spot.add(0, .45, 0))) continue;
                    bestScore = score;
                    best = candidate;
                }
            }
        }
        return best;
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
        double gravity = actor.getAttributeValue(Attributes.GRAVITY);
        double best = Double.POSITIVE_INFINITY;
        float chosenYaw = yaw;
        float chosenPitch = pitch;
        for (float turn : TURNS) {
            float nextYaw = yaw + Mth.clamp(Mth.wrapDegrees(targetYaw + turn - yaw), -26f, 26f);
            for (float candidate : PITCHES) {
                float nextPitch = pitch + Mth.clamp(candidate - pitch, -14f, 14f);
                double score = trajectory(position, velocity, aim, destination, nextYaw, nextPitch, gravity, rocketTicks);
                if (score < best) {
                    best = score;
                    chosenYaw = nextYaw;
                    chosenPitch = nextPitch;
                }
            }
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

    private double trajectory(Vec3 position, Vec3 velocity, Vec3 aim, Vec3 destination,
                              float nextYaw, float nextPitch, double gravity, int rocketTicks) {
        Vec3 origin = position;
        Vec3 direction = Vec3.directionFromRotation(nextPitch, nextYaw);
        for (int step = 0; step < HORIZON; step++) {
            velocity = glide(velocity, direction, nextPitch, gravity);
            Vec3 next = position.add(velocity);
            if (destination != null && position.y >= destination.y && next.y <= destination.y) {
                double fraction = (position.y - destination.y) / Math.max(.0001, position.y - next.y);
                Vec3 touch = position.lerp(next, fraction);
                if (touch.subtract(destination).horizontalDistance() <= .85 && velocity.y > -.46
                        && sweep(origin, position, touch.add(0,.02,0))) {
                    return -18 + touch.distanceToSqr(destination) * 6 + velocity.horizontalDistance() * 3;
                }
            }
            if (!sweep(origin, position, next)) return Double.POSITIVE_INFINITY;
            position = next;
            if (step < rocketTicks) velocity = velocity.scale(.5).add(direction.scale(.85));
        }
        Vec3 error = aim.subtract(position);
        double score = error.horizontalDistance() + Math.abs(error.y) * 1.8;
        if (destination != null && position.y < destination.y + .35) score += 20;
        if (destination != null && position.subtract(destination).horizontalDistance() < 7) {
            score += velocity.horizontalDistance() * 3 + Math.max(0,-velocity.y-.28) * 10;
        }
        return score + Math.abs(Mth.wrapDegrees(nextYaw-yaw)) * .016;
    }

    private boolean sweep(Vec3 origin, Vec3 from, Vec3 to) {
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

    private static Vec3 glide(Vec3 velocity, Vec3 look, float pitch, double gravity) {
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
