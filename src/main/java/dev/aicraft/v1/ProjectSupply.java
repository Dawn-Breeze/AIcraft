package dev.aicraft.v1;

import java.util.*;
import com.google.gson.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import static dev.aicraft.v1.ProjectStock.*;

/** Shared restocking loop. All inventory mutations run on the server thread at the selected port. */
final class ProjectSupply {
    final ProjectDesk desk;
    final RobotBody body;
    final List<Port> sources=new ArrayList<>(),sites=new ArrayList<>();
    final Set<Port> unavailable=new HashSet<>();

    final String task="print-"+UUID.randomUUID();
    final Set<String> started=new HashSet<>(),attempted=new HashSet<>();
    Work child;
    Port moving,oven;
    String stalled="",production="";

    final Map<String,Integer> portWaits=new HashMap<>();
    ItemStack refill=ItemStack.EMPTY;
    int minRefill,maxRefill;

    int deadline,productionGoal,furnaceDeadline;

    final List<String> keys;
    final Set<String> checkedSite=new HashSet<>();
    int cursor,shortages;
    final ProductionPlan graph;
    ItemStack cooking=ItemStack.EMPTY;
    String cookingInput="";
    int toCollect;

    ProjectSupply(ProjectDesk desk,RobotBody body){
        this.desk=desk;this.body=body;
        graph=desk.production;
        if(graph!=null)for(var p:graph.ports){
            if(p.furnace())oven=p;else sources.add(p);
        }
        keys=new ArrayList<>(desk.plan.materials.keySet());
        for(var p:desk.config.ports){
            if(p.site())sites.add(p);
            else if(p.furnace())oven=p;
            else sources.add(p);
        }
        discoverOutputs();
    }
    final Map<String,Port> distant=new TreeMap<>();
    private void discoverOutputs(){
        distant.clear();
        for(var e:desk.machines.projectMachines().entrySet()){
            var zone=e.getValue().has("products")&&e.getValue().get("products").isJsonObject()?e.getValue().getAsJsonObject("products"):null;
            if(zone==null||sources.stream().anyMatch(p->p.machine().equals(e.getKey())))continue;
            String dim=zone.get("dimension").getAsString();
            var world=MachineFiles.level(desk.server,dim);if(world==null)continue;
            var min=Tools.position(zone,"min");var max=Tools.position(zone,"max");
            var used=new HashSet<BlockPos>();
            for(int x=min.getX()>>4;x<=max.getX()>>4;x++)
                for(int z=min.getZ()>>4;z<=max.getZ()>>4;z++){
                    var chunk=world.getChunkSource().getChunkNow(x,z);
                    if(chunk==null){
                        distant.put(e.getKey(),new Port("stock",dim,min.getX(),min.getY(),min.getZ(),120,0,e.getKey()));
                        continue;
                    }
                    for(var pos:chunk.getBlockEntities().keySet()){
                        if(pos.getX()<min.getX()||pos.getX()>max.getX()||pos.getY()<min.getY()||
                                pos.getY()>max.getY()||pos.getZ()<min.getZ()||pos.getZ()>max.getZ()||used.contains(pos))continue;
                        var storage=ContainerWork.storage(world,pos);
                        if(storage.error()!=null)continue;
                        used.addAll(storage.blocks());
                        var existing=sources.stream().filter(p->p.dimension().equals(dim)&&storage.blocks().contains(p.pos())).findFirst().orElse(null);
                        if(existing!=null){
                            if(existing.machine().isEmpty()){
                                sources.remove(existing);
                                sources.add(new Port(existing.type(),dim,existing.x(),existing.y(),existing.z(),existing.waitTicks(),existing.keep(),e.getKey()));
                            }
                        }else if(sites.stream().noneMatch(p->p.dimension().equals(dim)&&storage.blocks().contains(p.pos())))
                            sources.add(new Port("stock",dim,pos.getX(),pos.getY(),pos.getZ(),120,0,e.getKey()));
                    }
                }
        }
    }
    ServerPlayer actor(){return body.player();}
    Container pack(){return actor().getInventory();}
    ServerLevel level(Port p){return MachineFiles.level(desk.server,p.dimension());}
    int time(){return desk.server.getTickCount();}
    void cancel(){
        if(child!=null)child.cancel();
        child=null;
        desk.machines.cancelTask(task);
    }
    boolean busy(){
        if(child==null){
            if(!cooking.isEmpty()){cookTick();return true;}
            return false;
        }
        var receipt=child.tick();
        if(receipt==null)return true;
        child.cancel();child=null;
        if(!receipt.state().equals("verified")){
            if(moving!=null)unavailable.add(moving);
            else stalled=receipt.code();
            desk.note("子任务 "+receipt.code()+(moving==null?"":" · "+moving.label()));
        }
        if(moving!=null&&distant.containsValue(moving)){
            var id=moving.machine();discoverOutputs();distant.remove(id);
        }
        moving=null;
        return true;
    }
    boolean approach(Port p){
        if(actor().level()==level(p)&&close(actor(),p.pos()))return true;
        if(actor().level()==level(p)&&actor().blockPosition().distSqr(p.pos())<128*128)
            child=new Navigation(body,p.pos(),Navigation.Mode.TOUCH,null).traversalOnly();
        else child=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@project",p.dimension(),
                WorldAccess.coords(p.pos()),null,""),null);
        moving=p;desk.status="前往 "+p.label();
        return false;
    }
    private boolean matchProduct(Port p,ItemStack item){
        if(p.machine().isBlank())return false;
        var data=desk.machines.projectMachines().get(p.machine());
        if(data==null)return false;
        if(graph!=null){
            var step=graph.routes.get(WorldAccess.item(item));
            if(step!=null&&p.machine().equals(step.machine()))return true;
        }
        var z=data.has("products")&&data.get("products").isJsonObject()?data.getAsJsonObject("products"):null;
        if(z!=null&&z.getAsJsonArray("items")!=null)
            for(var e:z.getAsJsonArray("items"))if(WorldAccess.item(item).equals(e.getAsJsonObject().get("item").getAsString()))return true;
        return false;
    }
    private int products(ItemStack item){
        int n=0;
        for(var p:sources)if(started.contains(p.machine()))
            n+=count(at(level(p),p.pos()),item).units(item.getMaxStackSize());
        return n;
    }
    boolean producing(){
        if(production.isEmpty())return false;
        if(time()%10!=0)return true;
        var item=stackOf(production);
        int actual=products(item);
        desk.status="生产 "+production+" · "+actual+" / "+productionGoal;
        String machine=started.iterator().next();
        var state=desk.machines.projectMachines().get(machine);
        if(state==null||state.has("alert")||!state.get("state").getAsString().equals("running")
                ||!state.has("task")||!state.get("task").getAsString().equals(task)){
            stalled="机器状态变化，请检查 "+machine;return true;
        }
        if(actual>=productionGoal||time()>=deadline){
            if(actual<productionGoal)desk.note("生产已超时，核对输出和机器状态 "+production);
            else attempted.remove(production+machine);
            child=desk.machines.operation(machine,"stop",task,false);
            production="";portWaits.clear();unavailable.clear();started.clear();
        }
        return true;
    }
    private ItemStack stackOf(String id){
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(id)).getDefaultInstance();
    }
    private boolean start(ItemStack item,int wanted){
        String id=WorldAccess.item(item);
        if(!ItemStack.isSameItemSameComponents(item,item.getItem().getDefaultInstance())||desk.floor(id)>0&&PrintBlueprint.PROTECTED.contains(PrintBlueprint.shortId(id)))return false;
        for(var p:sources){
            var choice=graph==null?null:graph.routes.get(id);
            if(choice==null||!choice.type().equals("machine")||!choice.machine().equals(p.machine())
                    ||unavailable.contains(p)||attempted.contains(id+p.machine()))continue;
            var m=desk.machines.projectMachines().get(p.machine());
            if(m==null||m.get("revision").getAsInt()!=choice.revision()||!m.get("availableToStart").getAsBoolean())continue;
            if(!approach(p))return true;
            attempted.add(id+p.machine());
            child=desk.machines.operation(p.machine(),"start",task,false);
            started.add(p.machine());production=id;
            int current=products(item);
            int batch=choice.batch();
            int capacity=0;
            for(var port:sources)if(port.machine().equals(p.machine())){
                var c=at(level(port),port.pos());if(c==null)continue;
                var products=m.has("products")&&m.get("products").isJsonObject()?m.getAsJsonObject("products"):null;
                boolean box=port.bulk()||products!=null&&products.toString().contains("full_box");
                capacity+=c.getContainerSize()*item.getMaxStackSize()*(box?27:1);
            }
            productionGoal=current+Math.max(1,Math.min(Math.max(batch,wanted),Math.max(1,capacity-current)));
            deadline=time()+72000;
            desk.note("已请求 "+p.machine()+" 产出 "+(productionGoal-current)+" "+id+"，多余库存保留在产物区");
            return true;
        }
        return false;
    }
    private boolean waitPort(Port p,String id){
        String key=id+p;
        portWaits.putIfAbsent(key,time()+p.waitTicks());
        if(time()>=portWaits.get(key))return false;
        if(time()%20==0)desk.status="等待出口补充 · "+p.label()+" · "+(portWaits.get(key)-time())+" tick";
        return true;
    }
    // Returns true while obtaining material. No withdrawal is performed from the upstream estimate.
    boolean fetch(ItemStack item,int wanted,boolean printing,boolean processing){
        String id=WorldAccess.item(item);
        int size=item.getMaxStackSize(),cap=27*size;
        if(Set.of("skip","hold").contains(desk.policy(id)))return false;
        var ports=new ArrayList<Port>();
        if(printing)ports.addAll(sites);
        ports.addAll(sources);
        ports.sort(Comparator.comparingInt((Port p)->p.site()?0:
            p.bulk()?(wanted>=cap?1:4):p.type().equals("loose")?2:3)
            .thenComparingDouble(p->level(p)==actor().level()?actor().blockPosition().distSqr(p.pos()):Double.MAX_VALUE));
        Port pending=null,remote=null;
        for(var p:ports){
            if(unavailable.contains(p))continue;
            if(p.bulk()&&wanted<cap&&!desk.config.split)continue;
            var world=level(p);
            if(world==null)continue;
            if(WorldAccess.state(world,p.pos())==null){if(remote==null)remote=p;continue;}
            var c=at(world,p.pos());
            if(c==null||c instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)continue;
            var flow=flow(world,p,item,desk.floor(id));
            int avail=flow.available();
            if(avail<=0){
                if((p.bulk()||p.type().equals("loose")||flow.upstream()>0)&&p.waitTicks()>0
                        &&portWaits.getOrDefault(id+p,Integer.MAX_VALUE)>time()&&pending==null)pending=p;
                continue;
            }
            boolean allowBox=!p.type().equals("loose")&&(desk.config.split||!printing&&wanted>=cap);
            int max=Math.min(avail,allowBox&&wanted<cap?cap:wanted);
            if(flow.now().loose()==0&&!allowBox)continue;
            if(p.bulk()&&max<cap)continue;
            if(p.bulk()&&wanted<cap&&pending!=null&&waitPort(pending,id))return true;
            if(!approach(p))return true;
            int moved=moveItem(c,pack(),item,max,allowBox,p.bulk());
            if(moved<=0){unavailable.add(p);continue;}
            if(moved>wanted){
                desk.note("拆盒零取 "+id+" · 余 "+(moved-wanted)+" 件留在背包，不回流满盒口");
                desk.checkpoint.remainders.put(id,moved-wanted);
            }
            portWaits.remove(id+p);
            desk.status="取货 "+item.getHoverName().getString()+" ×"+moved+" · "+p.label();
            return true;
        }
        if(remote!=null){
            if(!approach(remote))return true;
            unavailable.add(remote);return true;
        }
        if(pending!=null&&waitPort(pending,id))return true;
        for(var port:distant.values())if(matchProduct(port,item)&&!unavailable.contains(port)){
            if(level(port)==actor().level()&&WorldAccess.state(level(port),port.pos())!=null){
                discoverOutputs();distant.remove(port.machine());return true;
            }
            moving=port;
            child=new RouteTravel(desk.routes,body,new RouteBook.Point("@output",port.dimension(),
                    WorldAccess.coords(port.pos().above()),null,""),0);
            return true;
        }
        if(start(item,wanted))return true;
        if(!processing||graph==null||!CraftBatch.usable(item))return false;
        var step=graph.routes.get(id);
        if(step==null||step.type().equals("machine"))return false;
        int batch=Math.min(item.getMaxStackSize(),Math.max(1,wanted));
        int runs=(batch+step.yield()-1)/step.yield();
        Map<String,Integer> inputs=new LinkedHashMap<>();
        for(var input:step.inputs())inputs.merge(input,runs,Integer::sum);
        if(step.type().equals("smelt")){
            if(oven==null){desk.note("缺少普通熔炉工作站 "+id);return false;}
            inputs.merge("minecraft:coal",(runs+7)/8,Integer::sum);
        }
        for(var entry:inputs.entrySet()){
            var raw=stackOf(entry.getKey());
            int have=count(pack(),raw).loose();
            if(have>=entry.getValue())continue;
            if(unpack(pack(),raw))return true;
            if(step.type().equals("smelt")&&have>0&&!raw.is(Items.COAL)){runs=have;continue;}
            boolean result=fetch(raw,entry.getValue()-have,printing,!raw.is(Items.COAL));
            if(!result)desk.note("缺少中间原料 "+entry.getKey()+" → "+id);
            return result;
        }
        if(step.type().equals("smelt")){
            cooking=item; cookingInput=step.inputs().getFirst();toCollect=runs;
            furnaceDeadline=time()+72000;return true;
        }
        int goal=count(pack(),item).loose()+batch;
        if(goal>256)return false;
        var args=new JsonObject();var targets=new JsonObject();
        targets.addProperty(id,goal);args.add("targets",targets);
        child=new CraftBatch(body,args);desk.status="按原料清单合成 "+id;return true;
    }
    // Keep the active recipe across travel and furnace ticks. Only the verified output feeds the next edge.
    private void cookTick(){
        if(time()>furnaceDeadline||unavailable.contains(oven)){stalled="熔炉等待超时";return;}
        if(!approach(oven))return;
        var world=level(oven);
        if(!world.getBlockState(oven.pos()).is(Blocks.FURNACE)){stalled="需要普通熔炉";return;}
        var c=at(world,oven.pos());var input=stackOf(cookingInput);
        if(c==null){stalled="熔炉不可用";return;}
        if(!c.getItem(2).isEmpty()){
            if(!same(c.getItem(2),cooking)){stalled="熔炉产物冲突";return;}
            int n=move(c,2,pack(),spaceSlot(pack(),cooking),toCollect);
            if(n==0){stalled="背包已满，请收取产物";return;}
            toCollect-=n;
            if(toCollect==0){cooking=ItemStack.EMPTY;return;}
        }
        var in=c.getItem(0);
        if(!in.isEmpty()&&!same(in,input)){stalled="熔炉原料冲突";return;}
        if(in.getCount()<toCollect){
            int slot=find(pack(),input);
            if(slot<0||move(pack(),slot,c,0,toCollect-in.getCount())<=0){stalled="熔炉原料不足";return;}
        }
        if(c.getItem(1).isEmpty()&&!world.getBlockState(oven.pos()).getValue(AbstractFurnaceBlock.LIT)){
            if(move(pack(),find(pack(),Items.COAL.getDefaultInstance()),c,1,(toCollect+7)/8)<=0){stalled="熔炉缺煤";return;}
        }
        desk.status="烧制 "+cookingInput+" → "+WorldAccess.item(cooking)+" · 剩 "+toCollect;
    }
    // A resupply trip owns movement until a useful batch is in the pack, even when the site unloads.
    void request(ItemStack item,int min,int desired){
        refill=item;minRefill=min;
        maxRefill=Math.max(min,Math.min(desired,24*item.getMaxStackSize()));
        if(desk.config.split&&desired>=27*item.getMaxStackSize())maxRefill=27*item.getMaxStackSize();
        portWaits.clear();unavailable.clear();
    }
    boolean restocking(){
        if(refill.isEmpty())return false;
        var have=count(pack(),refill);
        int held=have.units(refill.getMaxStackSize());
        if(held<maxRefill&&spaceSlot(pack(),refill)>=0&&fetch(refill,maxRefill-held,true,true))return true;
        if(have.loose()<minRefill&&desk.config.split&&unpack(pack(),refill))return true;
        if(have.loose()<minRefill){
            stalled="材料不足或没有拆盒空槽 "+refill.getHoverName().getString();
            return true;
        }
        refill=ItemStack.EMPTY;
        return false;
    }
    private boolean deliver(String key,ItemStack item,int need){
        for(var p:sites){
            if(unavailable.contains(p))continue;
            var c=at(level(p),p.pos());
            if(c==null&&level(p)!=null&&WorldAccess.state(level(p),p.pos())==null){
                if(!approach(p))return true;
                unavailable.add(p);continue;
            }
            if(c==null||c instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)continue;
            if(!approach(p))return true;
            int n=moveItem(pack(),c,item,need,true,false);
            if(n>0){
                desk.checkpoint.shipped.merge(key,n,Integer::sum);
                desk.status="交付 "+item.getHoverName().getString()+" ×"+n+" · "+p.label();
                desk.save();return true;
            }
        }
        return false;
    }
    Work.Receipt prepare(){
        if(sites.isEmpty())return Work.Receipt.blocked("请登记工地交付箱 site");
        if(cursor>=keys.size()){
            var evidence=Map.of("items",cursor,"unresolved",shortages,"delivered",desk.checkpoint.shipped);
            return shortages==0?Work.Receipt.verified(evidence):Work.Receipt.partial("备货仍有缺口",evidence);
        }
        String k=keys.get(cursor);
        var item=desk.plan.materials.get(k);
        int goal=desk.target(k,desk.need(k));
        if(goal==0&&desk.policy(k).equals("hold")){shortages++;desk.note("待确认 "+k);}
        if(goal>0&&checkedSite.add(k)){
            var seen=new HashSet<String>();
            int onSite=0;
            for(var p:sites){
                var world=level(p);var c=at(world,p.pos());
                if(c==null||!seen.add(p.dimension()+p.pos()))continue;
                var group=ContainerWork.storage(world,p.pos());
                if(group.error()==null)for(var other:group.blocks())seen.add(p.dimension()+other);
                onSite+=count(c,item).units(item.getMaxStackSize());
            }
            if(onSite>desk.checkpoint.shipped.getOrDefault(k,0)){
                desk.checkpoint.shipped.put(k,Math.min(onSite,goal));desk.save();
            }
        }
        int remaining=goal-desk.checkpoint.shipped.getOrDefault(k,0);
        if(remaining<=0){cursor++;unavailable.clear();portWaits.clear();return null;}
        int size=item.getMaxStackSize();
        var have=count(pack(),item);
        int available=have.units(size);
        if(have.loose()>=size*27&&remaining>=size*27&&repack(pack(),item))return null;
        if(available>remaining&&have.loose()<remaining&&desk.config.split){
            if(unpack(pack(),item))return null;
        }
        if(available<remaining&&spaceSlot(pack(),item)>=0&&fetch(item,remaining-available,false,true))return null;
        if(available>0&&deliver(k,item,remaining))return null;
        desk.note(k+" 尚缺 "+remaining+" · 检查货源、背包、拆盒设置或交付箱");
        shortages++;cursor++;portWaits.clear();unavailable.clear();
        return null;
    }
}
