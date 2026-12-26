package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.nio.file.*;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import static dev.aicraft.v1.ProjectStock.*;
import static dev.aicraft.v1.Warehouse.*;

/** Only the designated robot may consolidate empty boxes. All external writes use ordinary single boxes. */
final class RobotSupplies {
    static final String STACK="aicraft:empty_bundle";
    static class Options {
        boolean enabled=false,autoJunk=false;
        int emptyLimit=4,stack=1,rocketGrade=0,emeraldReserve=0;
        boolean autonomous=false,emeralds=true;
        String levels="golden_carrot 4 16 64\nfirework_rocket 8 32 192\ntotem_of_undying 1 2 3",names="",junk="",protect="";
    }
    record Level(String id,int min,int warn,int goal,String zone){}
    record Entry(String id,Zone zone){}
    final Path file;
    final ProjectDesk d;
    Options options;
    final List<Level> levels=new ArrayList<>();
    final Map<String,String> names=new LinkedHashMap<>();
    final Set<String> junk=new HashSet<>(),protect=new HashSet<>();
    String message="待命";
    int next;
    RobotSupplies(Path path,ProjectDesk desk){
        file=path.resolve("robot-logistics.json");d=desk;
        try{configure(AICraft.JSON.fromJson(MachineFiles.read(file),Options.class),false);}
        catch(RuntimeException ex){configure(new Options(),false);message="配置错误，自动补给已关闭";}
    }
    void configure(Options o,boolean persist){
        if(o.rocketGrade<0||o.rocketGrade>3||o.emeraldReserve<0)throw new IllegalArgumentException("烟花等级 0–3，绿宝石保留数量不能为负数");
        if(o.stack<1||o.stack>64||o.emptyLimit<2||o.emptyLimit>36)throw new IllegalArgumentException("空盒堆叠 1–64，清理阈值 2–36");
        var parsed=new ArrayList<Level>();var map=new LinkedHashMap<String,String>();var trash=new HashSet<String>();var kept=new HashSet<String>();
        for(String line:o.levels.lines().toList()){
            if(line.isBlank())continue;
            var a=line.strip().split("\\s+",5);
            if(a.length<4)throw new IllegalArgumentException("补给每行填写物品 ID、最低、警告、目标和可选区域名");
            int min=Integer.parseInt(a[1]),warn=Integer.parseInt(a[2]),goal=Integer.parseInt(a[3]);
            String id=ProjectDesk.itemId(a[0]);
            if(min<0||warn<min||goal<=warn||goal>2304||parsed.stream().anyMatch(v->v.id.equals(id)))
                throw new IllegalArgumentException("补给项目重复或阈值不合法 "+id);
            if(BoxedItems.shulker(AssemblyStation.stack(id))&&goal>o.stack*(o.emptyLimit/2))throw new IllegalArgumentException("空盒补给目标超过清理后保留量");
            parsed.add(new Level(id,min,warn,goal,a.length>4?a[4]:""));kept.add(id);
        }
        for(String line:o.names.lines().toList()){
            if(line.isBlank())continue;
            var v=line.split("=>",2);
            if(v.length!=2||v[0].isBlank()||v[1].isBlank())throw new IllegalArgumentException("请用 精确名称=>区域名 或 精确名称=>销毁");
            map.put(v[0].strip(),v[1].strip());
        }
        for(String s:o.junk.split("[,，\\s]+"))if(!s.isBlank())trash.add(ProjectDesk.itemId(s));
        for(String s:o.protect.split("[,，\\s]+"))if(!s.isBlank())kept.add(ProjectDesk.itemId(s));
        if(persist)MachineFiles.write(file,AICraft.JSON.toJsonTree(o).getAsJsonObject());
        levels.clear();levels.addAll(parsed);names.clear();names.putAll(map);protect.clear();protect.addAll(kept);junk.clear();junk.addAll(trash);options=o;next=0;
    }
    List<Entry> zones(){
        var list=new ArrayList<Entry>();
        for(var id:d.machines.projectMachines().keySet())for(var z:d.machines.zones(id))list.add(new Entry(id,z));
        list.sort(Comparator.comparingInt(v->v.zone.priority));return list;
    }
    String coverage(){
        var all=zones();var missing=new ArrayList<String>();
        for(int i=0;i<BoxedItems.FORMS.length;i++){
            boolean ok=false;
            for(var e:all){
                var z=e.zone;
                if(!z.role.equals("存入")||z.priority<1||!z.item.isBlank())continue;
                if(z.accept.equals("全部")||z.accept.equals(i==2||i==3?"仅标准满盒":"除标准满盒")
                        ||Arrays.asList(z.accept.split("[,，\\s]+")).contains(BoxedItems.FORMS[i])){ok=true;break;}
            }
            if(!ok)missing.add(BoxedItems.FORMS[i]);
        }
        return missing.isEmpty()?"所有形式均有默认入口":"缺通用入口 · "+String.join("、",missing);
    }
    static boolean bundled(ItemStack s){
        var tag=s.get(DataComponents.CUSTOM_DATA);
        return tag!=null&&tag.copyTag().getBooleanOr(STACK,false);
    }
    static boolean empty(ItemStack s){
        if(!BoxedItems.empty(s))return false;
        if(bundled(s)||CraftBatch.usable(s))return true;
        // Earlier refills removed the container component. Permit only that exact difference.
        if(s.has(DataComponents.CONTAINER)||PortableStorage.reserved(s))return false;
        var normalized=s.copy();
        normalized.set(DataComponents.CONTAINER,net.minecraft.world.item.component.ItemContainerContents.EMPTY);
        return CraftBatch.usable(normalized);
    }
    static void put(Container c,int i,ItemStack sample,int count){
        if(count==0){c.setItem(i,ItemStack.EMPTY);return;}
        var copy=sample.getItem().getDefaultInstance().copyWithCount(count);
        if(count>1){
            copy.set(DataComponents.MAX_STACK_SIZE,64);
            CustomData.update(DataComponents.CUSTOM_DATA,copy,t->t.putBoolean(STACK,true));
        }
        c.setItem(i,copy);
    }
    static void merge(ServerPlayer actor,int limit){
        if(limit<=1)return;
        var c=actor.getInventory();
        for(int i=0;i<36;i++){
            var a=c.getItem(i);if(!empty(a)||a.getCount()>=limit)continue;
            for(int j=i+1;j<36;j++){
                var b=c.getItem(j);if(!empty(b)||b.getItem()!=a.getItem())continue;
                int n=Math.min(limit-a.getCount(),b.getCount());
                if(n>0){put(c,i,a,a.getCount()+n);put(c,j,b,b.getCount()-n);a=c.getItem(i);}
                if(a.getCount()>=limit)break;
            }
        }
    }
    static boolean splitOne(ServerPlayer actor){
        var c=actor.getInventory();
        for(int i=0;i<36;i++){
            var s=c.getItem(i);if(!bundled(s))continue;
            int slot=c.getFreeSlot();if(slot<0)return false;
            put(c,slot,s,1);put(c,i,s,s.getCount()-1);return true;
        }
        return false;
    }
    private boolean matchesSupply(ItemStack v,String id){
        if(v.isEmpty()||!WorldAccess.item(v).equals(id)||PortableStorage.reserved(v))return false;
        if(v.is(Items.FIREWORK_ROCKET)){
            int grade=FlightRockets.grade(v);
            return grade>0&&(options.rocketGrade==0||options.rocketGrade==grade);
        }
        return CraftBatch.usable(v)||bundled(v);
    }
    int held(ServerPlayer p,String id){
        int n=0;
        for(int i=0;i<36;i++){
            var v=p.getInventory().getItem(i);
            if(matchesSupply(v,id))n+=v.getCount();
        }
        if(p.getOffhandItem().is(Items.FIREWORK_ROCKET)&&matchesSupply(p.getOffhandItem(),id))n+=p.getOffhandItem().getCount();
        if(p.getOffhandItem().is(Items.TOTEM_OF_UNDYING)&&id.equals("minecraft:totem_of_undying"))n++;
        return n;
    }
    String rule(ItemStack s){
        var name=s.get(DataComponents.CUSTOM_NAME);
        return name==null?null:names.get(name.getString());
    }
    int empties(ServerPlayer p){
        int count=0;for(int i=0;i<36;i++)if(empty(p.getInventory().getItem(i)))count++;return count;
    }
    boolean spare(ItemStack s){
        if(s.isEmpty()||PortableStorage.reserved(s)||d.protectedKey(WorldAccess.item(s))||protect.contains(WorldAccess.item(s)))return false;
        if(d.plan!=null&&d.plan.materials.containsKey(d.material(s))&&!d.order.stage.equals("done"))return false;
        // A partly used delivery box is never fed into a full-box-only input.
        for(var spare:d.spares.values())if(s==spare.reference()&&ItemStack.matches(s,spare.snapshot()))
            return !protect.contains(spare.item())&&(d.plan==null||d.order.stage.equals("done")||!d.plan.materials.containsKey(spare.item()));
        return rule(s)!=null||junk.contains(WorldAccess.item(s));
    }
    boolean critical(ServerPlayer p){
        return options.enabled&&levels.stream().anyMatch(r->held(p,r.id)<r.min);
    }
    private static boolean receiver(List<Entry> zones,ItemStack s){
        return zones.stream().anyMatch(e->e.zone.role.equals("存入")&&e.zone.accepts(s));
    }
    JsonObject pressure(ServerPlayer actor){
        int free=0;var accepted=new TreeSet<String>();var entries=zones();
        for(int i=0;i<36;i++){
            var s=actor.getInventory().getItem(i);
            if(s.isEmpty())free++;
            else if(receiver(entries,s))accepted.add(WorldAccess.item(s));
        }
        return AICraft.JSON.toJsonTree(Map.of("freeSlots",free,"usedSlots",36-free,"hasReceiver",accepted)).getAsJsonObject();
    }
    // Only run at a planning boundary. Never discard an item or touch a delivery slot here.
    String pullMeal(RobotBody body,java.util.function.Predicate<String> reserved){
        var actor=body.player();var inv=actor.getInventory();var ext=PortableStorage.of(inv);
        if(actor.containerMenu!=actor.inventoryMenu||actor.isUsingItem()||!actor.inventoryMenu.getCarried().isEmpty()
                ||ext==null||!ext.enabled()||d.running!=null)return "";
        for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return "";
        for(var pocket:PortableStorage.Pocket.values()){
            var source=ext.findIn(actor,pocket,s->LocalSurvival.edible(s)&&!reserved.test(WorldAccess.item(s)));
            if(source==null)continue;
            int slot=inv.getFreeSlot();
            if(slot<0)break;
            String id=WorldAccess.item(source.stack());
            var r=ext.move(actor,pocket,false,slot,source.index(),Math.min(8,source.stack().getCount()));
            if(r.state().equals("verified"))return id;
        }
        return "";
    }
    boolean stowableTool(RobotBody b,int slot,java.util.function.Predicate<String> reserved){
        var s=b.player().getInventory().getItem(slot);
        if(s.isEmpty()||!s.isDamageableItem()||!Kit.surplus(b,slot))return false;
        String id=WorldAccess.item(s);
        return !reserved.test(id)&&!protect.contains(id)&&!d.protectedKey(id)
                &&(d.plan==null||!d.plan.materials.containsKey(d.material(s)));
    }
    private static final Set<String> RUBBLE=Set.of("minecraft:cobblestone","minecraft:cobbled_deepslate",
            "minecraft:granite","minecraft:andesite","minecraft:diorite","minecraft:tuff","minecraft:netherrack");
    private static boolean spareStack(net.minecraft.world.entity.player.Inventory inv,ItemStack stack){
        if(!RUBBLE.contains(WorldAccess.item(stack)))return false;
        int other=0;
        for(int i=0;i<36;i++){
            var s=inv.getItem(i);
            if(s!=stack && ItemStack.isSameItemSameComponents(stack,s))other+=s.getCount();
        }
        return other>=64;
    }
    boolean canStashRubble(RobotBody body,int slot,java.util.function.Predicate<String> reserved){
        var actor=body.player();var inv=actor.getInventory();var stack=inv.getItem(slot);
        String id=WorldAccess.item(stack);
        if(d.running!=null||actor.containerMenu!=actor.inventoryMenu||!actor.inventoryMenu.getCarried().isEmpty()
                ||actor.isUsingItem()||!actor.onGround()||!RUBBLE.contains(id)||!CraftBatch.usable(stack)
                ||protectedMaterial(stack)||reserved.test(id)||d.protectedKey(id)||receiver(zones(),stack)
                ||d.plan!=null&&d.plan.materials.containsKey(d.material(stack)))return false;
        for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return false;
        return !(id.equals("minecraft:cobblestone")||id.equals("minecraft:cobbled_deepslate"))||spareStack(inv,stack);
    }
    JsonObject planningPressure(RobotBody body,java.util.function.Predicate<String> reserved){
        var actor=body.player();var result=pressure(actor);
        if(result.get("freeSlots").getAsInt()>4)return result;
        var entries=zones();var amounts=new TreeMap<String,Integer>();
        for(int i=0;i<36;i++){
            var s=actor.getInventory().getItem(i);
            if(body.cargoSlot().test(i)||!CraftBatch.usable(s)||protectedMaterial(s)||receiver(entries,s))continue;
            String id=WorldAccess.item(s);
            if(RUBBLE.contains(id)&&!reserved.test(id))amounts.merge(id,s.getCount(),Math::min);
        }
        result.add("smallStacks",AICraft.JSON.toJsonTree(amounts));
        result.add("storage",AICraft.JSON.toJsonTree(storageFacts(body,reserved,4)));
        return result;
    }
    Map<String,Object> storageFacts(RobotBody body,java.util.function.Predicate<String> reserved,int wanted){
        var p=body.player();var inv=p.getInventory();
        var pockets=PortableStorage.bags(p);
        int empty=0,eligible=0;
        boolean busy=p.containerMenu!=p.inventoryMenu||!p.inventoryMenu.getCarried().isEmpty()||p.isUsingItem()
                ||!p.onGround()||d.running!=null;
        for(var c:pockets)if(c!=inv)for(int i=0;i<c.getContainerSize();i++)if(c.getItem(i).isEmpty())empty++;
        for(int i=0;i<36;i++){
            if(body.cargoSlot().test(i))busy=true;
            var s=inv.getItem(i);
            if(s.isEmpty()||PortableStorage.reserved(s)||i==inv.getSelectedSlot())continue;
            String id=WorldAccess.item(s);
            if(stowableTool(body,i,reserved)||CraftBatch.usable(s)&&(junk.contains(id)||spareStack(inv,s))&&!reserved.test(id)
                    &&!protectedMaterial(s)&&!d.protectedKey(id)&&(d.plan==null||!d.plan.materials.containsKey(d.material(s))))eligible++;
        }
        return Map.of("wantedFreeSlots",wanted,"boundPockets",pockets.size()-1,"emptyPocketSlots",empty,
                "eligibleCandidates",eligible,"scope","portable_only","reason",busy?"BUSY_OR_CARGO":
                pockets.size()==1?"NO_PORTABLE_STORAGE":eligible==0?"NO_STOWABLE_ITEMS":"NO_COMPATIBLE_SPACE");
    }
    Map<String,Object> organize(RobotBody body,java.util.function.Predicate<String> reserved) {
        return organize(body,reserved,6);
    }
    Map<String,Object> organize(RobotBody body,java.util.function.Predicate<String> reserved,int wanted) {
        var actor=body.player();var inv=actor.getInventory();
        if(actor.containerMenu!=actor.inventoryMenu||!actor.inventoryMenu.getCarried().isEmpty()
                ||actor.isUsingItem()||!actor.onGround()||d.running!=null)return Map.of();
        var ext=PortableStorage.of(inv);
        int free=0;
        for(int i=0;i<36;i++){
            if(body.cargoSlot().test(i))return Map.of();
            if(inv.getItem(i).isEmpty())free++;
        }
        boolean hungry=actor.getFoodData().getFoodLevel()<=14&&LocalSurvival.chooseFood(actor,body.cargoSlot())<0;
        if(free>=wanted&&!hungry)return Map.of();
        int original=free,merged=0;
        var stored=new ArrayList<String>();
        for(int i=35;i>=0&&free<wanted;i--){
            if(i==inv.getSelectedSlot() || i<9 && (free>1 || !RUBBLE.contains(WorldAccess.item(inv.getItem(i)))))continue;
            var s=inv.getItem(i);if(s.isEmpty()||!s.isStackable()||PortableStorage.reserved(s))continue;
            for(int j=0;j<i&&!s.isEmpty();j++){
                var target=inv.getItem(j);
                if(PortableStorage.reserved(target)||!ItemStack.isSameItemSameComponents(s,target))continue;
                int n=Math.min(s.getCount(),target.getMaxStackSize()-target.getCount());
                if(n<=0)continue;
                target.grow(n);s.shrink(n);merged+=n;
                if(s.isEmpty()){inv.setItem(i,ItemStack.EMPTY);free++;}
            }
        }
        if(ext!=null&&ext.enabled()){
            for(int i=35;i>=0&&free<wanted;i--){
                var s=inv.getItem(i);
                if(i==inv.getSelectedSlot()||s.isEmpty()||PortableStorage.reserved(s)||(!CraftBatch.usable(s)&&!Kit.surplus(body,i)))continue;
                String id=WorldAccess.item(s);
                if(reserved.test(id)||protect.contains(id)||d.protectedKey(id)||s.has(DataComponents.FOOD)
                        ||d.plan!=null&&d.plan.materials.containsKey(d.material(s)))continue;
                boolean duplicate=Kit.surplus(body,i);
                for(int j=0;j<36&&!duplicate;j++){
                    var other=inv.getItem(j);
                    duplicate=i!=j&&ItemStack.isSameItemSameComponents(s,other)&&!PortableStorage.reserved(other);
                }
                // Keep one normal copy of every tool; configured junk can also be stowed.
                if(!(duplicate&&s.isDamageableItem())&&!((junk.contains(id)||spareStack(inv,s))&&!protectedMaterial(s)))continue;
                if(s.has(DataComponents.CONTAINER)||BoxedItems.shulker(s)||s.has(DataComponents.BUNDLE_CONTENTS))continue;
                for(var pocket:PortableStorage.Pocket.values()){
                    if(ext.putWhole(actor,pocket,i)){
                        stored.add(id);free++;break;
                    }
                }
            }
        }
        String meal=hungry&&free>0?pullMeal(body,reserved):"";
        if(!meal.isEmpty())free--;
        if(original==free&&merged==0&&stored.isEmpty()&&meal.isEmpty())return Map.of();
        inv.setChanged();actor.inventoryMenu.broadcastChanges();
        return Map.of("before",original,"freeSlots",free,"merged",merged,"stored",stored,"meal",meal);
    }
    boolean protectedMaterial(ItemStack s){
        String id=WorldAccess.item(s);
        return PortableStorage.reserved(s)||d.protectedKey(id)||protect.contains(id)||s.isDamageableItem()||s.has(DataComponents.EQUIPPABLE)
                ||s.has(DataComponents.CONTAINER)||s.has(DataComponents.BUNDLE_CONTENTS)||BoxedItems.shulker(s)||bundled(s)
                ||d.plan!=null&&d.plan.materials.containsKey(d.material(s))&& !"done".equals(d.order.stage);
    }
    Work.Receipt clean(RobotBody body,JsonObject args,java.util.function.Predicate<String> reserved){
        String id=Tools.optionalId(args,"item");int n=Tools.integer(args.get("amount"),"amount",1,64);
        var p=body.player();var pack=p.getInventory();
        if(!body.online()||!p.isAlive()||p.isUsingItem()||p.isFallFlying()||p.containerMenu!=p.inventoryMenu||d.running!=null||d.analyzing||!d.pending.isEmpty())return Work.Receipt.blocked("BODY_BUSY");
        int free=pressure(p).get("freeSlots").getAsInt();
        if(free>4)return Work.Receipt.blocked("PACK_NOT_FULL");
        if(reserved.test(id))return Work.Receipt.blocked("TASK_MATERIAL_PROTECTED");
        var base=AssemblyStation.stack(id);
        if(base.has(DataComponents.FOOD)&&p.getFoodData().getFoodLevel()<18)
            return Work.Receipt.blocked("FOOD_NEEDED");
        if(base.isDamageableItem()||base.has(DataComponents.EQUIPPABLE)){
            var slots=new ArrayList<Integer>();
            for(int i=0;i<36;i++)
                if(id.equals(WorldAccess.item(pack.getItem(i)))&&stowableTool(body,i,reserved))slots.add(i);
            return Work.Receipt.blocked("EQUIPMENT_PROTECTED",Map.of("item",id,"surplusSlots",slots,
                    "alternative",slots.isEmpty()?"保留装备":"先用 pack.organize 收入扩容，或向已知安全容器用 purpose=stash 寄存淘汰的普通工具"));
        }
        var entries=zones();var slots=new ArrayList<Integer>();int available=0;
        for(int i=35;i>=0;i--){
            var s=pack.getItem(i);
            if(body.cargoSlot().test(i)||!CraftBatch.usable(s)||!id.equals(WorldAccess.item(s))||protectedMaterial(s))continue;
            if(receiver(entries,s))return Work.Receipt.blocked("REGISTERED_RECEIVER");
            available+=s.getCount();slots.add(i);
        }
        if(available<n)return Work.Receipt.blocked("INSUFFICIENT_UNPROTECTED_ITEMS");
        // Empty small stacks first; never increase the requested discard quantity.
        slots.sort(Comparator.comparingInt(i->pack.getItem(i).getCount()));
        int dropped=0;
        for(int i:slots){
            int count=Math.min(n-dropped,pack.getItem(i).getCount());
            if(!Discard.toss(p,i,count))break;
            dropped+=count;if(dropped==n)break;
        }
        var ev=Map.of("item",id,"dropped",dropped,"requested",n,"freeBefore",free,"freeAfter",pressure(p).get("freeSlots"));
        return dropped==n?Work.Receipt.verified(ev):dropped==0?Work.Receipt.blocked("DROP_FAILED",ev):Work.Receipt.partial("DROP_INCOMPLETE",ev);
    }
    boolean needed(ServerPlayer p){
        if(!options.enabled||d.server.getTickCount()<next)return false;
        next=d.server.getTickCount()+100;
        merge(p,options.stack);
        for(var r:levels)if(held(p,r.id)<r.warn)return true;
        if(empties(p)>=options.emptyLimit)return true;
        if(options.autoJunk)for(int i=0;i<36;i++)if(spare(p.getInventory().getItem(i)))return true;
        return false;
    }
    Work create(RobotBody body,boolean force){return new Service(body,force);}
    private boolean food(Level level){
        return LocalSurvival.edible(AssemblyStation.stack(level.id));
    }
    boolean canRefillFood(RobotBody body){
        var actor=body.player();
        if(!options.enabled||d.running!=null||actor.getFoodData().getFoodLevel()>14
                ||actor.getInventory().getFreeSlot()<0||LocalSurvival.chooseFood(actor,body.cargoSlot())>=0)return false;
        for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return false;
        for(var r:levels)if(food(r)&&held(actor,r.id)<r.warn)
            for(var e:zones())if(e.zone.role.equals("机器人补给")&&e.zone.supports(r.id)
                    &&(r.zone.isBlank()||r.zone.equals(e.zone.name)))return true;
        return false;
    }
    Work foodService(RobotBody body){
        var service=new Service(body,false);service.foodOnly=true;return service;
    }
    final class Service implements Work {
        final RobotBody body;final boolean force;
        final List<Entry> entries=zones();
        final Set<String> failed=new HashSet<>();
        Work travel;String traveling="";MachineDeposit deposit;String depositKey;
        boolean clearing,receiverBlocked,foodOnly;int changes,discarded,foodTicks;
        Service(RobotBody b,boolean f){body=b;force=f;}
        ServerPlayer p(){return body.player();}
        boolean approach(Zone z,BlockPos pos,boolean feet,boolean required){
            var dest=MachineFiles.level(d.server,z.dimension);
            if(p().level()==dest&&(feet?p().blockPosition().equals(pos):close(p(),pos)))return true;
            if(!required&&(p().level()!=dest||p().blockPosition().distSqr(pos)>32*32))return false;
            traveling=z.dimension+pos;if(failed.contains(traveling))return false;
            if(p().level()==dest&&p().blockPosition().distSqr(pos)<128*128)
                travel=new Navigation(body,pos,feet?Navigation.Mode.FEET:Navigation.Mode.TOUCH,null).traversalOnly();
            else travel=RouteTravel.toContainer(d.routes,body,new RouteBook.Point("@service",z.dimension,WorldAccess.coords(pos),null,""),null);
            message="前往 "+z.name;return false;
        }
        ItemStack supplyStack(Container c,String id){
            for(int i=0;i<c.getContainerSize();i++)if(matchesSupply(c.getItem(i),id)&&!bundled(c.getItem(i)))return c.getItem(i).copyWithCount(1);
            return ItemStack.EMPTY;
        }
        boolean serve(Level r,int remain,boolean required){
            for(var bag:PortableStorage.bags(p()))if(bag!=p().getInventory()){
                var item=supplyStack(bag,r.id);
                if(!item.isEmpty()&&moveItem(bag,p().getInventory(),item,remain,false,false)>0)return true;
            }
            for(var e:entries){
                var z=e.zone;if(!z.role.equals("机器人补给")||!z.supports(r.id)||!r.zone.isBlank()&&!r.zone.equals(z.name))continue;
                var level=MachineFiles.level(d.server,z.dimension);
                if(level==null)continue;
                if(WorldAccess.state(level,z.min())==null){
                    if(!approach(z,z.min(),false,required)&&travel!=null)return true;
                    continue;
                }
                for(var b:scan(level,z,false)){
                    var item=supplyStack(b.c(),r.id);
                    if(item.isEmpty())continue;
                    if(!approach(z,b.p(),false,required)){if(travel!=null)return true;continue;}
                    if(moveItem(b.c(),p().getInventory(),item,remain,false,false)>0){changes++;return true;}
                }
            }
            return false;
        }
        boolean store(int slot,ItemStack s,boolean box){
            var inv=p().getInventory();var name=rule(s);
            if("销毁".equals(name)){
                if(BoxedItems.shulker(s)&&!BoxedItems.empty(s))return false;
                d.log("gear.destroy",Map.of("item",WorldAccess.item(s),"count",s.getCount(),"name",s.getHoverName().getString()));
                inv.setItem(slot,ItemStack.EMPTY);changes++;return true;
            }
            var plain=box?s.getItem().getDefaultInstance():s;
            for(var e:entries){
                var z=e.zone;
                if(!z.role.equals("存入")||!(name==null?z.priority>0:z.name.equals(name))||!z.accepts(plain))continue;
                var level=MachineFiles.level(d.server,z.dimension);
                if(level==null)continue;
                if(z.method.equals("实体容器")||z.triggers()){
                    depositKey=e.id+"/"+z.name;
                    if(failed.contains(depositKey))continue;
                    if(bundled(s)&&s.getCount()>1){
                        int free=inv.getFreeSlot();if(free<0)continue;
                        put(inv,free,s,1);put(inv,slot,s,s.getCount()-1);
                        slot=free;s=inv.getItem(slot);
                    }
                    deposit=new MachineDeposit(d,body,e.id,z.name,WorldAccess.item(s),box?1:s.getCount(),false,slot);
                    return true;
                }
                if(!z.method.equals("容器")){
                    if(!approach(z,pos(z.stand),true,true)){if(travel!=null)return true;continue;}
                    var target=pos(z.look);
                    if(!z.has(target)||!close(p(),target)||z.method.equals("末地物流")&&!level.getBlockState(target).is(Blocks.END_PORTAL))continue;
                    var v=Vec3.atCenterOf(target).subtract(p().getEyePosition());
                    p().setYRot((float)Math.toDegrees(Math.atan2(-v.x,v.z)));p().setXRot((float)-Math.toDegrees(Math.atan2(v.y,v.horizontalDistance())));
                    if(p().drop(plain.copy(),false,net.minecraft.util.Prediction.SERVER_ONLY)==null)continue;
                    if(box)put(inv,slot,s,s.getCount()-1);else inv.setItem(slot,ItemStack.EMPTY);
                    d.log("gear.dispatched",Map.of("zone",z.name,"item",WorldAccess.item(plain),"confirmed",false));changes++;return true;
                }
                if(WorldAccess.state(level,z.min())==null){
                    if(!approach(z,z.min(),false,true)&&travel!=null)return true;continue;
                }
                for(var b:scan(level,z,false)){
                    int to=spaceSlot(b.c(),plain);if(to<0)continue;
                    if(!approach(z,b.p(),false,true)){if(travel!=null)return true;continue;}
                    if(box){
                        b.c().setItem(to,plain.copyWithCount(b.c().getItem(to).getCount()+1));b.c().setChanged();
                        put(inv,slot,s,s.getCount()-1);
                    }else if(move(inv,slot,b.c(),to,s.getCount())<=0)continue;
                    changes++;return true;
                }
            }
            return false;
        }
        @Override public Receipt tick(){
            if(foodOnly){
                if(++foodTicks>2400)return Receipt.blocked("FOOD_SOURCE_TIMEOUT");
                if(!options.enabled||d.running!=null)return Receipt.blocked("SUPPLY_DISABLED");
                for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return Receipt.blocked("ACTIVE_CONSIGNMENT");
                if(LocalSurvival.chooseFood(p(),body.cargoSlot())>=0||p().getFoodData().getFoodLevel()>14)
                    return Receipt.verified(progress());
            }
            if(deposit!=null){
                var r=deposit.tick();if(r==null)return null;
                deposit.cancel();deposit=null;
                if(!r.state().equals("verified")){
                    if(r.state().equals("partial"))return r;
                    failed.add(depositKey);
                }else changes++;
                return null;
            }
            if(travel!=null){
                var r=travel.tick();if(r==null)return null;travel.cancel();travel=null;
                if(!r.state().equals("verified"))failed.add(traveling);
                return null;
            }
            var actor=p();var pack=actor.getInventory();
            if(actor.containerMenu!=actor.inventoryMenu)return Receipt.blocked("请先结束容器操作");
            if(foodOnly){
                for(var r:levels)if(food(r)&&held(actor,r.id)<r.warn&&serve(r,r.goal-held(actor,r.id),true))return null;
                return Receipt.blocked("FOOD_SOURCE_UNAVAILABLE",progress());
            }
            merge(actor,options.stack);
            for(var r:levels){
                int n=held(actor,r.id);
                if(n>=r.goal||!force&&n>=r.warn&&!resuming.contains(r.id))continue;
                boolean urgent=n<r.min||required.contains(r.id);
                if(urgent)required.add(r.id);
                if(serve(r,r.goal-n,force||urgent)){resuming.add(r.id);return null;}
                if(urgent){message="必须补给但未找到货源或空间 "+r.id;next=d.server.getTickCount()+600;return Receipt.partial(message,progress());}
            }
            if(d.running!=null){message="工程随身补给完成";return Receipt.verified(progress());}
            int slots=empties(actor);
            if(slots>=options.emptyLimit)clearing=true;
            for(int i=35;i>=0;i--){
                var s=pack.getItem(i);
                if(clearing&&slots>options.emptyLimit/2&&empty(s)){
                    if(store(i,s,true))return null;
                }else if((force||options.autoJunk)&&spare(s)){
                    if(store(i,s,false))return null;
                    if(receiver(zones(),s)){receiverBlocked=true;continue;}
                    var partner=AICraft.partner(actor);
                    if(options.enabled && options.autoJunk && discarded<4 && !body.cargoSlot().test(i) && !protectedMaterial(s)
                            && (CraftBatch.usable(s)||rule(s)!=null) && !"销毁".equals(rule(s)) && !d.analyzing && d.pending.isEmpty()
                            && partner!=null && partner.idleForDiscard() && !actor.isUsingItem()){
                        String id=WorldAccess.item(s);int n=s.getCount();
                        if(Discard.toss(actor,i,n)){
                            discarded++;changes++;d.log("gear.discard",Map.of("item",id,"count",n));return null;
                        }
                    }
                }
            }
            next=d.server.getTickCount()+(changes==0?600:200);
            if(receiverBlocked){
                message="存入区暂不可用，已保留未存入的物品";
                return changes==0?Receipt.blocked("RECEIVER_UNAVAILABLE",progress()):Receipt.partial("RECEIVER_UNAVAILABLE",progress());
            }
            message=clearing&&slots>options.emptyLimit/2?"没有可用的空盒入口":"补给整理结束 · "+changes+" 次转移";
            return Receipt.verified(progress());
        }
        final Set<String> resuming=new HashSet<>(),required=new HashSet<>();
        public void cancel(){if(deposit!=null)deposit.cancel();if (travel!=null)travel.cancel();}
        public boolean allowsTransit(String dim){return deposit!=null&&deposit.allowsTransit(dim)||travel!=null&&travel.allowsTransit(dim);}
        public Object progress(){return Map.of("status",message,"changes",changes,"discardedStacks",discarded);}
    }
}
