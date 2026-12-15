package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.*;

/** A route point never grants container or editing rights. Authorization expires with its navigation. */
final class RecordedWalk implements Work {
    private static final Map<ServerLevel,RecordedWalk> running=Collections.synchronizedMap(new WeakHashMap<>());
    private final RobotBody body;
    private final ServerLevel world;
    private final MachineRuntime.Step step;
    private Navigation path;
    private int ticks;
    RecordedWalk(RobotBody body,MachineRuntime.Step step){
        this.body=body;this.world=body.player().level();this.step=step;
    }
    static boolean active(ServerLevel w,BlockPos p){
        var r=running.get(w);
        return r!=null && r.step.pos().equals(p);
    }
    static boolean valid(ServerLevel w,MachineRuntime.Step step){
        var pos=step.pos();
        var state=WorldAccess.state(w,pos);
        if(state==null||!WorldAccess.id(state).equals(step.raw().split(" ")[1]))return false;
        return state.isAir()||state.getBlock() instanceof BasePressurePlateBlock||state.getBlock() instanceof TripWireBlock
                ||Double.isFinite(MachineAccess.surface(w,pos));
    }
    public Receipt tick(){
        if(!body.online()||body.player().level()!=world||!valid(world,step)||++ticks>600){
            cancel();return Receipt.blocked("RECORDED_PATH_CHANGED_OR_BLOCKED");
        }
        if(path==null){
            path=new Navigation(body,step.pos(),Navigation.Mode.FEET,null).traversalOnly();
            running.put(world,this);
        }
        try{
            var result=path.tick();
            if(result!=null)cancel();
            return result;
        }catch(RuntimeException e){cancel();throw e;}
    }
    public void cancel(){
        running.remove(world,this);
        if(path!=null){path.cancel();path=null;}
    }
}
