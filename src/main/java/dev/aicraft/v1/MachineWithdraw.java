package dev.aicraft.v1;

import java.util.*;
import net.minecraft.world.item.ItemStack;
import static dev.aicraft.v1.Warehouse.*;
import static dev.aicraft.v1.ProjectStock.*;

/** Resolve only registered outputs. Each run ends when its requested amount or carrying capacity is reached. */
final class MachineWithdraw implements Work {
    private record Source(String machine,Zone z,int revision){}
    final ProjectDesk desk;
    final RobotBody body;
    final String id;
    final boolean boxes;
    final ItemStack item;
    final int amount;
    final List<Source> sources=new ArrayList<>();
    int at,taken,waitTicks;
    String refillKey,lastFailure="";
    int refillSlot=-1;
    MachineWithdraw refillRun;
    final Set<String> attempted=new HashSet<>();
    private ItemStack refillBox;
    private final Set<String> unreachable=new HashSet<>();
    private String walkingTo="";
    Work walk;
    BinBinding approaching,refillTarget;
    Receipt failure;
    interface Collector { void receive(int slot,int count); }
    Collector collector;
    boolean immediate;
    String actualSource="";
    private int destination(net.minecraft.world.Container bag,ItemStack stack){
        if(bag!=body.player().getInventory())return spaceSlot(bag,stack);
        int empty=-1;
        for(int i=0;i<36;i++){
            if(body.cargoSlot().test(i)||!bag.canPlaceItem(i,stack))continue;
            var current=bag.getItem(i);
            if(current.isEmpty()&&empty<0)empty=i;
            if(same(current,stack)&&current.getCount()<current.getMaxStackSize())return i;
        }
        return empty;
    }
    MachineWithdraw(ProjectDesk d,RobotBody b,String owners,String id,boolean boxes,int amount){
        desk=d;body=b;this.id=id;this.boxes=boxes;this.amount=amount;item=AssemblyStation.stack(id);
        if(d.protectedKey(id))throw new IllegalArgumentException("母方块材料需手动处理");
        var ids=owners.isBlank()?d.machines.sourcesByType(""):new LinkedHashSet<>(Arrays.asList(owners.split("[,，\\n]+")));
        for(String name:ids){
            String key=d.machines.resolveId(name.strip());
            for(var z:d.machines.zones(key))if(z.source()&&z.supports(id)&&(boxes||!z.bulk()&&!z.mode.equals("满盒"))&&(!boxes||!Set.of("手动散货","自动换盒").contains(z.role)))
                sources.add(new Source(key,z,d.machines.revision(key)));
        }
    }
    void next(){approaching=refillTarget=null;at++;waitTicks=0;unreachable.clear();walkingTo="";}
    public Receipt tick(){
        if(at<sources.size()&&desk.machines.revision(sources.get(at).machine)!=sources.get(at).revision){
            cancel();return Receipt.blocked("货源已删除或更新",progress());
        }
        if(refillRun!=null){
            var r=refillRun.tick();if(r==null)return null;
            refillRun.cancel();refillRun=null;
            if(!r.state().equals("verified")){failure=r;lastFailure=r.code();refillKey=null;next();return null;}
            if(refillSlot<0)return Receipt.partial("未找到待拆满盒，请核查背包",progress());
        }
        if(taken>=amount)return Receipt.verified(progress());
        if(walk!=null){
            var r=walk.tick();if(r==null)return null;cancel();
            if(!r.state().equals("verified")){
                approaching=null;failure=r;lastFailure=r.code();
                if(lastFailure.startsWith("ENTITY_"))return taken>0?Receipt.partial(lastFailure,progress()):Receipt.blocked(lastFailure,progress());
                desk.machines.trace("withdraw.unreachable",Map.of("result",r,"progress",progress()));
                if(refillKey!=null)return Receipt.partial("待拆满盒保留在背包，无法抵达指定散货位",progress());
                if(walkingTo.isEmpty())next();else unreachable.add(walkingTo);
            }
            walkingTo="";
            return null;
        }
        if(at>=sources.size())return taken==0?Receipt.blocked(lastFailure.isBlank()?"登记出口无可取库存":lastFailure,progress()):Receipt.partial("仅取到部分库存",progress());
        var src=sources.get(at);var z=src.z;
        if(desk.machines.revision(src.machine)!=src.revision)return Receipt.blocked("货源配置已更新",progress());
        var actor=body.player();var world=MachineFiles.level(desk.server,z.dimension);
        if(world==null){next();return null;}
        if(actor.level()!=world||WorldAccess.state(world,z.min())==null){
            walk=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@supply",z.dimension,WorldAccess.coords(z.min()),null,""),null);
            return null;
        }
        if(waitTicks>0&&++waitTicks%20!=0)return null;
        if(!fullyLoaded(world,z))lastFailure="MACHINE_ZONE_UNLOADED";
        var bins=scan(world,z,false);
        if(approaching!=null&&!approaching.present(world,bins))
            return taken>0?Receipt.partial("MACHINE_CONTAINER_CHANGED",progress()):Receipt.blocked("MACHINE_CONTAINER_CHANGED",progress());
        approaching=null;
        bins.sort(Comparator.comparingDouble(bin->bin.p().distSqr(actor.blockPosition())));
        // Prefer standing still even when a different bin has a nearer centre.
        bins.sort(Comparator.comparing(bin->bin.p().distSqr(actor.blockPosition())>64||!MachineAccess.close(actor,bin)));
        if(refillKey!=null){
            var selected=bins.stream().filter(bin->bin.key().equals(refillKey)&&id.equals(z.mapping.get(bin.key()))).findFirst().orElse(null);
            if(selected==null||!refillTarget.present(world,bins)||!selected.c().isEmpty()||actor.getInventory().getItem(refillSlot)!=refillBox||body.cargoSlot().test(refillSlot))return Receipt.partial("散货位已变化，保留满盒",progress());
            if(!close(actor,selected.p())){walk=MachineAccess.approach(body,selected.p()).container(selected.p());return null;}
            if(!ProjectStock.refill(actor.getInventory(),refillSlot,selected.c(),item))return Receipt.partial("散货区无法整盒补充，保留满盒",progress());
            desk.log("bulk.refill",Map.of("item",id,"destination",refillKey));refillKey=null;refillSlot=-1;refillBox=null;return null;
        }
        Bin empty=null;
        for(var bin:bins){
            if(unreachable.contains(bin.key()))continue;
            if(!z.mapping.isEmpty()&&!id.equals(z.mapping.get(bin.key())))continue;
            var c=bin.c();
            if(z.role.equals("手动散货")||z.role.equals("自动换盒")){
                if(boxes||!id.equals(z.mapping.get(bin.key())))continue;
                for(int i=0;i<limit(c);i++)if(!c.getItem(i).isEmpty()&&!same(c.getItem(i),item))return Receipt.partial("散货分类异常，请更新区域绑定",progress());
                if(z.role.equals("手动散货")&&c.isEmpty()&&limit(c)>=27&&!(c instanceof net.minecraft.world.entity.Entity))empty=bin;
            }
            for(int i=0;i<limit(c);i++){
                var s=c.getItem(i);
                boolean plainEmpty=BoxedItems.shulker(item)&&s.is(item.getItem())&&RobotSupplies.empty(s)&&!PortableStorage.reserved(s);
                if(!(boxes?AssemblyStation.full(s,id):same(s,item)||plainEmpty)||!z.accepts(s))continue;
                if(!MachineAccess.close(actor,bin)){
                    walkingTo=bin.key();
                    approaching=BinBinding.capture(world,bin);
                    walk=MachineAccess.approach(body,bin);
                    return null;
                }
                for(var bag:PortableStorage.bags(actor)){
                    if(collector!=null&&bag!=actor.getInventory())continue;
                    int slot=destination(bag,s);
                    if(slot<0||bag==actor.getInventory()&&body.cargoSlot().test(slot))continue;
                    int n=OperationLog.move(body,"machine.withdraw",bin.key(),c,i,bag,slot,amount-taken);
                    if(n>0){actualSource=src.machine;if(collector!=null)collector.receive(slot,n);taken+=n;waitTicks=0;desk.log("machine.withdraw",progress());return null;}
                }
                return taken>0?Receipt.partial("本趟背包已满",progress()):Receipt.blocked("没有空余背包空间",progress());
            }
        }
        if(empty!=null&&actor.getInventory().getFreeSlot()>=0&&attempted.add(src.machine+"/"+empty.key()+"/"+taken)){
            refillTarget=BinBinding.capture(world,empty);
            refillKey=empty.key();refillRun=new MachineWithdraw(desk,body,src.machine,id,true,1);
            refillRun.collector=(slot,n)->{refillSlot=slot;refillBox=body.player().getInventory().getItem(slot);};
            refillRun.immediate=immediate;return null;
        }
        if(unreachable.isEmpty()&&(!immediate||taken>0||z.mapping.containsValue(id))&&(!boxes&&z.role.equals("自动换盒")&&z.mapping.containsValue(id)||z.bulk())&&waitTicks<z.wait*20){if(waitTicks==0){desk.machines.trace("withdraw.wait",progress());waitTicks=1;}return null;}
        next();return null;
    }
    public Object progress(){return Map.of("item",id,"unit",boxes?"盒":"件","target",amount,"taken",taken,"cause",failure==null?Map.of():failure,"source",at<sources.size()?sources.get(at).z.name:"");}
    public void cancel(){if(refillRun!=null)refillRun.cancel();if(walk!=null){walk.cancel();walk=null;}}
    public boolean allowsTransit(String dim){return refillRun!=null&&refillRun.allowsTransit(dim)||walk!=null&&walk.allowsTransit(dim);}
}
