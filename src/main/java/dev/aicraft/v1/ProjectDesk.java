package dev.aicraft.v1;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import static dev.aicraft.v1.ProjectStock.*;
import static dev.aicraft.v1.PrintBlueprint.*;

/** Per-save owner-only engineering controls. Only immutable strings cross to the client. */
final class ProjectDesk {
    static final class Settings {
        SupplyScope scope=new SupplyScope();
        List<Port> ports=new ArrayList<>();
        Map<String,String> rules=new TreeMap<>();
        Map<String,Integer> reserve=new TreeMap<>();
        Map<String,Integer> replenish=new TreeMap<>();
        
        boolean fill, sensitive, split=true, flight, exact, difference=true;
        int spare=2;
    }
    static final class Checkpoint {
        Map<String,Integer> shipped=new TreeMap<>(),loss=new TreeMap<>(),remainders=new TreeMap<>();
        String last="",job="";
        ProjectOrder order=new ProjectOrder();
        Map<String,String> shortfall=new TreeMap<>();
        Map<String,Integer> withdrawn=new TreeMap<>();
        int layer=-2048;
    }
    record Material(String key,String item,String label,String rule,String build,int needed,int target,int fill,int shipped,int lost,int stack,boolean special,boolean custom,String issue){}
    record History(String id,String title,String dimension,String position,String last){}
    record View(String name,String status,List<String> details,List<String> ports,List<String> machines,String options,
                String dimension,boolean busy,List<Material> table,int blocks,int inventories,String stage,String order,
                String hash,String destination,String location,List<History> history,boolean valid,int done,int total,boolean canApprove,boolean providedConflict,Map<String,Boolean> starts){}
    final Path dir;
    ProjectOrder order=new ProjectOrder();
    LivePlacements.Guard guard;
    int surveyAt=-1,unread;
    String surveySummary="";
    final List<History> history=new ArrayList<>();
    final Map<String,Integer> carried=new TreeMap<>();
    boolean providedConflict;
    String stage(){
        if(loading)return "loading";
        if(plan==null)return "home";
        if(analyzing)return "planning";
        if(surveyAt>=0)return "survey";
        if(!pending.isEmpty())return "approval";
        return order.stage;
    }
    boolean awaitingOwner(JsonObject last){
        if(!pending.isEmpty()||running!=null&&running.supply.waiting)return true;
        if(last==null||plan==null)return false;
        var receipt=last.has("receipt")?last.getAsJsonObject("receipt"):last;
        if("OWNER_CONFIRM_IN_MENU".equals(Warehouse.get(receipt,"code","")))return true;
        // A previously loaded blueprint alone does not make a different task wait for approval.
        return "materials".equals(stage())&&"supply.plan".equals(Warehouse.get(last,"tool",""))
                &&last.get("args") instanceof JsonObject args&&args.has("operation");
    }
    boolean valid(){return guard!=null&&guard.valid();}
    boolean protectedKey(String k){return PROTECTED.contains(shortId(k.split("#",2)[0]));}
    String buildMode(String key){
        return order.build.getOrDefault(key,"skip".equals(config.rules.get(key))?"ignore":"auto");
    }
    String material(ItemStack s){
        if(plan!=null&&plan.simpleKeys.containsKey(s.getItem())&&ItemStack.isSameItemSameComponents(s,s.getItem().getDefaultInstance()))
            return plan.simpleKeys.get(s.getItem());
        if(plan!=null)for(var e:plan.materials.entrySet())if(same(e.getValue(),s))return e.getKey();
        return id(s);
    }
    final MinecraftServer server;
    final MachineRuntime machines;
    final RouteBook routes;
    final StockIndex stock;
    final RobotSupplies logistics;
    final Map<Integer,FetchWork.Spare> spares=new HashMap<>();
    final Journal journal;
    final PlaceMemory memory;
    final SkillBook skills;
    ProductionPlan production;
    String runId="";
    String originDim="";
    BlockPos origin;
    boolean inventoryOnly;
    void log(String event,Object data){
        try{
            Files.createDirectories(dir);
            var row=Map.of("time",java.time.Instant.now().toString(),"tick",server.getTickCount(),"run",runId,
                    "project",hash,"name",name,"event",event,"data",data);
            if(Set.of("order","search.end","stock.balance","production.request","production.error","production.skip",
                    "production.balance","policy.failed","cancel","finish").contains(event))
                journal.append("engineering/"+event,null,Map.of("run",runId,"project",hash,"name",name,"details",data));
            Files.writeString(dir.resolve("events.jsonl"),AICraft.JSON.toJson(row)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        }catch(IOException|RuntimeException e){AICraft.LOG.warn("工程日志写入失败",e);}
    }
    String pending="";
    boolean analyzing;
    CompletableFuture<Model.Reply> request;
    Settings config;
    PrintBlueprint plan;
    Checkpoint checkpoint;
    String name="未选择投影",hash="",status="选择已放置的投影或新建物料单";
    ProjectWork running;
    final List<String> details=new ArrayList<>(),inspection=new ArrayList<>();
    final Map<String,Integer> delta=new TreeMap<>();
    boolean loading,closed;
    private String permission="";
    private CompletableFuture<?> reader;
    ProjectDesk(Path root,MinecraftServer server,MachineRuntime machines,RouteBook routes,Tools tools,Journal journal,SkillBook skills){
        stock=new StockIndex(server);this.journal=journal;this.memory=journal.places;this.skills=skills;
        this.dir=root.resolve("engineering");this.server=server;this.machines=machines;this.routes=routes;
        config=AICraft.JSON.fromJson(MachineFiles.read(dir.resolve("settings.json")),Settings.class);
        var saved=MachineFiles.read(dir.resolve("history.json"));
        if(saved.has("rows"))history.addAll(Arrays.asList(AICraft.JSON.fromJson(saved.get("rows"),History[].class)));
        logistics=new RobotSupplies(root,this);
        tools.register("stock.query","按物品 ID 查询登记库存，区分实时出口和库存总量。含快照、待刷新或未读时需现场核实。","item","offset",
                (robot,args)->Work.immediate(()->stock.query(itemId(Tools.string(args,"item",128)),args.has("offset")?Tools.integer(args.get("offset"),"offset",0,100):0)));
        tools.register("machine.deposit","向指定机器的存入入口交付背包物品，按入口配置操作容器、矿车、按钮或投递。form=full_box 时 item 是盒内物品 ID，amount 按盒。普通物品可改传 items={物品ID:数量} 一次交付多种，统一触发。","id zone","item amount form items",
            (robot,args)->new MachineDeposit(this,robot,args));
        tools.register(FetchWork.TOOL,"本地取货并交付。amount 为总件数，boxes 是其中要求保持标准满盒的盒数。source 指定机器，否则存储优先。delivery=player 默认交入背包，keep 留在机器人，container 需 pos，machine 需 destination 机器和可选 zone，toss 仅限明确要求扔给玩家。loose=true 散装。","item amount","source prefer boxes loose delivery destination zone dimension pos",
            (robot,args)->new FetchWork(this,robot,args,tools.knowledge));
        tools.register("machine.withdraw","优先用此工具从登记的机器出口批量取货，禁止自行搜索内部容器。id 为机器名称或 ID，form=full_box 表示标准满盒，默认散货，amount 为盒数或件数。","id item amount","form",
            (robot,args)->new MachineWithdraw(this,robot,Tools.string(args,"id",80),tools.knowledge.itemId(Tools.string(args,"item",128)),"full_box".equals(Warehouse.get(args,"form","")),Tools.integer(args.get("amount"),"amount",1,100000)));
        tools.register("machine.feed","优先使用背包，缺料时按配置顺序从登记出口取货，向指定机器区域投料或运行补充，zone 为区域名，按包装用件或满盒计，amount 为明确追加量，target 为补至库存，普通补充二者均省略，自动补至登记目标。","id zone item","amount target",
                (robot,args)->new MachineFeed(this,robot,args));
        tools.register("pack.unbundle","从机器人堆叠空盒拆出一只，需一个空槽。","","",(robot,args)->Work.immediate(()->
                RobotSupplies.splitOne(robot.player())?Work.Receipt.verified("已拆出一个空盒"):Work.Receipt.blocked("没有堆叠空盒或背包已满")));
        tools.register("pack.service","按主人设置补充随身物资及整理指定物品。foodOnly=true 时只从配置的补给源取普通食物。","","foodOnly",
                (robot,args)->args.has("foodOnly")&&Tools.bool(args,"foodOnly")?logistics.foodService(robot):logistics.create(robot,false));
        tools.register("machine.assemble","使用已登记的九路复杂配方合成站。recipe 为完整配方 ID，amount 为需求件数，整盒生产。可选 inputs 为每个非空配方格的物品 ID 数组。","id recipe amount","inputs plan",
            (robot,args)->new AssemblyStation(this,robot,Tools.string(args,"id",48),Tools.string(args,"recipe",128),
                    Tools.integer(args.get("amount"),"amount",1,65536),args.has("inputs")?Arrays.asList(AICraft.JSON.fromJson(args.get("inputs"),String[].class)):List.of(),
                    Warehouse.get(args,"plan",""),config.ports));
        tools.register("schematic.inspect","查看已提交原理图、待确认项与材料。可选 offset 分页。","","offset",
                (body,args)->Work.immediate(()->Work.Receipt.verified(summary(args))));
        tools.register("supply.status","查看当前工程进度、已交付和损耗。","","offset",
                (body,args)->Work.immediate(()->Work.Receipt.verified(summary(args))));
        tools.register("supply.plan","当前工程备货，或传 items 物品ID到数量映射建独立单。operation=prepare|print 时提交清单，等待玩家 T+C 确认后规划。","","items offset operation",
                (body,args)->Work.immediate(()->{
                    if(args.has("items"))manual(args.getAsJsonObject("items"),body.player().level());
                    if(args.has("operation")){
                        idle();
                        String operation=Tools.string(args,"operation",10);
                        if(!Set.of("print","prepare").contains(operation))throw new IllegalArgumentException("operation=print|prepare");
                        if(plan==null)throw new IllegalArgumentException("请先在工程中心选择投影");
                        order.construct=operation.equals("print");order.stage="materials";save();
                        status="请打开工程确认备货清单";
                        alert("待确认");
                        return Work.Receipt.partial("等待 T+C → 工程确认清单，本轮请结束规划",summary(args));
                    }
                    return Work.Receipt.verified(summary(args));
                }));
        for(String op:List.of("supply.prepare","schematic.print","schematic.verify")){
            String label=switch(op){case "supply.prepare"->"按已批准的清单独立备货";case "schematic.print"->"逐层精准打印已批准的投影";default->"只读复核当前投影与填充物";};
            tools.register(op,label+"。执行和开机范围由玩家在 T+C 工程界面一次确认。","","",(body,args)->create(body,op));
        }
    }
    private Map<String,Object> summary(JsonObject args){
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,100000):0;
        var rows=rows();
        return Map.of("project",name,"status",status,"materials",rows.stream().skip(offset).limit(24).toList(),
                "totalRows",rows.size(),"issues",details.stream().limit(10).toList(),"running",running!=null);
    }
    private void idle(){
        if(loading||analyzing||running!=null||surveyAt>=0)throw new IllegalStateException("请先暂停当前工程或等待导入完成");
    }
    void persist(){stock.rebuild=true;
        MachineFiles.write(dir.resolve("settings.json"),AICraft.JSON.toJsonTree(config).getAsJsonObject());
    }
    void save(){
        if(checkpoint!=null)MachineFiles.write(dir.resolve(hash+".json"),AICraft.JSON.toJsonTree(checkpoint).getAsJsonObject());
    }
    void remember(JsonObject record){
        MachineFiles.write(dir.resolve(hash+".project.json"),record);
        history.removeIf(row->row.id().equals(hash));
        history.addFirst(new History(hash,name,plan.spec.dimension(),plan.order.length==0?"独立备货":plan.spec.main().origin().toShortString(),checkpoint.last));
        while(history.size()>50)history.removeLast();
        saveIndex();
    }
    void saveIndex(){
        var index=new JsonObject();index.add("rows",AICraft.JSON.toJsonTree(history));
        MachineFiles.write(dir.resolve("history.json"),index);
    }
    void finished(String stage){
        order.stage=stage;checkpoint.last=status;save();
        for(int i=0;i<history.size();i++)if(history.get(i).id().equals(hash)){
            var h=history.get(i);history.set(i,new History(hash,name,h.dimension(),h.position(),status));saveIndex();break;
        }
        alert(stage.equals("ready")?"备货完成":stage.equals("done")?"已完成":"待处理");
    }
    void alert(String title){
        ProjectOverlay.show(new ProjectOverlay.Frame(title,status,"",0,0,0,!Set.of("已完成","备货完成").contains(title)));
    }
    void close(){stock.close();closed=true;LivePlacements.watch(null);ProjectOverlay.clear();if(request!=null)request.cancel(true);if(reader!=null)reader.cancel(true);}
    record Loaded(PrintBlueprint blueprint,String hash,String fileId){}
    static String digest(byte[] data){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    void select(LivePlacements.Capture capture,ServerPlayer owner,boolean construct){
        load(capture.row().spec(),owner,"",capture,construct);
    }
    private void load(Spec spec,ServerPlayer owner,String saved,LivePlacements.Capture capture,boolean construct){
        idle();
        if(!WorldAccess.dimension(owner.level()).equals(spec.dimension()))throw new IllegalArgumentException("当前维度已改变");
        var registry=owner.level().registryAccess();
        status="正在读取原理图…";loading=true;permission="";
        plan=null;pending="";production=null;guard=capture==null?null:capture.guard();LivePlacements.watch(guard);
        details.clear();delta.clear();ProjectOverlay.clear();
        reader=CompletableFuture.supplyAsync(()->{
            try{
                if(!saved.isEmpty()&&!saved.matches("[0-9a-f]{64}"))throw new IOException("无效工程快照");
                byte[] bytes;
                if(capture!=null){
                    var out=new ByteArrayOutputStream();
                    net.minecraft.nbt.NbtIo.writeCompressed(capture.data(),out);
                    bytes=out.toByteArray();
                }else{
                    var path=dir.resolve(saved+".litematic");
                    if(saved.isEmpty()||Files.size(path)>128L<<20)throw new IOException("快照不可读");
                    bytes=Files.readAllBytes(path);
                }
                if(bytes.length>128L<<20)throw new IOException("投影超过 128 MiB");
                String fileId=digest(bytes);
                if(!saved.isEmpty()&&!fileId.equals(saved))throw new IOException("快照内容校验失败");
                Files.createDirectories(dir);
                var frozen=dir.resolve(fileId+".litematic");
                if(!Files.exists(frozen)){
                    var temp=Files.createTempFile(dir,"snapshot",".pending");
                    Files.write(temp,bytes);
                    Files.move(temp,frozen,StandardCopyOption.ATOMIC_MOVE);
                }
                String id=digest((fileId+AICraft.JSON.toJson(spec)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return new Loaded(PrintBlueprint.read(frozen,spec,registry),id,fileId);
            }catch(Exception e){throw new CompletionException(e);}
        }).whenCompleteAsync((result,error)->{
            if(closed)return;
            loading=false;
            if(error!=null){status="导入失败 · "+error.getCause();hash="";name="未选择投影";alert("导入失败");return;}
            try{
                install(result.blueprint(),result.hash(),spec.file());
                var record=AICraft.JSON.toJsonTree(spec).getAsJsonObject();
                record.addProperty("snapshot",result.fileId());
                if(capture!=null){order.construct=construct;order.automatic=false;order.stage="materials";}
                else order.construct=false;
                remember(record);save();
            }catch(RuntimeException e){plan=null;surveyAt=-1;hash="";status="无法建立工程 · "+e.getMessage();}
        },server);
    }
    void manual(JsonObject list,ServerLevel level){
        idle();
        if(list.isEmpty()||list.size()>1024)throw new IllegalArgumentException("请输入 1 到 1024 项物品");
        String dim=WorldAccess.dimension(level);
        var p=new PrintBlueprint(new Spec("物料单",dim,new Transform(0,0,0,"NONE","NONE",true),Map.of(),""));
        p.order=new long[0];
        for(var row:list.entrySet()){
            String id=itemId(row.getKey());
            var stack=BuiltInRegistries.ITEM.getValue(Identifier.parse(id)).getDefaultInstance();
            p.full.put(p.material(stack),Tools.integer(row.getValue(),"count",1,100000000));
        }
        guard=null;LivePlacements.watch(null);
        install(p,digest((dim+p.full).getBytes(java.nio.charset.StandardCharsets.UTF_8)),"独立物料单");
        var record=new JsonObject();record.add("items",list);remember(record);save();
    }
    static String itemId(String name){
        var id=Identifier.parse(name);
        if(!BuiltInRegistries.ITEM.containsKey(id)||id.toString().equals("minecraft:air"))throw new IllegalArgumentException("无效物品 "+name);
        return id.toString();
    }
    void install(PrintBlueprint p,String id,String label){
        pending="";production=null;plan=p;hash=id;name=label;permission="";delta.clear();details.clear();
        checkpoint=AICraft.JSON.fromJson(MachineFiles.read(dir.resolve(id+".json")),Checkpoint.class);
        order=checkpoint.order;providedConflict=false;
        if(!order.configured){order.fill=config.fill;order.sensitive=config.sensitive;order.configured=true;}
        if(!Set.of("done","ready","paused","short","review").contains(order.stage))order.stage="materials";
        carried.clear();surveySummary="";inspection.clear();
        details.addAll(p.notes);
        details.add("子区域 "+String.join(" / ",p.regions));
        details.add("含槽位记录 "+p.fills.size()+" · 无库存记录的方块实体 "+p.unknownInventories);
        for(var row:p.fills.entrySet()){
            if(details.size()>=500)break;
            var fill=row.getValue();
            details.add(pos(row.getKey()).toShortString()+" "+fill.slots().entrySet().stream()
                .map(e->e.getKey()+"="+e.getValue().getHoverName().getString()+"×"+e.getValue().getCount()).toList()
                +(fill.disabled().isEmpty()?"":" 禁用 "+fill.disabled()));
        }
        for(var c:p.palette)if(c.manual()||c.sensitive())details.add((c.manual()?"人工 · ":"敏感 · ")+WorldAccess.id(c.state()));
        status="已读取 "+p.order.length+" 格 · "+p.materials.size()+" 种物资 "+checkpoint.last;
        ProjectOverlay.clear();
        if(config.difference&&p.order.length>0)survey();
    }
    void survey(){
        delta.clear();unread=0;surveyAt=0;surveySummary="";
        for(String k:plan.materials.keySet())delta.put(k,plan.full.getOrDefault(k,0)+plan.stuffing.getOrDefault(k,0));
    }
    private void deduct(ItemStack item,int n){
        if(n<=0||item.isEmpty())return;
        delta.computeIfPresent(material(item),(k,v)->Math.max(0,v-n));
    }
    void surveyTick(){
        if(surveyAt<0||plan==null||closed)return;
        try{
            var world=MachineFiles.level(server,plan.spec.dimension());
            int end=Math.min(plan.order.length,surveyAt+4096);
            for(;surveyAt<end;surveyAt++){
                long k=plan.order[surveyAt];var p=pos(k);var c=plan.cell(k);
                var actual=WorldAccess.state(world,p);
                if(actual==null){unread++;continue;}
                if(ProjectWork.matches(actual,c.state()))deduct(c.item(),c.units());
                else if(actual.is(c.state().getBlock())&&actual.getBlock() instanceof SlabBlock&&c.units()==2)deduct(c.item(),1);
                var f=plan.fills.get(k);
                if(f==null||!MachineAccess.permitted(world,p,"read")||!(world.getBlockEntity(p) instanceof net.minecraft.world.Container bin))continue;
                if(bin instanceof net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity loot&&loot.getLootTable()!=null)continue;
                for(var e:f.slots().entrySet())if(e.getKey()<bin.getContainerSize()){
                    var stack=bin.getItem(e.getKey());
                    if(same(stack,e.getValue()))deduct(stack,Math.min(stack.getCount(),e.getValue().getCount()));
                }
            }
            status="核对已建部分 "+surveyAt+" / "+plan.order.length;
            if(surveyAt>=plan.order.length){
                surveyAt=-1;
                surveySummary=unread==0?"已扣除现场已有材料":"已扣除现场已有材料 · 未加载 "+unread+" 格按全量计算";
                status=surveySummary;
            }
        }catch(RuntimeException e){surveyAt=-1;delta.clear();status="现场不可读，按全量计算";note(status);}
    }
    String policy(String key){
        String id=key.split("#",2)[0];
        String rule=order.mode.getOrDefault(key,config.rules.get(id));
        if("skip".equals(rule)||"none".equals(rule)||buildMode(key).equals("ignore"))return "none";
        if(protectedKey(key))return order.released.contains(key)?"mother":"hold";
        if(rule!=null)return rule;
        return Set.of("diamond_block","netherite_block","diamond","netherite_ingot").contains(shortId(id))?"hold":config.exact?"exact":"normal";
    }
    int floor(String id){
        String key=id.contains("#")?id.substring(0,id.indexOf('#')):id;
        return Math.max(config.reserve.getOrDefault(key,0),PROTECTED.contains(shortId(key))?1:0);
    }
    int target(String key,int n){
        var s=plan.materials.get(key);
        String rule=policy(key);
        if(rule.equals("none")||rule.equals("hold"))return 0;
        if(order.amounts.containsKey(key))return order.amounts.get(key);
        if(n<=0)return 0;
        if(s.getMaxStackSize()==1||Set.of("exact","mother","allow").contains(rule))return n;
        int size=s.getMaxStackSize(),box=27*size;
        if(n<10)return n+config.spare;
        if(size==64&&n<=32)return 32;
        int unit=n>=box&&size>1&&!(s.getItem() instanceof BlockItem b&&b.getBlock() instanceof ShulkerBoxBlock)?box:size;
        return Math.toIntExact(((long)n+unit-1)/unit*unit);
    }
    int need(String key){
        if(surveyAt<0&&config.difference&&delta.containsKey(key))return delta.get(key);
        return plan.full.getOrDefault(key,0)+plan.stuffing.getOrDefault(key,0);
    }
    List<String> rows(){
        var out=new ArrayList<String>();
        if(plan==null)return out;
        for(var row:plan.materials.entrySet()){
            String k=row.getKey();var s=row.getValue();
            int n=need(k),t=target(k,n);
            out.add(s.getHoverName().getString()+" ["+shortId(k)+"] "+policy(k)+"  需 "+n+" / 备 "+t+
                    "  填 "+plan.stuffing.getOrDefault(k,0)+"  交 "+checkpoint.shipped.getOrDefault(k,0)+
                    "  损 "+checkpoint.loss.getOrDefault(k,0)+"  ×"+s.getMaxStackSize());
        }
        return out;
    }
    void note(String text){
        if(details.size()>=1000)details.remove(details.size()-1);
        details.add(0,text);
    }
    private void inspectPorts(String key){
        inspection.clear();
        if(plan==null||!plan.materials.containsKey(key))return;
        var item=plan.materials.get(key);
        int n=need(key),t=target(key,n),cap=item.getMaxStackSize()*27;
        inspection.add(item.getHoverName().getString()+" · "+key+" · 堆叠 "+item.getMaxStackSize()+" · "+policy(key));
        inspection.add("需求 "+n+" · 目标 "+t+" · "+(t/cap)+" 满盒 + "+(t%cap)+" 件 · 余量 "+Math.max(0,t-n));
        inspection.add("已交 "+checkpoint.shipped.getOrDefault(key,0)+" · 损耗 "+checkpoint.loss.getOrDefault(key,0)+
                " · 货源保留 "+floor(key)+" · 生产批量 "+config.replenish.getOrDefault(id(item),0));
        if(checkpoint.shortfall.containsKey(key))inspection.add("上次备货 · "+checkpoint.shortfall.get(key));
        for(var entry:config.ports){
            var p=config.scope.bind(this,entry);
            if(p.furnace())continue;
            if(!config.scope.permits(this,p)){inspection.add(p.label()+" · 取货范围外或受保护");continue;}
            var world=MachineFiles.level(server,p.dimension());
            if(world==null||at(world,p.pos())==null){inspection.add(p.label()+" · 未加载或不可读");continue;}
            var report=flow(world,p,item,floor(key),!config.scope.restricted());
            var v=report.now();
            inspection.add(p.label()+" · 可取 "+report.available()+" · 满盒 "+v.full()+" · 散 "+v.loose()+
                    " · 零盒内 "+v.partial()+" · 上游估计 "+report.upstream()+(report.partial()?"（部分）":""));
        }
        inspection.add("上游仅供判断补货等待。点材料行可重新查看，切换页面可返回。");
    }
    View view(ServerPlayer owner){
        var choices=new ArrayList<String>();
        var starts=new TreeMap<String,Boolean>();
        if(production!=null){
            choices.addAll(production.display);
            for(var step:production.routes.values())if(step.type().equals("machine"))
                starts.put(step.machine(),!production.disabled.contains(step.machine()));
        }
        if(!pending.isEmpty()&&production==null)choices.add(status);
        if(!pending.isEmpty()&&!order.memo.isEmpty())choices.add("本次备注 · "+order.memo);
        var sites=order.sites(this);
        var table=new ArrayList<Material>();
        if(plan!=null&&surveyAt<0)for(var e:plan.materials.entrySet()){
            String key=e.getKey();var s=e.getValue();
            int delivered=sites.isEmpty()?carried.getOrDefault(key,0):checkpoint.shipped.getOrDefault(key,0);
            table.add(new Material(key,id(s),s.getHoverName().getString(),policy(key),buildMode(key),need(key),target(key,need(key)),
                plan.stuffing.getOrDefault(key,0),delivered,checkpoint.loss.getOrDefault(key,0),s.getMaxStackSize(),protectedKey(key),order.amounts.containsKey(key),checkpoint.shortfall.getOrDefault(key,"")));
        }
        String destination=sites.isEmpty()?"机器人背包":sites.getFirst().pos().toShortString()+(sites.size()>1?" 等 "+sites.size()+" 处":"");
        var frame=ProjectOverlay.frame();
        return new View(name,status,inspection.isEmpty()?List.copyOf(details):List.copyOf(inspection),
            config.ports.stream().map(p->p.label()+" 等"+p.waitTicks()+" 留"+p.keep()).toList(),choices,AICraft.JSON.toJson(config),
            WorldAccess.dimension(owner.level()),running!=null||loading||analyzing||surveyAt>=0,table,plan==null?0:plan.order.length,
            plan==null?0:plan.fills.size(),stage(),AICraft.JSON.toJson(order),hash,destination,
            plan==null?"":plan.spec.dimension()+"  "+plan.spec.main().origin().toShortString(),List.copyOf(history),valid(),
            frame==null?0:frame.done(),frame==null?0:frame.total(),production!=null&&!production.conflict,providedConflict,starts);
    }
    void act(Partner partner,ServerPlayer owner,String action,String value){
        if(action.equals("pause")){
            order.stagedOnly=true;
            if(running!=null)partner.stop(owner);
            if(request!=null){request.cancel(true);request=null;}
            analyzing=false;pending="";production=null;ProjectOverlay.clear();status="已暂停";
            if(plan!=null){order.stage="paused";save();}
            return;
        }
        if(action.equals("toggleStart")){
            if(production==null||pending.isEmpty()||production.routes.values().stream().noneMatch(s->s.machine().equals(value)))
                throw new IllegalArgumentException("该机器没有待确认计划");
            if(!production.disabled.add(value))production.disabled.remove(value);
            return;
        }
        if(action.equals("inspect")){
            inspectPorts(value);
            if(plan!=null&&plan.materials.containsKey(value)){
                var want=plan.materials.get(value);
                if(want.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME))
                    inspection.add(1,"需同名物品 · "+want.getHoverName().getString()+" · 无同名库存需人工改名");
                if(plan.stuffing.containsKey(value))for(var f:plan.fills.entrySet()){
                    for(var slot:f.getValue().slots().entrySet())if(same(want,slot.getValue()))
                        inspection.add(pos(f.getKey()).toShortString()+" · 槽 "+slot.getKey()+" × "+slot.getValue().getCount());
                    if(inspection.size()>512){inspection.add("仅展示前 512 条槽位");break;}
                }
            }
            return;
        }
        inspection.clear();
        if(action.equals("refresh"))return;
        if(running!=null&&running.supply.waiting){
            if(action.equals("confirm")||action.equals("stockOnly")){
                if(action.equals("confirm")&&production.conflict)throw new IllegalArgumentException("请核对生产限制");
                running.supply.decide(action.equals("confirm"));return;
            }
            if(action.equals("draft"))partner.stop(owner);
        }
        idle();
        permission="";
        ProjectOverlay.clear();
        if(!Set.of("confirm","stockOnly","build","editBuild","schematic.verify").contains(action)){
            providedConflict=false;pending="";production=null;order.stagedOnly=true;
        }
        switch(action){
            case "finish" -> {
                if(plan==null)throw new IllegalArgumentException("没有当前工程");
                save();guard=null;LivePlacements.watch(null);plan=null;hash="";name="未选择投影";
                order=new ProjectOrder();checkpoint=null;details.clear();carried.clear();delta.clear();
                status="工程已归档，可从历史工程查看";
            }
            case "history" -> {
                var row=history.stream().filter(r->r.id().equals(value)&&value.matches("[0-9a-f]{64}")).findFirst().orElseThrow();
                if(!row.dimension().equals(WorldAccess.dimension(owner.level())))throw new IllegalArgumentException("请先进入 "+row.dimension());
                var record=MachineFiles.read(dir.resolve(value+".project.json"));
                if(record.has("items"))manual(record.getAsJsonObject("items"),owner.level());
                else load(AICraft.JSON.fromJson(record,Spec.class),owner,record.get("snapshot").getAsString(),null,false);
            }
            case "manual" -> manual(JsonParser.parseString(value).getAsJsonObject(),owner.level());
            case "reset" -> {
                if(plan==null)throw new IllegalArgumentException("未选工程");
                checkpoint=new Checkpoint();order=checkpoint.order;order.configured=true;
                order.fill=config.fill;order.sensitive=config.sensitive;carried.clear();save();status="已新建批次";
                if(config.difference&&plan.order.length>0)survey();
            }
            case "edit","editBuild" -> {
                if(plan==null)throw new IllegalArgumentException("未选工程");
                var data=JsonParser.parseString(value).getAsJsonObject();
                order.apply(this,data);
                if(action.equals("edit"))order.stage="materials";
                status=surveySummary.isEmpty()?"清单已更新":surveySummary;save();
            }
            case "draft" -> {
                order.stage="materials";save();
                if(config.difference&&plan.order.length>0)survey();
            }
            case "survey" -> {config.difference=true;persist();survey();}
            case "scope" -> {
                var copy=AICraft.JSON.fromJson(AICraft.JSON.toJson(config.scope),SupplyScope.class);
                for(String line:value.lines().toList())copy.edit(owner,line);
                config.scope=copy;persist();
            }
            case "portsBox" -> {
                var data=JsonParser.parseString(value).getAsJsonObject();
                var list=new ArrayList<>(config.ports);
                String type=Tools.string(data,"type",16);
                if(!Set.of("stock","bulk","loose","site","furnace").contains(type))throw new IllegalArgumentException("无效类型");
                int delay=Tools.integer(data.get("wait"),"wait",0,72000),keep=Tools.integer(data.get("keep"),"keep",0,100000);
                int count=0;
                for(var box:data.getAsJsonArray("boxes")){
                    var zone=AICraft.JSON.fromJson(box,Warehouse.Zone.class);zone.name="登记";zone.dimension=WorldAccess.dimension(owner.level());zone.validate(server);
                    for(var bin:Warehouse.scan(owner.level(),zone,true)){
                        var p=bin.p();
                        if(bin.c() instanceof net.minecraft.world.entity.Entity||at(owner.level(),p)==null||
                                (bin.c() instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity)!=type.equals("furnace"))continue;
                        if(list.stream().anyMatch(old->old.dimension().equals(zone.dimension)&&SupplyScope.parts(owner.level(),p).contains(old.pos())))continue;
                        list.add(new Port(type,zone.dimension,p.getX(),p.getY(),p.getZ(),delay,keep,""));count++;
                    }
                }
                if(count==0||count>512)throw new IllegalArgumentException("未发现新容器或单次超过 512 个");
                config.ports=list;persist();
            }
            case "port" -> {
                String[] f=value.strip().split("\\s+");
                if(f.length<4||!Set.of("stock","bulk","loose","site","furnace").contains(f[0]))throw new IllegalArgumentException("格式为 类型 x y z [等候刻] [保留] [机器ID]");
                int wait=f.length>=5?Integer.parseInt(f[4]):f[0].equals("bulk")?1400:120;
                int keep=f.length>=6?Integer.parseInt(f[5]):0;
                String id=f.length>=7?f[6]:"";
                if(wait<0||wait>72000||keep<0||keep>100000||!id.isEmpty()&&!machines.suggestions().containsKey(id))
                    throw new IllegalArgumentException("检查等待时间、保留量或机器 ID");
                var p=new Port(f[0],WorldAccess.dimension(owner.level()),Integer.parseInt(f[1]),Integer.parseInt(f[2]),Integer.parseInt(f[3]),wait,keep,id);
                config.ports.removeIf(old->old.dimension().equals(p.dimension())&&old.pos().equals(p.pos()));
                config.ports.add(p);persist();
            }
            case "remove" -> {config.ports.remove(Integer.parseInt(value));persist();}
            case "rule" -> {
                String[] f=value.strip().split("\\s+");
                if(f.length<2||!Set.of("normal","skip","exact","allow","hold").contains(f[1]))throw new IllegalArgumentException("物品ID normal/skip/exact/allow/hold [保留件] [生产批量件]");
                String id=itemId(f[0]);
                int keep=f.length>2?Integer.parseInt(f[2]):0,batch=f.length>3?Integer.parseInt(f[3]):0;
                if(keep<0||batch<0||batch>100000000)throw new IllegalArgumentException("数量超限");
                config.rules.put(id,f[1]);
                if(f.length>2)config.reserve.put(id,keep);
                if(f.length>3)config.replenish.put(id,batch);
                persist();status="已保存 "+id+" · "+policy(id)+" · 货源保留 "+floor(id);
            }
            case "switch" -> {
                switch(value){
                    case "fill" -> config.fill=!config.fill;
                    case "sensitive" -> config.sensitive=!config.sensitive;
                    case "flight" -> config.flight=!config.flight;
                    case "split" -> config.split=!config.split;
                    case "exact" -> config.exact=!config.exact;
                    case "difference" -> config.difference=!config.difference;
                    case "spare" -> config.spare=config.spare==1?2:1;
                    default -> throw new IllegalArgumentException("未知设置");
                }
                persist();
                if(value.equals("difference")&&plan!=null){
                    delta.clear();if(config.difference&&plan.order.length>0)survey();
                }
            }
            case "prepare" -> {
                if(plan==null)throw new IllegalArgumentException("请先选择投影");
                var data=JsonParser.parseString(value).getAsJsonObject();
                order.memo=data.get("memo").getAsString().strip();
                if(order.memo.length()>2000)throw new IllegalArgumentException("备注最多 2000 字");
                if(order.construct&&!valid())throw new IllegalArgumentException("投影发生变化，请重新选择或切换仅备货");
                if(plan.materials.keySet().stream().anyMatch(k->need(k)>0&&policy(k).equals("hold")))
                    throw new IllegalArgumentException("请先处理待确认物料");
                order.stage="materials";order.resume="supply";carried.clear();save();
                var conflicts=order.provided(this);
                if(!conflicts.isEmpty()){
                    status="备注中由你提供，但清单仍要求取货 · "+conflicts.stream().map(k->plan.materials.get(k).getHoverName().getString()).toList();
                    providedConflict=true;pending="supply.prepare";alert("材料冲突");return;
                }
                if(plan.materials.keySet().stream().noneMatch(k->target(k,need(k))>0)){
                    status="本批无需取货";finished("ready");return;
                }
                propose(partner,owner);
            }
            case "build" -> {
                if(plan==null||plan.order.length==0||!valid())throw new IllegalArgumentException("请重新选择当前投影再施工");
                if(!pending.isEmpty())throw new IllegalArgumentException("请先确认备货计划");
                launch(partner,owner,"schematic.print");
            }
            case "stockOnly","confirm","schematic.verify" -> {
                String op=action.equals("schematic.verify")?action:pending;
                if(op.isEmpty())throw new IllegalArgumentException("请先生成计划");
                if(providedConflict)throw new IllegalArgumentException("请先处理备注冲突");
                if(action.equals("stockOnly")){production=null;inventoryOnly=true;}
                if(action.equals("confirm")&&(production==null||production.conflict))throw new IllegalArgumentException("请核对备注和清单");
                launch(partner,owner,op);
            }
            default -> throw new IllegalArgumentException("未知工程操作");
        }
    }
    private void launch(Partner partner,ServerPlayer owner,String op){
        if(!op.equals("supply.prepare"))runId=UUID.randomUUID().toString();
        if(op.equals("schematic.print")&&!valid())throw new IllegalArgumentException("请重新选择投影再施工");
        if(op.equals("supply.prepare")){
            if(order.construct&&!valid())throw new IllegalArgumentException("投影已改变，请重新选择");
            order.stagedOnly=false;
        }
        originDim=WorldAccess.dimension(owner.level());origin=owner.blockPosition().immutable();
        permission=op;
        try{partner.direct(owner,op,new JsonObject());pending="";}
        finally{permission="";}
    }
    void propose(Partner partner,ServerPlayer owner){
        pending="supply.prepare";production=null;inventoryOnly=order.stockOnly();
        runId=UUID.randomUUID().toString();
        log("order",Map.of("source",order.source,"scope",config.scope,"stockOnly",inventoryOnly,"sites",order.sites(this),"items",plan.materials.size()));
        if(!order.needsPolicy()){
            status="搜索现成成品";launch(partner,owner,pending);return;
        }
        if(!Model.LIVE_PLANNER.available()){
            status="模型不可用，无法核对取货限制";alert("待确认");log("policy.unavailable",status);return;
        }
        var proposal=new ProductionPlan(this,owner,Map.of(),null);
        log("policy.request","仅解析取货限制");
        var invocation=Model.LIVE_PLANNER.request(proposal.messages(),"engineering-"+hash,"stock-policy",false);
        request=invocation.result();analyzing=true;status="正在核对备注中的取货限制";alert("规划中");
        request.whenCompleteAsync((reply,error)->{
            if(closed||request!=invocation.result())return;
            analyzing=false;request=null;
            try{
                if(error!=null)throw new IllegalArgumentException("取货限制解析失败 · "+error.getClass().getSimpleName());
                proposal.parse(reply.content());production=proposal;
                log("policy.result",proposal.display);
                if(proposal.needsApproval()){
                    status=proposal.conflict?"清单和备注有冲突，请修改":"请核对取货限制与来源";alert("待确认");
                }else if(server.getPlayerList().getPlayer(owner.getUUID())==owner&&!server.isPublished()){
                    launch(partner,owner,pending);
                }else{status="请存档主人重新确认";alert("待确认");}
            }catch(RuntimeException e){
                status=e.getMessage()==null?"规划中断":e.getMessage();
                log("policy.failed",status);
                if(production==null)status+=" · 可手动改用库存";
                alert("待确认");
            }
        },server);
    }
    Work create(RobotBody body,String op){
        if(plan==null||loading||analyzing||surveyAt>=0)throw new IllegalArgumentException("请在 T+C 界面导入原理图或物料单");
        if(!op.equals("schematic.verify")&&!permission.equals(op))
            return Work.immediate(()->Work.Receipt.blocked("OWNER_CONFIRM_IN_MENU",summary(new JsonObject())));
        if(running!=null||!pending.isEmpty()&&op.equals("schematic.verify"))throw new IllegalArgumentException("已有工程正在运行或待确认");
        running=new ProjectWork(this,body,op);
        return running;
    }
}
