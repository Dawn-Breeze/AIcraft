package dev.aicraft.v1;

import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Outer loop for straight open flight. The pilot owns collision checks, takeoff and final approach. */
final class CruiseGlide {
    record Control(float pitch,boolean fire) {}
    private static final int HORIZON=80;
    private static final float DIVE=38, PULL=-38;
    private int dive, pull, coast, cycles, ticks, climbTicks, glideTicks;
    private boolean preparing;

    void reset() {
        dive=pull=coast=0;
        preparing=false;
    }

    Map<String,Integer> progress() {
        return Map.of("ticks",ticks,"cycles",cycles,"unpoweredTicks",glideTicks,"climbTicks",climbTicks);
    }

    Control choose(ServerPlayer actor,BlockPos goal,Vec3 aim,float pitch,double gravity,int boost,boolean canFire) {
        var pos=actor.position();
        var velocity=actor.getDeltaMovement();
        var heading=aim.subtract(pos).multiply(1,0,1).normalize();
        double distance=Vec3.atBottomCenterOf(goal).subtract(pos).horizontalDistance();
        double speed=velocity.horizontalDistance();
        if (speed>.5 && velocity.dot(heading)<speed*.94 || gravity<=0) return null;
        // Sample a band of loaded columns, including leaves and roof builds. Never query a chunk synchronously.
        var world=actor.level();
        double floor=goal.getY()-Math.min(4,Math.max(0,distance-110)*.16);
        int span=(int)Math.min(distance,112);
        for (int d=0;d<=span;d+=4) {
            for (int side=-1;side<=1;side++) {
                int x=Mth.floor(pos.x+heading.x*d-heading.z*side);
                int z=Mth.floor(pos.z+heading.z*d+heading.x*side);
                var chunk=world.getChunkSource().getChunkNow(x>>4,z>>4);
                if (chunk==null) return null;
                floor=Math.max(floor,chunk.getHeight(Heightmap.Types.MOTION_BLOCKING,x&15,z&15)+1);
            }
        }
        double height=pos.y-floor;
        if (height<6 || pos.y>=world.getMaxY()-3) return null;
        ticks++;
        // Avoid spending a rocket on the low horizontal speed at the crest of a pull-up.
        double trigger=12+Math.max(0,-velocity.y-.16)*12;
        double desired=Math.min(world.getMaxY()-5-floor,Math.min(42,11+(distance-80)*.095));
        boolean needClimb=height<=trigger && velocity.y<.08 && desired>height+2;
        if (boost>0 || canFire && (preparing || needClimb)) {
            dive=pull=coast=0;
            // Flatten while thrust is still available. Otherwise vertical inertia can overshoot a short runway.
            float climb=height>=desired-3 || boost>0 && boost<=4?0:height>desired-8?-24:-56;
            // Turn into the climb before lighting. A level rocket wastes much of its impulse.
            preparing=boost==0 && pitch>-30 && climb<=-30;
            if (!preparing) climbTicks++;
            return new Control(climb,boost==0 && !preparing);
        }
        preparing=false;
        glideTicks++;
        if (dive>0 && (height<16 || distance<154)) dive=0;
        if (pull>0 && dive==0 && (speed<.82 || height>=desired || distance<115)) {
            pull=0;
            coast=12;
        }
        if (dive==0 && pull==0 && coast==0) {
            coast=6;
            if (distance>245 && speed>=1.24 && height>23 && Math.abs(pitch)<8 && velocity.y<.1) {
                // Compare at the same horizon, including deceleration and the return to level flight.
                double best=score(velocity,heading,pitch,gravity,height,desired,0,0)+2;
                for (int down : new int[]{24,40,54}) for (int up : new int[]{16,22}) {
                    double score=score(velocity,heading,pitch,gravity,height,desired,down,up);
                    if (score>best) { best=score; dive=down; pull=up; }
                }
                if (dive>0) cycles++;
            }
        }
        if (dive>0) { dive--; return new Control(DIVE,false); }
        if (pull>0) { pull--; return new Control(PULL,false); }
        coast--;
        // Bleed excess height early, before the pilot takes over the approach.
        return new Control(pos.y-goal.getY()>Math.max(18,(distance-70)*.16) && height>21?18:0,false);
    }

    private static double score(Vec3 velocity,Vec3 heading,float pitch,double gravity,double height,
                                double desired,int down,int up) {
        double advance=0;
        for (int i=0;i<HORIZON;i++) {
            float target=i<down?DIVE:i<down+up?PULL:0;
            pitch+=Mth.clamp(target-pitch,-14f,14f);
            double angle=Math.toRadians(pitch);
            var look=heading.scale(Math.cos(angle)).add(0,-Math.sin(angle),0);
            velocity=ElytraPilot.glide(velocity,look,pitch,gravity);
            height+=velocity.y;
            if (height<17 || height>desired+8 && velocity.y>0) return Double.NEGATIVE_INFINITY;
            advance+=velocity.dot(heading);
        }
        // Value usable altitude, with a terminal speed credit to avoid choosing a near-stall.
        return advance+Math.min(height,desired)*4.5+velocity.dot(heading)*24;
    }
}
