package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.world.item.ItemStack;
import static dev.aicraft.v1.ProjectStock.*;
import static dev.aicraft.v1.Warehouse.*;

/** Transfer prepared supplies to one explicitly selected input, never to an inferred neighbour. */
final class MachineFeed implements Work {
    final ProjectDesk desk;
    final RobotBody body;
    final Zone zone;
    final String machine,id;
    final ItemStack item;
    final int revision,requested;
    final boolean boxes,automatic;
    Work fetching;
    int delivered,goal=-1;
    final Set<String> rejected=new HashSet<>();
    String destination;
    Work walk;
    MachineFeed(ProjectDesk d,RobotBody b,JsonObject args){
        desk=d;body=b;machine=d.machines.resolveId(Tools.string(args,"id",80));automatic=args.has("automatic");
        id=ProjectDesk.itemId(Tools.string(args,"item",128));item=AssemblyStation.stack(id);
        if(d.protectedKey(id))throw new IllegalArgumentException("请手动处理母方块材料");
        var name=Tools.string(args,"zone",128);
        var zones=d.machines.zones(machine).stream().filter(z->z.name.equals(name)).toList();
        if(zones.size()!=1)throw new IllegalArgumentException("未找到唯一匹配的投料或运行补充区域");
        zone=zones.getFirst();
        if(!Set.of("投料","运行补充").contains(zone.role)||!zone.supports(id))throw new IllegalArgumentException("区域用途或物品不匹配");
        boxes=zone.mode.equals("满盒");
        requested=args.has("amount")?Tools.integer(args.get("amount"),"amount",1,65536):0;
        if(requested==0&&(zone.role.equals("投料")||zone.target<=0))throw new IllegalArgumentException("请指定数量或在运行补充区配置补至数量");
        revision=d.machines.projectMachines().get(machine).get("revision").getAsInt();
    }
    static int stock(List<Bin> bins,ItemStack item,boolean boxes){
        int stock=0;
        for(var b:bins){var n=count(b.c(),item);stock+=boxes?n.full():n.loose();}
        return stock;
    }
    @Override public Receipt tick(){
        if(revision!=desk.machines.revision(machine))return Receipt.partial("机器档案已变化",progress());
        if(fetching!=null){
            var r=fetching.tick();if(r==null)return null;
            fetching.cancel();fetching=null;
            if(!r.state().equals("verified")&&!r.code().equals("本趟背包已满")&&!r.code().equals("仅取到部分库存"))return r;
        }
        var actor=body.player();
        if(walk!=null){
            var r=walk.tick();if(r==null)return null;
            cancel();
            if(!r.state().equals("verified")){
                if(destination==null)return Receipt.partial("补充区无法抵达",progress());
                rejected.add(destination);
            }
            return null;
        }
        var world=MachineFiles.level(desk.server,zone.dimension);
        if(world==null||actor.containerMenu!=actor.inventoryMenu)return Receipt.blocked("维度或背包不可用",progress());
        if(actor.level()!=world||WorldAccess.state(world,zone.min())==null){
            destination=null;
            walk=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@feed",zone.dimension,WorldAccess.coords(zone.min()),null,""),null);
            return null;
        }
        var bins=scan(world,zone,true);
        bins.sort(java.util.Comparator.comparingDouble(bin->actor.distanceToSqr(net.minecraft.world.phys.Vec3.atCenterOf(bin.p()))));
        int stock=0;
        for(var b:bins){var n=count(b.c(),item);stock+=boxes?n.full():n.loose();}
        if(goal<0&&automatic&&stock>=zone.minimum)return Receipt.verified(progress());
        if(goal<0)goal=requested>0?requested:Math.max(0,zone.target-stock);
        if(delivered>=goal||requested==0&&stock>=zone.target)return Receipt.verified(progress());
        int left=goal-delivered;
        if(requested==0)left=Math.min(left,zone.target-stock);
        for(var bag:PortableStorage.bags(actor))for(int i=0;i<limit(bag);i++){
            if(bag==actor.getInventory()&&body.cargoSlot().test(i))continue;
            var s=bag.getItem(i);
            if(!(boxes?AssemblyStation.full(s,id):same(s,item)))continue;
            for(var bin:bins){
                if(rejected.contains(bin.key()))continue;
                int to=spaceSlot(bin.c(),s);if(to<0)continue;
                if(!close(actor,bin.p())){
                    destination=bin.key();
                    walk=bin.c() instanceof net.minecraft.world.entity.Entity?new Navigation(body,bin.p(),Navigation.Mode.NEAR,null).traversalOnly():MachineAccess.approach(body,bin.p()).container(bin.p());
                    return null;
                }
                int n=move(bag,i,bin.c(),to,left);
                if(n>0){delivered+=n;desk.log("machine.feed",progress());return null;}
            }
        }
        int held=0;
        for(var bag:PortableStorage.bags(actor)){var c=count(bag,item);held+=boxes?c.full():c.loose();}
        if(held>0)return Receipt.partial("补充区容量不足或操作站位不可用",progress());
        fetching=new MachineWithdraw(desk,body,zone.sources,id,boxes,left);
        return null;
    }
    public void cancel(){if(fetching!=null)fetching.cancel();if(walk!=null){walk.cancel();walk=null;}}
    public boolean allowsTransit(String dim){return fetching!=null&&fetching.allowsTransit(dim)||walk!=null&&walk.allowsTransit(dim);}
    public Object progress(){return Map.of("machine",machine,"zone",zone.name,"item",id,"unit",boxes?"盒":"件","goal",goal,"delivered",delivered);}
}
