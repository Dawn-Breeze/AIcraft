package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.block.*;
import net.minecraft.world.phys.*;
import static dev.aicraft.v1.Warehouse.*;
import static dev.aicraft.v1.ProjectStock.*;

/** Owner-configured nine-lane machines. Never infer switches, stations or routing from machine names. */
final class AssemblyStation implements Work {
    static class Config {
        String a="",b="",axis="X",direction="正序",stand="",table="",packStand="",box="",packing="机器人装盒";
        int slots=27,timeout=30;
        List<String> layout=new ArrayList<>();
        List<Bin> lanes(ServerLevel w){
            var z=new Zone();z.name="合成站输入";z.a=a;z.b=b;z.dimension=WorldAccess.dimension(w);z.validate(w.getServer());
            var list=scan(w,z,true);
            if(list.size()!=9)throw new IllegalArgumentException("需要恰好九个独立输入容器，识别到 "+list.size());
            var first=w.getBlockState(list.getFirst().p()).getBlock();
            for(var lane:list)if(lane.c() instanceof net.minecraft.world.entity.Entity||w.getBlockState(lane.p()).getBlock()!=first
                    ||lane.c().getContainerSize()!=list.getFirst().c().getContainerSize())throw new IllegalArgumentException("九个输入须为相同规格的固定容器");
            list.sort(Comparator.comparingInt(bin->bin.p().get(Direction.Axis.valueOf(axis))));
            if(direction.equals("逆序"))Collections.reverse(list);
            return list;
        }
        void validate(ServerLevel w){
            layout=lanes(w).stream().map(b->b.key()+" / "+b.c().getContainerSize()).toList();
            if(slots<9||slots>36||timeout<1||timeout>3600)throw new IllegalArgumentException("需 9 至 36 个空槽，超时 1 至 3600 秒");
            pos(stand);pos(table);
            if(!w.getBlockState(pos(table)).is(Blocks.CRAFTING_TABLE))throw new IllegalArgumentException("工作台坐标无效");
            if(packing.equals("机器人装盒")){pos(packStand);pos(box);}
        }
    }
    record Job(String recipe,String output,List<String> inputs,List<String> grid,int batches,int units,int boxes){}
    static Job job(ServerLevel w,String recipe,int target,List<String> chosen){
        var ctx=SlotDisplayContext.fromLevel(w);
        for(var h:w.recipeAccess().getRecipes()){
            if(!h.id().identifier().toString().equals(recipe))continue;
            if(!(h.value() instanceof CraftingRecipe r)||!(r instanceof ShapedRecipe||r instanceof ShapelessRecipe)||r.placementInfo().isImpossibleToPlace())break;
            var info=r.placementInfo();
            if(!chosen.isEmpty()&&chosen.size()!=info.ingredients().size())throw new IllegalArgumentException("请为每个非空格指定一份原料");
            var inputs=new ArrayList<String>();int size=0;
            for(var slot:info.ingredients()){
                var variants=slot.items().toList();
                if(variants.isEmpty())throw new IllegalArgumentException("配方原料为空");
                String id=chosen.isEmpty()?WorldAccess.item(variants.getFirst().value().getDefaultInstance()):chosen.get(inputs.size());
                var item=stack(id);
                if(!slot.test(item)||item.getItem().getCraftingRemainder()!=null||!Set.of(16,64).contains(item.getMaxStackSize())||size!=0&&size!=item.getMaxStackSize())
                    throw new IllegalArgumentException("原料堆叠不一致、含返还物或不匹配 "+id);
                size=item.getMaxStackSize();inputs.add(id);
            }
            if(size==0||inputs.size()>9)break;
            var grid=new ArrayList<>(Collections.nCopies(9,""));
            int width=r instanceof ShapedRecipe s?s.getWidth():3;
            var index=info.slotsToIngredientIndex();
            for(int i=0;i<index.size();i++)if(index.getInt(i)>=0)grid.set(i/width*3+i%width,inputs.get(index.getInt(i)));
            var out=r.display().getFirst().result().resolveForFirstStack(ctx);
            if(!CraftBatch.usable(out)||!Set.of(16,64).contains(out.getMaxStackSize()))break;
            int per=27*size*out.getCount(),cap=27*out.getMaxStackSize();
            int cycles=Math.ceilDiv(Math.max(1,target),per);
            while((long)cycles*per%cap!=0)cycles++;
            int units=Math.multiplyExact(cycles,per);
            if(units>65536)throw new IllegalArgumentException("单次合成超过 65536 件，请分批");
            return new Job(recipe,WorldAccess.item(out),inputs,grid,cycles,units,units/cap);
        }
        throw new IllegalArgumentException("无法使用该配方，请填完整配方 ID，确认产物可装标准满盒");
    }
    static ItemStack stack(String id){return net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(id)).getDefaultInstance();}
    final ProjectDesk d;
    final RobotBody body;
    final String id,task="assembly-"+UUID.randomUUID();
    final Config cfg;
    final Job job;
    final ServerLevel level;
    final List<Zone> areas;
    final List<Port> ports=new ArrayList<>();
    final int revision;
    final String plan;
    int stage,deadline,baseline,packed;
    Work sub;
    CraftWork craft;
    boolean started;
    String failure="";
    AssemblyStation(ProjectDesk desk,RobotBody robot,String id,String recipe,int amount,List<String> ingredients,String plan,List<Port> sources){
        d=desk;body=robot;this.id=id;this.plan=plan;
        var m=d.machines.projectMachines().get(id);
        if(m==null||!m.has("station")||!m.get("availableToStart").getAsBoolean())throw new IllegalArgumentException("合成站不可用或未配置");
        revision=m.get("revision").getAsInt();
        level=MachineFiles.level(d.server,get(m,"dimension",""));
        cfg=AICraft.JSON.fromJson(m.get("station"),Config.class);
        areas=zones(m);job=job(level,recipe,amount,ingredients);
        for(var p:sources)if(!p.furnace()&&!p.site())ports.add(d.config.scope.bind(d,p));
        if(d.config.scope.discover(d)){
            for(var machine:d.machines.projectMachines().keySet())for(var z:d.machines.zones(machine)){
                if(!z.source()||z.role.equals("手动散货")||z.role.equals("自动换盒")||!z.dimension.equals(WorldAccess.dimension(level)))continue;
                for(var bin:scan(level,z,false)){
                    var p=bin.p();
                    if(bin.c() instanceof net.minecraft.world.entity.Entity||ports.stream().anyMatch(v->SupplyScope.atPos(v,z.dimension,p)))continue;
                    ports.add(new Port(z.bulk()?"bulk":"stock",z.dimension,p.getX(),p.getY(),p.getZ(),20*z.wait,0,machine));
                }
            }
        }
        for(var key:job.inputs)if(d.protectedKey(key)||Set.of("none","hold").contains(d.policy(key)))throw new IllegalArgumentException("原料被保护 "+key);
        d.log("station.plan",job);
    }
    ServerPlayer actor(){return body.player();}
    int time(){return d.server.getTickCount();}
    boolean near(BlockPos p,boolean feet){
        if(feet?actor().blockPosition().equals(p)&&actor().onGround():close(actor(),p))return true;
        sub=new Navigation(body,p,feet?Navigation.Mode.FEET:Navigation.Mode.TOUCH,null).traversalOnly();return false;
    }
    int output(){
        int n=0;var seen=new HashSet<String>();
        for(var z:areas)if(z.role.equals("装盒输出"))for(var b:scan(MachineFiles.level(d.server,z.dimension),z,true))
            if(seen.add(z.dimension+b.key()))n+=count(b.c(),stack(job.output)).full();
        return n;
    }
    static boolean full(ItemStack s,String item){
        return BoxedItems.standard(s)&&boxed(s,stack(item))==27*stack(item).getMaxStackSize();
    }
    void preflight(){
        d.machines.verifyInputs(id);
        if(areas.stream().noneMatch(z->z.role.equals("装盒输出")))throw new IllegalArgumentException("请配置装盒输出区");
        var seen=new HashSet<String>();int available=0;
        for(var z:areas)if(z.role.equals("空盒供应"))for(var b:scan(MachineFiles.level(d.server,z.dimension),z,true)){
            if(!seen.add(z.dimension+b.key()))continue;
            for(int i=0;i<b.c().getContainerSize();i++){
                var s=b.c().getItem(i);if(BoxedItems.empty(s)&&!BoxedItems.named(s)&&!PortableStorage.reserved(s))available+=s.getCount();
            }
        }
        if(!cfg.box.isBlank()&&level.getBlockState(pos(cfg.box)).getBlock() instanceof ShulkerBoxBlock&&at(level,pos(cfg.box)) instanceof Container c&&c.isEmpty())available++;
        if(!cfg.box.isBlank()&&at(level,pos(cfg.box)) instanceof Container active&&!active.isEmpty())
            throw new IllegalArgumentException("装盒位已有物品，请清空后再启动");
        if(available<job.boxes)throw new IllegalArgumentException("空盒不足，需 "+job.boxes+"，可用 "+available);
    }
    record Source(Container inventory,int available){}
    Source source(Port p,String key){
        if(!p.dimension().equals(WorldAccess.dimension(level))||p.type().equals("loose")||!d.config.scope.permits(d,p))return null;
        for(var q:SupplyScope.parts(level,p.pos())){
            if(!d.machines.projectZone(p.dimension(),q,"supplies").isEmpty())return null;
        }
        if(!p.machine().isBlank()&&d.machines.zones(p.machine()).stream().anyMatch(z->z.dimension.equals(p.dimension())&&z.has(p.pos())
                &&(!z.supports(key)||z.role.equals("手动散货")||z.role.equals("自动换盒"))))return null;
        var src=at(level,p.pos());if(src==null)return null;
        int cap=stack(key).getMaxStackSize()*27;
        long keep=Math.max(d.floor(key),(long)p.keep()*(p.bulk()?cap:1));
        if(d.production!=null){
            if(d.production.excluded.contains(p.machine())||d.production.limits.containsKey(key))return null;
            keep=Math.max(keep,d.production.reserve.getOrDefault(key,0));
        }
        int n=(int)Math.max(0,count(src,stack(key)).full()-Math.ceilDiv(keep,cap));
        return n==0?null:new Source(src,n);
    }
    boolean checked;
    void checkIngredients(Map<String,Integer> need){
        var deficits=new TreeMap<String,Integer>();
        for(var entry:need.entrySet()){
            String key=entry.getKey();int left=entry.getValue();
            for(var bag:PortableStorage.bags(actor()))left-=count(bag,stack(key)).full();
            var seen=new HashSet<BlockPos>();
            for(var p:ports){
                if(left<=0)break;
                if(!p.dimension().equals(WorldAccess.dimension(level))||seen.contains(p.pos()))continue;
                var src=source(p,key);if(src==null)continue;
                seen.addAll(SupplyScope.parts(level,p.pos()));
                left-=src.available;
            }
            if(left>0)deficits.put(key,left);
        }
        if(!deficits.isEmpty())throw new IllegalArgumentException("未投料，缺少以下标准满盒 "+deficits);
        checked=true;
    }
    boolean load(){
        var bins=cfg.lanes(level);
        if(!cfg.layout.equals(bins.stream().map(b->b.key()+" / "+b.c().getContainerSize()).toList()))throw new IllegalArgumentException("合成站输入结构已变化");
        int lane=-1;var need=new TreeMap<String,Integer>();
        for(int i=0;i<9;i++){
            var b=bins.get(i);var key=job.grid.get(i);int n=0;
            for(int j=0;j<b.c().getContainerSize();j++){
                var s=b.c().getItem(j);if(s.isEmpty())continue;
                if(key.isBlank()||!full(s,key)||s.getCount()!=1||++n>job.batches)throw new IllegalArgumentException("输入错误或多余，检查第 "+(i+1)+" 路");
            }
            if(!key.isBlank()&&job.batches>b.c().getContainerSize())throw new IllegalArgumentException("批量超过输入容量");
            if(!key.isBlank()&&n<job.batches){
                need.merge(key,job.batches-n,Integer::sum);
                if(lane<0)lane=i;
            }
        }
        if(lane<0)return true;
        if(!checked)checkIngredients(need);
        var key=job.grid.get(lane);var dest=bins.get(lane);
        for(var bag:PortableStorage.bags(actor()))for(int i=0;i<limit(bag);i++)if(full(bag.getItem(i),key)){
            if(!near(dest.p(),false))return false;
            if(move(bag,i,dest.c(),spaceSlot(dest.c(),bag.getItem(i)),1)!=1)throw new IllegalArgumentException("输入容器拒收");
            d.log("station.load",Map.of("lane",lane+1,"item",key));return false;
        }
        for(var p:ports){
            var available=source(p,key);if(available==null)continue;
            var src=available.inventory;
            for(int i=0;i<src.getContainerSize();i++)if(full(src.getItem(i),key)){
                if(!near(p.pos(),false))return false;
                if(move(src,i,actor().getInventory(),spaceSlot(actor().getInventory(),src.getItem(i)),1)!=1)throw new IllegalArgumentException("需要一个运输空槽");
                return false;
            }
        }
        throw new IllegalArgumentException("缺标准满盒 "+key+"，已投原料保留在原位");
    }
    void face(BlockPos p){
        var v=Vec3.atCenterOf(p).subtract(actor().getEyePosition());
        actor().setYRot((float)Math.toDegrees(Math.atan2(-v.x,v.z)));
        actor().setXRot((float)-Math.toDegrees(Math.atan2(v.y,v.horizontalDistance())));
        actor().setYHeadRot(actor().getYRot());
    }
    void change(int n){stage=n;d.log("station.phase",progress());deadline=time()+cfg.timeout*20;}
    @Override public Receipt tick(){
        try{
            if(actor().level()!=level)return stop("请先前往合成站维度");
            if(stage==3&&(!actor().blockPosition().equals(pos(cfg.stand))||!actor().onGround()||actor().containerMenu==actor().inventoryMenu))
                return stop("偏离喷射站位或工作台已关闭");
            if(sub!=null){
                var r=sub.tick();if(r==null)return null;
                sub.cancel();sub=null;
                if(!r.state().equals("verified"))return stop(r.code());
                return null;
            }
            if(stage<=2&&d.machines.projectMachines().get(id).get("revision").getAsInt()!=revision)return stop("合成站配置发生变化");
            switch(stage){
                case 0->{
                    preflight();
                    if(loose(actor().getInventory(),stack(job.output))>0&&cfg.packing.equals("机器人装盒"))return stop("请先移走背包内现成的散装产物");
                    baseline=output();change(1);
                }
                case 1->{if(load())change(2);}
                case 2->{
                    if(!near(pos(cfg.stand),true))return null;
                    if(!PortableStorage.tidy(actor(),cfg.slots,v->false))return stop("扩容后空槽不足 "+cfg.slots);
                    var table=pos(cfg.table);face(table);
                    if(!close(actor(),table)||!level.getBlockState(table).is(Blocks.CRAFTING_TABLE))return stop("站位无法使用工作台");
                    preflight();if(!load()){change(1);return null;}
                    for(String key:job.inputs)if(loose(actor().getInventory(),stack(key))>0)return stop("请先移走背包内同类散装原料 "+key);
                    var a=new JsonObject();a.addProperty("output",job.output);a.addProperty("recipe",job.recipe);
                    a.addProperty("delivery","drop");a.addProperty("pickup",true);a.addProperty("amount",job.units);
                    a.add("pos",AICraft.JSON.toJsonTree(WorldAccess.coords(table)));
                    craft=new CraftWork(body,a).station(job.inputs);
                    var open=craft.tick();if(open!=null)return stop(open.code());
                    sub=d.machines.operation(id,"start",task,false,plan);started=true;change(3);
                }
                case 3->{
                    if(!d.machines.ownsRun(id,task))return stop("合成站运行状态已变化");
                    if(!actor().blockPosition().equals(pos(cfg.stand)))return stop("偏离喷射站位");
                    face(pos(cfg.table));
                    var r=craft.tick();if(r==null)return null;
                    craft.cancel();
                    if(!r.state().equals("verified"))failure="断料或合成中断 "+r.code();
                    sub=d.machines.operation(id,"stop",task,false);change(4);
                }
                case 4->{started=false;if(!failure.isEmpty())return stop(failure);change(cfg.packing.equals("机器人装盒")?5:6);}
                case 5->{
                    if(!near(pos(cfg.packStand),true)){deadline=time()+cfg.timeout*20;return null;}
                    var item=stack(job.output);var box=pos(cfg.box);face(box);
                    if(!close(actor(),box))return stop("装盒位置超出交互距离");
                    for(var e:level.getEntitiesOfClass(ItemEntity.class,actor().getBoundingBox().inflate(1,.6,1),e->!Discard.marked(e)&&same(e.getItem(),item)&&!e.hasPickUpDelay()))e.playerTouch(actor());
                    if(level.getBlockState(box).getBlock() instanceof ShulkerBoxBlock){
                        var c=at(level,box);
                        if(c==null||!safe(c))return stop("装盒目标不可用");
                        for(int i=0;i<c.getContainerSize();i++)if(!c.getItem(i).isEmpty()&&!same(c.getItem(i),item))return stop("装盒位混入异物");
                        int n=moveItem(actor().getInventory(),c,item,job.units-packed,false,false);
                        if(n>0){packed+=n;deadline=time()+cfg.timeout*20;}
                    }
                    if(packed>=job.units)change(6);
                    else if(time()>deadline)return stop("水道断料或换盒超时");
                }
                case 6->{
                    if(output()-baseline>=job.boxes)return Receipt.verified(progress());
                    if(time()>deadline)return stop("未确认成品满盒入库");
                }
            }
            return null;
        }catch(RuntimeException e){return stop(String.valueOf(e.getMessage()));}
    }
    Receipt stop(String reason){cancel();d.log("station.stop",reason);return Receipt.partial(reason,progress());}
    @Override public Object progress(){return Map.of("machine",id,"stage",stage,"planned",job.units,"ejected",craft==null?0:craft.ejected(),"packed",packed,"boxes",job.boxes);}
    @Override public void cancel(){
        if(sub!=null){sub.cancel();sub=null;}
        if(craft!=null){craft.cancel();craft=null;}
        if(started){d.machines.cancelTask(task);started=false;}
    }
}
