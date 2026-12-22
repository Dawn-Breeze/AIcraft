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
    final int revision,requested,target;
    int observed=-1;
    final boolean boxes,automatic;
    Work fetching;
    int delivered,goal=-1;
    final Set<String> rejected=new HashSet<>();
    String destination;
    BinBinding approaching;
    Receipt failure;
    private boolean available(net.minecraft.world.Container bag,int slot){
        if(bag==body.player().getInventory()&&body.cargoSlot().test(slot))return false;
        var stack=bag.getItem(slot);
        return !PortableStorage.reserved(stack)&&(boxes?AssemblyStation.full(stack,id):same(stack,item));
    }
    private Receipt fail(Receipt cause){
        failure=cause;
        return delivered>0||cause.state().equals("partial")?Receipt.partial(cause.code(),progress()):Receipt.blocked(cause.code(),progress());
    }
    Work walk;
    static boolean ordinaryRefill(String order){
        String text=order.replace("一下","").replace("一遍","").strip();
        return text.matches("(?s).*(补充|补货|补给|补足|补满).*")
            && !text.matches("(?s).*[0-9０-９一二两三四五六七八九十百千万半几少些点].*")
            && !text.matches("(?s).*(最低|阈值|下限|不要|别|停止|只需|足够|如果|先看|查看|查询|是否|够用|[？?]).*");
    }
    static JsonObject resolveRefill(JsonObject goal,MachineRuntime machines,JsonObject args){
        if(!args.has("amount")&&!args.has("target")||goal.has(TaskPlan.FIELD)||!ordinaryRefill(Kit.playerText(goal)))return args;
        var id=machines.resolveId(Tools.string(args,"id",80));
        for(var z:machines.zones(id))if(z.role.equals("运行补充")&&z.target>0&&z.name.equals(Tools.string(args,"zone",128))){
            var resolved=args.deepCopy();resolved.remove("amount");resolved.remove("target");return resolved;
        }
        return args;
    }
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
        if(args.has("target")&&requested>0)throw new IllegalArgumentException("amount 和 target 只能选一项");
        target=args.has("target")?Tools.integer(args.get("target"),"target",1,65536):zone.target;
        if(requested==0&&(zone.role.equals("投料")||target<=0))throw new IllegalArgumentException("请指定数量或在运行补充区配置补至数量");
        revision=d.machines.projectMachines().get(machine).get("revision").getAsInt();
    }
    static int stock(List<Bin> bins,ItemStack item,boolean boxes){
        int stock=0;
        for(var b:bins){var n=count(b.c(),item);stock+=boxes?n.full():n.loose();}
        return stock;
    }
    @Override public Receipt tick(){
        if(body.operations!=null&&!body.operations.machineAllowed(machine,zone.name,id,boxes,"machine.feed"))
            return Receipt.blocked("DELIVERY_DESTINATION_OR_UNIT_CHANGED",progress());
        if(revision!=desk.machines.revision(machine))return Receipt.partial("机器档案已变化",progress());
        if(fetching!=null){
            var r=fetching.tick();if(r==null)return null;
            fetching.cancel();fetching=null;
            if(!r.state().equals("verified")&&!r.code().equals("本趟背包已满")&&!r.code().equals("仅取到部分库存"))return fail(r);
        }
        var actor=body.player();
        if(walk!=null){
            var r=walk.tick();if(r==null)return null;
            cancel();
            if(!r.state().equals("verified")){
                if(destination==null||r.code().startsWith("ENTITY_"))return fail(r);
                failure=r;
                approaching=null;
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
        if(!fullyLoaded(world,zone))return fail(Receipt.blocked("MACHINE_ZONE_UNLOADED"));
        var bins=scan(world,zone,true);
        if(approaching!=null&&!approaching.present(world,bins))return fail(Receipt.blocked("MACHINE_CONTAINER_CHANGED"));
        approaching=null;
        bins.sort(java.util.Comparator.comparingDouble(bin->actor.distanceToSqr(net.minecraft.world.phys.Vec3.atCenterOf(bin.p()))));
        int stock=observed=stock(bins,item,boxes);
        if(goal<0&&automatic&&stock>=zone.minimum)return Receipt.verified(progress());
        if(goal<0)goal=requested>0?requested:Math.max(0,target-stock);
        if(requested>0?delivered>=goal:stock>=target)return Receipt.verified(progress());
        if(delivered>=goal)return fail(Receipt.blocked("STOCK_CHANGED_DURING_REFILL"));
        int left=goal-delivered;
        if(requested==0)left=Math.min(left,target-stock);
        for(var bag:PortableStorage.bags(actor))for(int i=0;i<limit(bag);i++){
            if(!available(bag,i))continue;
            var s=bag.getItem(i);
            for(var bin:bins){
                if(rejected.contains(bin.key()))continue;
                int to=spaceSlot(bin.c(),s);if(to<0)continue;
                if(!MachineAccess.close(actor,bin)){
                    destination=bin.key();
                    approaching=BinBinding.capture(world,bin);
                    walk=MachineAccess.approach(body,bin);
                    return null;
                }
                int n=OperationLog.move(body,"machine.feed",bin.key(),bag,i,bin.c(),to,left);
                if(n>0){delivered+=n;desk.log("machine.feed",progress());return null;}
            }
        }
        for(var bag:PortableStorage.bags(actor))for(int i=0;i<limit(bag);i++)
            if(available(bag,i))return fail(failure!=null?failure:Receipt.blocked(bins.isEmpty()?"NO_REGISTERED_INPUT":"INPUT_CAPACITY_EXHAUSTED"));
        fetching=new MachineWithdraw(desk,body,zone.sources,id,boxes,left);
        return null;
    }
    public void cancel(){if(fetching!=null)fetching.cancel();if(walk!=null){walk.cancel();walk=null;}}
    public boolean allowsTransit(String dim){return fetching!=null&&fetching.allowsTransit(dim)||walk!=null&&walk.allowsTransit(dim);}
    public Object progress(){return Map.of("machine",machine,"zone",zone.name,"item",id,"unit",boxes?"盒":"件","stockCheck",Map.of("observed",observed,"minimum",zone.minimum,"target",requested==0?target:0,"shortfall",observed<0||requested>0?0:Math.max(0,target-observed)),"goal",goal,"delivered",delivered,"revision",revision,"rejected",Set.copyOf(rejected),"cause",failure==null?Map.of():failure);}
}
