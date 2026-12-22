package dev.aicraft.v1;

import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Single server writer. Only immutable values, never the path executor or world, cross threads. */
public final class GuideFeed {
    public record Actor(String dimension,BlockPos position,Vec3 feet,int entityId,UUID uuid,int health,int maxHealth,int food){
        public String vitals(){return "生命 "+health+"/"+maxHealth+"  饥饿 "+food+"/20";}
    }
    public record Route(String dimension,List<BlockPos> nodes,BlockPos target,UUID entity,BlockPos blocker){}
    public record Frame(Actor actor,Route route){}
    private static volatile Frame frame=new Frame(null,null);
    private static Route pending;
    private GuideFeed(){}
    public static Frame frame(){return frame;}
    public static Actor actor(){return frame.actor();}
    static void route(String dimension,List<BlockPos> nodes,BlockPos target,UUID entity,BlockPos blocker){
        pending=new Route(dimension,nodes,target==null?null:target.immutable(),entity,blocker==null?null:blocker.immutable());
    }
    static void mining(String dimension,BlockPos target){
        route(dimension,List.of(),target,null,null);
    }
    /** Extend an active approach only when it actually ends at the next excavation step. */
    static void excavation(String dimension,List<BlockPos> steps){
        if(steps.isEmpty())return;
        if(pending==null){route(dimension,steps,null,null,null);return;}
        if(!pending.dimension().equals(dimension))return;
        var nodes=pending.nodes();
        if(!nodes.isEmpty()){
            if(!nodes.getLast().equals(steps.getFirst()))return;
            var joined=new java.util.ArrayList<>(nodes);
            joined.addAll(steps.subList(1,steps.size()));
            steps=List.copyOf(joined);
        }
        route(dimension,steps,pending.target(),pending.entity(),pending.blocker());
    }
    static void publish(RobotBody body){
        var route=pending;
        pending=null;
        if(body==null||!body.online()||!body.player().isAlive()){
            if(frame.actor()!=null)frame=new Frame(null,null);
            return;
        }
        var p=body.player();
        var actor=new Actor(WorldAccess.dimension(p.level()),p.blockPosition().immutable(),p.position(),p.getId(),p.getUUID(),
                (int)Math.ceil(p.getHealth()),(int)p.getMaxHealth(),p.getFoodData().getFoodLevel());
        frame=new Frame(actor,route);
    }
}
