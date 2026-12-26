package dev.aicraft.v1;

import com.google.gson.*;
import dev.aicraft.baritone.api.pathing.goals.*;
import net.minecraft.core.BlockPos;
import java.util.*;

/** Read-only local walk search. Expensive searches are throttled by dimension and stance. */
final class RespawnDescent {
    static final String TOOL="recovery.descend";
    private RespawnDescent(){}
    static List<BlockPos> candidates(JsonObject goal,RobotBody body){
        var actor=body.player();
        if(!actor.onGround()||actor.isInWater()||actor.isPassenger()||actor.isFallFlying())return List.of();
        var feet=actor.blockPosition();
        var world=actor.level();
        boolean automatic=goal!=null;
        if(MachineAccess.protectedAt(world,feet))return List.of();
        if(automatic){
            var death=goal.getAsJsonObject("lastDeath");
            boolean fresh=death!=null&&death.has("sequence")&&!death.get("sequence").equals(goal.get("descentReview"));
            if(fresh)goal.add("descentReview",death.get("sequence"));
            var last=goal.getAsJsonObject("lastResult");
            if(!fresh&&(last==null||"verified".equals(Warehouse.get(
                    last.get("receipt") instanceof JsonObject r?r:last,"state","verified"))
                    ||!Set.of("route.go","travel.go","world.goto","world.excavate","world.traverse").contains(Warehouse.get(last,"tool",""))))return List.of();
            String key=WorldAccess.dimension(world)+"/"+feet.toShortString();
            var attempts=goal.getAsJsonObject("descentAttempts");
            if(attempts==null)goal.add("descentAttempts",attempts=new JsonObject());
            long now=world.getGameTime();
            if(attempts.has(key)&&now-attempts.get(key).getAsLong()<1200)return List.of();
            attempts.addProperty(key,now);
            if(attempts.size()>24)attempts.remove(attempts.keySet().iterator().next());
        }
        var landings=new ArrayList<BlockPos>();
        int lower=0,nearby=0;
        for(int x=-10;x<=10;x++)for(int z=-10;z<=10;z++){
            int distance=x*x+z*z;
            if(distance==0||distance>100)continue;
            var column=feet.offset(x,0,z);
            Integer y=TerrainEnvironment.surfaceY(world,column);
            if(y==null)continue;
            int drop=feet.getY()-y;
            if(distance<=16){nearby++;if(drop>=3)lower++;}
            if(drop<2||drop>16)continue;
            var at=new BlockPos(column.getX(),y,column.getZ());
            if(SafeExcavation.safeStanding(world,actor,at)&&!MachineAccess.protectedAt(world,at))
                landings.add(at);
        }
        if(automatic&&(nearby<8||lower*2<nearby))return List.of();
        landings.sort(Comparator.comparingDouble(feet::distSqr));
        return landings.stream().limit(32).toList();
    }
    // Leaves are temporary footholds only. Never credit them as a final landing
    // unless they independently pass the normal safeStanding check.
    static boolean canopy(net.minecraft.server.level.ServerLevel world,net.minecraft.server.level.ServerPlayer actor,BlockPos at){
        var floor=at.below();
        var state=WorldAccess.state(world,floor);
        if(state==null||!state.is(net.minecraft.tags.BlockTags.LEAVES)||!SafeExcavation.dry(state)
                ||!SafeExcavation.dry(WorldAccess.state(world,at))||!SafeExcavation.dry(WorldAccess.state(world,at.above()))
                ||MachineAccess.protectedAt(world,at)||!WorldGuard.risk(world,floor).isEmpty())return false;
        var shape=state.getCollisionShape(world,floor);
        return !shape.isEmpty() && net.minecraft.world.level.block.Block.isShapeFullBlock(shape)
                &&world.noCollision(actor,actor.getDimensions(net.minecraft.world.entity.Pose.STANDING)
                        .makeBoundingBox(net.minecraft.world.phys.Vec3.atBottomCenterOf(at)));
    }
    static Navigation walk(RobotBody body,List<BlockPos> sites){
        var goal=new GoalComposite(sites.stream().map(GoalBlock::new).toArray(Goal[]::new));
        return new Navigation(body,sites.getFirst(),Navigation.Mode.FEET,null).goal(goal).descent();
    }
}
