package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.*;
import net.minecraft.world.item.trading.*;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.*;
import dev.aicraft.v1.mixin.OfferView;

/** A hall is an explicit list of reachable villagers. No stock resets or price writes. */
final class VillagerTrade implements Work {
    static void register(Tools tools,MachineRuntime runtime){
        tools.register("trade.list","读取已登记交易所当前已加载的村民报价，不初始化未知交易。id 为交易所，可选 item 输出物品。","id","item",
            (b,a)->Work.immediate(()->list(b.player(),runtime,a)));
        tools.register("trade.buy","在已登记交易所向多个村民购买普通物品。传 id、item、amount(需要新获取的件数)，可选 maxPrice 限制每次绿宝石数量。机器人先带足绿宝石，按每次成交确认数量，可能有余量。","id item amount","maxPrice",
            (b,a)->new VillagerTrade(b,runtime,a));
    }
    static BlockPos stand(ServerPlayer actor,Villager v,Set<Long> platform){
        BlockPos best=null;
        double min=Double.MAX_VALUE;
        var w=actor.level();
        var at=v.blockPosition();
        for(var p:BlockPos.betweenClosed(at.offset(-4,-3,-4),at.offset(4,3,4))){
            if(!platform.contains(p.asLong())||!MachineAccess.path(w,p))continue;
            double y=MachineAccess.surface(w,p);
            if(!Double.isFinite(y))continue;
            var eyes=new Vec3(p.getX()+.5,y+1.62,p.getZ()+.5);
            if(eyes.distanceToSqr(v.getEyePosition())>Math.pow(actor.entityInteractionRange(),2)
                ||!WorldAccess.loadedRay(w,eyes,v.getEyePosition())||w.clip(new ClipContext(eyes,v.getEyePosition(),
                  ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,actor)).getType()!=HitResult.Type.MISS)continue;
            var distance=actor.blockPosition().distSqr(p);
            if(distance<min){best=p.immutable();min=distance;}
        }
        return best;
    }
    static JsonArray scan(ServerPlayer owner,String id){
        var w=owner.level();
        var feet=MachineAccess.platform(w,id);
        if(feet.isEmpty())throw new IllegalArgumentException("请先登记交易走廊的操作平台");
        var ids=new JsonArray();
        var seen=new HashSet<UUID>();
        var chunks=new HashSet<net.minecraft.world.level.ChunkPos>();
        for(long p:feet)chunks.add(new net.minecraft.world.level.ChunkPos(BlockPos.of(p).getX()>>4,BlockPos.of(p).getZ()>>4));
        for(var c:chunks){
            var box=new AABB(c.getMinBlockX()-4,w.getMinY(),c.getMinBlockZ()-4,c.getMaxBlockX()+5,w.getMaxY(),c.getMaxBlockZ()+5);
            for(var v:w.getEntitiesOfClass(Villager.class,box,v->v.isAlive()&&!v.isBaby()&&seen.add(v.getUUID()))){
                var pos=stand(owner,v,feet);
                if(pos!=null)ids.add(v.getUUID().toString());
            }
        }
        return ids;
    }
    static List<Villager> villagers(ServerPlayer p,JsonObject hall){
        var list=new ArrayList<Villager>();
        if(!WorldAccess.dimension(p.level()).equals(Warehouse.get(hall,"dimension","")))return list;
        for(var id:hall.getAsJsonArray("traders"))
            if(p.level().getEntity(UUID.fromString(id.getAsString())) instanceof Villager v&&v.isAlive()&&!v.isBaby())list.add(v);
        return list;
    }
    static Receipt list(ServerPlayer p,MachineRuntime m,JsonObject args){
        String key=m.resolveId(Tools.string(args,"id",80));
        var hall=m.hall(key);var vs=villagers(p,hall);
        String filter=Tools.optionalId(args,"item");
        int unknown=0;
        var rows=new ArrayList<Object>();
        for(var v:vs){
            var known=((OfferView)v).aicraft$knownOffers();
            if(known==null){unknown++;continue;}
            for(var o:known)if(filter==null||filter.equals(WorldAccess.item(o.getResult())))
                rows.add(Map.of("villager",v.getUUID(),"result",o.getResult().toString(),"costA",o.getCostA().toString(),
                    "costB",o.getCostB().toString(),"uses",o.getUses(),"maxUses",o.getMaxUses(),"outOfStock",o.isOutOfStock()));
        }
        return Receipt.verified(Map.of("registered",hall.getAsJsonArray("traders").size(),"loaded",vs.size(),"unknown",unknown,"offers",rows));
    }
    final RobotBody body;
    final MachineRuntime runtime;
    final String id,item;
    final int target,maxPrice,revision;
    final Set<UUID> visited=new HashSet<>();
    int got,paid,ticks,extensions,stalled;
    Villager current;
    Navigation walk;
    VillagerTrade(RobotBody b,MachineRuntime m,JsonObject args){
        body=b;runtime=m;id=m.resolveId(Tools.string(args,"id",80));revision=m.revision(id);
        m.hall(id);
        item=ProjectDesk.itemId(Tools.string(args,"item",128));
        target=Tools.integer(args.get("amount"),"amount",1,100000);
        maxPrice=args.has("maxPrice")?Tools.integer(args.get("maxPrice"),"maxPrice",1,64):64;
    }
    boolean allowed(MerchantOffer o){
        return !o.isOutOfStock()&&o.getCostA().is(Items.EMERALD)&&o.getCostA().getCount()<=maxPrice
            &&o.getCostB().isEmpty()&&CraftBatch.usable(o.getResult())&&item.equals(WorldAccess.item(o.getResult()));
    }
    double price(Villager v){
        var offers=((OfferView)v).aicraft$knownOffers();
        if(offers==null)return 100;
        return offers.stream().filter(this::allowed).mapToDouble(o->(double)o.getCostA().getCount()/o.getResult().getCount()).min().orElse(Double.POSITIVE_INFINITY);
    }
    @Override public Object progress(){
        return Map.of("item",item,"target",target,"obtained",got,"emeraldsSpent",paid,"visited",visited.size(),
            "observedLimitExtensions",extensions,"remaining",Math.max(0,target-got));
    }
    private Receipt stop(String reason){return got>0?Receipt.partial(reason,progress()):Receipt.blocked(reason,progress());}
    @Override public List<String> recoveryEntities(){return current==null?List.of():List.of(current.getUUID().toString());}
    @Override public void cancel(){if(walk!=null)walk.cancel();walk=null;}
    @Override public boolean yieldForDefense(){cancel();current=null;return true;}
    @Override public Receipt tick(){
        if(got>=target)return Receipt.verified(progress());
        if(runtime.revision(id)!=revision)return stop("交易所档案改变");
        if(++ticks>72000)return stop("交易超时");
        var opts=runtime.desk.logistics.options;
        if(!opts.emeralds)return stop("已禁止消耗绿宝石");
        var p=body.player();
        if(p.containerMenu!=p.inventoryMenu)return stop("其他菜单占用");
        if(walk!=null){
            var r=walk.tick();if(r==null)return null;
            cancel();if(!r.state().equals("verified"))current=null;return null;
        }
        var platform=MachineAccess.platform(p.level(),id);
        if(current==null){
            current=villagers(p,runtime.hall(id)).stream().filter(v->!visited.contains(v.getUUID())&&!v.isTrading()&&Double.isFinite(price(v)))
                .min(Comparator.comparingDouble(this::price).thenComparingDouble(v->p.distanceToSqr(v))).orElse(null);
            if(current==null)return stop("当前可用报价不足，请检查区块、补货、价格及交易条件");
            visited.add(current.getUUID());stalled=0;
        }
        var v=current;
        if(!v.isAlive()||v.level()!=p.level()||v.isTrading()){current=null;return null;}
        if(!platform.contains(p.blockPosition().asLong())||!p.isWithinEntityInteractionRange(v,0)||!p.hasLineOfSight(v)){
            var stand=stand(p,v,platform);
            if(stand==null||++stalled>1){current=null;return null;}
            walk=new Navigation(body,stand,Navigation.Mode.FEET,null).traversalOnly();return null;
        }
        body.lookAt(v.getEyePosition());
        var inv=p.getInventory();
        if(inv.getSelectedItem().is(Items.VILLAGER_SPAWN_EGG))return stop("请先移开手持物");
        v.mobInteract(p,InteractionHand.MAIN_HAND);
        try{
            if(!(p.containerMenu instanceof MerchantMenu menu)||v.getTradingPlayer()!=p||!menu.stillValid(p)){current=null;return null;}
            var offers=menu.getOffers();int index=-1;
            for(int i=0;i<offers.size();i++)if(allowed(offers.get(i))&&(index<0||offers.get(i).getCostA().getCount()<offers.get(index).getCostA().getCount()))index=i;
            if(index<0){current=null;return null;}
            var offer=offers.get(index);
            int cost=offer.getCostA().getCount(),count=offer.getResult().getCount();
            var emerald=Items.EMERALD.getDefaultInstance();
            int balance=ProjectStock.loose(inv,emerald);
            if(balance-cost<opts.emeraldReserve)return stop("绿宝石不足或达到保留量");
            for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return stop("背包有正在运输的货物");
            int before=ProjectStock.loose(inv,offer.getResult());
            int uses=offer.getUses(),max=offer.getMaxUses();
            int free=0;
            for(int i=0;i<36;i++){
                var s=inv.getItem(i);
                if(s.isEmpty()||ProjectStock.same(s,offer.getResult()))free+=offer.getResult().getMaxStackSize()-s.getCount();
            }
            if(free<count)return stop("交易需要背包空间");
            menu.setSelectionHint(index);
            int left=cost;
            for(int i=0;i<36&&left>0;i++)if(ProjectStock.same(inv.getItem(i),emerald))
                left-=ProjectStock.move(inv,i,menu.getSlot(0).container,0,left);
            menu.updateSellItem();
            var sale=menu.getSlot(2).getItem();
            if(left!=0||!ProjectStock.same(sale,offer.getResult())||sale.getCount()!=count)return stop("报价发生变化");
            menu.quickMoveStack(p,2);
            p.closeContainer();
            int received=ProjectStock.loose(inv,offer.getResult())-before;
            int spent=balance-ProjectStock.loose(inv,emerald);
            runtime.trace("trade.receipt",Map.of("hall",id,"villager",v.getUUID(),"item",item,"received",received,"spent",spent,
                "usesBefore",uses,"usesAfter",offer.getUses(),"maxBefore",max,"maxAfter",offer.getMaxUses()));
            if(offer.getMaxUses()>max)extensions++;
            if(received>0)got+=received;
            if(spent>0)paid+=spent;
            if(received!=count||spent!=cost)return Receipt.partial("EFFECT_UNCONFIRMED",progress());
            if(offer.isOutOfStock())current=null;
            return null;
        }finally{
            if(p.containerMenu instanceof MerchantMenu)p.closeContainer();
        }
    }
}
