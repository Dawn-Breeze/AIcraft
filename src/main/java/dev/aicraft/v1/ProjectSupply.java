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
    final Map<String,Integer> withdrawn;
    final ProjectManifest manifest;
    final Set<String> stores=new HashSet<>();
    final Set<String> batch=new LinkedHashSet<>();
    private int extraLoads;
    int cursor,shortages;
    ProductionPlan graph,proposal;
    final SupplyScope scope;
    final SupplySearch search;
    final Map<String,Integer> gaps=new LinkedHashMap<>();
    final Map<String,String> blocked=new LinkedHashMap<>();
    final Set<String> reported=new HashSet<>();
    boolean productionPass,waiting,settled;
    String reason="备货仍有缺口";
    void problem(String key,String why){
        blocked.putIfAbsent(key,why);
        if(reported.add(key+why))desk.log("stock.blocked",Map.of("item",key,"reason",why));
    }
    ItemStack cooking=ItemStack.EMPTY;
    String cookingInput="";
    int toCollect;

    ProjectSupply(ProjectDesk desk,RobotBody body){
        this.desk=desk;this.body=body;
        graph=desk.production;scope=desk.config.scope;
        withdrawn=desk.checkpoint.withdrawn;
        if(graph!=null)for(var p:graph.ports){
            if(!scope.permits(desk,p))continue;
            if(p.furnace())oven=p;else sources.add(p);
        }
        keys=new ArrayList<>(desk.plan.materials.keySet().stream().filter(k->desk.target(k,desk.need(k))>0).toList());
        sites.addAll(desk.order.sites(desk));
        manifest=new ProjectManifest(this);
        desk.machines.projectMachines().forEach((id,m)->{if(Warehouse.storage(m))stores.add(id);});
        for(var entry:desk.config.ports){
            var p=scope.bind(desk,entry);
            if(p.site()||sites.stream().anyMatch(s->s.dimension().equals(p.dimension())&&s.pos().equals(p.pos())))continue;
            else if(!scope.permits(desk,p)){desk.log("source.rejected",p);continue;}
            else if(p.furnace())oven=p;
            else sources.add(p);
        }
        if(scope.discover(desk))discoverOutputs();
        search=new SupplySearch(this);

        desk.log("stock.start",Map.of("sources",sources,"sites",sites,"items",keys.size(),"dimension",WorldAccess.dimension(actor().level()),"position",actor().blockPosition().toShortString()));
    }
    final Map<Port,Warehouse.Zone> linked=new LinkedHashMap<>();
    final Map<Port,String> entities=new HashMap<>(),binding=new HashMap<>();
    final Map<String,Integer> opening=new HashMap<>(),taken=new HashMap<>();
    final Set<String> warned=new HashSet<>();
    Port refillDestination;
    ItemStack refillBox=ItemStack.EMPTY;
    String collecting="";
    void discoverZones(String id){
        for(var z:desk.machines.zones(id)){
            if(!z.source())continue;
            var w=MachineFiles.level(desk.server,z.dimension);
            if(w==null)continue;
            var bins=Warehouse.scan(w,z,false);
            for(var b:bins){
                var pos=b.p();
                var p=new Port(z.bulk()?"bulk":z.role.equals("手动散货")||z.role.equals("自动换盒")?"loose":"stock",z.dimension,
                        pos.getX(),pos.getY(),pos.getZ(),20*z.wait,0,id);
                var known=sources.stream().filter(v->SupplyScope.atPos(v,z.dimension,pos)).findFirst().orElse(null);
                if(known!=null)p=known;
                if(!scope.permits(desk,p))continue;
                if(known==null)sources.add(p);
                linked.put(p,z);binding.put(p,b.key());
                if(b.c() instanceof net.minecraft.world.entity.Entity)entities.put(p,b.key());
            }
            if(z.role.equals("自动换盒"))for(String loc:z.mapping.keySet()){
                if(!loc.contains(" "))continue;
                var q=Warehouse.pos(loc);
                if(!z.has(q)||sources.stream().anyMatch(v->SupplyScope.atPos(v,z.dimension,q)))continue;
                var p=new Port("loose",z.dimension,q.getX(),q.getY(),q.getZ(),20*z.wait,0,id);
                if(scope.permits(desk,p)){sources.add(p);linked.put(p,z);binding.put(p,loc);}
            }
            if(WorldAccess.state(w,z.min())==null&&scope.allows(z.dimension,z.min()))
                distant.putIfAbsent(id,new Port("stock",z.dimension,z.min().getX(),z.min().getY(),z.min().getZ(),0,0,id));
        }
    }
    Container bin(Port p){
        var w=level(p);if(w==null||WorldAccess.state(w,p.pos())==null)return null;
        if(entities.containsKey(p)){
            var entity=w.getEntity(UUID.fromString(entities.get(p)));
            return entity instanceof Container c&&entity.blockPosition().equals(p.pos())&&Warehouse.safe(c)?c:null;
        }
        var c=at(w,p.pos());
        if(linked.containsKey(p)){
            var z=linked.get(p);
            if(SupplyScope.parts(w,p.pos()).stream().anyMatch(q->!z.has(q)))return null;
            if(c==null&&Warehouse.safe(w.getBlockEntity(p.pos())))c=(Container)w.getBlockEntity(p.pos());
        }
        return c;
    }
    private boolean compatible(Port p,String id){
        var z=linked.get(p);
        if(z==null)return true;
        if(!z.supports(id))return false;
        if(!p.type().equals("loose"))return true;
        return id.equals(z.mapping.getOrDefault(binding.get(p),""));
    }
    private boolean replenishLoose(){
        if(refillDestination==null)return false;
        var p=refillDestination;
        if(!scope.permits(desk,p)||unavailable.contains(p)||!linked.containsKey(p)||!linked.get(p).role.equals("手动散货")){
            stalled="散货补充位置不可用";return true;
        }
        if(!approach(p))return true;
        var c=bin(p);var item=refillBox;
        if(c==null||!c.isEmpty()||c.getContainerSize()<27||!compatible(p,WorldAccess.item(item))){
            stalled="散货箱有变动，满盒保留在背包";return true;
        }
        for(int i=0;i<36;i++){
            if(!ProjectStock.refill(pack(),i,c,item))continue;
            desk.log("bulk.refill",Map.of("item",WorldAccess.item(item),"destination",p));
            refillDestination=null;refillBox=ItemStack.EMPTY;return true;
        }
        stalled="待拆满盒已变化";return true;
    }
    private void warn(String key,int n){
        int total=opening.getOrDefault(key,0),used=taken.merge(key,n,Integer::sum);
        if(total>0&&(long)used*5>4L*total&&warned.add(key)){
            String msg=key+" 已取 "+used+"，超过初次盘点可见库存的 80%，继续执行";
            desk.log("stock.warning",msg);desk.note(msg);
            for(var p:desk.server.getPlayerList().getPlayers())if(desk.server.isSingleplayerOwner(p.nameAndId()))AICraft.reply(p,msg);
        }
    }
    final Map<String,Port> distant=new TreeMap<>();
    private void discoverOutputs(){
        distant.clear();
        for(var e:desk.machines.projectMachines().entrySet()){
            if(graph==null||!graph.excluded.contains(e.getKey()))discoverZones(e.getKey());
            var zone=e.getValue().has("products")&&e.getValue().get("products").isJsonObject()?e.getValue().getAsJsonObject("products"):null;
            if(zone==null||graph!=null&&graph.excluded.contains(e.getKey()))continue;
            String dim=zone.get("dimension").getAsString();
            var world=MachineFiles.level(desk.server,dim);if(world==null)continue;
            var min=Tools.position(zone,"min");var max=Tools.position(zone,"max");
            var used=new HashSet<BlockPos>();
            for(int x=min.getX()>>4;x<=max.getX()>>4;x++)
                for(int z=min.getZ()>>4;z<=max.getZ()>>4;z++){
                    var chunk=world.getChunkSource().getChunkNow(x,z);
                    if(chunk==null){
                        if(scope.allows(dim,min))distant.put(e.getKey(),new Port("stock",dim,min.getX(),min.getY(),min.getZ(),120,0,e.getKey()));
                        continue;
                    }
                    for(var pos:chunk.getBlockEntities().keySet()){
                        if(pos.getX()<min.getX()||pos.getX()>max.getX()||pos.getY()<min.getY()||
                                pos.getY()>max.getY()||pos.getZ()<min.getZ()||pos.getZ()>max.getZ()||used.contains(pos))continue;
                        var candidate=new Port("stock",dim,pos.getX(),pos.getY(),pos.getZ(),120,0,e.getKey());
                        if(!scope.permits(desk,candidate))continue;
                        if(at(world,pos)==null||world.getBlockState(pos).getBlock() instanceof AbstractFurnaceBlock)continue;
                        var parts=SupplyScope.parts(world,pos);
                        used.addAll(parts);
                        if(sources.stream().noneMatch(p->p.dimension().equals(dim)&&parts.contains(p.pos())))sources.add(candidate);
                    }
                }
        }
    }
    ServerPlayer actor(){return body.player();}
    Container pack(){return actor().getInventory();}
    ServerLevel level(Port p){return MachineFiles.level(desk.server,p.dimension());}
    int time(){return desk.server.getTickCount();}
    void cancel(){
        if(proposal!=null||waiting){
            if(desk.request!=null)desk.request.cancel(true);
            desk.request=null;desk.analyzing=false;desk.pending="";desk.production=null;
        }
        if(child!=null)child.cancel();
        child=null;
        desk.machines.cancelTask(task);
    }
    Count carried(ItemStack item){
        Count total=EMPTY;for(var bag:PortableStorage.bags(actor()))total=total.add(count(bag,item));
        return total;
    }
    boolean pull(ItemStack item,int need){
        if(loose(pack(),item)>=need)return false;
        for(var bag:PortableStorage.bags(actor())){
            if(bag==pack())continue;
            if(count(bag,item).units(item.getMaxStackSize())==0)continue;
            PortableStorage.tidy(actor(),1,s->same(s,item)||boxed(s,item)>0);
            for(var src:PortableStorage.bags(actor()))if(src!=pack()&&moveItem(src,pack(),item,27*item.getMaxStackSize(),true,false)>0)return true;
        }
        return false;
    }
    boolean space(ItemStack item){
        if(spaceSlot(pack(),item)>=0)return true;
        return PortableStorage.tidy(actor(),1,s->same(s,item)||BoxedItems.empty(s));
    }
    private boolean spareBox(ItemStack box){
        int keep=reserved(desk.material(box));
        return keep==0||loose(pack(),box)>keep;
    }
    private boolean canPackHere(ItemStack item){
        if(item.getMaxStackSize()==1||!item.getItem().canFitInsideContainerItems())return false;
        int free=0;boolean spare=false;
        for(int i=0;i<limit(pack());i++){
            var stack=pack().getItem(i);
            if(stack.isEmpty())free++;
            else if(stack.getCount()==1&&BoxedItems.empty(stack)&&!BoxedItems.named(stack)
                    &&!PortableStorage.reserved(stack)&&spareBox(stack))spare=true;
        }
        return spare&&free*item.getMaxStackSize()+loose(pack(),item)>=27*item.getMaxStackSize();
    }
    boolean packBulk(ItemStack item){
        if(item.getMaxStackSize()==1||loose(pack(),item)<27*item.getMaxStackSize()||!item.getItem().canFitInsideContainerItems())return false;
        if(repack(pack(),item,this::spareBox)||RobotSupplies.splitOne(actor()))return true;
        if(actor().getInventory().getFreeSlot()<0)return false;
        for(var e:desk.logistics.zones()){
            var z=e.zone();
            if(!z.role.equals("机器人补给")||!z.dimension.equals(WorldAccess.dimension(actor().level())))continue;
            for(var b:Warehouse.scan(actor().level(),z,false)){
                if(scope.mode.equals("registered")||!scope.allows(z.dimension,b.p())||b.c() instanceof net.minecraft.world.entity.Entity
                        ||!MachineAccess.permitted(actor().level(),b.p(),"take")
                        ||desk.order.warehouse()||graph!=null&&graph.excluded.contains(e.id()))continue;
                var port=new Port("stock",z.dimension,b.p().getX(),b.p().getY(),b.p().getZ(),0,0,e.id());
                if(unavailable.contains(port))continue;
                for(int i=0;i<b.c().getContainerSize();i++){
                    var box=b.c().getItem(i);
                    if(!RobotSupplies.empty(box)||PortableStorage.reserved(box)||BoxedItems.named(box)||!z.supports(WorldAccess.item(box)))continue;
                    String boxId=WorldAccess.item(box);
                    int keep=Math.max(desk.floor(boxId),graph==null?0:graph.reserve.getOrDefault(boxId,0));
                    if(loose(b.c(),box)<=keep||graph!=null&&graph.limits.containsKey(boxId)
                            &&withdrawn.getOrDefault(boxId,0)>=graph.limits.get(boxId))continue;
                    if(!approach(port))return true;
                    if(move(b.c(),i,pack(),actor().getInventory().getFreeSlot(),1)==1){
                        withdrawn.merge(boxId,1,Integer::sum);desk.save();return true;
                    }
                }
            }
        }
        return false;
    }
    boolean busy(){
        if(child==null){
            if(replenishLoose())return true;
            if(!cooking.isEmpty()){cookTick();return true;}
            return false;
        }
        var receipt=child.tick();
        if(receipt==null)return true;
        desk.log("action.end",Map.of("action",child.getClass().getSimpleName(),"result",receipt.state(),"reason",String.valueOf(receipt.code()),"destination",moving==null?"":moving.label()));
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
            child=MachineAccess.approach(body,p.pos());
        else child=RouteTravel.toContainer(desk.routes,body,new RouteBook.Point("@project",p.dimension(),
                WorldAccess.coords(p.pos()),null,""),null);
        moving=p;desk.log("travel",p);desk.status="前往 "+p.label();
        return false;
    }
    private boolean matchProduct(Port p,ItemStack item){
        if(p.machine().isBlank())return false;
        var data=desk.machines.projectMachines().get(p.machine());
        if(data==null)return false;
        if(desk.machines.zones(p.machine()).stream().anyMatch(z->z.source()&&z.supports(WorldAccess.item(item))))return true;
        if(graph!=null){
            var step=graph.routes.get(WorldAccess.item(item));
            if(step!=null&&p.machine().equals(step.machine()))return true;
        }
        var z=data.has("products")&&data.get("products").isJsonObject()?data.getAsJsonObject("products"):null;
        if(z!=null&&z.getAsJsonArray("items")!=null)
            for(var e:z.getAsJsonArray("items"))if(WorldAccess.item(item).equals(e.getAsJsonObject().get("item").getAsString()))return true;
        return false;
    }
    private String binKey(Port p){
        if(entities.containsKey(p))return "entity/"+entities.get(p);
        return p.dimension()+SupplyScope.parts(level(p),p.pos()).stream().map(q->q.asLong()).sorted().toList();
    }
    private int products(ItemStack item){
        long n=0;
        var seen=new HashSet<String>();
        for(var p:sources)if(collecting.equals(p.machine())&&scope.permits(desk,p)&&compatible(p,WorldAccess.item(item))&&seen.add(binKey(p))){
            var stock=count(bin(p),item);
            int size=item.getMaxStackSize();
            n+=p.bulk()?stock.full()*27*size:p.type().equals("loose")?stock.loose():stock.units(size);
        }
        return (int)Math.min(Integer.MAX_VALUE,n);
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
        var choice=graph==null?null:graph.routes.get(id);
        if(choice==null||!choice.type().equals("machine")||graph.disabled.contains(choice.machine())||graph.excluded.contains(choice.machine()))return false;
        String machine=choice.machine();
        collecting=graph.destinations.getOrDefault(id,machine);
        if(graph.stations.containsKey(id)&&attempted.add("station:"+id)){
            var m=desk.machines.projectMachines().get(machine);
            if(m==null||m.get("revision").getAsInt()!=choice.revision())return false;
            child=new AssemblyStation(desk,body,machine,graph.stations.get(id),Math.max(wanted,choice.batch()),choice.inputs(),graph.variants.getOrDefault(id,""),sources);
            return true;
        }
        if(graph.stations.containsKey(id))return false;
        for(var p:sources){
            if(!compatible(p,id))continue;
            if(!scope.permits(desk,p)||choice==null||graph.excluded.contains(p.machine())||graph.disabled.contains(p.machine())||!choice.type().equals("machine")||!collecting.equals(p.machine())
                    ||unavailable.contains(p)||attempted.contains(id+machine))continue;
            var m=desk.machines.projectMachines().get(machine);
            if(m==null||m.get("revision").getAsInt()!=choice.revision()||!m.get("availableToStart").getAsBoolean())continue;
            if(!approach(p))return true;
            int current=products(item);
            long room=0;
            var seen=new HashSet<String>();
            for(var port:sources){
                if(!collecting.equals(port.machine())||!scope.permits(desk,port)||!compatible(port,id)||unavailable.contains(port))continue;
                var c=bin(port);
                if(c==null||!seen.add(binKey(port)))continue;
                boolean box=port.bulk()||!linked.containsKey(port)&&collecting.equals(machine)
                        &&m.get("products") instanceof JsonObject products&&products.toString().contains("full_box");
                room+=outputRoom(c,item,box);
            }
            if(room<=0){problem(id,"产物区无可用空位");return false;}
            attempted.add(id+machine);
            child=desk.machines.operation(machine,"start",task,false,graph.variants.getOrDefault(id,""));
            started.add(machine);production=id;
            productionGoal=(int)Math.min(Integer.MAX_VALUE,current+Math.min(Math.max(choice.batch(),wanted),room));
            deadline=time()+72000;
            desk.log("machine.start",Map.of("machine",machine,"output",id,"gap",wanted,"target",productionGoal));
            desk.note("已请求 "+machine+" 产出 "+(productionGoal-current)+" "+id+"，多余库存保留在产物区");
            return true;
        }
        return false;
    }
    Port waitingForOutlet;
    String waitingForItem="";
    int nextOutletPoll;
    private String waitKey(Port p,String id){
        var z=linked.get(p);
        return z==null?id+p:id+"/"+p.machine()+"/"+z.role;
    }
    private boolean waitPort(Port p,String id){
        String key=waitKey(p,id);
        portWaits.putIfAbsent(key,time()+p.waitTicks());
        if(time()>=portWaits.get(key))return false;
        waitingForOutlet=p;waitingForItem=id;nextOutletPoll=time()+20;
        desk.status="当前无货，等待出口补充 · "+p.label()+" · "+(portWaits.get(key)-time())+" tick";
        return true;
    }
    // Returns true while obtaining material. No withdrawal is performed from the upstream estimate.
    boolean fetch(ItemStack item,int wanted,boolean printing,boolean processing){
        return fetch(item,wanted,printing,processing,Integer.MAX_VALUE);
    }
    private boolean fetch(ItemStack item,int wanted,boolean printing,boolean processing,int looseBudget){
        String id=WorldAccess.item(item);
        int size=item.getMaxStackSize(),cap=27*size;
        String key=desk.material(item);
        if(wanted<=0||desk.policy(key).equals("hold"))return false;
        boolean supplied=desk.policy(key).equals("none")||printing&&desk.order.stagedOnly;
        if(supplied&&!printing)return false;
        var ports=new ArrayList<Port>();
        if(printing)ports.addAll(sites);
        if(!supplied)for(var p:sources)if(printing||productionPass||search.possible(p,id))ports.add(p);
        ports.removeIf(p->!p.site()&&(desk.order.warehouse()&&!p.machine().isBlank()||graph!=null&&graph.excluded.contains(p.machine())));
        ports.sort(Comparator.comparingInt((Port p)->p.site()?0:graph!=null&&graph.preferred.contains(p)?1:
            p.bulk()&&wanted<cap?5:p.machine().isEmpty()||stores.contains(p.machine())?2:3)
            .thenComparingInt(p->p.bulk()&&wanted>=cap?0:p.type().equals("loose")?1:2)
            .thenComparingDouble(p->level(p)==actor().level()?actor().blockPosition().distSqr(p.pos()):Double.MAX_VALUE));
        ports.removeIf(p->!compatible(p,id));
        if(!opening.containsKey(key)&&!printing){
            int total=0;
            for(var p:ports)if(scope.permits(desk,p))total+=count(bin(p),item).units(size);
            opening.put(key,total);
        }
        var estimates=new HashMap<String,Long>();
        if(waitingForOutlet!=null&&id.equals(waitingForItem)&&time()<nextOutletPoll
                &&portWaits.getOrDefault(waitKey(waitingForOutlet,id),0)>time())return true;
        waitingForOutlet=null;
        Port pending=null,remote=null,manual=null;
        for(var p:ports){
            if(unavailable.contains(p)){problem(key,"货源不可达或无法取出 · "+p.label());continue;}
            if(!scope.permits(desk,p)||level(p)==null)continue;
            if(p.site()&&!MachineAccess.permitted(level(p),p.pos(),"take"))continue;
            if(p.bulk()&&wanted<cap&&!desk.config.split){
                if(count(at(level(p),p.pos()),item).full()>0)problem(key,"仅有满盒，未允许拆盒");
                continue;
            }
            var world=level(p);
            if(world==null)continue;
            if(WorldAccess.state(world,p.pos())==null){
                if(p.site()&&printing){if(!approach(p))return true;unavailable.add(p);continue;}
                if(remote==null)remote=p;
                continue;
            }
            var c=bin(p);
            var z=linked.get(p);
            if(z!=null&&p.type().equals("loose")){
                if(c!=null)for(int j=0;j<c.getContainerSize();j++)if(!c.getItem(j).isEmpty()&&!same(c.getItem(j),item)){
                    stalled="散货分类冲突 · "+p.label();return true;
                }
                if(c==null||c.isEmpty()){
                    if(z.role.equals("手动散货"))manual=p;
                    else if(portWaits.getOrDefault(waitKey(p,id),Integer.MAX_VALUE)>time())pending=p;
                    else problem(key,"自动换盒超时，请检查 "+p.label());
                    continue;
                }
            }
            if(c==null||c instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)continue;
            if(!p.site()&&!sites.isEmpty()){
                var group=ContainerWork.storage(world,p.pos());
                if(sites.stream().anyMatch(site->site.dimension().equals(p.dimension())&&(site.pos().equals(p.pos())||
                    group.error()==null&&group.blocks().contains(site.pos()))))continue;
            }
            int floor=p.site()?0:Math.max(desk.floor(id),graph==null?0:graph.reserve.getOrDefault(id,0));
            var flow=flow(world,p,item,floor,!scope.restricted()&&!search.contents.containsKey(p)&&z==null,c);
            int avail=flow.available();
            if(!p.site()&&graph!=null&&graph.limits.containsKey(id))
                avail=Math.min(avail,graph.limits.get(id)-withdrawn.getOrDefault(id,0));
            if(flow.now().units(size)>0&&reported.add(key+p+productionPass))
                desk.log("stock.observed",Map.of("item",key,"port",p,"count",flow.now(),"available",Math.max(0,avail),"wanted",wanted,"floor",floor));
            if(avail<=0){
                if((p.bulk()&&(z==null||!z.item.isEmpty()||taken.containsKey(key)||estimates.computeIfAbsent(p.machine(),m->desk.stock.replenishable(m,id))>0)||p.type().equals("loose")||flow.upstream()>0)&&p.waitTicks()>0
                        &&portWaits.getOrDefault(waitKey(p,id),Integer.MAX_VALUE)>time()&&pending==null)pending=p;
                continue;
            }
            boolean allowBox=!p.type().equals("loose")&&(desk.config.split||!printing&&wanted>=cap);
            // Prefer an exact loose withdrawal. Only expand the limit for an actual box.
            if(!p.bulk()&&wanted<cap&&flow.now().loose()>0)allowBox=false;
            int max=Math.min(avail,allowBox&&wanted<cap?cap:wanted);
            if(flow.now().loose()==0&&!allowBox){problem(key,"仅有盒装成品，未允许拆盒");continue;}
            boolean sealed=allowBox&&max>=cap&&flow.now().full()>0;
            if(looseBudget<wanted&&!sealed){
                if(looseBudget<=0)continue;
                max=Math.min(max,looseBudget);
            }
            if(p.bulk()&&max<cap)continue;
            if(p.bulk()&&wanted<cap&&pending!=null&&waitPort(pending,id))return true;
            if(!approach(p))return true;
            int moved=moveItem(c,pack(),item,max,allowBox,p.bulk()||sealed&&looseBudget<wanted,
                    s->MachineAccess.accepts(world,p.pos(),s,false));
            if(moved<=0){problem(key,"无法转移或背包空间不足 · "+p.label());unavailable.add(p);continue;}
            if(moved>wanted&&manual!=null&&manual.machine().equals(p.machine())&&p.bulk()&&moved==cap){
                refillDestination=manual;refillBox=item;
            }
            if(!p.site()&&refillDestination==null)warn(key,moved);
            desk.log(refillDestination==null?"stock.take":"bulk.stage",Map.of("item",key,"port",p,"wanted",wanted,"moved",moved,"phase",printing?"print":productionPass?"production":"finished_goods"));
            if(refillDestination==null&&!p.site()&&graph!=null&&graph.limits.containsKey(id)){
                withdrawn.merge(id,moved,Integer::sum);desk.save();
            }
            if(moved>wanted&&refillDestination==null){
                desk.note("拆盒零取 "+id+" · 余 "+(moved-wanted)+" 件留在背包，不回流满盒口");
                desk.checkpoint.remainders.put(id,moved-wanted);
            }
            portWaits.remove(waitKey(p,id));
            if(!printing&&!productionPass&&refillDestination==null&&!sites.isEmpty()&&moved==wanted)
                loadNearby(p,key);
            desk.status="取货 "+item.getHoverName().getString()+" ×"+moved+" · "+p.label();
            desk.note(desk.status);
            return true;
        }
        if(remote!=null){
            if(!approach(remote))return true;
            unavailable.add(remote);return true;
        }
        if(pending!=null&&waitPort(pending,id))return true;
        if(pending!=null&&linked.containsKey(pending)&&linked.get(pending).role.equals("自动换盒")){
            problem(key,"换盒超时 · "+pending.label());return false;
        }
        if(supplied)return false;
        for(var port:distant.values())if(scope.allows(port.dimension(),port.pos())&&matchProduct(port,item)&&!unavailable.contains(port)&&!(graph!=null&&graph.excluded.contains(port.machine()))){
            if(level(port)==actor().level()&&WorldAccess.state(level(port),port.pos())!=null){
                discoverOutputs();distant.remove(port.machine());return true;
            }
            moving=port;
            child=new RouteTravel(desk.routes,body,new RouteBook.Point("@output",port.dimension(),
                    WorldAccess.coords(port.pos().above()),null,""),0);
            return true;
        }
        if(looseBudget<=0)return false;
        int toMake=Math.min(wanted,looseBudget);
        if(!productionPass||!processing||printing||desk.inventoryOnly||desk.order.stockOnly()||graph==null||blocked.containsKey(key))return false;
        if(!desk.order.noStart()&&start(item,toMake))return true;
        if(!CraftBatch.usable(item))return false;
        var step=graph.routes.get(id);
        if(step==null||step.type().equals("machine"))return false;
        int batch=Math.min(item.getMaxStackSize(),Math.max(1,toMake));
        int runs=(batch+step.yield()-1)/step.yield();
        if(step.type().equals("craft")){
            runs=craftRuns(step,item,runs);
            if(runs==0){problem(key,"背包不足以容纳一轮原料和产物");return false;}
        }
        Map<String,Integer> inputs=new LinkedHashMap<>();
        for(var input:step.inputs())inputs.merge(input,runs,Integer::sum);
        if(step.type().equals("smelt")){
            if(oven==null){desk.note("缺少普通熔炉工作站 "+id);return false;}
            inputs.merge("minecraft:coal",(runs+7)/8,Integer::sum);
        }
        for(var entry:inputs.entrySet()){
            var raw=stackOf(entry.getKey());
            int keep=reserved(entry.getKey());
            int have=Math.max(0,count(pack(),raw).loose()-keep);
            if(have>=entry.getValue())continue;
            if(pull(raw,entry.getValue()+keep)||unpack(pack(),raw))return true;
            if(step.type().equals("smelt")&&have>0&&!raw.is(Items.COAL)){runs=have;continue;}
            boolean result=fetch(raw,entry.getValue()-have,printing,!raw.is(Items.COAL));
            if(!result)desk.note("缺少中间原料 "+entry.getKey()+" → "+id);
            return result;
        }
        if(step.type().equals("smelt")){
            desk.log("smelt",Map.of("output",id,"runs",runs,"inputs",inputs,"oven",oven));
            cooking=item; cookingInput=step.inputs().getFirst();toCollect=runs;
            furnaceDeadline=time()+72000;return true;
        }
        String recipe=graph.selectedRecipes.get(id);
        var fixed=new BatchRecipes.Step(id,runs*step.yield(),runs,recipe,step.inputs(),graph.recipes.get(recipe).table());
        desk.log("craft",Map.of("output",id,"gap",wanted,"recipe",recipe,"runs",runs,"inputs",inputs));
        child=new CraftBatch(body,fixed,reserved("minecraft:crafting_table"));desk.status="按原料清单合成 "+id;return true;
    }
    private int craftRuns(ProductionPlan.Step step,ItemStack output,int requested){
        var quantities=new LinkedHashMap<String,Integer>();
        for(var id:step.inputs())quantities.merge(id,1,Integer::sum);
        for(int runs=requested;runs>0;runs--){
            var copy=new net.minecraft.world.SimpleContainer(36);
            for(int i=0;i<36;i++)copy.setItem(i,pack().getItem(i).copy());
            boolean fits=true;
            for(var e:quantities.entrySet()){
                var s=stackOf(e.getKey());
                int amount=runs*e.getValue();
                int missing=Math.max(0,amount-Math.max(0,loose(copy,s)-reserved(e.getKey())));
                if(!insert(copy,s,missing)){fits=false;break;}
            }
            if(!fits)continue;
            for(var e:quantities.entrySet()){
                var s=stackOf(e.getKey());
                int left=runs*e.getValue();
                for(int i=0;i<36&&left>0;i++)if(same(copy.getItem(i),s))left-=copy.removeItem(i,left).getCount();
                var remainder=s.getItem().getCraftingRemainder();
                if(remainder!=null&&!insert(copy,remainder.create(),remainder.count()*runs*e.getValue()))fits=false;
            }
            if(fits&&insert(copy,output,runs*step.yield()))return runs;
        }
        return 0;
    }
    private static boolean insert(Container c,ItemStack s,int n){
        while(n>0){
            int i=spaceSlot(c,s);if(i<0)return false;
            int old=c.getItem(i).getCount(),add=Math.min(n,s.getMaxStackSize()-old);
            if(add<=0)return false;
            c.setItem(i,s.copyWithCount(old+add));n-=add;
        }
        return true;
    }
    // Keep the active recipe across travel and furnace ticks. Only the verified output feeds the next edge.
    private void cookTick(){
        if(time()>furnaceDeadline||unavailable.contains(oven)){stalled="熔炉等待超时";return;}
        if(!scope.permits(desk,oven)){stalled="熔炉超出取货范围";return;}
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
        if(pull(refill,minRefill))return true;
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
    // Opportunistic consolidation never travels, opens an unregistered interface or splits a box.
    // Only immediately reachable loose finished goods compete for the same simulated site slots.
    private void loadNearby(Port origin,String key){
        if(!origin.machine().isEmpty()&&!stores.contains(origin.machine())||graph!=null&&!graph.preferred.isEmpty())return;
        var current=desk.plan.materials.get(key);
        int n=reserved(key);
        if(n<=0||loose(pack(),current)<n)return;
        var space=manifest.new Space();
        if(space.add(current,n)<n)return;
        var nearby=new LinkedHashSet<Port>();
        nearby.add(origin);
        for(var p:sources){
            if(nearby.size()>=12)break;
            if(level(p)==actor().level()&&p.pos().distSqr(actor().blockPosition())<49&&close(actor(),p.pos()))nearby.add(p);
        }
        int writes=0;
        for(var p:nearby){
            if(!p.type().equals("stock")||unavailable.contains(p)||!scope.permits(desk,p)
                    ||!p.machine().isBlank()&&!stores.contains(p.machine())
                    ||graph!=null&&graph.excluded.contains(p.machine()))continue;
            var src=bin(p);
            if(src==null||src instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)continue;
            for(int i=0;i<limit(src)&&writes<12;i++){
                var stack=src.getItem(i);
                if(stack.isEmpty()||PortableStorage.reserved(stack)||BoxedItems.shulker(stack))continue;
                String other=desk.material(stack);
                var target=desk.plan.materials.get(other);
                if(target==null||!same(stack,target)||key.equals(other)||desk.protectedKey(other)||reserved(other)<=0)continue;
                String id=WorldAccess.item(stack);
                if(!compatible(p,id)||!MachineAccess.accepts(level(p),p.pos(),stack,false))continue;
                int need=reserved(other)-carried(target).units(target.getMaxStackSize());
                if(need<=0)continue;
                int slot=spaceSlot(pack(),target);
                if(slot<0)return;
                var old=pack().getItem(slot);
                int floor=Math.max(desk.floor(id),graph==null?0:graph.reserve.getOrDefault(id,0));
                int available=flow(level(p),p,target,floor,false,src).available();
                if(graph!=null&&graph.limits.containsKey(id))available=Math.min(available,graph.limits.get(id)-withdrawn.getOrDefault(id,0));
                int limit=Math.min(Math.min(need,available),Math.min(stack.getCount(),target.getMaxStackSize()-old.getCount()));
                if(limit<=0)continue;
                int allowed=space.add(target,limit);
                if(allowed<=0)continue;
                opening.computeIfAbsent(other,ignored->visibleStock(target));
                int moved=move(src,i,pack(),slot,allowed);
                if(moved<=0)continue;
                if(graph!=null&&graph.limits.containsKey(id)){withdrawn.merge(id,moved,Integer::sum);desk.save();}
                batch.add(other);writes++;extraLoads++;warn(other,moved);
                desk.log("stock.consolidated",Map.of("item",other,"port",p,"moved",moved,"alongside",key));
            }
            if(writes>=12)break;
        }
    }
    private int visibleStock(ItemStack target){
        int n=0;
        for(var p:sources)if(scope.permits(desk,p)&&compatible(p,WorldAccess.item(target))
                &&(graph==null||!graph.excluded.contains(p.machine())))n+=count(bin(p),target).units(target.getMaxStackSize());
        return n;
    }
    private int deposit(Port p,Container c,String key){
        int need=reserved(key);
        if(need<=0)return 0;
        var item=desk.plan.materials.get(key);
        for(var bag:PortableStorage.bags(actor())){
            int before=count(c,item).units(item.getMaxStackSize());
            int n=moveItem(bag,c,item,need,true,false,s->MachineAccess.accepts(level(p),p.pos(),s,true));
            if(n<=0)continue;
            int after=count(c,item).units(item.getMaxStackSize());
            if(after-before!=n)throw new IllegalStateException("交付数量与实收不一致 "+key);
            desk.checkpoint.shipped.merge(key,n,Integer::sum);
            desk.log("delivery",Map.of("item",key,"port",p,"moved",n,"before",before,"after",after));
            return n;
        }
        return 0;
    }
    private boolean deliver(String key,ItemStack item){
        for(var p:manifest.ports()){
            if(unavailable.contains(p))continue;
            var c=at(level(p),p.pos());
            if(c==null&&WorldAccess.state(level(p),p.pos())==null){
                if(!approach(p))return true;
                unavailable.add(p);continue;
            }
            if(c==null)continue;
            if(!approach(p))return true;
            if(!manifest.refresh(p,c))return true;
            int n=deposit(p,c,key);
            int budget=12;
            for(String extra:batch){
                while(budget>0&&deposit(p,c,extra)>0)budget--;
                if(budget==0)break;
            }
            if(n>0||budget<12||reserved(key)<=0){
                manifest.refresh(p,c);
                desk.status="交付 "+item.getHoverName().getString()+" ×"+n+" · "+p.label();
                desk.save();return true;
            }
        }
        return false;
    }
    private void advance(){
        String key=keys.get(cursor);
        var item=desk.plan.materials.get(key);
        int held=carried(item).units(item.getMaxStackSize());
        desk.log("stock.item",Map.of("item",key,"goal",desk.target(key,desk.need(key)),"held",held,
                "delivered",sites.isEmpty()?0:desk.checkpoint.shipped.getOrDefault(key,0),"gap",Math.max(0,reserved(key)-held),
                "pass",productionPass?"production":"stock"));
        cursor++;unavailable.clear();portWaits.clear();
        batch.clear();
    }
    Map<String,Integer> ingredients(){
        var stock=new TreeMap<String,Integer>();
        for(int i=0;i<limit(pack());i++){
            var stack=pack().getItem(i);
            if(CraftBatch.usable(stack))stock.merge(WorldAccess.item(stack),stack.getCount(),Integer::sum);
        }
        stock.replaceAll((id,n)->Math.max(0,n-reserved(id)));
        var supply=new TreeMap<String,Integer>();
        var seen=new HashSet<String>();
        for(var p:sources){
            if(p.bulk()||!scope.permits(desk,p)||unavailable.contains(p)||graph!=null&&graph.excluded.contains(p.machine()))continue;
            var c=bin(p);if(c==null||c instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)continue;
            if(!seen.add(binKey(p)))continue;
            var bin=new HashMap<String,Integer>();
            for(int i=0;i<c.getContainerSize();i++){
                var s=c.getItem(i);
                if(!CraftBatch.usable(s)||!compatible(p,WorldAccess.item(s))||!MachineAccess.accepts(level(p),p.pos(),s,false))continue;
                bin.merge(WorldAccess.item(s),s.getCount(),Integer::sum);
            }
            bin.forEach((id,n)->{
                int keep=Math.max(p.keep(),Math.max(desk.floor(id),graph==null?0:graph.reserve.getOrDefault(id,0)));
                if(n>keep)supply.merge(id,n-keep,Integer::sum);
            });
        }
        supply.forEach((id,n)->{
            if(graph!=null&&graph.limits.containsKey(id))n=Math.min(n,graph.limits.get(id)-withdrawn.getOrDefault(id,0));
            if(n>0)stock.merge(id,n,Integer::sum);
        });
        stock.values().removeIf(n->n<=0);
        return stock;
    }
    int reserved(String id){
        if(!desk.plan.materials.containsKey(id))return 0;
        int goal=desk.target(id,desk.need(id));
        if(!sites.isEmpty())goal-=desk.checkpoint.shipped.getOrDefault(id,0);
        return Math.max(0,goal);
    }
    private Work.Receipt result(){
        var missing=new LinkedHashMap<String,Integer>();
        gaps.clear();
        for(String k:keys){
            var item=desk.plan.materials.get(k);
            int held=carried(item).units(item.getMaxStackSize());
            desk.carried.put(k,held);
            int remaining=reserved(k);
            int shortage=sites.isEmpty()?remaining-held:remaining;
            if(shortage<=0)continue;
            missing.put(k,shortage);
            int gap=remaining-held;
            if(gap>0&&!blocked.containsKey(k)&&!k.contains("#")&&!desk.protectedKey(k)&&CraftBatch.usable(item))
                gaps.put(k,gap);
        }
        shortages=missing.size();
        for(var entry:missing.entrySet()){
            String k=entry.getKey();
            String why=blocked.getOrDefault(k,desk.carried.getOrDefault(k,0)>=reserved(k)?"待交付":"现货不足");
            desk.checkpoint.shortfall.put(k,why);
        }
        desk.checkpoint.shortfall.keySet().retainAll(missing.keySet());
        desk.save();
        blocked.keySet().retainAll(missing.keySet());
        desk.log(productionPass?"production.balance":"stock.balance",Map.of("missing",missing,"eligible",gaps,"blocked",blocked,
                "backpack",desk.carried,"delivered",sites.isEmpty()?Map.of():desk.checkpoint.shipped));
        if(!productionPass&&!settled&&!missing.isEmpty()){
            if(desk.inventoryOnly||desk.order.stockOnly())reason="仅用库存 · 未安排生产";
            else if(gaps.isEmpty())reason="请检查取货、交付或特殊物料";
            else{
                try{
                    proposal=new ProductionPlan(desk,actor(),gaps,graph);
                    if(proposal.localCraft(actor(),ingredients())){
                        desk.log("production.local",Map.of("demand",gaps,"recipes",proposal.selectedRecipes));
                        desk.production=proposal;
                        decide(true);
                        return null;
                    }
                    if(!Model.LIVE_PLANNER.available()){
                        proposal=null;settled=true;reason="已取现货 · 本地无法补齐，模型不可用";
                        return null;
                    }
                    desk.log("production.request",Map.of("demand",gaps,"recipes",proposal.recipes.size()));
                    desk.request=Model.LIVE_PLANNER.request(proposal.messages(),"engineering-"+desk.hash,"production",false).result();
                    desk.analyzing=true;desk.status="已取现货 · 仅规划 "+gaps.size()+" 种缺口";desk.note(desk.status);
                    desk.alert("规划缺口");return null;
                }catch(RuntimeException e){failed(e);}
            }
        }
        var evidence=Map.of("items",cursor,"extraLoads",extraLoads,"unresolved",shortages,"missing",missing,"blocked",blocked,
                "delivered",sites.isEmpty()?desk.carried:desk.checkpoint.shipped);
        if(!productionPass)desk.log("production.skip",shortages==0?"现货已备齐":reason);
        return shortages==0?Work.Receipt.verified(evidence):Work.Receipt.partial(reason,evidence);
    }
    private void failed(RuntimeException e){
        desk.request=null;desk.analyzing=false;proposal=null;settled=true;
        reason="已取现货 · 缺口规划失败";
        var cause=e.getCause()==null?e:e.getCause();
        desk.note(reason+" · "+cause.getClass().getSimpleName());
        desk.log("production.error",Map.of("type",cause.getClass().getName(),"reason",String.valueOf(cause.getMessage())));
    }
    private void poll(){
        if(!desk.request.isDone())return;
        try{
            var reply=desk.request.join();
            desk.request=null;desk.analyzing=false;
            proposal.parse(reply.content());
            desk.log("production.plan",Map.of("steps",proposal.routes,"details",proposal.display,"demand",proposal.wanted));
            desk.production=proposal;
            if(proposal.needsApproval()){
                waiting=true;desk.pending="supply.prepare";
                desk.status=proposal.conflict?"请核对缺口与备注冲突":"已取现货 · 请核对剩余缺口的加工计划";
                desk.alert("待确认");return;
            }
            decide(true);
        }catch(RuntimeException e){failed(e);}
    }
    void decide(boolean approve){
        desk.pending="";waiting=false;settled=true;
        desk.log("production.decision",Map.of("approved",approve,"disabled",proposal.disabled));
        if(!approve||proposal.routes.isEmpty()){
            reason=approve?"缺口无可执行生产路线":"仅用库存 · 未安排生产";
            desk.production=graph;proposal=null;return;
        }
        graph=proposal;proposal=null;productionPass=true;manifest.resurvey();
        for(var p:graph.ports)if(scope.permits(desk,p)&&p.furnace())oven=p;
        cursor=shortages=0;unavailable.clear();portWaits.clear();
        desk.status="复查现货并补齐缺口";desk.note(desk.status);
    }
    Work.Receipt prepare(){
        if(waiting)return null;
        if(proposal!=null){poll();return null;}
        if(!manifest.survey(false))return null;
        if(cursor>=keys.size()){
            if(!manifest.survey(true))return null;
            return result();
        }
        String k=keys.get(cursor);
        var item=desk.plan.materials.get(k);
        int goal=desk.target(k,desk.need(k));
        boolean processing=productionPass&&gaps.containsKey(k);
        if(sites.isEmpty()){
            int available=carried(item).units(item.getMaxStackSize());
            desk.carried.put(k,available);
            if(available>=goal){advance();return null;}
            if(available>=item.getMaxStackSize()*27&&packBulk(item))return null;
            if(!space(item))problem(k,"背包空间不足，请选择交付箱");
            else if(fetch(item,goal-available,false,processing))return null;
            desk.note(item.getHoverName().getString()+" 缺 "+(goal-available)+" · "+blocked.getOrDefault(k,productionPass?"请检查生产路线":"现货未备齐"));
            shortages++;advance();return null;
        }
        int remaining=goal-desk.checkpoint.shipped.getOrDefault(k,0);
        if(remaining<=0){advance();return null;}
        int size=item.getMaxStackSize();
        var have=carried(item);
        int available=have.units(size);
        if(have.loose()>=size*27&&remaining>=size*27&&manifest.capacity(Items.SHULKER_BOX.getDefaultInstance(),1)>0
                &&packBulk(item))return null;
        // Ship intact boxes first. Otherwise a full box plus a fractional tail can
        // oscillate between unpack and repack without ever visiting the destination.
        if(available>remaining&&manifest.fitsBox(item,remaining)){
            if(deliver(k,item))return null;
            problem(k,"交付箱未接受已备盒装物品");shortages++;advance();return null;
        }
        if(available>remaining&&have.loose()<remaining&&desk.config.split){
            if(pull(item,remaining)||unpack(pack(),item))return null;
        }
        int room=manifest.capacity(item,remaining);
        int cap=size*27;
        int boxes=remaining>=cap&&item.getItem().canFitInsideContainerItems()?
                manifest.capacity(Items.SHULKER_BOX.getDefaultInstance(),remaining/cap):0;
        // One empty destination slot is shared by loose items and boxes. Finish
        // the full-box portion before reserving the tail against the new image.
        int shipment=boxes>0?boxes*cap:room;
        if(shipment==0&&!manifest.fitsBox(item,remaining)){
            problem(k,"交付箱无可用容量或不接受该物品");shortages++;advance();return null;
        }
        if(available>0&&have.loose()==0&&!manifest.fitsBox(item,remaining)&&room>0&&desk.config.split){
            if(pull(item,1)||unpack(pack(),item))return null;
        }
        // Projected full-box capacity must never turn into a loose withdrawal
        // unless an actual spare box and the space to fill it are present.
        int looseLimit=room;
        if(shipment>room&&canPackHere(item))looseLimit=Math.max(room,cap);
        int looseBudget=Math.max(0,looseLimit-available);
        if(available<shipment&&space(item)&&fetch(item,shipment-available,false,processing,looseBudget))return null;
        if(refillDestination!=null)return null;
        if(available>0&&deliver(k,item))return null;
        if(available>0)problem(k,"交付箱已满或无法转移");
        else if(spaceSlot(pack(),item)<0)problem(k,"背包空间不足");
        desk.note(k+" 尚缺 "+remaining+" · 检查货源、背包、拆盒设置或交付箱");
        shortages++;advance();
        return null;
    }
}
