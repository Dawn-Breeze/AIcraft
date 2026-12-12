package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/** Reads only loaded server collision shapes. Recreate for each control tick. */
final class ElytraAirspace {
    private static final double EPSILON=1.0e-5;
    private final ServerPlayer actor;
    private final CollisionContext context;
    private final Map<Long,List<AABB>> cells=new HashMap<>();
    private final AABB glideBox;

    ElytraAirspace(ServerPlayer actor) {
        this.actor=actor;
        context=CollisionContext.of(actor);
        glideBox=actor.getDimensions(Pose.FALL_FLYING).makeBoundingBox(Vec3.ZERO);
    }

    boolean clear(Vec3 from,Vec3 to) { return clear(glideBox,from,to); }

    boolean clearMovement(Vec3 from,Vec3 to) {
        var motion=to.subtract(from);
        for (var axis : Direction.axisStepOrder(motion)) {
            double delta=motion.get(axis);
            if (delta==0) continue;
            var next=from.relative(axis.getPositive(),delta);
            if (!clear(from,next)) return false;
            from=next;
        }
        return true;
    }

    boolean open(Vec3 from,Vec3 to) {
        return clear(glideBox.inflate(1.25,1.5,1.25),from,to);
    }

    boolean standingJump(Vec3 from,double rise) {
        return standing(from,from.add(0,rise,0));
    }

    boolean standing(Vec3 from,Vec3 to) {
        var standing=actor.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.ZERO);
        return clear(standing,from,to);
    }

    private boolean clear(AABB box,Vec3 from,Vec3 to) {
        var bounds=box.move(from).expandTowards(to.subtract(from)).deflate(EPSILON);
        var world=actor.level();
        if (bounds.minY<world.getMinY() || bounds.maxY>=world.getMaxY()+1) return false;
        var pos=new BlockPos.MutableBlockPos();
        for (int x=Mth.floor(bounds.minX);x<=Mth.floor(bounds.maxX);x++) {
            // Fences and walls can extend above the cell that owns their collision shape.
            for (int y=Mth.floor(bounds.minY)-1;y<=Mth.floor(bounds.maxY);y++) {
                for (int z=Mth.floor(bounds.minZ);z<=Mth.floor(bounds.maxZ);z++) {
                    pos.set(x,y,z);
                    var obstacles=cells.computeIfAbsent(pos.asLong(),ignored -> read(pos));
                    for (var obstacle : obstacles) {
                        if (!obstacle.intersects(bounds)) continue;
                        // Expand the obstacle by the actual pose, then trace the moving feet.
                        var forbidden=new AABB(obstacle.minX-box.maxX,obstacle.minY-box.maxY,obstacle.minZ-box.maxZ,
                                obstacle.maxX-box.minX,obstacle.maxY-box.minY,obstacle.maxZ-box.minZ).deflate(EPSILON);
                        if (forbidden.contains(from) || forbidden.contains(to) || forbidden.clip(from,to).isPresent()) return false;
                    }
                }
            }
        }
        return true;
    }

    private List<AABB> read(BlockPos pos) {
        var world=actor.level();
        var state=WorldAccess.state(world,pos);
        if (state==null || !state.getFluidState().isEmpty() || state.is(Blocks.COBWEB)
                || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_GATEWAY) || state.is(Blocks.END_PORTAL))
            return List.of(new AABB(pos));
        var shape=state.getCollisionShape(world,pos,context);
        if (shape.isEmpty()) return List.of();
        var boxes=new ArrayList<AABB>();
        shape.forAllBoxes((a,b,c,d,e,f)->boxes.add(new AABB(a+pos.getX(),b+pos.getY(),c+pos.getZ(),
                d+pos.getX(),e+pos.getY(),f+pos.getZ())));
        return boxes;
    }
}
