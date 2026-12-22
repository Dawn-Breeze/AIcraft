package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import static dev.aicraft.v1.ProjectStock.*;
import static dev.aicraft.v1.Warehouse.get;

/** Server-thread order. Only the measured delta of a withdrawal belongs to this consignment. */
final class FetchWork implements Work {
    static final String TOOL="logistics.fetch";
    private record Cargo(ItemStack expected,int count,int units){}
    record Spare(ItemStack reference,ItemStack snapshot,String item){}
    private final ProjectDesk desk;
    private final RobotBody body;
    private final String item,delivery,destination,zone,dimension;
    private final BlockPos pos;
    private final ItemStack sample;
    private final int max,cap,amount,requiredBoxes;
    private final boolean loose,explicit;
    private final Map<Integer,Cargo> cargo=new LinkedHashMap<>();
    private final List<String> owners=new ArrayList<>();
    private final Set<String> used=new LinkedHashSet<>();
    private int source,step,loaded,delivered,intact,reused,packed,remaining,age;
    private String failure="";
    private MachineWithdraw take;
    private Work travel;
    private MachineDeposit deposit;
    private boolean split,prepared,checked;
    boolean canContinue(RobotBody current){
        return current==body&&current.online()&&valid();
    }
    void suspend(){
        if(travel!=null){travel.cancel();travel=null;}
        if(take!=null)take.cancel();
        if(deposit!=null)deposit.cancel();
    }
    private int splitSlot=-1;
    FetchWork(ProjectDesk d,RobotBody b,JsonObject args,Knowledge knowledge){
        desk=d;body=b;
        item=ProjectDesk.itemId(knowledge.itemId(Tools.string(args,"item",128)));
        if(d.protectedKey(item))throw new IllegalArgumentException("母方块材料需手动处理");
        sample=AssemblyStation.stack(item);max=sample.getMaxStackSize();cap=27*max;
        amount=Tools.integer(args.get("amount"),"amount",1,100000);
        requiredBoxes=args.has("boxes")?Tools.integer(args.get("boxes"),"boxes",0,amount/cap):0;
        loose=args.has("loose")&&Tools.bool(args,"loose");
        if(requiredBoxes>0&&(loose||!boxable()))throw new IllegalArgumentException("无法同时按整盒和散货交付");
        delivery=get(args,"delivery","player");
        if(!Set.of("player","keep","container","machine","toss").contains(delivery))throw new IllegalArgumentException("不支持的交付方式");
        dimension=get(args,"dimension",WorldAccess.dimension(b.player().level()));
        pos=delivery.equals("container")?Tools.position(args,"pos"):null;
        destination=delivery.equals("machine")?d.machines.resolveId(Tools.string(args,"destination",80)):"";
        zone=get(args,"zone","");
        if(!destination.isEmpty()&&d.machines.zones(destination).stream().noneMatch(z->z.role.equals("存入")&&(zone.isEmpty()||zone.equals(z.name))))
            throw new IllegalArgumentException("目标没有登记匹配的存入入口");
        explicit=args.has("source");
        if(explicit)owners.add(d.machines.resolveId(Tools.string(args,"source",80)));
        else{
            d.machines.sourcesByType(get(args,"prefer","")).stream()
                .filter(k->d.machines.zones(k).stream().anyMatch(z->z.source()&&z.supports(item)))
                .forEach(owners::add);
        }
    }
    private Container inv(){return body.player().getInventory();}
    private boolean boxable(){return (max==64||max==16)&&sample.getItem().canFitInsideContainerItems()&&!BoxedItems.shulker(sample);}
    private boolean available(int i){return !body.cargoSlot().test(i)&&!PortableStorage.reserved(inv().getItem(i));}
    private void claim(int slot,int count,int units){
        var old=cargo.get(slot);
        cargo.put(slot,new Cargo(inv().getItem(slot).copy(),count+(old==null?0:old.count),units+(old==null?0:old.units)));
    }
    private boolean valid(){
        for(var e:cargo.entrySet())if(!available(e.getKey())||!ItemStack.matches(inv().getItem(e.getKey()),e.getValue().expected))return false;
        return true;
    }
    private void received(int slot,int n){
        if(split){splitSlot=slot;return;}
        int units=take.boxes?cap*n:n;
        if(take.boxes)intact+=n;
        claim(slot,n,units);loaded+=units;
    }
    private int free(){
        for(int i=0;i<36;i++)if(available(i)&&inv().getItem(i).isEmpty())return i;
        return -1;
    }
    private void contents(int slot,int n){
        var box=inv().getItem(slot).getItem().getDefaultInstance();
        if(n>0){
            var list=new ArrayList<ItemStack>();
            for(int left=n;left>0;left-=max)list.add(sample.copyWithCount(Math.min(left,max)));
            box.set(DataComponents.CONTAINER,ItemContainerContents.fromItems(list));
        }
        inv().setItem(slot,box);inv().setChanged();
    }
    // Split only a complete, physically withdrawn box or our own unchanged remainder.
    private boolean extract(int slot,int need){
        var box=inv().getItem(slot);
        int stock=boxed(box,sample);
        if(stock<=0||stock>cap||!available(slot)||box.getCount()!=1)return false;
        var plain=box.getItem().getDefaultInstance();
        plain.set(DataComponents.CONTAINER,box.get(DataComponents.CONTAINER));
        if(!ItemStack.isSameItemSameComponents(plain,box))return false;
        int n=Math.min(stock,need),left=stock-n;
        if(left==0&&!loose&&n>=3*max&&!delivery.equals("machine")&&!delivery.equals("container")){
            claim(slot,1,n);packed++;
        }else{
            int packingSlot=-1;
            if(!loose&&n>=3*max&&!delivery.equals("machine")&&!delivery.equals("container"))packingSlot=emptyBox();
            if(packingSlot>=0){
                contents(slot,left);contents(packingSlot,n);
                claim(packingSlot,1,n);packed++;
            }else{
                int required=(n+max-1)/max;
                List<Integer> slots=new ArrayList<>();
                for(int i=0;i<36&&slots.size()<required;i++)if(available(i)&&inv().getItem(i).isEmpty())slots.add(i);
                if(slots.size()<required)return false;
                contents(slot,left);
                for(int j=0;j<slots.size();j++){
                    int k=Math.min(max,n-j*max),i=slots.get(j);
                    inv().setItem(i,sample.copyWithCount(k));claim(i,k,k);
                }
            }
        }
        loaded+=n;
        desk.spares.remove(slot);
        if(left>0){
            var s=inv().getItem(slot);
            desk.spares.put(slot,new Spare(s,s.copy(),item));remaining+=left;
        }
        desk.log("fetch.split",Map.of("item",item,"used",n,"left",left,"slot",slot));
        return true;
    }
    private void reuse(){
        checked=true;
        if(!explicit&&delivery.equals("player")&&BoxedItems.empty(sample)&&!desk.logistics.protect.contains(item)){
            // Only unmodified, unreserved empty boxes, never an occupied or bound box.
            for(int i=0;i<36&&loaded<amount;i++){
                var stack=inv().getItem(i);
                if(!canPack(i)||!available(i)||!same(stack,sample))continue;
                int n=Math.min(amount-loaded,stack.getCount());
                claim(i,n,n);loaded+=n;reused+=n;
            }
            if(loaded>0)pack();
            return;
        }
        if(explicit||!boxable()||desk.logistics.protect.contains(item)||desk.plan!=null&&!desk.order.stage.equals("done")&&desk.plan.materials.containsKey(item))return;
        for(int i:new ArrayList<>(desk.spares.keySet())){
            var spare=desk.spares.get(i);
            if(inv().getItem(i)!=spare.reference||!ItemStack.matches(spare.snapshot,inv().getItem(i))){desk.spares.remove(i);continue;}
            int tail=amount-loaded-requiredBoxes*cap;
            if(tail<=0)break;
            int before=loaded;
            if(item.equals(spare.item)&&extract(i,tail))reused+=loaded-before;
        }
    }
    private Receipt acquire(){
        if(!checked){reuse();if(prepared||loaded==amount)return null;}
        if(take!=null){
            var r=take.tick();if(r==null)return null;
            take.cancel();
            if(!take.actualSource.isEmpty())used.add(take.actualSource);
            take=null;
            if(splitSlot>=0){
                int slot=splitSlot;splitSlot=-1;
                if(!extract(slot,amount-loaded))return stop("无法安全分装，已保留原满盒");
            }
            if(!r.state().equals("verified")){
                if(Set.of("本趟背包已满","没有空余背包空间").contains(r.code())&&!cargo.isEmpty()&&!delivery.equals("keep")){
                    // Capacity reached. Deliver the measured batch and return to the same machine.
                    step=0;pack();return null;
                }
                if(!r.code().equals("登记出口无可取库存"))failure=r.code();
                if(r.code().contains("保留")||r.code().contains("待拆")||r.code().contains("异常")||r.code().contains("变更"))return stop(r.code());
            }
            return null;
        }
        if(source>=owners.size())return stop(failure.isEmpty()?"登记出口库存不足":failure);
        String owner=owners.get(source);
        int need=amount-loaded;
        // Within a store: standard boxes, mapped loose bins, then a whole box for the tail.
        boolean boxes=false;split=false;
        switch(step++){
            case 0 -> {if(!boxable()||loose||need<cap)return null;boxes=true;need/=cap;}
            case 1 -> {need-=(Math.max(0,requiredBoxes-intact)*cap);if(need<=0)return null;}
            case 2 -> {
                if(!boxable()||need>=cap||requiredBoxes>intact)return null;
                // Reserve the slot for the incoming full box as well as room for its payload.
                int slots=0;boolean carrier=false;
                for(int i=0;i<36;i++){
                    var s=inv().getItem(i);
                    if(available(i)&&s.isEmpty())slots++;
                    if(canPack(i)&&s.getCount()==1&&!RobotSupplies.bundled(s))carrier=true;
                }
                boolean canUseBox=carrier&&!loose&&need>=3*max&&Set.of("player","keep","toss").contains(delivery);
                if(slots<1+(canUseBox?0:Math.ceilDiv(need,max))){
                    if(!cargo.isEmpty()&&!delivery.equals("keep")){step=0;pack();return null;}
                    failure="无法腾出整盒分装空间";return null;
                }
                boxes=true;split=true;need=1;
            }
            default -> {source++;step=0;return null;}
        }
        take=new MachineWithdraw(desk,body,owner,item,boxes,need);
        take.collector=this::received;
        take.immediate=!explicit;
        return null;
    }
    private boolean canPack(int i){
        var s=inv().getItem(i);
        if(body.cargoSlot().test(i)||cargo.containsKey(i)||!RobotSupplies.empty(s))return false;
        if(desk.plan!=null&&!desk.order.stage.equals("done")&&desk.plan.materials.containsKey(desk.material(s)))return false;
        return !desk.logistics.protect.contains(WorldAccess.item(s));
    }
    private int emptyBox(){
        for(int i=0;i<36;i++){
            var s=inv().getItem(i);
            if(!canPack(i))continue;
            if(s.getCount()==1&&!RobotSupplies.bundled(s))return i;
            int slot=free();
            if(slot>=0&&RobotSupplies.bundled(s)&&s.getCount()>1){
                RobotSupplies.put(inv(),slot,s,1);RobotSupplies.put(inv(),i,s,s.getCount()-1);return slot;
            }
        }
        return -1;
    }
    private void pack(){
        prepared=true;
        if(loose||!boxable()||delivery.equals("machine")||delivery.equals("container"))return;
        while(true){
            int total=cargo.values().stream().filter(c->same(c.expected,sample)).mapToInt(Cargo::count).sum();
            if(total<3*max)return;
            int slot=emptyBox();if(slot<0)return;
            int n=Math.min(cap,total),left=n;
            for(int i:new ArrayList<>(cargo.keySet())){
                var c=cargo.get(i);if(!same(c.expected,sample))continue;
                int k=Math.min(left,c.count);inv().removeItem(i,k);cargo.remove(i);left-=k;
                if(c.count>k)claim(i,c.count-k,c.count-k);
                if(left==0)break;
            }
            contents(slot,n);claim(slot,1,n);packed++;
        }
    }
    private Receipt stop(String code){
        return loaded>0?Receipt.partial(code,progress()):Receipt.blocked(code,progress());
    }
    private Receipt sendMachine(){
        if(deposit==null){
            var entries=desk.machines.zones(destination).stream().filter(z->z.role.equals("存入")&&(zone.isEmpty()||zone.equals(z.name))
                &&cargo.values().stream().allMatch(c->z.accepts(c.expected))).toList();
            if(entries.size()!=1)return stop("请指定唯一且接受本批物品的存入入口");
            int count=cargo.values().stream().mapToInt(Cargo::count).sum();
            deposit=new MachineDeposit(desk,body,destination,entries.getFirst().name,item,count,false,-1);
            deposit.consignment=new LinkedHashMap<>();
            cargo.forEach((i,c)->deposit.consignment.put(i,c.expected.copyWithCount(c.count)));
        }
        var r=deposit.tick();
        if(r==null)return null;
        if(!r.state().equals("verified")){
            if(Set.of("容器","实体容器").contains(deposit.zone.method)){
                for(var e:cargo.entrySet()){
                    var pending=deposit.consignment.get(e.getKey());
                    if(pending==null)delivered+=e.getValue().units;
                    else delivered+=e.getValue().count-pending.getCount();
                }
            }
            return stop(r.code());
        }
        delivered=loaded;cargo.clear();return null;
    }
    private Receipt send(){
        if(delivery.equals("keep")){delivered=loaded;return null;}
        if(delivery.equals("machine"))return sendMachine();
        if(travel!=null){
            var r=travel.tick();if(r==null)return null;
            travel.cancel();travel=null;
            if(!r.state().equals("verified"))return stop("交付位置不可达 · "+r.code());
            return null;
        }
        var actor=body.player();var owner=CompanionActions.owner(actor);
        Container dst;
        if(pos!=null){
            var world=MachineFiles.level(desk.server,dimension);
            if(world==null)return stop("目标维度不可用");
            if(world!=actor.level()||!world.isLoaded(pos)||actor.blockPosition().distSqr(pos)>128*128){
                travel=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@delivery",dimension,WorldAccess.coords(pos),null,""),null);return null;
            }
            if(SupplyScope.parts(world,pos).stream().anyMatch(q->MachineAccess.protectedAt(world,q))||!MachineAccess.permitted(world,pos,"put"))return stop("机器范围内请指定登记的存入入口");
            if(!close(actor,pos)){travel=MachineAccess.approach(body,pos).container(pos);return null;}
            dst=ProjectStock.at(world,pos);
            if(dst==null)return stop("交付容器不可用");
        }else{
            if(owner==null)return stop("玩家不在当前维度");
            if(actor.distanceToSqr(owner)>16||!actor.hasLineOfSight(owner)){
                var args=new JsonObject();args.addProperty("mode","come");travel=new CompanionActions.Follow(body,args);return null;
            }
            dst=owner.getInventory();
        }
        int slot=cargo.keySet().iterator().next();
        var c=cargo.get(slot);int moved;
        if(delivery.equals("toss")){
            body.lookAt(owner.getBoundingBox().getCenter());
            if(actor.drop(c.expected.copyWithCount(c.count),false,net.minecraft.util.Prediction.SERVER_ONLY)==null)return stop("未能抛出");
            inv().removeItem(slot,c.count);moved=c.count;
        }else{
            moved=move(inv(),slot,dst,spaceSlot(dst,c.expected),c.count);
            if(moved<=0)return stop("交付空间不足，余货留在机器人背包");
            if(pos==null)owner.containerMenu.broadcastChanges();
        }
        cargo.remove(slot);
        delivered+=moved==c.count?c.units:moved;
        if(moved<c.count)claim(slot,c.count-moved,c.units-moved);
        return null;
    }
    public Receipt tick(){
        if(!delivery.equals("keep")&&body.operations!=null&&body.operations.cargo(item))return stop("DELIVERY_CARGO_RESERVED");
        if(++age>72000)return stop("本次调取超时");
        if(body.player().containerMenu!=body.player().inventoryMenu)return stop("请先关闭容器");
        if(delivered==amount)return Receipt.verified(progress());
        if(delivered==loaded&&prepared&&cargo.isEmpty()){prepared=false;deposit=null;}
        if(deposit==null&&!valid())return stop("本批货物已变动，请核对背包");
        if(take!=null||loaded<amount&&!prepared)return acquire();
        if(!prepared)pack();
        return send();
    }
    public void cancel(){suspend();}
    public boolean allowsTransit(String dim){return take!=null&&take.allowsTransit(dim)||travel!=null&&travel.allowsTransit(dim)||deposit!=null&&deposit.allowsTransit(dim);}
    public Object progress(){
        var r=new LinkedHashMap<String,Object>();
        r.put("item",item);r.put("amount",amount);r.put("loaded",loaded);r.put("delivered",delivered);r.put("delivery",delivery);
        r.put("sources",List.copyOf(used));r.put("reused",reused);r.put("remainder",remaining);r.put("intact",intact);r.put("packed",packed);
        if(take!=null)r.put("withdraw",take.progress());
        if(deposit!=null)r.put("deposit",deposit.progress());
        return r;
    }
}
