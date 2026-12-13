package dev.aicraft.v1;

import java.util.*;
import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.*;
import net.minecraft.core.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** One owner's demonstration, confined to the integrated server thread. Never persists raw chat. */
public final class MachineRecording {
    private static MachineRecording current;
    private final ServerPlayer owner;
    private final String dimension;
    private final List<String> steps=new ArrayList<>();
    private int last=-1;
    private boolean overflow;

    private MachineRecording(ServerPlayer player){
        owner=player;
        dimension=WorldAccess.dimension(player.level());
    }
    static void start(ServerPlayer player,String dim){
        AICraft.instance.localPartner(player);
        if(!WorldAccess.dimension(player.level()).equals(dim))throw new IllegalArgumentException("请先进入目标维度");
        current=new MachineRecording(player);
        current.hint();
    }
    static String finish(ServerPlayer player){
        var session=current;
        current=null;
        if(session==null||!session.active(player))throw new IllegalStateException("录制中断，原流程已保留");
        AICraft.instance.localPartner(player).console().machines().trace("record.finish",Map.of(
            "dimension",session.dimension,"steps",session.steps.size(),"overflow",session.overflow,
            "actions",session.steps.stream().map(line->line.split(" ",2)[0]).toList()));
        if(session.overflow)throw new IllegalStateException("超过 24 步，原流程已保留，请缩短录制");
        return String.join("\n",session.steps);
    }
    static void tick(MinecraftServer server){
        var r=current;
        if(r==null)return;
        if(!r.active(r.owner)||r.owner.isRemoved()){current=null;return;}
        if(server.getTickCount()%20==0)r.hint();
    }
    static void clear(){current=null;}
    private boolean active(ServerPlayer p){
        return owner==p&&!p.level().getServer().isPublished()&&WorldAccess.dimension(p.level()).equals(dimension);
    }
    private void hint(){
        owner.sendOverlayMessage(Component.literal("● 正在录制机器操作   "+(overflow?"超出步数":steps.size()+" 步")+"   F8 结束并编辑"));
    }
    private void add(String line){
        int now=owner.level().getServer().getTickCount();
        int pause=now-last;
        if(last==now&&!steps.isEmpty()&&steps.getLast().equals(line))return;
        if(last>=0&&pause>=10)steps.add("wait "+pause);
        if(steps.size()>=24||line.length()>480){overflow=true;hint();return;}
        steps.add(line);last=now;hint();
    }
    public static void used(ServerPlayer player,BlockPos pos,Direction face){
        var r=current;
        if(r==null||!r.active(player))return;
        var world=player.level();var state=world.getBlockState(pos);
        if(world.getBlockEntity(pos) instanceof net.minecraft.world.Container||state.isAir())return;
        String xyz=Warehouse.xyz(pos);
        if(state.getBlock() instanceof LeverBlock)r.add("lever "+(state.getValue(BlockStateProperties.POWERED)?"on ":"off ")+xyz);
        else if(state.getBlock() instanceof ButtonBlock)r.add("button "+xyz);
        else r.add("right "+WorldAccess.id(state)+" "+face.getName()+" "+xyz);
    }
    public static boolean tap(ServerPlayer p,BlockPos pos,Direction face){
        var r=current;
        if(r==null||!r.active(p)||p.isSpectator()||!p.isWithinBlockInteractionRange(pos,0)||!p.level().mayInteract(p,pos))return false;
        var state=p.level().getBlockState(pos);
        if(!state.is(Blocks.NOTE_BLOCK))return false;
        state.attack(p.level(),pos,p);
        r.add("left "+WorldAccess.id(state)+" "+face.getName()+" "+Warehouse.xyz(pos));
        return true;
    }
    public static ParseResults<CommandSourceStack> observe(ParseResults<CommandSourceStack> parsed){
        var r=current;
        if(r==null||!(parsed.getContext().getSource().getEntity() instanceof ServerPlayer p)||!r.active(p))return parsed;
        String raw=parsed.getReader().getString().strip();
        if(raw.startsWith("/"))raw=raw.substring(1);
        if(!raw.matches("player\\s+[A-Za-z0-9_]{1,16}\\s+[^\\r\\n]+"))return parsed;
        String action="command /"+raw;
        return Commands.mapSource(parsed,source->source.withCallback((ok,value)->{
            if(ok&&value>0&&r==current&&r.active(p))r.add(action);
        },CommandResultCallback::chain));
    }
}
