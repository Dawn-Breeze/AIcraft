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
    final Set<Integer> previouslyFull=new HashSet<>();
    Work walk;
    MachineWithdraw(ProjectDesk d,RobotBody b,String owners,String id,boolean boxes,int amount){
        desk=d;body=b;this.id=id;this.boxes=boxes;this.amount=amount;item=AssemblyStation.stack(id);
        if(d.protectedKey(id))throw new IllegalArgumentException("母方块材料需手动处理");
        var machines=d.machines.projectMachines();
        var ids=owners.isBlank()?machines.keySet():new LinkedHashSet<>(Arrays.asList(owners.split("[,，\\n]+")));
        for(String name:ids){
            String key=d.machines.resolveId(name.strip());
            for(var z:d.machines.zones(key))if(z.source()&&z.supports(id)&&(boxes||!z.bulk()&&!z.mode.equals("满盒"))&&(!boxes||!Set.of("手动散货","自动换盒").contains(z.role)))
                sources.add(new Source(key,z,machines.get(key).get("revision").getAsInt()));
        }
    }
    void next(){at++;waitTicks=0;}
    public Receipt tick(){
        if(at<sources.size()&&desk.machines.revision(sources.get(at).machine)!=sources.get(at).revision){
            cancel();return Receipt.blocked("货源已删除或更新",progress());
        }
        if(refillRun!=null){
            var r=refillRun.tick();if(r==null)return null;
            refillRun.cancel();refillRun=null;
            if(!r.state().equals("verified")){refillKey=null;next();return null;}
            for(int i=0;i<36;i++)if(!previouslyFull.contains(i)&&AssemblyStation.full(body.player().getInventory().getItem(i),id)){refillSlot=i;break;}
            if(refillSlot<0)return Receipt.partial("未找到待拆满盒，请核查背包",progress());
        }
        if(taken>=amount)return Receipt.verified(progress());
        if(walk!=null){
            var r=walk.tick();if(r==null)return null;cancel();
            if(!r.state().equals("verified")){lastFailure=r.code();desk.machines.trace("withdraw.unreachable",Map.of("result",r,"progress",progress()));if(refillKey!=null)return Receipt.partial("待拆满盒保留在背包，无法抵达指定散货位",progress());next();}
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
        var bins=scan(world,z,false);
        bins.sort(Comparator.comparingDouble(bin->actor.distanceToSqr(net.minecraft.world.phys.Vec3.atCenterOf(bin.p()))));
        if(refillKey!=null){
            var selected=bins.stream().filter(bin->bin.key().equals(refillKey)&&id.equals(z.mapping.get(bin.key()))).findFirst().orElse(null);
            if(selected==null||!selected.c().isEmpty())return Receipt.partial("散货位已变化，保留满盒",progress());
            if(!close(actor,selected.p())){walk=MachineAccess.approach(body,selected.p());return null;}
            if(!ProjectStock.refill(actor.getInventory(),refillSlot,selected.c(),item))return Receipt.partial("散货区无法整盒补充",progress());
            desk.log("bulk.refill",Map.of("item",id,"destination",refillKey));refillKey=null;refillSlot=-1;return null;
        }
        Bin empty=null;
        for(var bin:bins){
            if(!z.mapping.isEmpty()&&!id.equals(z.mapping.get(bin.key())))continue;
            var c=bin.c();
            if(z.role.equals("手动散货")||z.role.equals("自动换盒")){
                if(boxes||!id.equals(z.mapping.get(bin.key())))continue;
                for(int i=0;i<limit(c);i++)if(!c.getItem(i).isEmpty()&&!same(c.getItem(i),item))return Receipt.partial("散货分类异常，请更新区域绑定",progress());
                if(z.role.equals("手动散货")&&c.isEmpty()&&limit(c)>=27&&!(c instanceof net.minecraft.world.entity.Entity))empty=bin;
            }
            for(int i=0;i<limit(c);i++){
                var s=c.getItem(i);
                if(!(boxes?AssemblyStation.full(s,id):same(s,item)))continue;
                if(!close(actor,bin.p())){
                    walk=bin.c() instanceof net.minecraft.world.entity.Entity?new Navigation(body,bin.p(),Navigation.Mode.NEAR,null).traversalOnly():MachineAccess.approach(body,bin.p());
                    return null;
                }
                for(var bag:PortableStorage.bags(actor)){
                    int slot=spaceSlot(bag,s);
                    if(slot<0||bag==actor.getInventory()&&body.cargoSlot().test(slot))continue;
                    int n=move(c,i,bag,slot,amount-taken);
                    if(n>0){taken+=n;waitTicks=0;desk.log("machine.withdraw",progress());return null;}
                }
                return taken>0?Receipt.partial("本趟背包已满",progress()):Receipt.blocked("没有空余背包空间",progress());
            }
        }
        if(empty!=null&&actor.getInventory().getFreeSlot()>=0&&attempted.add(src.machine+"/"+empty.key()+"/"+taken)){
            previouslyFull.clear();
            for(int i=0;i<36;i++)if(AssemblyStation.full(actor.getInventory().getItem(i),id))previouslyFull.add(i);
            refillKey=empty.key();refillRun=new MachineWithdraw(desk,body,src.machine,id,true,1);return null;
        }
        if((!boxes&&z.role.equals("自动换盒")&&z.mapping.containsValue(id)||z.bulk())&&waitTicks<z.wait*20){if(waitTicks==0){desk.machines.trace("withdraw.wait",progress());waitTicks=1;}return null;}
        next();return null;
    }
    public Object progress(){return Map.of("item",id,"unit",boxes?"盒":"件","target",amount,"taken",taken,"source",at<sources.size()?sources.get(at).z.name:"");}
    public void cancel(){if(refillRun!=null)refillRun.cancel();if(walk!=null){walk.cancel();walk=null;}}
    public boolean allowsTransit(String dim){return refillRun!=null&&refillRun.allowsTransit(dim)||walk!=null&&walk.allowsTransit(dim);}
}
