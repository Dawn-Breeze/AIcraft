package dev.aicraft.v1;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import net.fabricmc.loader.api.FabricLoader;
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
        List<Port> ports=new ArrayList<>();
        Map<String,String> rules=new TreeMap<>();
        Map<String,Integer> reserve=new TreeMap<>();
        Map<String,Integer> replenish=new TreeMap<>();
        
        boolean fill, sensitive, split, flight, exact, difference;
        int spare=2;
    }
    static final class Checkpoint {
        Map<String,Integer> shipped=new TreeMap<>(),loss=new TreeMap<>(),remainders=new TreeMap<>();
        String last="",job="";
        int layer=-2048;
    }
    record Material(String key,String item,String label,String rule,int needed,int target,int fill,int shipped,int lost,int stack){}
    record View(String name,String status,List<String> materials,List<String> details,List<String> ports,
                List<String> machines,String options,String dimension,boolean busy,String rules,List<Material> table,int blocks,int inventories){}
    final Path dir;
    final MinecraftServer server;
    final MachineRuntime machines;
    final RouteBook routes;
    final PlaceMemory memory;
    final SkillBook skills;
    ProductionPlan production;
    String pending="";
    boolean analyzing;
    CompletableFuture<Model.Reply> request;
    Settings config;
    PrintBlueprint plan;
    Checkpoint checkpoint;
    String name="尚未导入",hash="",status="从原理图页选择文件或读取已保存投影";
    ProjectWork running;
    final List<String> details=new ArrayList<>(),inspection=new ArrayList<>();
    final Map<String,Integer> delta=new TreeMap<>();
    boolean loading,closed;
    private String permission="";
    private CompletableFuture<?> reader;
    ProjectDesk(Path root,MinecraftServer server,MachineRuntime machines,RouteBook routes,Tools tools,PlaceMemory memory,SkillBook skills){
        this.memory=memory;this.skills=skills;
        this.dir=root.resolve("engineering");this.server=server;this.machines=machines;this.routes=routes;
        config=AICraft.JSON.fromJson(MachineFiles.read(dir.resolve("settings.json")),Settings.class);
        tools.register("schematic.inspect","查看已提交原理图、待确认项与材料。可选 offset 分页。","","offset",
                (body,args)->Work.immediate(()->Work.Receipt.verified(summary(args))));
        tools.register("supply.status","查看当前工程进度、已交付和损耗。","","offset",
                (body,args)->Work.immediate(()->Work.Receipt.verified(summary(args))));
        tools.register("supply.plan","当前工程备货，或传 items 物品ID到数量映射建独立单。operation=prepare|print 时调用模型和本地记忆规划多步生产，等待玩家 F8 确认。","","items offset operation",
                (body,args)->Work.immediate(()->{
                    if(args.has("items"))manual(args.getAsJsonObject("items"),body.player().level());
                    if(args.has("operation")){
                        idle();
                        String operation=Tools.string(args,"operation",10);
                        if(!Set.of("print","prepare").contains(operation))throw new IllegalArgumentException("operation=print|prepare");
                        var owner=server.getPlayerList().getPlayers().stream().filter(p->server.isSingleplayerOwner(p.nameAndId())).findFirst().orElseThrow();
                        propose(owner,operation.equals("print")?"schematic.print":"supply.prepare");
                        return Work.Receipt.partial("等待 F8 → 工程 → 生产确认，本轮请结束规划",summary(args));
                    }
                    return Work.Receipt.verified(summary(args));
                }));
        for(String op:List.of("supply.prepare","schematic.print","schematic.verify")){
            String label=switch(op){case "supply.prepare"->"按已批准的清单独立备货";case "schematic.print"->"逐层精准打印已批准的投影";default->"只读复核当前投影与填充物";};
            tools.register(op,label+"。执行和开机范围由玩家在 F8 工程界面一次确认。","","",(body,args)->create(body,op));
        }
    }
    private Map<String,Object> summary(JsonObject args){
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,100000):0;
        var rows=rows();
        return Map.of("project",name,"status",status,"materials",rows.stream().skip(offset).limit(24).toList(),
                "totalRows",rows.size(),"issues",details.stream().limit(10).toList(),"running",running!=null);
    }
    private void idle(){
        if(loading||analyzing||running!=null)throw new IllegalStateException("请先暂停当前工程或等待导入完成");
    }
    void persist(){
        MachineFiles.write(dir.resolve("settings.json"),AICraft.JSON.toJsonTree(config).getAsJsonObject());
    }
    void save(){
        if(checkpoint!=null)MachineFiles.write(dir.resolve(hash+".json"),AICraft.JSON.toJsonTree(checkpoint).getAsJsonObject());
    }
    void close(){closed=true;ProjectOverlay.clear();if(request!=null)request.cancel(true);if(reader!=null)reader.cancel(true);}
    static Path library(){return FabricLoader.getInstance().getGameDir().resolve("schematics");}
    record Loaded(PrintBlueprint blueprint,String hash,String fileId){}
    static String digest(byte[] data){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    void load(Spec spec,ServerPlayer owner){load(spec,owner,"");}
    private void load(Spec spec,ServerPlayer owner,String saved){
        idle();
        if(!WorldAccess.dimension(owner.level()).equals(spec.dimension()))throw new IllegalArgumentException("当前维度已改变");
        var registry=owner.level().registryAccess();
        status="正在读取原理图…";loading=true;permission="";
        plan=null;details.clear();delta.clear();
        reader=CompletableFuture.supplyAsync(()->{
            try{
                if(!saved.isEmpty()&&!saved.matches("[0-9a-f]{64}"))throw new IOException("无效工程快照");
                var root=(saved.isEmpty()?library():dir).toRealPath();
                var path=root.resolve(saved.isEmpty()?spec.file():saved+".litematic").toRealPath();
                if(!path.startsWith(root)||!path.toString().endsWith(".litematic")||Files.size(path)>128L<<20)
                    throw new IOException("请选择 schematics 下的 .litematic 文件（最大 128 MiB）");
                var bytes=Files.readAllBytes(path);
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
            if(error!=null){status="导入失败 · "+error.getCause();return;}
            try{
                install(result.blueprint(),result.hash(),spec.file());
                var record=AICraft.JSON.toJsonTree(spec).getAsJsonObject();
                record.addProperty("snapshot",result.fileId());
                MachineFiles.write(dir.resolve("last.json"),record);
            }catch(RuntimeException e){plan=null;status="无法建立工程 · "+e.getMessage();}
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
        install(p,digest((dim+p.full).getBytes(java.nio.charset.StandardCharsets.UTF_8)),"独立物料单");
    }
    static String itemId(String name){
        var id=Identifier.parse(name);
        if(!BuiltInRegistries.ITEM.containsKey(id)||id.toString().equals("minecraft:air"))throw new IllegalArgumentException("无效物品 "+name);
        return id.toString();
    }
    void install(PrintBlueprint p,String id,String label){
        pending="";production=null;plan=p;hash=id;name=label;permission="";delta.clear();details.clear();
        checkpoint=AICraft.JSON.fromJson(MachineFiles.read(dir.resolve(id+".json")),Checkpoint.class);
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
        status="已导入 "+p.order.length+" 格 · "+p.materials.size()+" 种物资 "+checkpoint.last;
    }
    String policy(String key){
        String id=key.contains("#")?key.substring(0,key.indexOf('#')):key,shortName=shortId(id);
        String rule=config.rules.get(id);
        if("skip".equals(rule))return rule;
        if(PROTECTED.contains(shortName))return "allow".equals(rule)?"mother":"hold";
        if(rule!=null)return rule;
        return Set.of("diamond_block","netherite_block","diamond","netherite_ingot").contains(shortName)?"hold":"normal";
    }
    int floor(String id){
        String key=id.contains("#")?id.substring(0,id.indexOf('#')):id;
        return Math.max(config.reserve.getOrDefault(key,0),PROTECTED.contains(shortId(key))?1:0);
    }
    int target(String key,int n){
        if(n<=0)return 0;
        var s=plan.materials.get(key);
        String rule=policy(key);
        if(rule.equals("skip")||rule.equals("hold"))return 0;
        if(config.exact||Set.of("exact","mother","allow").contains(rule))return n;
        int size=s.getMaxStackSize(),box=27*size;
        if(n<10)return n+config.spare;
        if(size==64&&n<=32)return 32;
        int unit=n>=box&&size>1&&!(s.getItem() instanceof BlockItem b&&b.getBlock() instanceof ShulkerBoxBlock)?box:size;
        return Math.toIntExact(((long)n+unit-1)/unit*unit);
    }
    int need(String key){
        if(config.difference&&delta.containsKey(key))return delta.get(key);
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
        for(var p:config.ports){
            if(p.furnace())continue;
            var world=MachineFiles.level(server,p.dimension());
            if(world==null||at(world,p.pos())==null){inspection.add(p.label()+" · 未加载或不可读");continue;}
            var report=flow(world,p,item,floor(key));
            var v=report.now();
            inspection.add(p.label()+" · 可取 "+report.available()+" · 满盒 "+v.full()+" · 散 "+v.loose()+
                    " · 零盒内 "+v.partial()+" · 上游估计 "+report.upstream()+(report.partial()?"（部分）":""));
        }
        inspection.add("上游仅供判断补货等待。点材料行可重新查看，切换页面可返回。");
    }
    View view(ServerPlayer owner){
        var choices=new ArrayList<String>();
        if(production!=null)choices.addAll(production.display);
        if(!pending.isEmpty()&&plan!=null){
            var held=plan.materials.keySet().stream().filter(k->policy(k).equals("hold")).toList();
            if(!held.isEmpty())choices.add("人工 · 暂不取货 "+held);
            if(config.sensitive&&pending.equals("schematic.print"))choices.add("注意 · 已允许侦测器等敏感组件，请确认机器隔离");
            if(config.fill&&pending.equals("schematic.print"))choices.add("注意 · 将按原图槽位填充，运行中的机器请勿确认");
            for(String k:plan.materials.keySet())if(policy(k).equals("mother"))
                choices.add("特殊取货 "+k+" · 每处保留至少 "+floor(k)+" 件");
        }
        if(!pending.isEmpty())choices.add(0,(pending.equals("schematic.print")?"逐层打印":"独立备货")+" · 请核对以下计划，确认后才会取货或开机");
        else if(choices.isEmpty())machines.suggestions().forEach((id,label)->choices.add("档案 "+id+" "+label));
        var table=new ArrayList<Material>();
        if(plan!=null)for(var e:plan.materials.entrySet()){
            String key=e.getKey();var s=e.getValue();
            table.add(new Material(key,id(s),s.getHoverName().getString(),policy(key),need(key),target(key,need(key)),
                plan.stuffing.getOrDefault(key,0),checkpoint.shipped.getOrDefault(key,0),checkpoint.loss.getOrDefault(key,0),s.getMaxStackSize()));
        }
        return new View(name,status,rows(),inspection.isEmpty()?List.copyOf(details):List.copyOf(inspection),config.ports.stream().map(p->p.label()+" 等"+p.waitTicks()+" 留"+p.keep()).toList(),
                choices,AICraft.JSON.toJson(config),WorldAccess.dimension(owner.level()),running!=null||loading||analyzing,
                config.rules+" 保留 "+config.reserve+" 生产 "+config.replenish,table,plan==null?0:plan.order.length,plan==null?0:plan.fills.size());
    }
    void act(Partner partner,ServerPlayer owner,String action,String value){
        if(action.equals("pause")){
            if(running!=null)partner.stop(owner);
            if(request!=null){request.cancel(true);request=null;}
            analyzing=false;pending="";production=null;ProjectOverlay.clear();status="已暂停";return;
        }
        if(action.equals("inspect")){inspectPorts(value);return;}
        inspection.clear();
        if(action.equals("refresh"))return;
        idle();
        permission="";
        ProjectOverlay.clear();
        if(!action.equals("confirm")&&!action.equals("stockOnly")){pending="";production=null;}
        switch(action){
            case "load" -> load(AICraft.JSON.fromJson(value,Spec.class),owner);
            case "last" -> {
                var previous=AICraft.JSON.fromJson(MachineFiles.read(dir.resolve("last.json")),Spec.class);
                if(previous.main()==null)throw new IllegalArgumentException("还没有导入记录");
                var record=MachineFiles.read(dir.resolve("last.json"));
                load(previous,owner,record.has("snapshot")?record.get("snapshot").getAsString():"");
            }
            case "manual" -> manual(JsonParser.parseString(value).getAsJsonObject(),owner.level());
            case "reset" -> {if(checkpoint!=null){checkpoint=new Checkpoint();save();status="开始新批次，原有交付记录已归零";}}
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
            }
            case "schematic.print","supply.prepare" -> propose(owner,action);
            case "stockOnly","confirm","schematic.verify" -> {
                String op=action.equals("schematic.verify")?action:pending;
                if(op.isEmpty())throw new IllegalArgumentException("请先生成计划");
                if(action.equals("stockOnly"))production=null;
                if(production==null&&action.equals("confirm"))throw new IllegalArgumentException("无生产计划，可选仅用库存");
                permission=op;
                try{partner.direct(owner,op,new JsonObject());pending="";}finally{permission="";}
            }
            default -> throw new IllegalArgumentException("未知工程操作");
        }
    }
    void propose(ServerPlayer owner,String operation){
        if(plan==null)throw new IllegalArgumentException("请先导入原理图或物料单");
        if(operation.equals("schematic.print")&&plan.order.length==0)throw new IllegalArgumentException("独立物料单无法打印");
        pending=operation;production=null;
        if(!Model.LIVE_PLANNER.available()){status="未配置模型，可选择仅用库存";return;}
        var proposal=new ProductionPlan(this,owner,operation);
        var invocation=Model.LIVE_PLANNER.request(proposal.messages(),"engineering-"+hash,"production",false);
        request=invocation.result();analyzing=true;status="模型正在根据本地记忆和配方规划生产…";
        request.whenCompleteAsync((reply,error)->{
            if(closed||request!=invocation.result())return;
            analyzing=false;request=null;
            try{
                if(error!=null)throw new IllegalArgumentException("模型请求失败");
                proposal.parse(reply.content());
                production=proposal;
                ProjectOverlay.show(new ProjectOverlay.Frame("待确认","F8 → 工程 → 生产，核对计划","",0,0,0,true));
                status="请核对生产步骤、机器与补库量后一次确认";
            }catch(RuntimeException e){status="计划未通过 · "+e.getMessage()+" · 可仅用库存";}
        },server);
    }
    Work create(RobotBody body,String op){
        if(plan==null||loading||analyzing)throw new IllegalArgumentException("请在 F8 界面导入原理图或物料单");
        if(!op.equals("schematic.verify")&&!permission.equals(op))
            return Work.immediate(()->Work.Receipt.blocked("OWNER_CONFIRM_IN_F8",summary(new JsonObject())));
        if(running!=null)throw new IllegalArgumentException("已有工程正在运行");
        running=new ProjectWork(this,body,op);
        return running;
    }
}
