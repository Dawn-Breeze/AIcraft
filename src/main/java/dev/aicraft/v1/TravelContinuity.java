package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;

/** The same encounter can span many Work instances. Never infer safety from timeout alone. */
final class TravelContinuity {
    int rounds;
    private int generation,lastTick,passStart=-1;
    private String dimension="";
    private BlockPos previous;
    private Set<UUID> group=Set.of();
    private final Set<UUID> screened=new HashSet<>();
    final Set<BlockPos> rejected=new LinkedHashSet<>();
    private RobotBody screenBody;
    private int screenGeneration=-1;
    private long edits;
    private double priorRange;
    Set<UUID> screened(RobotBody body){
        if(screenBody!=body||screenGeneration!=body.generation()){
            screened.clear();rejected.clear();rounds=0;screenBody=body;screenGeneration=body.generation();
        }
        return screened;
    }
    void clearPassing(){passStart=-1;}
    boolean passing(ServerPlayer p,List<Mob> nearby,int now){
        if(!p.onGround()||p.isOnFire()||p.getHealth()<14||p.hurtTime>0||nearby.size()>2)return false;
        double distance=nearby.stream().mapToDouble(p::distanceToSqr).min().orElse(0);
        if(distance<36||p.getDeltaMovement().horizontalDistanceSqr()<0.004)return false;
        if(passStart<0){passStart=now;priorRange=distance;}
        boolean movingClear=distance>=priorRange-0.1;
        priorRange=distance;
        return movingClear && now-passStart<40;
    }
    int begin(RobotBody body,List<Mob> nearby,int tick){
        clearPassing();
        var p=body.player();
        var ids=new HashSet<UUID>();
        for(var e:nearby)ids.add(e.getUUID());
        if(generation!=body.generation()||!dimension.equals(WorldAccess.dimension(p.level()))||
                tick-lastTick>600||Collections.disjoint(group,ids)||previous==null||previous.distSqr(p.blockPosition())>144){
            rounds=0;rejected.clear();
        }
        if(edits!=body.blockBreaks()){rejected.clear();edits=body.blockBreaks();}
        group=ids;dimension=WorldAccess.dimension(p.level());generation=body.generation();
        previous=p.blockPosition();lastTick=tick;
        return rounds;
    }
    void finish(RobotBody b,Work.Receipt result){
        if(!"THREAT_PERSISTS".equals(result.code())||b==null||!b.online()||previous==null||
                previous.distSqr(b.player().blockPosition())>144){rounds=0;rejected.clear();}
        else rounds=Math.min(8,rounds+1);
    }
}
