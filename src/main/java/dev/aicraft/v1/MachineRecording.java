package dev.aicraft.v1;

import java.util.*;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.registries.BuiltInRegistries;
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
    private boolean overflow,precise;
    record Inlet(String method,String pos,String entityType,String stand,String look){}
    record Result(String steps,Inlet inlet,Map<String,String> station){}
    private StationTrace station;
    private boolean tracePath;
    private BlockPos lastFoot;
    private Direction heading;
    private boolean wasTrigger;
    private void track(){
        if(!tracePath||overflow||!owner.onGround()||(!sample.isEmpty()&&inlet==null))return;
        var foot=owner.blockPosition();
        if(foot.equals(lastFoot))return;
        var state=owner.level().getBlockState(foot);
        boolean trigger=state.getBlock() instanceof BasePressurePlateBlock||state.getBlock() instanceof TripWireBlock;
        if(lastFoot!=null && lastFoot.distSqr(foot)>9){error="路径出现跳跃或传送，请分段录制";return;}
        Direction dir=lastFoot==null?null:Direction.getApproximateNearest(foot.getX()-lastFoot.getX(),foot.getY()-lastFoot.getY(),foot.getZ()-lastFoot.getZ());
        if(lastFoot==null||trigger||wasTrigger||dir!=heading||foot.getY()!=lastFoot.getY()){
            if(lastFoot!=null&&heading!=null&&dir!=heading&&!wasTrigger)waypoint(lastFoot);
            waypoint(foot);
        }
        lastFoot=foot.immutable();heading=dir;wasTrigger=trigger;
    }
    private void waypoint(BlockPos p){
        String line="walk "+WorldAccess.id(owner.level().getBlockState(p))+" "+Warehouse.xyz(p);
        if(!steps.isEmpty()&&steps.getLast().equals(line))return;
        if(steps.size()>=24){overflow=true;return;}
        steps.add(line);
        last=owner.level().getServer().getTickCount();
    }
    private Inlet inlet,candidate;
    private ItemStack sample=ItemStack.EMPTY;
    private AbstractContainerMenu menu;
    private int before,slotCount,carried;
    private String error="";
    private boolean same(ItemStack stack){return ItemStack.isSameItemSameComponents(stack,sample);}
    private int deposited(){
        int total=0;
        for(var s:menu.slots)if(s.container!=owner.getInventory()&&same(s.getItem()))total+=s.getItem().getCount();
        return total;
    }
    private void accept(Inlet next){
        if(inlet!=null&&!inlet.equals(next))error="样例流向多个入口，请仅演示一个入口";
        if(inlet==null&&!steps.isEmpty())error="请先存入样例，再演示存入后的操作";
        inlet=next;
        last=owner.level().getServer().getTickCount();
    }
    public static void crafted(ServerPlayer player,ItemStack stack){
        var r=current;
        if(r!=null&&r.station!=null&&r.active(player))r.station.crafted(player.containerMenu,stack);
    }
    public static void clicked(Player player,AbstractContainerMenu menu,boolean after){
        var r=current;
        if(r!=null&&r.station!=null&&player==r.owner&&r.active(r.owner)){r.station.click(menu,after);return;}
        if(r==null||player!=r.owner||r.menu!=menu||r.sample.isEmpty()||!r.active(r.owner)||r.candidate==null)return;
        var slot=player.getInventory().getItem(8);
        int count=r.same(slot)?slot.getCount():0;
        int hand=r.same(menu.getCarried())?menu.getCarried().getCount():0;
        if(!after){
            r.before=r.deposited();r.slotCount=count;r.beforeHand=hand;return;
        }
        int moved=r.deposited()-r.before;
        int out=r.slotCount-count;
        if(out>0&&hand>r.beforeHand&&r.beforeHand==0&&out==hand)r.carried=hand;
        if(moved>0&&((moved==out&&hand==r.beforeHand)||(r.carried==r.beforeHand&&moved==r.beforeHand-hand&&out==0))){
            r.accept(r.candidate);
        }else if(moved!=0)r.error="请只从快捷栏第 9 格向入口转移样例，不要混入同类物品";
        if(hand>r.carried||hand==0)r.carried=0;
        else r.carried=hand;
    }
    private int beforeHand;
    private void opened(BlockPos pos,String type){
        if(sample.isEmpty()||owner.containerMenu==owner.inventoryMenu)return;
        menu=owner.containerMenu;
        candidate=new Inlet(type.isEmpty()?"容器":"实体容器",Warehouse.xyz(pos),type,"","");
        carried=0;
    }
    public static void interacted(Player player,Entity entity,Vec3 point){
        var r=current;
        if(r==null||player!=r.owner||!r.active(r.owner))return;
        String type=BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        if(entity instanceof net.minecraft.world.Container){
            r.opened(entity.blockPosition(),type);return;
        }
        if(point==null)return;
        if(entity instanceof net.minecraft.world.entity.decoration.ArmorStand||entity instanceof net.minecraft.world.entity.decoration.ItemFrame){
            r.add("entity "+type+" "+entity.getUUID()+" "+point.x+" "+point.y+" "+point.z+" "+Warehouse.xyz(entity.blockPosition()));
        }
    }
    public static void thrown(ServerPlayer p,ItemStack stack){
        var r=current;
        if(r==null||!r.active(p)||r.sample.isEmpty()||!r.same(stack)||p.getInventory().getSelectedSlot()!=8||p.containerMenu!=p.inventoryMenu)return;
        var hit=p.pick(p.blockInteractionRange(),0,false);
        if(!(hit instanceof net.minecraft.world.phys.BlockHitResult b)||hit.getType()!=net.minecraft.world.phys.HitResult.Type.BLOCK){
            r.error="定向投递时请对准实际入口方块";return;
        }
        var pos=Warehouse.xyz(b.getBlockPos());
        r.accept(new Inlet(p.level().getBlockState(b.getBlockPos()).is(Blocks.END_PORTAL)?"末地物流":"定向投递",pos,"",Warehouse.xyz(p.blockPosition()),pos));
    }

    private MachineRecording(ServerPlayer player){
        owner=player;
        dimension=WorldAccess.dimension(player.level());
    }
    static void start(ServerPlayer player,String dim,boolean sample,boolean precise){
        AICraft.instance.localPartner(player);
        if(!WorldAccess.dimension(player.level()).equals(dim))throw new IllegalArgumentException("请先进入目标维度");
        if(sample&&player.getInventory().getItem(8).isEmpty())throw new IllegalArgumentException("请先把样例物品放入快捷栏第 9 格");
        current=new MachineRecording(player);
        current.precise=precise;
        if(sample)current.sample=player.getInventory().getItem(8).copy();
        current.hint();
    }
    static void mode(boolean path,boolean station){
        current.tracePath=path;
        if(station){current.station=new StationTrace(current.owner);current.hint();}
    }
    static Result finish(ServerPlayer player){
        var session=current;
        current=null;
        if(session==null||!session.active(player))throw new IllegalStateException("录制中断，原流程已保留");
        AICraft.instance.localPartner(player).console().machines().trace("record.finish",Map.of(
            "mode",session.station==null?"flow":"station","dimension",session.dimension,"steps",session.steps.size(),"overflow",session.overflow,
            "actions",session.steps.stream().map(line->line.split(" ",2)[0]).toList()));
        if(session.overflow)throw new IllegalStateException("超过 24 步，原流程已保留，请缩短录制");
        if(!session.error.isEmpty())throw new IllegalStateException(session.error);
        if(!session.sample.isEmpty()&&session.inlet==null)throw new IllegalStateException("未确认第 9 格样例的去向，原设置已保留");
        return new Result(String.join("\n",session.steps),session.inlet,
                session.station==null?Map.of():session.station.finish());
    }
    static void tick(MinecraftServer server){
        var r=current;
        if(r==null)return;
        if(!r.active(r.owner)||r.owner.isRemoved()){current=null;return;}
        r.track();
        if(server.getTickCount()%20==0)r.hint();
    }
    static void clear(){current=null;}
    private boolean active(ServerPlayer p){
        return owner==p&&!p.level().getServer().isPublished()&&WorldAccess.dimension(p.level()).equals(dimension);
    }
    private void hint(){
        if(station!=null){owner.sendOverlayMessage(Component.literal("合成站 · "+station.hint()));return;}
        owner.sendOverlayMessage(Component.literal((sample.isEmpty()?"● 正在录制机器操作   ":inlet==null?"● 请存入快捷栏第 9 格样例   ":"● 入口已确认，演示后续动作   ")+(overflow?"超出步数":steps.size()+" 步")+"   T+C 结束并编辑"));
    }
    private void add(String line){
        if(station!=null){station.action(line);hint();return;}
        if(precise&&!line.startsWith("command ")){
            Vec3 pos=owner.position();
            line="pose "+pos.x+" "+pos.y+" "+pos.z+" "+owner.getYRot()+" "+owner.getXRot()+" "+owner.isShiftKeyDown()+" | "+line;
        }
        int now=owner.level().getServer().getTickCount();
        int pause=now-last;
        if(last==now&&!steps.isEmpty()&&steps.getLast().equals(line))return;
        if(last>=0&&pause>=10)steps.add("wait "+pause);
        if(steps.size()>=24||line.length()>480){overflow=true;hint();return;}
        steps.add(line);last=now;hint();
    }
    public static void used(ServerPlayer player,net.minecraft.world.phys.BlockHitResult hit){
        var pos=hit.getBlockPos();var face=hit.getDirection();
        var r=current;
        if(r==null||!r.active(player))return;
        var world=player.level();var state=world.getBlockState(pos);
        if(r.station!=null){
            if(state.is(Blocks.CRAFTING_TABLE)||world.getBlockEntity(pos) instanceof net.minecraft.world.Container){
                r.station.open(hit);r.hint();return;
            }
            if(!(state.getBlock() instanceof LeverBlock||state.getBlock() instanceof ButtonBlock||state.is(Blocks.NOTE_BLOCK)))return;
        }
        if(world.getBlockEntity(pos) instanceof net.minecraft.world.Container){r.opened(pos,"");return;}
        if(state.isAir())return;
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
