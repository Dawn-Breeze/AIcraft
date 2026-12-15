package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import static dev.aicraft.v1.Warehouse.*;
import static dev.aicraft.v1.ProjectStock.*;

/** A bounded deposit, with an optional single dispatch per load. No probing outside the dock. */
final class MachineDeposit implements Work {
    final ProjectDesk desk;
    final RobotBody body;
    final Zone zone;
    final String machine,id;
    final int revision,amount;
    final boolean boxes;
    final int onlySlot;
    int moved,waited;
    Map<Integer,ItemStack> consignment;
    private void sent(int slot,int n){
        if(consignment!=null){
            var s=consignment.get(slot);s.shrink(n);if(s.isEmpty())consignment.remove(slot);
        }
        moved+=n;
    }
    Work travel;
    boolean dispatch;
    int actionIndex,delay,alignmentTicks,attempts;
    final List<MachineRuntime.Step> actions;
    String loadedKey="",priorKey="";
    MachineDeposit(ProjectDesk d,RobotBody b,JsonObject args){
        this(d,b,d.machines.resolveId(Tools.string(args,"id",80)),Tools.string(args,"zone",128),
            ProjectDesk.itemId(Tools.string(args,"item",128)),Tools.integer(args.get("amount"),"amount",1,100000),
            "full_box".equals(Warehouse.get(args,"form","")),-1);
        if(d.protectedKey(id))throw new IllegalArgumentException("母方块材料需手动处理");
    }
    MachineDeposit(ProjectDesk d,RobotBody b,String key,String label,String item,int count,boolean full,int slot){
        desk=d;body=b;machine=key;id=item;amount=count;boxes=full;onlySlot=slot;
        zone=d.machines.zones(machine).stream().filter(z->z.role.equals("存入")&&z.name.equals(label)).findFirst()
            .orElseThrow(()->new IllegalArgumentException("未登记此存入入口"));
        revision=d.machines.revision(machine);
        actions=zone.dispatchSteps().lines().filter(v->!v.isBlank()).map(MachineRuntime::step).toList();
    }
    boolean match(ItemStack s){
        if(s.isEmpty()||PortableStorage.reserved(s)||!zone.accepts(s))return false;
        return boxes?AssemblyStation.full(s,id):WorldAccess.item(s).equals(id);
    }
    Receipt fail(String code){desk.machines.trace("deposit.failed",Map.of("reason",code,"progress",progress()));return moved==0?Receipt.blocked(code,progress()):Receipt.partial(code,progress());}
    Receipt waitFor(String code){
        if(++waited>zone.wait*20)return fail(code);
        return null;
    }
    Receipt approach(BlockPos p,boolean feet){
        var actor=body.player();
        if(!WorldAccess.dimension(actor.level()).equals(zone.dimension)||actor.blockPosition().distSqr(p)>128*128)
            travel=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@deposit",zone.dimension,WorldAccess.coords(p),null,""),null);
        else travel=feet?new Navigation(body,p,Navigation.Mode.FEET,null).traversalOnly():MachineAccess.approach(body,p);
        return null;
    }
    public Receipt tick(){
        if(revision!=desk.machines.revision(machine))return fail("入口档案已变更");
        if(travel!=null){
            if(++attempts>72000)return fail("入口路径超时");
            var result=travel.tick();if(result==null)return null;
            cancel();if(!result.state().equals("verified"))return fail("无法抵达入口");return null;
        }
        var actor=body.player();var inv=actor.getInventory();
        if(actor.containerMenu!=actor.inventoryMenu)return fail("请先关闭容器");
        ServerLevel world=MachineFiles.level(desk.server,zone.dimension);
        if(world==null)return fail("入口维度不可用");
        if(actor.level()!=world||WorldAccess.state(world,zone.min())==null)return approach(zone.min(),false);
        boolean entity=zone.method.equals("实体容器");
        if(dispatch){
            if(delay>0){delay--;return null;}
            if(actionIndex<actions.size()){
                var action=actions.get(actionIndex);
                var p=action.pos();
                if(action.kind().equals("walk")){
                    if(actor.level()!=world || !RecordedWalk.valid(world,action))return fail("存入路径已变化");
                    if(!actor.blockPosition().equals(p)||!actor.onGround()){
                        travel=new RecordedWalk(body,action);return null;
                    }
                }else if(p!=null){
                    if(action.pose()!=null){
                        var stand=BlockPos.containing(action.pose().feet());
                        if(!stand.equals(actor.blockPosition()))return approach(stand,true);
                        if(!MachineAccess.stance(world,stand,p)||++alignmentTicks>50)return fail("存入后录制站位无效或无法对齐");
                        if(!action.pose().align(body))return null;
                        if(!action.contact(actor))return fail("录制站位无法触及存入后目标");
                        alignmentTicks=0;
                    }
                    if(!MachineAccess.stance(world,actor.blockPosition(),p)||!action.contact(actor))return approach(p,false);
                    if(!world.mayInteract(actor,p)||!actor.isWithinBlockInteractionRange(p,0))return fail("无法触及存入后操作目标");
                    body.lookAt(Vec3.atCenterOf(p));
                }
                if(entity&&actions.subList(0,actionIndex).stream().allMatch(a->a.kind().equals("wait")||a.kind().equals("walk"))){
                    var carts=scan(world,zone,true);
                    if(carts.size()!=1||!carts.getFirst().key().equals(loadedKey))return fail("操作前实体已变化，请检查入口");
                }
                if(action.kind().equals("wait"))delay=action.waitTicks()-1;
                else{
                    if(action.kind().equals("button")&&world.getBlockState(p).getBlock() instanceof ButtonBlock&&world.getBlockState(p).getValue(BlockStateProperties.POWERED))
                        return waitFor("按钮持续激活");
                    try{desk.machines.applyStep(world,actor,action,zone.min());}
                    catch(RuntimeException e){return fail("存入后操作第 "+(actionIndex+1)+" 步失败 · "+e.getMessage());}
                    if(action.kind().equals("command"))delay=19;
                }
                desk.machines.trace("deposit.action",Map.of("machine",machine,"zone",zone.name,"index",actionIndex,"kind",action.kind(),"moved",moved));
                actionIndex++;return null;
            }
            actionIndex=0;
            dispatch=false;priorKey=loadedKey;loadedKey="";waited=0;
            desk.log("machine.dispatch",progress());
            return null;
        }
        if(moved>=amount)return Set.of("容器","实体容器").contains(zone.method)?Receipt.verified(progress()):Receipt.partial("已投出，尚未确认入库",progress());
        int slot=-1;
        if(consignment!=null){
            for(var e:consignment.entrySet()){
                var s=inv.getItem(e.getKey());
                if(body.cargoSlot().test(e.getKey())||PortableStorage.reserved(s)||!zone.accepts(s)
                    ||!ItemStack.isSameItemSameComponents(s,e.getValue())||s.getCount()<e.getValue().getCount())
                    return fail("本次交付货物发生变化");
                if(slot<0)slot=e.getKey();
            }
        }else for(int i=0;i<36;i++)if((onlySlot<0||i==onlySlot)&&!body.cargoSlot().test(i)&&match(inv.getItem(i))){slot=i;break;}
        if(slot<0){
            if(!loadedKey.isBlank()&&zone.triggers()){dispatch=true;return null;}
            return fail("背包缺少入口允许的物品");
        }
        var stack=inv.getItem(slot);
        int need=consignment!=null?consignment.get(slot).getCount():Math.min(stack.getCount(),amount-moved);
        if(!entity&&!zone.method.equals("容器")){
            if(!actor.blockPosition().equals(pos(zone.stand)))return approach(pos(zone.stand),true);
            var target=pos(zone.look);
            if(!zone.has(target)||!close(actor,target)||zone.method.equals("末地物流")&&!world.getBlockState(target).is(net.minecraft.world.level.block.Blocks.END_PORTAL))
                return fail("投递目标不符合登记");
            body.lookAt(Vec3.atCenterOf(target));
            if(actor.drop(stack.copyWithCount(need),false,net.minecraft.util.Prediction.SERVER_ONLY)==null)return fail("投递失败");
            inv.removeItem(slot,need);sent(slot,need);
            desk.log("machine.dispatched",progress());
            if(moved==amount)dispatch=zone.triggers();
            return null;
        }
        if(waited>0&&waited%10!=0)return waitFor("等待容器超时");
        var bins=scan(world,zone,true);
        if(entity&&bins.size()>1)return fail("停靠范围内有多个实体容器");
        if(entity&&bins.isEmpty()){priorKey="";return waitFor("未等到实体容器");}
        bins.sort(Comparator.comparingDouble(bin->actor.distanceToSqr(Vec3.atCenterOf(bin.p()))));
        for(var bin:bins){
            if(entity&&bin.key().equals(priorKey))continue;
            if(entity&&!loadedKey.isEmpty()&&!bin.key().equals(loadedKey))return fail("装载中的实体已离开");
            int to=spaceSlot(bin.c(),stack);if(to<0)continue;
            if(bin.c() instanceof Entity e){
                if(!actor.isWithinEntityInteractionRange(e,0)||!MachineAccess.stance(world,actor.blockPosition(),bin.p())){
                    travel=new Navigation(body,bin.p(),Navigation.Mode.NEAR,null).traversalOnly();return null;
                }
            }else if(!close(actor,bin.p())){travel=MachineAccess.approach(body,bin.p()).container(bin.p());return null;}
            int n=move(inv,slot,bin.c(),to,need);
            if(n<=0)continue;
            sent(slot,n);waited=0;loadedKey=bin.key();
            dispatch=moved==amount&&zone.triggers();
            desk.log("machine.deposit",progress());return null;
        }
        if(!loadedKey.isEmpty()&&zone.triggers()){dispatch=true;return null;}
        return waitFor("存入入口无可用空间");
    }
    public void cancel(){if(alignmentTicks>0&&body.online())body.stop();if(travel!=null){travel.cancel();travel=null;}}
    public boolean allowsTransit(String dim){return travel!=null&&travel.allowsTransit(dim);}
    public Object progress(){return Map.of("machine",machine,"zone",zone.name,"delivered",moved,"amount",amount,"dispatch",dispatch);}
}
