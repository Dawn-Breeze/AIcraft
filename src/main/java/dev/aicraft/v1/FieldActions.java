package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Prediction;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class FieldActions {
    static void register(Tools tools){
        CompanionActions.register(tools);
        tools.register("pack.give","把背包里的物品交到存档主人背包。item 和 amount 件数或 all=true，选填 slot、name、components，先用 companion.move 靠近。回执 delivered 是实际交付数。",
                "item","amount all slot name components",(body,args)->Work.immediate(()->transfer(body,args,true)));
        tools.register("pack.drop","将背包物品实际扔到地上，item 和 amount 件数或 all=true，选填 slot、name、components、look 坐标或 toOwner=true 朝玩家抛。数量不足不丢，默认跳过命名和特殊物品。指定堆栈请传 slot。回执 dropped 表示已抛出，不保证对方拾取。",
                "item","amount all slot name components look toOwner",(body,args)->Work.immediate(()->transfer(body,args,false)));
        tools.register("combat.clear","按玩家要求清怪，type 可选敌对生物 ID，radius 1..32，count 击杀数，省略数量清理当前范围，center 可选中心坐标。只在当前维度已加载范围内行动，跳过命名怪。优先就近处理，返回实际击杀和未处理数量。",
                "","type radius count center",Clear::new);
    }
    static Work.Receipt transfer(RobotBody body,JsonObject args,boolean give){
        var actor=body.player();var inv=actor.getInventory();
        if(actor.containerMenu!=actor.inventoryMenu||!actor.inventoryMenu.getCarried().isEmpty()||actor.isUsingItem())
            return Work.Receipt.blocked("背包正在使用");
        String id=ProjectDesk.itemId(Tools.string(args,"item",128));
        if(body.operations!=null&&body.operations.cargo(id))return Work.Receipt.blocked("DELIVERY_CARGO_RESERVED");
        boolean all=args.has("all")&&Tools.bool(args,"all");
        if(all==args.has("amount"))throw new IllegalArgumentException("明确指定 amount 或 all=true");
        int requested=all?0:Tools.integer(args.get("amount"),"amount",1,3564);
        int slot=-1;
        if(args.has("slot")){
            var v=args.get("slot");
            slot=v.isJsonObject()?Tools.integer(v.getAsJsonObject().get("ordinal"),"ordinal",1,36)-1:Tools.integer(v,"slot",0,35);
        }
        var filter=Tools.components(args);
        String name=args.has("name")?Tools.string(args,"name",256):null;
        var slots=new LinkedHashMap<Integer,ItemStack>();int found=0;
        for(int i=0;i<36;i++){
            var s=inv.getItem(i);
            if(slot>=0&&slot!=i||s.isEmpty()||body.cargoSlot().test(i)||PortableStorage.reserved(s)||!WorldAccess.item(s).equals(id))continue;
            if(name!=null&&(!BoxedItems.named(s)||!s.getHoverName().getString().equals(name)))continue;
            if(slot<0&&name==null&&(filter==null||filter.isEmpty())&&!CraftBatch.usable(s))continue;
            if(!ItemFacts.matches(actor.level(),s,filter))continue;
            slots.put(i,s.copy());found+=s.getCount();
        }
        if(all)requested=found;
        if(found==0||found<requested)return Work.Receipt.blocked("可用数量不足，特殊物品可先查背包并指定槽位",Map.of("available",found,"requested",requested,"item",id));
        if(give){
            var owner=CompanionActions.owner(actor);
            if(owner==null||actor.distanceToSqr(owner)>16||!actor.hasLineOfSight(owner))return Work.Receipt.blocked("请先走到玩家附近");
            var dst=owner.getInventory();int delivered=0;
            for(var e:slots.entrySet()){
                int i=e.getKey();
                while(delivered<requested&&!inv.getItem(i).isEmpty()){
                    int n=ProjectStock.move(inv,i,dst,ProjectStock.spaceSlot(dst,inv.getItem(i)),requested-delivered);
                    if(n<=0)break;
                    delivered+=n;
                }
            }
            owner.containerMenu.broadcastChanges();actor.inventoryMenu.broadcastChanges();
            var result=Map.of("item",id,"requested",requested,"delivered",delivered,"recipient",owner.getUUID().toString());
            return delivered==requested?Work.Receipt.verified(result):Work.Receipt.partial("玩家背包空间不足",result);
        }
        if(args.has("toOwner")&&Tools.bool(args,"toOwner")){
            if(args.has("look"))throw new IllegalArgumentException("不能同时指定 look 和 toOwner");
            var owner=actor.level().players().stream().filter(p->actor.level().getServer().isSingleplayerOwner(p.nameAndId())).findFirst().orElse(null);
            if(owner==null||actor.distanceToSqr(owner)>16||!actor.hasLineOfSight(owner))return Work.Receipt.blocked("请先走到玩家附近");
            body.lookAt(owner.getBoundingBox().getCenter());
        }else if(args.has("look"))body.lookAt(Vec3.atCenterOf(Tools.position(args,"look")));
        int dropped=0;var entities=new ArrayList<String>();
        for(var e:slots.entrySet()){
            if(dropped>=requested||!ItemStack.matches(inv.getItem(e.getKey()),e.getValue()))break;
            int n=Math.min(requested-dropped,e.getValue().getCount());
            var stack=inv.removeItem(e.getKey(),n);
            var entity=actor.drop(stack.copy(),false,Prediction.SERVER_ONLY);
            if(entity==null){inv.setItem(e.getKey(),e.getValue());break;}
            Discard.justThrown(entity,actor);
            dropped+=n;entities.add(entity.getUUID().toString());
        }
        inv.setChanged();actor.inventoryMenu.broadcastChanges();
        var result=Map.of("dropped",dropped,"requested",requested,"item",id,"entities",entities,"feet",WorldAccess.coords(actor.blockPosition()));
        return dropped==requested?Work.Receipt.verified(result):Work.Receipt.partial("未全部抛出，按差额处理",result);
    }

    /** Work from a bounded initial list so continual spawns cannot keep a task alive forever. */
    static final class Clear implements Work {
        final RobotBody body;
        final BlockPos center;
        final ServerLevel world;
        final int radius,goal;
        final String type;
        final Set<UUID> pending=new LinkedHashSet<>();
        final List<UUID> killed=new ArrayList<>();
        final Map<UUID,String> missed=new LinkedHashMap<>();
        UUID target;
        Work move;
        LocalDefense fight;
        int ticks,age;
        boolean truncated;
        Clear(RobotBody body,JsonObject a){
            this.body=body;var p=body.player();world=p.level();
            center=a.has("center")?Tools.position(a,"center"):p.blockPosition();
            if(center.distSqr(p.blockPosition())>32*32)throw new IllegalArgumentException("请先前往清怪区域");
            radius=a.has("radius")?Tools.integer(a.get("radius"),"radius",1,32):12;
            type=Tools.optionalId(a,"type");
            if(type!=null&&!BuiltInRegistries.ENTITY_TYPE.containsKey(net.minecraft.resources.Identifier.parse(type)))throw new IllegalArgumentException("未知生物类型");
            var list=world.getEntitiesOfClass(Mob.class,new AABB(center).inflate(radius),this::matches);
            list.sort(Comparator.comparingDouble(p::distanceToSqr));
            truncated=list.size()>64;
            list.stream().limit(64).forEach(m->pending.add(m.getUUID()));
            goal=a.has("count")?Tools.integer(a.get("count"),"count",1,64):pending.size();
        }
        boolean matches(Mob mob){
            return mob instanceof Enemy&&mob.isAlive()&&!WorldGuard.protectedMob(mob)&&mob.blockPosition().distSqr(center)<=radius*radius
                    &&(type==null||BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString().equals(type));
        }
        void stopChild(){
            if(move!=null){move.cancel();move=null;}
            if(fight!=null){fight.cancel();fight=null;}
        }
        void finish(String code){
            stopChild();pending.remove(target);
            if(code==null)killed.add(target);else missed.put(target,code);
            target=null;age=0;
        }
        @Override public Receipt tick(){
            var p=body.player();
            if(p.level()!=world||++ticks>6000)return Receipt.partial("清怪范围已变化或超时",progress());
            if(killed.size()>=goal)return truncated&&goal==64?Receipt.partial("本次最多处理 64 只",progress()):Receipt.verified(progress());
            if(pending.isEmpty())return Receipt.partial("未达到指定击杀数量",progress());
            if(target==null)target=pending.stream().min(Comparator.comparingDouble(id->world.getEntity(id) instanceof Mob m?p.distanceToSqr(m):Double.MAX_VALUE)).orElseThrow();
            if(fight!=null&&fight.defeatedRequested()){finish(null);return null;}
            if(!(world.getEntity(target) instanceof Mob mob)||!matches(mob)){finish("已离开范围或消失");return null;}
            if(++age>600){finish("目标超时");return null;}
            if(p.distanceToSqr(mob)>144||!p.hasLineOfSight(mob)){
                if(fight!=null||age%60==0)stopChild();
                if(move==null)move=new Navigation(body,mob.blockPosition(),Navigation.Mode.NEAR,null,null,2,2).traversalOnly();
                var r=move.tick();
                if(r!=null){
                    stopChild();
                    if(!r.state().equals("verified")||!p.hasLineOfSight(mob))finish("目标不可达");
                }
                return null;
            }
            if(move!=null)stopChild();
            if(fight==null)fight=LocalDefense.ordered(body,target);
            var r=fight.tick();
            if(fight.defeatedRequested())finish(null);
            else if(r!=null)finish(r.code());
            return null;
        }
        @Override public void cancel(){stopChild();}
        @Override public List<String> recoveryEntities(){return pending.stream().map(UUID::toString).toList();}
        @Override public Object progress(){return Map.of("center",WorldAccess.coords(center),"radius",radius,"requested",goal,
            "defeats",killed.size(),"killed",killed,"skipped",missed,"pending",pending.size(),"truncated",truncated,"loadedOnly",true);}
    }
}
