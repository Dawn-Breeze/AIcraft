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
    private final Set<List<Integer>> deliveredAt=new LinkedHashSet<>();
    private Map<String,Integer> order;
    private final Map<String,Integer> byItem=new LinkedHashMap<>(),missing=new LinkedHashMap<>();
    private final Map<Integer,String> excluded=new LinkedHashMap<>();
    private void sent(int slot,int n,String actual){
        byItem.merge(boxes?id:actual,n,Integer::sum);
        if(body.operations!=null)body.operations.sentBox(actual,slot,n);
        if(consignment!=null){
            var s=consignment.get(slot);s.shrink(n);if(s.isEmpty())consignment.remove(slot);
        }
        moved+=n;
    }
    Work travel;
    BinBinding approaching;
    final Map<String,BinBinding> loadedBins=new HashMap<>();
    Receipt failure;
    boolean dispatch;
    int actionIndex,delay,alignmentTicks,attempts;
    final List<MachineRuntime.Step> actions;
    String loadedKey="",priorKey="";
    MachineDeposit(ProjectDesk d,RobotBody b,JsonObject args){
        this(d,b,args,order(args));
    }
    static Map<String,Integer> order(JsonObject args){
        var order=new LinkedHashMap<String,Integer>();
        if(!args.has("items")){
            if(args.has("form")&&!Set.of("full_box","item").contains(Tools.string(args,"form",16)))throw new IllegalArgumentException("未知交付形式");
            order.put(ProjectDesk.itemId(Tools.string(args,"item",128)),Tools.integer(args.get("amount"),"amount",1,100000));
        }else{
            if(args.has("item")||args.has("amount")||args.has("form"))throw new IllegalArgumentException("items 与 item、amount、form 不能混用");
            var items=SkillBook.object(args,"items");
            if(items.isEmpty()||items.size()>36)throw new IllegalArgumentException("一次交付 1 至 36 种物品");
            for(var e:items.entrySet())if(order.put(ProjectDesk.itemId(e.getKey()),Tools.integer(e.getValue(),"amount",1,100000))!=null)
                throw new IllegalArgumentException("重复物品");
        }
        return order;
    }
    private MachineDeposit(ProjectDesk d,RobotBody b,JsonObject args,Map<String,Integer> order){
        this(d,b,d.machines.resolveId(Tools.string(args,"id",80)),Tools.string(args,"zone",128),
            order.keySet().iterator().next(),order.values().stream().mapToInt(Integer::intValue).sum(),
            "full_box".equals(Warehouse.get(args,"form","")),-1);
        for(String item:order.keySet())if(d.protectedKey(item))throw new IllegalArgumentException("母方块材料需手动处理");
        this.order=order;
    }
    private Receipt prepare(){
        var actor=body.player();var inv=actor.getInventory();
        consignment=new LinkedHashMap<>();
        missing.putAll(order);
        for(int i=0;i<36&&!missing.isEmpty();i++){
            var s=inv.getItem(i);
            if(s.isEmpty()||body.cargoSlot().test(i)||PortableStorage.reserved(s))continue;
            String key=boxes?id:WorldAccess.item(s);
            if(!missing.containsKey(key)||boxes&&!AssemblyStation.full(s,id))continue;
            int available=body.operations==null?s.getCount():body.operations.transferable(actor,i,s);
            if(available==0){excluded.put(i,"非本次取货或内容已变化");continue;}
            if(!zone.accepts(s)){excluded.put(i,"入口拒收 "+BoxedItems.FORMS[BoxedItems.form(s)]);continue;}
            int n=Math.min(missing.get(key),available);
            consignment.put(i,s.copyWithCount(n));
            if(missing.merge(key,-n,Integer::sum)==0)missing.remove(key);
        }
        if(!missing.isEmpty())return fail(excluded.isEmpty()?"背包缺少入口允许的物品":"MACHINE_CARGO_MISMATCH");
        return null;
    }
    MachineDeposit(ProjectDesk d,RobotBody b,String key,String label,String item,int count,boolean full,int slot){
        desk=d;body=b;machine=key;id=item;amount=count;boxes=full;onlySlot=slot;
        var ports=d.machines.zones(machine).stream().filter(z->z.role.equals("存入")).toList();
        var matched=ports.stream().filter(z->z.name.equals(label)).toList();
        if(matched.size()!=1)throw new IllegalArgumentException("请指定唯一的存入入口，已登记 "+ports.stream().map(z->z.name+" ("+z.accept+")").toList());
        zone=matched.getFirst();
        revision=d.machines.revision(machine);
        actions=zone.dispatchSteps().lines().filter(v->!v.isBlank()).map(MachineRuntime::step).toList();
    }
    boolean match(ItemStack s){
        if(s.isEmpty()||PortableStorage.reserved(s)||!zone.accepts(s))return false;
        return boxes?AssemblyStation.full(s,id):WorldAccess.item(s).equals(id);
    }
    Receipt fail(String code){desk.machines.trace("deposit.failed",Map.of("reason",code,"progress",progress()));return moved==0&&(failure==null||!failure.state().equals("partial"))?Receipt.blocked(code,progress()):Receipt.partial(code,progress());}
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
        if(body.operations!=null)for(String item:order==null?Set.of(id):order.keySet())if(!body.operations.machineAllowed(machine,zone.name,item,boxes,"machine.deposit"))
            return Receipt.blocked("DELIVERY_DESTINATION_OR_UNIT_CHANGED",progress());
        if(revision!=desk.machines.revision(machine))return fail("入口档案已变更");
        if(travel!=null){
            if(++attempts>72000)return fail("入口路径超时");
            var result=travel.tick();if(result==null)return null;
            cancel();if(!result.state().equals("verified")){failure=result;return fail(result.code());}return null;
        }
        var actor=body.player();var inv=actor.getInventory();
        if(actor.containerMenu!=actor.inventoryMenu)return fail("请先关闭容器");
        if(order!=null&&consignment==null){
            var problem=prepare();if(problem!=null)return problem;
        }
        ServerLevel world=MachineFiles.level(desk.server,zone.dimension);
        if(world==null)return fail("入口维度不可用");
        if(actor.level()!=world||WorldAccess.state(world,zone.min())==null)return approach(zone.min(),false);
        boolean entity=zone.method.equals("实体容器");
        if((entity||zone.method.equals("容器"))&&!fullyLoaded(world,zone))return fail("MACHINE_ZONE_UNLOADED");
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
                if(!loadedBins.isEmpty()&&!action.kind().equals("wait")&&!action.kind().equals("walk")
                        &&actions.subList(0,actionIndex).stream().allMatch(a->a.kind().equals("wait")||a.kind().equals("walk"))){
                    var current=scan(world,zone,true);
                    if((entity&&current.size()!=1)||loadedBins.values().stream().anyMatch(bin->!bin.present(world,current)))
                        return fail("MACHINE_CONTAINER_CHANGED");
                }
                if(action.kind().equals("wait"))delay=action.waitTicks()-1;
                else{
                    if(action.kind().equals("button")&&world.getBlockState(p).getBlock() instanceof ButtonBlock&&world.getBlockState(p).getValue(BlockStateProperties.POWERED))
                        return waitFor("按钮持续激活");
                    if(body.operations!=null)body.operations.intent("machine.dispatch",Map.of("machine",machine,"zone",zone.name,
                            "revision",revision,"action",actionIndex,"loaded",loadedKey,"moved",moved));
                    try{desk.machines.applyStep(world,actor,action,zone.min());}
                    catch(RuntimeException e){return fail("存入后操作第 "+(actionIndex+1)+" 步失败 · "+e.getMessage());}
                    if(body.operations!=null){
                        body.operations.record("machine.dispatch",Map.of("machine",machine,"zone",zone.name,"index",actionIndex,"kind",action.kind()));
                        body.operations.confirmed();
                    }
                    if(action.kind().equals("command"))delay=19;
                }
                desk.machines.trace("deposit.action",Map.of("machine",machine,"zone",zone.name,"index",actionIndex,"kind",action.kind(),"moved",moved));
                actionIndex++;return null;
            }
            actionIndex=0;
            loadedBins.clear();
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
        var stack=inv.getItem(slot);String actual=WorldAccess.item(stack);
        int need=consignment!=null?consignment.get(slot).getCount():Math.min(stack.getCount(),amount-moved);
        if(!entity&&!zone.method.equals("容器")){
            if(!actor.blockPosition().equals(pos(zone.stand)))return approach(pos(zone.stand),true);
            var target=pos(zone.look);
            if(!zone.has(target)||!close(actor,target)||zone.method.equals("末地物流")&&!world.getBlockState(target).is(net.minecraft.world.level.block.Blocks.END_PORTAL))
                return fail("投递目标不符合登记");
            body.lookAt(Vec3.atCenterOf(target));
            if(body.operations!=null)body.operations.intent("machine.drop",Map.of("target",WorldAccess.coords(target),
                    "revision",revision,"slot",slot,"item",actual,"amount",need));
            var dropped=actor.drop(stack.copyWithCount(need),false,net.minecraft.util.Prediction.SERVER_ONLY);
            if(dropped==null)return fail("投递失败");
            if(inv.removeItem(slot,need).getCount()!=need)return fail("EFFECT_UNCONFIRMED");
            sent(slot,need,actual);
            if(body.operations!=null){
                body.operations.record("machine.drop",Map.of("from",slot,"entity",dropped.getStringUUID(),"amount",need));
                body.operations.confirmed();
            }
            desk.log("machine.dispatched",progress());
            if(moved==amount)dispatch=zone.triggers();
            return null;
        }
        if(waited>0&&waited%10!=0)return waitFor("等待容器超时");
        var bins=scan(world,zone,true);
        if(approaching!=null&&!approaching.present(world,bins)||loadedBins.values().stream().anyMatch(bin->!bin.present(world,bins)))
            return fail("MACHINE_CONTAINER_CHANGED");
        approaching=null;
        if(entity&&bins.size()>1)return fail("停靠范围内有多个实体容器");
        if(entity&&bins.isEmpty()){priorKey="";return waitFor("未等到实体容器");}
        bins.sort(Comparator.comparingDouble(bin->actor.distanceToSqr(Vec3.atCenterOf(bin.p()))));
        for(var bin:bins){
            if(entity&&bin.key().equals(priorKey))continue;
            if(entity&&!loadedKey.isEmpty()&&!bin.key().equals(loadedKey))return fail("装载中的实体已离开");
            int to=spaceSlot(bin.c(),stack);if(to<0)continue;
            if(!MachineAccess.close(actor,bin)){approaching=BinBinding.capture(world,bin);travel=MachineAccess.approach(body,bin);return null;}
            int n=OperationLog.move(body,"machine.deposit",bin.key(),inv,slot,bin.c(),to,need);
            if(n<=0)continue;
            loadedBins.put(bin.key(),BinBinding.capture(world,bin));
            deliveredAt.add(WorldAccess.coords(bin.p()));
            sent(slot,n,actual);waited=0;loadedKey=bin.key();
            dispatch=moved==amount&&zone.triggers();
            desk.log("machine.deposit",progress());return null;
        }
        if(!loadedKey.isEmpty()&&zone.triggers()){dispatch=true;return null;}
        return waitFor("存入入口无可用空间");
    }
    public void cancel(){if(alignmentTicks>0&&body.online())body.stop();if(travel!=null){travel.cancel();travel=null;}}
    public boolean allowsTransit(String dim){return travel!=null&&travel.allowsTransit(dim);}
    public Object progress(){
        var data=new LinkedHashMap<String,Object>();
        data.put("machine",machine);data.put("zone",zone.name);data.put("revision",revision);
        data.put("delivered",moved);data.put("amount",amount);data.put("item",order!=null&&order.size()>1?"batch":id);
        data.put("unit",boxes?"盒":"件");data.put("dispatch",dispatch);data.put("byItem",Map.copyOf(byItem));
        data.put("dimension",zone.dimension);data.put("positions",List.copyOf(deliveredAt));
        data.put("accept",zone.accept);data.put("method",zone.method);
        if(!missing.isEmpty())data.put("missing",Map.copyOf(missing));
        if(!excluded.isEmpty())data.put("excludedSlots",Map.copyOf(excluded));
        if(failure!=null)data.put("cause",failure);
        return data;
    }
}
