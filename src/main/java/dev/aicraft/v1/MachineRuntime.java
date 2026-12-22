package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

/** Owns timed machine runs and the acknowledgement of their alarms on the server thread. */
final class MachineRuntime {
    private static final int ALERT_INTERVAL = 600;
    private static final int MAX_STEPS = 24;
    private final MinecraftServer server;
    java.util.function.Supplier<RobotBody> body=()->null;
    ProjectDesk desk;
    static boolean remote(JsonObject m){return "允许".equals(Warehouse.get(m,"remote","关闭"));}
    String resolveId(String name){return require(name).id;}
    private final Journal journal;
    private final Path directory;
    private final MachineCheckpoints checkpoints;
    private final Knowledge knowledge;
    private final Map<String, Machine> machines = new LinkedHashMap<>();
    private JsonObject pendingDetail;
    private long tick;
    private final java.util.Map<String,Warehouse.Zone> stationInputs=new LinkedHashMap<>();
    private final java.util.Map<String,List<Warehouse.Zone>> zoneCache=new LinkedHashMap<>();
    List<String> sourcesByType(String prefer){
        return machines.keySet().stream().sorted(java.util.Comparator.<String,Boolean>comparing(k->!Warehouse.storage(machines.get(k).data))
            .thenComparing(k->!k.equals(prefer))).toList();
    }
    JsonObject hall(String key){
        var m=machines.get(key);
        if(m==null||!"村民交易所".equals(Warehouse.get(m.data,"template",""))||!m.data.has("traders"))
            throw new IllegalArgumentException("请先在村民交易所档案中扫描交易对象");
        return m.data;
    }
    int revision(String id){var m=machines.get(id);return m==null?-1:integer(m.data,"revision",0);}
    List<Warehouse.Zone> zones(String id){
        var m=machines.get(id);
        return m==null?List.of():zoneCache.computeIfAbsent(id,k->Warehouse.zones(m.data));
    }
    static JsonArray script(String steps){
        var a=new JsonArray();
        steps.lines().filter(v->!v.isBlank()).forEach(v->a.add(step(v.strip()).text()));
        if(a.size()>MAX_STEPS)throw new IllegalArgumentException("每个流程最多 24 步");
        return a;
    }
    boolean ownsRun(String id,String task){
        var m=machines.get(id);
        return m!=null&&task.equals(string(m.data,"task",""))&&m.state().equals("running")&&!m.data.has("alert");
    }
    void verifyInputs(String id){
        for(var z:zones(id))if(z.role.equals("运行补充")){
            var bins=Warehouse.scan(MachineFiles.level(server,z.dimension),z,true);
            for(String item:z.item.split(" ")){
                var want=net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(item)).getDefaultInstance();
                int total=0;
                for(var b:bins){
                    var n=ProjectStock.count(b.c(),want);
                    total+=z.mode.equals("满盒")?n.full():n.loose();
                }
                if(total<z.minimum)throw new IllegalArgumentException(z.name+" 缺 "+item+" "+total+"/"+z.minimum+" "+z.mode);
            }
        }
    }

    MachineRuntime(MinecraftServer server, Journal journal, Path world, Knowledge knowledge) {
        this.server = server;
        this.journal = journal;
        this.knowledge = knowledge;
        directory = world.resolve("machines");
        checkpoints = new MachineCheckpoints(server, directory);
        pendingDetail=MachineFiles.read(directory.resolve("pending-detail.json"));
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.newDirectoryStream(directory, "machine-*.json")) {
            for (Path file : files) {
                try {
                    String stem = file.getFileName().toString();
                    String id = MachineFiles.id(stem.substring(8, stem.length() - 5));
                    var machine = new Machine(id, MachineFiles.read(file));
                    machines.put(id, machine);
                    MachineAccess.register(server,id,machine.data);
                    if (machine.transitioning()) {
                        machine.state("unknown");
                        alarm(machine, "RUN_INTERRUPTED", Map.of("step", stepIndex(machine)));
                    }
                } catch (RuntimeException invalid) {
                    AICraft.LOG.warn("event=machine_file_invalid file={}", file.getFileName(), invalid);
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法读取存档机器目录。", error);
        }
    }

    void register(Tools tools) {
        tools.register("machine.list", "查当前存档机器 ID、名称、位置、运行状态和待处理故障。可按名称或 ID 搜索。", "", "query",
                (robot, args) -> Work.immediate(() -> Work.Receipt.verified(Map.of("machines",
                        summaries(args.has("query") ? Tools.string(args, "query", 80) : "", 24)))));
        tools.register("machine.status", "读取一台机器的运行阶段、检查点状态、最近证据和待处理故障。observed_running 表示检查点观测到手动运行，verified 表示正常检查已通过。故障等待玩家明确关闭、忽略或移交。供应区或收集区 none 表示明确没有，unspecified 表示未登记。", "id", "",
                (robot, args) -> Work.immediate(() -> Work.Receipt.verified(status(require(Tools.string(args, "id", 48))))));
        tools.register("machine.stock", "按机器 ID 或中文名盘点补充和收集区域，分别统计散装、盒装和满盒。", "id", "",
                (robot,args) -> Work.immediate(() -> Work.Receipt.verified(stock(require(Tools.string(args,"id",80))))));
        tools.register("machine.run", "按已登记机器的本地流程启动或停机。operation 取 start 或 stop，已配置的消耗品开机前会核验，假人命令按记录执行。可用 plan 指定方案名称。", "id operation", "plan",
                (robot, args) -> Work.immediate(() -> Work.Receipt.blocked("USE_MACHINE_RUN_AS_GOAL_TOOL")));
    }

    Object checkpointCommand(ServerPlayer player, String input) {
        return checkpoints.command(player, input, id -> machines.values().stream().anyMatch(machine ->
                machine.bindings().has(id) || machine.data.has("watchRules") && machine.data.getAsJsonObject("watchRules").has(id)));
    }

    Object command(ServerPlayer player, String input) {
        var words=input.strip().split("\\s+",2);
        String action=words[0];
        String target=words.length==2 ? words[1].strip() : "";
        if (input.isBlank() || action.equals("list")) return summaries(target,100);
        if (target.isEmpty()) throw new IllegalArgumentException("用法 /aicraft machine add|set|show|start|stop|alert|remove <id> …");
        var fields=target.split("\\s+",2);
        String rest=fields.length==2 ? fields[1] : "";
        String reference=fields[0];
        if (target.startsWith("\"") || target.startsWith("“")) {
            int end=target.indexOf(target.startsWith("\"") ? '"' : '”',1);
            if (end>0) {
                reference=target.substring(1,end);
                rest=target.substring(end+1).strip();
            }
        }
        if (action.equals("add")) {
            String id=MachineFiles.id(reference);
            String name=rest.isBlank() ? "" : machineName(rest);
            var existing=match(id,name);
            if (existing!=null && existing.data.has("nameConfirmed")) return status(existing);
            if (name.isBlank()) throw new IllegalArgumentException("新增机器请同时填写 ID 和中文名称。");
            if (existing!=null) return change(player,existing,"name "+name);
            var machine = fresh(player, id);
            machine.data.addProperty("name", name);
            machine.data.addProperty("nameConfirmed", true);
            commit(machine);
            machines.put(id, machine);
            return status(machine);
        }
        var machine=require(Set.of("show","status","start","stop","stock","remove").contains(action) ? target : reference);
        return switch (action) {
            case "show", "status" -> {
                var result=status(machine);
                result.put("on",machine.data.getAsJsonArray("on"));
                result.put("off",machine.data.getAsJsonArray("off"));
                result.put("delay",machine.data.get("warmup"));
                result.put("normalTimeout",integer(machine.data,"normalTimeout",0));
                yield result;
            }
            case "start", "stop" -> {
                begin(machine, action, null);
                yield status(machine);
            }
            case "stock" -> stock(machine);
            case "ask" -> ask(machine.id,rest).evidence();
            case "set" -> change(player, machine, rest);
            case "alert" -> acknowledge(machine, rest);
            case "remove" -> {
                try { Files.deleteIfExists(path(machine.id)); }
                catch (IOException failure) { throw new IllegalStateException("无法删除机器配置。", failure); }
                machines.remove(machine.id);MachineAccess.remove(server,machine.id);zoneCache.remove(machine.id);stationInputs.remove(machine.id);
                if (machine.id.equals(string(pendingDetail,"id",""))) clearDetail();
                trace("remove",Map.of("id",machine.id,"state",machine.state(),"step",stepIndex(machine)));
                yield Map.of("removed", machine.id);
            }
            default -> throw new IllegalArgumentException("未知机器指令。");
        };
    }

    Map<String,String> suggestions() {
        var result=new java.util.TreeMap<String,String>();
        machines.values().forEach(machine -> result.put(machine.id,machine.name()));
        return result;
    }

    Map<String,String> checkpointSuggestions() { return checkpoints.suggestions(); }

    JsonObject checkpointEditor() {
        var rows=new JsonObject();
        for(String id:checkpoints.suggestions().keySet())rows.add(id,checkpoints.definition(id));
        return rows;
    }

    void editCheckpoint(JsonObject form){
        checkpoints.edit(Tools.string(form,"id",48),Tools.string(form,"dimension",96),Tools.string(form,"rule",4096),
                Tools.bool(form,"pinned"),form.get("original").getAsString());
    }

    // Commit all validated fields for this part of the editor together. Live runs retain their startup snapshot.
    // Independent, bounded diagnostics. Keep commands, free text and model credentials out of the trace.
    private long editSequence;
    private Map<String,Object> editing;
    void trace(String kind,Object detail){
        try{
            Files.createDirectories(directory);
            var file=directory.resolve("machine-debug.jsonl");
            if(Files.exists(file)&&Files.size(file)>=32L*1024*1024)
                Files.move(file,directory.resolve("machine-debug.previous.jsonl"),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            var event=Map.of("time",java.time.Instant.now().toString(),"tick",tick,"kind",kind,"data",detail);
            Files.writeString(file,AICraft.JSON.toJson(event)+"\n",java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
        }catch(Exception e){AICraft.LOG.warn("machine trace unavailable",e);}
    }
    void editMachine(ServerPlayer player,JsonObject form) {
        editing=new LinkedHashMap<>();
        for(var k:List.of("id","revision","part","index","remove","classify"))if(form.has(k))editing.put(k,form.get(k));
        editing.put("edit",++editSequence);
        editing.put("feet",WorldAccess.coords(player.blockPosition()));
        var entry=form.getAsJsonObject("entry");
        if(entry!=null)for(var k:List.of("role","a","b","method","dimension","seed","radius"))if(entry.has(k))editing.put(k,entry.get(k));
        try{
            applyEdit(player,form);
            editing.put("feetCount",MachineAccess.feetCount(server,form.get("id").getAsString()));
            editing.put("savedRevision",revision(form.get("id").getAsString()));
            trace("config.saved",editing);
        }catch(RuntimeException failure){
            editing.put("reason",String.valueOf(failure.getMessage()));
            trace("config.rejected",editing);throw failure;
        }finally{editing=null;}
    }
    private void applyEdit(ServerPlayer player,JsonObject form) {
        String id=MachineFiles.id(Tools.string(form,"id",48));
        var existing=machines.get(id);
        int revision=form.get("revision").getAsInt();
        if((existing==null?0:existing.data.get("revision").getAsInt())!=revision)
            throw new IllegalArgumentException("机器已存在或档案版本改变，请重新打开");
        var machine=existing==null?fresh(player,id):existing;
        var next=machine.data.deepCopy();
        String part=Tools.string(form,"part",24);
        switch(part){
            case "profile" -> {
                for(String k:List.of("template","control","notes","remote","category"))if(form.has(k))next.add(k,form.get(k));
                var name=machineName(Tools.string(form,"name",80));
                var other=match("",name);
                if(other!=null&&other!=machine)throw new IllegalArgumentException("该名称已被 "+other.id+" 使用");
                String dim=Tools.string(form,"dimension",96);
                var level=MachineFiles.level(server,dim);
                if(level==null)throw new IllegalArgumentException("找不到该维度");
                next.addProperty("name",name);
                next.addProperty("nameConfirmed",true);
                next.addProperty("dimension",WorldAccess.dimension(level));
                var anchor=form.get("anchor").getAsString().strip();
                if(anchor.isBlank())next.remove("anchorConfirmed");
                else{
                    var pos=position(anchor);
                    if(level.isOutsideBuildHeight(pos)||!level.getWorldBorder().isWithinBounds(pos))
                        throw new IllegalArgumentException("锚点超出世界范围");
                    next.add("anchor",AICraft.JSON.toJsonTree(WorldAccess.coords(pos)));
                    next.addProperty("anchorConfirmed",true);
                }
                if(existing==null&&player.level()==level&&next.has("anchorConfirmed")&&Tools.position(next,"anchor").equals(player.blockPosition()))
                    next.add("walkSeed",AICraft.JSON.toJsonTree(WorldAccess.coords(player.blockPosition())));
                if(existing!=null&&(!dim.equals(string(machine.data,"dimension",""))||!next.get("anchor").equals(machine.data.get("anchor")))){
                    next.remove("walkSeed");next.remove("traders");
                }
                if(!"村民交易所".equals(Warehouse.get(next,"template","")))next.remove("traders");
                next.addProperty("warmup",ticks(form.get("warmup").getAsString(),true));
                next.addProperty("normalTimeout",ticks(form.get("normalTimeout").getAsString(),true));
            }
            case "traders" -> {
                if(!"村民交易所".equals(Warehouse.get(next,"template","")))throw new IllegalArgumentException("请先选择加工机器中的村民交易所");
                var traders=VillagerTrade.scan(player,id);
                if(traders.isEmpty())throw new IllegalArgumentException("在已登记平台附近未找到能触及的成年村民，原记录保留");
                next.add("traders",traders);
            }
            case "platforms" -> {
                var list=next.has(part)?next.getAsJsonArray(part):new JsonArray();
                int i=form.get("index").getAsInt();
                if(i<0||i>list.size())throw new IllegalArgumentException("请重新打开平台");
                if(form.has("remove"))list.remove(i);
                else{
                    var card=form.getAsJsonObject("entry");
                    var level=MachineFiles.level(server,next.get("dimension").getAsString());
                    if(player.level()!=level)throw new IllegalArgumentException("请先进入机器所在维度");
                    var feet=MachineAccess.scan(level,Warehouse.pos(Tools.string(card,"seed",96)),Integer.parseInt(Tools.string(card,"radius",3)));
                    card.add("feet",AICraft.JSON.toJsonTree(feet));
                    if(i==list.size())list.add(card);else list.set(i,card);
                }
                next.add(part,list);
            }
            case "switch" -> {
                var pos=position(Tools.string(form,"pos",96));
                var level=MachineFiles.level(server,next.get("dimension").getAsString());
                var s=WorldAccess.state(level,pos);
                if(s==null||!(s.getBlock() instanceof LeverBlock||s.getBlock() instanceof ButtonBlock))
                    throw new IllegalArgumentException("请选择已加载的拉杆或按钮");
                boolean lever=s.getBlock() instanceof LeverBlock;
                String xyz=Warehouse.xyz(pos);
                boolean inverse=form.has("inverse")&&form.get("inverse").getAsBoolean();
                next.add("on",script(lever?"lever "+(inverse?"off ":"on ")+xyz:"button "+xyz));
                next.add("off",script(lever?"lever "+(inverse?"on ":"off ")+xyz:""));
                next.addProperty("control",lever?"开关控制":"一键启动");
            }
            case "zones","plans" -> {
                var list=next.has(part)?next.getAsJsonArray(part):new JsonArray();
                int i=form.get("index").getAsInt();
                if(i<0||i>list.size())throw new IllegalArgumentException("请重新打开配置");
                if(form.has("remove"))list.remove(i);
                else{
                    var obj=form.getAsJsonObject("entry");
                    if(part.equals("zones")){
                        var z=AICraft.JSON.fromJson(obj,Warehouse.Zone.class);
                        if(!z.item.isBlank()){
                            var ids=new ArrayList<String>();
                            for(var raw:z.item.strip().split("[,，\\s]+")){
                                var term=BoxedItems.term(raw);
                                if(raw.startsWith("满盒")){
                                    z.mode="满盒";
                                    if(z.role.equals("存入"))z.accept="仅标准满盒";
                                    if(z.role.equals("取货"))z.role="满盒取货";
                                }
                                ids.add(knowledge.itemId(term.name()));
                            }
                            z.item=String.join(" ",ids);
                        }
                        z.validate(server);
                        for(int j=0;j<list.size();j++)if(j!=i&&Warehouse.get(list.get(j).getAsJsonObject(),"name","").equals(z.name))throw new IllegalArgumentException("同一机器的区域名称不能重复");
                        boolean changed=true;
                        if(i<list.size()){
                            var old=AICraft.JSON.fromJson(list.get(i),Warehouse.Zone.class);
                            if(z.role.equals(old.role)&&z.dimension.equals(old.dimension)&&z.min().equals(old.min())&&z.max().equals(old.max())&&z.method.equals(old.method)&&z.entityType.equals(old.entityType)){
                                z.mapping=old.mapping;changed=false;
                            }
                        }
                        if((changed||form.has("classify"))&&Set.of("手动散货","自动换盒").contains(z.role))
                            z.mapping=Warehouse.classify(MachineFiles.level(server,z.dimension),z,editing);
                        obj=AICraft.JSON.toJsonTree(z).getAsJsonObject();
                    }else{
                        var plan=AICraft.JSON.fromJson(obj,Warehouse.Plan.class);
                        if(plan.name.isBlank())throw new IllegalArgumentException("请输入方案名称");
                        for(int j=0;j<list.size();j++)if(j!=i&&list.get(j).getAsJsonObject().get("name").getAsString().equals(plan.name))
                            throw new IllegalArgumentException("方案名重复");
                        if(!plan.product.isBlank())plan.product=knowledge.itemId(plan.product);
                        if(!plan.destination.isEmpty()&&(!machines.containsKey(plan.destination)||plan.destination.equals(id)))throw new IllegalArgumentException("目标机器不可用");
                        script(plan.on);script(plan.run);script(plan.off);plan.validateOutcome();
                        obj=AICraft.JSON.toJsonTree(plan).getAsJsonObject();
                    }
                    if(i==list.size())list.add(obj);else list.set(i,obj);
                }
                next.add(part,list);
            }
            case "station" -> {
                var cfg=AICraft.JSON.fromJson(form.get("entry"),AssemblyStation.Config.class);
                var world=MachineFiles.level(server,next.get("dimension").getAsString());
                cfg.validate(world);
                if(!cfg.laneOrder.isBlank()){
                    if(form.has("demoOn")){
                        var on=script(Tools.string(form,"demoOn",12000));var off=script(Tools.string(form,"demoOff",12000));
                        if(on.isEmpty()||off.isEmpty())throw new IllegalArgumentException("示范缺开关流程");
                        next.add("on",on);next.add("off",off);next.addProperty("control","独立启停");
                    }
                    var list=new ArrayList<>(Warehouse.zones(next));var out=cfg.outlet(WorldAccess.dimension(world));
                    list.removeIf(z->z.name.equals(out.name)&&z.role.equals("装盒输出"));
                    if(list.stream().anyMatch(z->z.name.equals(out.name)))throw new IllegalArgumentException("成品出口名称与已有区域重复");
                    list.add(out);next.add("zones",AICraft.JSON.toJsonTree(list));
                }
                next.add("station",AICraft.JSON.toJsonTree(cfg));
            }
            case "on","off" -> {
                var saved=new JsonArray();
                for(String line:form.get("steps").getAsString().lines().toList()){
                    if(!line.isBlank())saved.add(step(line.strip()).text());
                }
                if(saved.size()>MAX_STEPS)throw new IllegalArgumentException("每个流程最多 24 步");
                next.add(part,saved);
                if(part.equals("on")&&saved.size()==1&&next.getAsJsonArray("off").isEmpty()){
                    var only=step(saved.get(0).getAsString());
                    if(only.kind().equals("lever")){
                        next.add("off",script(only.prefix()+"lever "+(only.powered()?"off ":"on ")+Warehouse.xyz(only.pos())));
                        next.addProperty("control","开关控制");
                    }else if(only.kind().equals("button"))next.addProperty("control","一键启动");
                }
                if(!saved.isEmpty()&&(Warehouse.control(next).equals("自动运行")||part.equals("off")&&Warehouse.control(next).equals("一键启动")))
                    next.addProperty("control","独立启停");
            }
            case "supplies","products" -> {
                String mode=Tools.string(form,"mode",16);
                if(mode.equals("none"))next.add(part,com.google.gson.JsonNull.INSTANCE);
                else if(mode.equals("unset"))next.remove(part);
                else{
                    var level=MachineFiles.level(server,Tools.string(form,"dimension",96));
                    if(level==null)throw new IllegalArgumentException("找不到库存维度");
                    String items=form.get("items").getAsString().strip().replace('\n',';');
                    next.add(part,MachineInventory.command(level,knowledge,Tools.string(form,"min",96)+" "+
                            Tools.string(form,"max",96)+(items.isEmpty()?"":" "+items),part.equals("supplies")));
                }
            }
            case "bindings" -> {
                var bindings=SkillBook.object(form,"bindings");
                if(bindings.size()>16)throw new IllegalArgumentException("每台机器最多绑定 16 个检查点");
                for(String checkpoint:bindings.keySet()){
                    checkpoints.definition(checkpoint);
                    if(!Set.of("running","normal","error").contains(bindings.get(checkpoint).getAsString()))
                        throw new IllegalArgumentException("检查点用途无效");
                }
                next.add("checkpoints",bindings.deepCopy());
            }
            default -> throw new IllegalArgumentException("未知机器设置");
        }
        if(part.equals("on")||part.equals("off"))editing.put("steps",next.getAsJsonArray(part).size());
        if(existing==null&&!part.equals("profile"))throw new IllegalArgumentException("请先建立机器档案");
        update(machine,next);
        if (existing==null)machines.put(id,machine);
        resolveDetail(machine,Set.of(part));
    }

    String projectZone(String dim,BlockPos pos,String key) {
        for(var entry:machines.entrySet()){
            var data=entry.getValue().data;
            if(key.equals("supplies")&&data.has("station")&&dim.equals(Warehouse.get(data,"dimension",""))){
                var z=stationInputs.computeIfAbsent(entry.getKey(),k->{
                    var cfg=data.getAsJsonObject("station");var v=new Warehouse.Zone();
                    v.a=Warehouse.get(cfg,"a","");v.b=Warehouse.get(cfg,"b","");v.look=Warehouse.get(cfg,"box","");return v;
                });
                if(!z.look.isBlank()&&Warehouse.pos(z.look).equals(pos))return entry.getKey();
                if(z.has(pos)&&AICraft.JSON.fromJson(data.get("station"),AssemblyStation.Config.class).inputZones(dim).stream().anyMatch(area->area.has(pos)))return entry.getKey();
            }
            for(var z:zones(entry.getKey()))if(!z.role.equals("保护范围")&&z.dimension.equals(dim)&&z.source()==key.equals("products")&&z.has(pos))return entry.getKey();
            if(!hasZone(entry.getValue(),key))continue;
            var zone=entry.getValue().data.getAsJsonObject(key);
            if(!dim.equals(zone.get("dimension").getAsString()))continue;
            var min=Tools.position(zone,"min");var max=Tools.position(zone,"max");
            if(pos.getX()>=min.getX()&&pos.getX()<=max.getX()&&pos.getY()>=min.getY()&&pos.getY()<=max.getY()
                    &&pos.getZ()>=min.getZ()&&pos.getZ()<=max.getZ())return entry.getKey();
        }
        return "";
    }
    Map<String,JsonObject> projectMachines() {
        var result=new LinkedHashMap<String,JsonObject>();
        machines.forEach((id,m)->{
            var data=m.data.deepCopy();
            data.addProperty("feetCount",MachineAccess.feetCount(server,id));
            data.addProperty("availableToStart",m.state().equals("stopped") && !m.externalRunning
                    && !data.has("alert") && missing(m).isEmpty());
            result.put(id,data);
        });
        return result;
    }

    Map<String,String> boundCheckpointSuggestions(String machineId) {
        var machine=match(machineId,machineId);
        if (machine==null) return Map.of();
        var result=checkpoints.suggestions();
        result.keySet().retainAll(machine.bindings().keySet());
        return result;
    }

    boolean respond(ServerPlayer player, String text) {
        var parts = text.strip().replaceFirst("[。！？]+$", "").split("\\s+", 2);
        String action = switch (parts[0]) {
            case "关闭机器", "停机" -> "stop";
            case "忽略故障", "忽略" -> "ignore";
            case "移交故障", "移交" -> "handoff";
            default -> "";
        };
        if (action.isEmpty()) return false;
        var faults = machines.values().stream().filter(machine -> machine.data.has("alert")).toList();
        if (faults.isEmpty()) return false;
        String suffix = parts.length == 2 ? parts[1].strip() : "";
        Machine selected = faults.size() == 1 && (suffix.isBlank() || action.equals("handoff")) ? faults.getFirst() : null;
        for (var machine : faults) {
            String key=suffix.equals(machine.id) || suffix.startsWith(machine.id+" ") ? machine.id : machine.name();
            if (suffix.equals(key) || suffix.startsWith(key+" ")) {
                selected = machine;
                suffix = suffix.substring(key.length()).strip();
                break;
            }
        }
        if (selected == null) {
            if (action.equals("stop") && !suffix.isBlank()) return false;
            throw new IllegalArgumentException("请在故障处理动作后写机器 ID。");
        }
        AICraft.reply(player,AICraft.JSON.toJson(acknowledge(selected, action + (suffix.isBlank() ? "" : " " + suffix))));
        return true;
    }

    Work.Receipt ask(String id,String field) {
        var machine=require(id);
        if (!Set.of("supplies","products").contains(field)) throw new IllegalArgumentException("可询问 supplies 或 products。");
        if (machine.data.has(field)) return Work.Receipt.verified(Map.of("id",machine.id,"configured",true,"field",field,
                "value",machine.data.get(field)));
        String subject=field.equals("supplies") ? "消耗品补充" : "产物收集";
        String question=machine.name()+" 的"+subject+"区域在哪？请给两个角点坐标"+(field.equals("supplies")?"、消耗品名和最低数量":"")
                +"，没有就回复 @无。";
        var detail=AICraft.JSON.toJsonTree(Map.of("id",machine.id,"field",field)).getAsJsonObject();
        saveDetail(detail);
        return Work.Receipt.partial("MACHINE_DETAIL_REQUESTED",Map.of("id",machine.id,"question",question));
    }

    private void saveDetail(JsonObject detail) {
        MachineFiles.write(directory.resolve("pending-detail.json"),detail);
        pendingDetail=detail;
    }

    private void clearDetail() { saveDetail(new JsonObject()); }

    private void resolveDetail(Machine machine,Set<String> fields) {
        if (machine.id.equals(string(pendingDetail,"id","")) && fields.contains(string(pendingDetail,"field",""))) clearDetail();
    }

    private Machine fresh(ServerPlayer player, String id) {
        if (machines.size() >= 64) throw new IllegalArgumentException("存档已经达到 64 台机器。");
        var data = new JsonObject();
        data.addProperty("name", id);
        data.addProperty("dimension", WorldAccess.dimension(player.level()));
        data.add("anchor", AICraft.JSON.toJsonTree(WorldAccess.coords(player.blockPosition())));
        data.add("on", new JsonArray());
        data.add("off", new JsonArray());
        data.add("checkpoints", new JsonObject());
        data.addProperty("warmup", 100);
        data.addProperty("revision", 1);
        data.addProperty("state", "stopped");
        return new Machine(id, data);
    }

    private Object change(ServerPlayer player, Machine machine, String input) {
        var options = input.strip().split("\\s+", 2);
        String value = options.length == 2 ? options[1] : "";
        var next = machine.data.deepCopy();
        switch (options[0]) {
            case "name" -> {
                String name=machineName(value);
                var existing=match("",name);
                if (existing!=null && existing!=machine) throw new IllegalArgumentException("这个中文名已注册为 "+existing.id);
                next.addProperty("name", name);
                next.addProperty("nameConfirmed", true);
            }
            case "anchor" -> {
                next.remove("walkSeed");
                next.add("anchor", AICraft.JSON.toJsonTree(WorldAccess.coords(position(value))));
                next.addProperty("dimension", WorldAccess.dimension(player.level()));
                next.addProperty("anchorConfirmed", true);
            }
            case "delay" -> next.addProperty("warmup", ticks(value, true));
            case "dimension" -> {
                var level=MachineFiles.level(server,value.strip());
                if (level==null) throw new IllegalArgumentException("机器维度不可用。");
                next.addProperty("dimension",WorldAccess.dimension(level));
            }
            case "normal_timeout" -> next.addProperty("normalTimeout", ticks(value, true));
            case "supplies", "products" -> {
                if (emptyZone(value)) next.add(options[0],com.google.gson.JsonNull.INSTANCE);
                else next.add(options[0],MachineInventory.command(player.level(),knowledge,value,options[0].equals("supplies")));
            }
            case "on", "off" -> {
                if (value.equals("clear")) next.add(options[0], new JsonArray());
                else if (value.startsWith("add ")) {
                    var steps = next.getAsJsonArray(options[0]);
                    if (steps.size() >= MAX_STEPS) throw new IllegalArgumentException("每个流程最多 24 步。");
                    steps.add(step(value.substring(4)).text());
                } else throw new IllegalArgumentException("流程用 on|off add <步骤> 或 on|off clear。");
            }
            case "checkpoint" -> {
                var tokens = value.split("\\s+");
                var bindings = next.getAsJsonObject("checkpoints");
                if (tokens.length == 3 && tokens[0].equals("add") && Set.of("running","normal", "error").contains(tokens[1])) {
                    String id = MachineFiles.id(tokens[2]);
                    checkpoints.definition(id);
                    if (!bindings.has(id) && bindings.size() >= 16) throw new IllegalArgumentException("每台机器最多 16 个检查点。");
                    bindings.addProperty(id, tokens[1]);
                } else if (tokens.length == 2 && tokens[0].equals("remove")) bindings.remove(MachineFiles.id(tokens[1]));
                else throw new IllegalArgumentException("用法 checkpoint add running|normal|error <id> 或 checkpoint remove <id>。");
            }
            default -> throw new IllegalArgumentException("可设置 name、on、off、dimension、checkpoint、supplies、products、delay、normal_timeout。");
        }
        update(machine, next);
        resolveDetail(machine,Set.of(options[0]));
        return status(machine);
    }

    private static boolean emptyZone(String value) { return value.equals("无") || value.equalsIgnoreCase("none"); }

    private Map<String,Object> stock(Machine machine) {
        var result=new LinkedHashMap<String,Object>();
        result.put("id",machine.id);
        var details=new ArrayList<Object>();
        for(var z:zones(machine.id)){
            if(z.role.equals("保护范围"))continue;
            var entry=new LinkedHashMap<String,Object>();
            entry.put("name",z.name);entry.put("role",z.role);entry.put("dimension",z.dimension);entry.put("a",z.a);entry.put("b",z.b);
            entry.put("method",z.method);entry.put("accept",z.accept);entry.put("entityType",z.entityType);
            entry.put("item",z.item);entry.put("mode",z.mode);
            if(z.role.equals("运行补充")){entry.put("minimum",z.minimum);entry.put("target",z.target);}
            try{
                var counts=new LinkedHashMap<String,Integer>();
                var bins=Warehouse.scan(MachineFiles.level(server,z.dimension),z,true);
                for(var bin:bins)for(int i=0;i<bin.c().getContainerSize();i++){
                    var stack=bin.c().getItem(i);if(stack.isEmpty())continue;
                    var box=BoxedItems.contents(stack);
                    counts.merge(box!=null&&box.full()?"满盒 "+box.item():WorldAccess.item(stack),stack.getCount(),Integer::sum);
                }
                entry.put("containers",bins.size());entry.put("counts",counts);
            }catch(IllegalArgumentException ex){entry.put("unavailable",ex.getMessage());}
            details.add(entry);
        }
        result.put("zones",details);
        for (String zone : List.of("supplies","products")) {
            result.put(zone,hasZone(machine,zone) ? MachineInventory.read(server,machine.data.getAsJsonObject(zone))
                    : machine.data.has(zone) ? "none" : "unspecified");
        }
        return result;
    }

    private static boolean hasZone(Machine machine,String name) {
        return machine.data.has(name) && machine.data.get(name).isJsonObject();
    }

    private void update(Machine machine, JsonObject next) {
        next.addProperty("revision", machine.data.get("revision").getAsInt() + 1);
        if (machine.data.has("run") && !machine.data.has("shutdownPlan")) {
            next.add("shutdownPlan", machine.data.getAsJsonArray("off").deepCopy());
        }
        MachineFiles.write(path(machine.id), next);
        zoneCache.remove(machine.id);stationInputs.remove(machine.id);
        machine.data = next;
        MachineAccess.register(server,machine.id,next);
    }

    Work operation(String id, String operation, String task, boolean canStopFault) {
        return operation(id,operation,task,canStopFault,"");
    }
    Work operation(String id,String operation,String task,boolean canStopFault,String plan) {
        var machine = require(id);
        if (operation.equals("stop") && machine.data.has("alert") && !canStopFault) {
            return Work.immediate(() -> Work.Receipt.blocked("FAULT_REQUIRES_PLAYER_DECISION", status(machine)));
        }
        return new Work() {
            private String run;
            private JsonObject before;
            private final int revisionAtStart=revision(machine.id);
            private Work walk;
            private int feedIndex,alignmentTicks,observedTicks;
            private Warehouse.Plan outcome;
            private Work feed;
            @Override public void cancel(){
                if(walk!=null)walk.cancel();
                if(alignmentTicks>0&&body.get()!=null&&body.get().online())body.get().stop();
                if(feed!=null)feed.cancel();
                if(machines.get(machine.id)!=machine)return;
                if(run!=null&&run.equals(string(machine.data,"run",""))&&machine.transitioning()&&!machine.remoteRun){
                    int i=stepIndex(machine);
                    boolean changed=machine.data.has("pendingStep");
                    for(int j=0;j<i;j++)if(!machine.data.getAsJsonArray("runSteps").get(j).getAsString().startsWith("wait "))changed=true;
                    if(!changed&&before!=null&&revisionAtStart==revision(machine.id)){
                        machine.data=before;machine.readyStep=-1;commit(machine);
                        event(machine,"approach_cancelled",Map.of("step",i,"operation",operation));
                    }else{machine.state("unknown");alarm(machine,"ON_SITE_INTERRUPTED",Map.of("step",i));}
                }
            }
            @Override public Receipt tick() {
                if(machines.get(machine.id)!=machine)return Receipt.blocked("机器档案已删除");
                if(run==null&&operation.equals("start")&&(machine.externalRunning||!machine.state().equals("stopped"))
                        &&!java.util.Objects.equals(task,string(machine.data,"task","")))return Receipt.blocked("机器正在由其他任务或玩家使用",status(machine));
                if(run==null&&operation.equals("stop")&&(task!=null&&task.startsWith("assembly-"))&&!task.equals(string(machine.data,"task","")))
                    return Receipt.blocked("合成站任务已变化",status(machine));
                if (operation.equals("start") && machine.externalRunning && !machine.transitioning()
                        && !machine.state().equals("running")) return Receipt.verified(status(machine));
                if (run == null) {
                    if(revisionAtStart!=revision(machine.id))return Receipt.blocked("机器配置已更新，请重新下达任务");
                    var b=body.get();
                    if(b==null||!b.online())return Receipt.blocked("机器人未上线");
                    if(operation.equals("start")&&(machine.data.has("alert")||!missing(machine).isEmpty()||
                        machine.data.has("station")&&(task==null||!task.startsWith("assembly-"))||
                        !plan.isBlank()&&Warehouse.plans(machine.data).stream().noneMatch(p->plan.equals(p.name))))
                        return Receipt.blocked("请先检查告警、开机流程和方案，合成站须从合成任务启动",status(machine));
                    if(operation.equals("start")&&desk!=null&&machine.state().equals("stopped")){
                        if(feed!=null){
                            var result=feed.tick();if(result==null)return null;
                            feed.cancel();feed=null;
                            if(!result.state().equals("verified"))return result;
                        }
                        var items=zones(machine.id).stream().filter(z->z.role.equals("运行补充")&&z.target>0&&z.minimum>0)
                            .flatMap(z->java.util.Arrays.stream(z.item.split(" ")).map(item->Map.entry(z,item))).toList();
                        while(feedIndex<items.size()){
                            var entry=items.get(feedIndex++);var z=entry.getKey();var item=entry.getValue();
                            var level=MachineFiles.level(server,z.dimension);
                            boolean loaded=WorldAccess.state(level,z.min())!=null;
                            if(loaded&&MachineFeed.stock(Warehouse.scan(level,z,true),AssemblyStation.stack(item),z.mode.equals("满盒"))>=z.minimum)continue;
                            var args=new JsonObject();args.addProperty("zone",z.name);args.addProperty("item",item);args.addProperty("id",machine.id);args.addProperty("automatic",true);
                            feed=new MachineFeed(desk,b,args);return null;
                        }
                    }
                    MachineAccess.refresh(server,machine.id,machine.data);
                    before=machine.data.deepCopy();
                    if(operation.equals("start")&&!plan.isBlank()){
                        outcome=Warehouse.plans(machine.data).stream().filter(p->p.name.equals(plan)&&!"运行".equals(p.outcome)).findFirst().orElse(null);
                        if(outcome!=null)outcome.validateOutcome();
                    }
                    try { run = begin(machine, operation, task,plan); }
                    catch (SupplyUnavailable shortage) { return Receipt.blocked(shortage.code,shortage.report); }
                }
                if (!run.equals(string(machine.data, "run", ""))) return Receipt.partial("MACHINE_RUN_SUPERSEDED", status(machine));
                if(machine.transitioning()&&!machine.remoteRun){
                    int i=stepIndex(machine);var steps=machine.data.getAsJsonArray("runSteps");
                    if(i>=steps.size()||tick<machine.due)return null;
                    var action=step(steps.get(i).getAsString());var p=action.pos();
                    if(p==null)return null;
                    var b=body.get();
                    if(b==null||!b.online()){cancel();return Receipt.partial("机器人离线",status(machine));}
                    var actor=b.player();
                    if(!WorldAccess.dimension(actor.level()).equals(string(machine.data,"runDimension",""))){
                        cancel();return Receipt.partial("需先抵达机器维度",status(machine));
                    }
                    if(action.kind().equals("walk")){
                        if(!RecordedWalk.valid(actor.level(),action)){cancel();return Receipt.blocked("路径触发点已改变");}
                        if(actor.blockPosition().equals(p)&&actor.onGround()){
                            if(walk!=null){walk.cancel();walk=null;}
                            machine.readyStep=i;
                        }else{
                            if(walk==null)walk=new RecordedWalk(b,action);
                            var stepResult=walk.tick();
                            if(stepResult!=null){
                                walk.cancel();walk=null;
                                if(!stepResult.state().equals("verified")){cancel();return stepResult;}
                            }
                        }
                        return null;
                    }
                    var hit=WorldAccess.contact(actor,actor.getEyePosition(),p,null);
                    var pose=action.pose();
                    if(pose!=null&&actor.blockPosition().equals(BlockPos.containing(pose.feet()))){
                        if(walk!=null){walk.cancel();walk=null;}
                        if(!MachineAccess.stance(actor.level(),actor.blockPosition(),p)||++alignmentTicks>50){
                            cancel();return Receipt.blocked("录制站位无效或无法对齐",Map.of("expected",pose.feet().toString(),"actual",actor.position().toString()));
                        }
                        if(!pose.align(b))return null;
                        if(!action.contact(actor)){cancel();return Receipt.blocked("录制站位无法触及指定目标",status(machine));}
                        alignmentTicks=0;
                    }
                    if(pose!=null&&!pose.reached(actor)||!action.contact(actor)||!MachineAccess.stance(actor.level(),actor.blockPosition(),p)){
                        if (machine.data.has("station")&&operation.equals("start")&&Warehouse.get(machine.data.getAsJsonObject("station"),"tablePose","").isEmpty()){
                            cancel();return Receipt.partial("合成站站位无法触及开关",status(machine));
                        }
                        if(walk==null){
                            trace("approach",Map.of("id",machine.id,"step",i,"feet",WorldAccess.coords(actor.blockPosition()),
                                "target",WorldAccess.coords(p),"contact",hit!=null,"stance",MachineAccess.stance(actor.level(),actor.blockPosition(),p)));
                            walk=pose==null?MachineAccess.approach(b,p):new Navigation(b,BlockPos.containing(pose.feet()),Navigation.Mode.FEET,null).traversalOnly();
                        }
                        var result=walk.tick();if(result==null)return null;
                        walk.cancel();walk=null;
                        if(!result.state().equals("verified")){trace("approach.failed",Map.of("id",machine.id,"result",result));cancel();return result;}
                        return null;
                    }
                    if(walk!=null){walk.cancel();walk=null;}
                    b.lookAt(hit==null?Vec3.atCenterOf(p):hit.getLocation());machine.readyStep=i;
                }
                if (machine.transitioning()) return null;
                boolean completed = operation.equals("start") ? machine.state().equals("running") : machine.state().equals("stopped");
                if(completed&&outcome!=null){
                    var operator=body.get();
                    if(operator==null||!operator.online())return Receipt.partial("OPERATOR_UNAVAILABLE",status(machine));
                    int value=outcome.observed(operator.player());
                    var evidence=Map.of("machine",machine.id,"plan",plan,"outcome",outcome.outcome,
                            "threshold",outcome.threshold,"observed",value,"elapsedTicks",observedTicks,"state",machine.state());
                    if(value>=outcome.threshold)return Receipt.verified(evidence);
                    if(++observedTicks>outcome.waitSeconds*20)return Receipt.partial("OUTCOME_TIMEOUT_MACHINE_RUNNING",evidence);
                    return null;
                }
                return completed ? Receipt.verified(status(machine)) : Receipt.partial("MACHINE_OPERATION_UNCONFIRMED", status(machine));
            }
            @Override public boolean yieldForDefense() { return true; }
            @Override public boolean allowsTransit(String dimension) { return true; }
        };
    }

    private String begin(Machine machine,String operation,String task){
        if(!remote(machine.data))throw new IllegalArgumentException("远程控制已关闭，请让机器人到现场操作");
        if(machine.transitioning()&&!machine.remoteRun)throw new IllegalArgumentException("机器人正在执行现场操作");
        var steps=machine.data.getAsJsonArray(operation.equals("start")?"on":machine.data.has("shutdownPlan")?"shutdownPlan":"off");
        for(var el:steps)if(el.getAsString().startsWith("pose ")||Set.of("left","right","entity","walk").contains(step(el.getAsString()).kind()))throw new IllegalArgumentException("点击动作需要机器人到场");
        var run=begin(machine,operation,task,"");
        machine.remoteRun=true;return run;
    }
    private String begin(Machine machine, String operation, String task,String choice) {
        if (!operation.equals("start") && !operation.equals("stop")) throw new IllegalArgumentException("机器动作应为 start 或 stop。");
        boolean starting = operation.equals("start");
        if(starting&&machine.data.has("station")&&!(task!=null&&task.startsWith("assembly-")))
            throw new IllegalArgumentException("请通过合成站作业启动，需先核验站位、工作台和物资");
        if (starting && machine.externalRunning && !machine.transitioning()) return string(machine.data,"run","");
        if ((starting && Set.of("starting", "running").contains(machine.state())) ||
                (!starting && (machine.state().equals("stopping") || machine.state().equals("stopped") && !machine.externalRunning)
                        && machine.data.has("run"))) {
            return string(machine.data, "run", "");
        }
        if (starting && (!machine.state().equals("stopped") || machine.data.has("alert"))) {
            throw new IllegalArgumentException("机器状态需要先处理或确认停机。");
        }
        Warehouse.Plan selected=null;
        if(starting&&!choice.isBlank())selected=Warehouse.plans(machine.data).stream().filter(p->choice.equals(p.name)).findFirst().orElseThrow(()->new IllegalArgumentException("未找到该生产方案"));
        boolean demonstrated=machine.data.has("station")&&!Warehouse.get(machine.data.getAsJsonObject("station"),"laneOrder","").isBlank();
        if(demonstrated&&selected!=null&&(!selected.on.isBlank()||!selected.off.isBlank()||!selected.run.isBlank()))
            throw new IllegalArgumentException("方案含独立控制步骤，请使用合成站的示范开关流程");
        String control=demonstrated?"独立启停":selected==null?Warehouse.control(machine.data):selected.control;
        if(starting&&control.equals("玩家操作"))throw new IllegalArgumentException("该方案需玩家接手");
        if(starting)verifyInputs(machine.id);
        if (starting && !missing(machine).isEmpty()) throw new IllegalArgumentException("机器仍是草稿，缺少 " + String.join("、",missing(machine)));
        if (starting && hasZone(machine,"supplies")) {
            var stock=MachineInventory.read(server,machine.data.getAsJsonObject("supplies"));
            if (!stock.ready()) throw new SupplyUnavailable(stock);
        }
        var level = MachineFiles.level(server, string(machine.data, starting ? "dimension" : "runDimension",
                machine.data.get("dimension").getAsString()));
        if (level == null) throw new IllegalArgumentException("机器维度不可用。");
        var steps = machine.data.getAsJsonArray(starting ? "on" : machine.data.has("shutdownPlan") ? "shutdownPlan" : "off");
        var shutdown=machine.data.getAsJsonArray("off").deepCopy();
        if(starting){
            steps=steps.deepCopy();
            if(selected!=null){
                if(!selected.on.isBlank())steps=script(selected.on);
                if(!selected.off.isBlank())shutdown=script(selected.off);
                steps.addAll(script(selected.run));
            }
            if(control.equals("一键启动")||control.equals("自动运行"))shutdown=new JsonArray();
            if(control.equals("自动运行"))steps=new JsonArray();
            if(steps.isEmpty()&&!control.equals("自动运行"))throw new IllegalArgumentException("请配置该方案的开机步骤");
            if(shutdown.isEmpty()&&!List.of("自动运行","一键启动").contains(control))throw new IllegalArgumentException("请配置关机步骤");
        }else if(steps.isEmpty()&&!machine.data.has("shutdownPlan"))throw new IllegalArgumentException("尚未设置关机步骤");
        for (var raw : steps) step(raw.getAsString());
        String run = java.util.UUID.randomUUID().toString();
        if (starting) {
            var rules = new JsonObject();
            machine.bindings().entrySet().forEach(binding -> {
                var rule = checkpoints.definition(binding.getKey());
                rule.addProperty("polarity", binding.getValue().getAsString());
                rules.add(binding.getKey(), rule);
            });
            machine.data.add("watchRules", rules);
            machine.data.add("shutdownPlan",shutdown);
            machine.data.addProperty("activePlan",choice);
            machine.data.addProperty("activeControl",control);
            machine.data.addProperty("runDimension", WorldAccess.dimension(level));
            if (machine.data.has("anchorConfirmed")) machine.data.add("runAnchor",machine.data.getAsJsonArray("anchor").deepCopy());
            else machine.data.remove("runAnchor");
            machine.data.addProperty("runWarmup", machine.data.get("warmup").getAsInt());
            machine.data.addProperty("runNormalTimeout", integer(machine.data, "normalTimeout", 0));
        }
        machine.data.addProperty("run", run);
        machine.data.addProperty("runRevision", machine.data.get("revision").getAsInt());
        if (task != null) machine.data.addProperty("task", task);
        else machine.data.remove("task");
        machine.data.add("runSteps", steps.deepCopy());
        machine.data.addProperty("index", 0);
        machine.data.remove("pendingStep");
        machine.remoteRun=false;machine.readyStep=-1;
        machine.state(starting ? "starting" : "stopping");
        machine.due = tick;
        machine.lastStepTick = tick;
        machine.commandDue = tick;
        machine.waitDeadline = 0;
        machine.monitoringSince = -1;
        machine.normalMissingSince = -1;
        machine.watches.clear();
        machine.externalRunning=false;
        machine.seenRunningMarker=false;
        machine.verified = false;
        commit(machine);
        event(machine, starting ? "start" : "stop", Map.of("run", run));
        return run;
    }

    void cancelTask(String task) {
        for (var machine : machines.values()) {
            if (!task.equals(string(machine.data, "task", "")) || !Set.of("starting", "running", "unknown").contains(machine.state())) continue;
            try { begin(machine, "stop", null); }
            catch (IllegalArgumentException failure) {
                machine.state("unknown");
                alarm(machine, "STOP_UNAVAILABLE", Map.of("reason", failure.getMessage()));
            }
        }
    }

    void tick() {
        tick++;
        checkpoints.tick(tick);
        for (var machine : machines.values()) {
            try {
                if(tick%40==1){
                    int count=MachineAccess.refresh(server,machine.id,machine.data);
                    if(count>0)trace("platform.loaded",Map.of("id",machine.id,"feetCount",count));
                }
                if (machine.transitioning() && tick >= machine.due) execute(machine);
                if (machine.state().equals("running")) monitor(machine);
                else if (!machine.transitioning()) monitorExternal(machine);
                remind(machine);
            } catch (RuntimeException failure) {
                AICraft.LOG.warn("event=machine_tick_failed machine={}", machine.id, failure);
                machine.state("unknown");
                try { alarm(machine, "MACHINE_RUNTIME_FAILED", Map.of("reason", String.valueOf(failure.getMessage()))); }
                catch (RuntimeException storageFailure) { AICraft.LOG.error("event=machine_alarm_save_failed machine={}", machine.id, storageFailure); }
            }
        }
        SessionFeed.machines(machines.values().stream().filter(machine -> !machine.state().equals("stopped")
                        || machine.externalRunning || machine.data.has("alert"))
                .map(machine -> new SessionFeed.Machine(machine.id, machine.name(), visibleState(machine), machine.verified, machine.data.has("alert"))).toList(),
                checkpoints.pinned());
    }

    private void execute(Machine machine) {
        int index = stepIndex(machine);
        var steps = machine.data.getAsJsonArray("runSteps");
        if (index >= steps.size()) {
            boolean started = machine.state().equals("starting");
            machine.state(started ? "running" : "stopped");
            machine.data.remove("pendingStep");
            machine.data.remove("runSteps");
            if (!started) {
                machine.data.remove("task");
                machine.data.remove("watchRules");
                machine.data.remove("shutdownPlan");machine.data.remove("activePlan");machine.data.remove("activeControl");
                machine.data.remove("alert");
                machine.data.remove("ignored");
                machine.passiveResumeAt=tick+200;
            } else machine.due = machine.lastStepTick + integer(machine.data, "runWarmup", 100);
            commit(machine);
            event(machine, started ? "started" : "stopped", Map.of("steps", index));
            return;
        }
        var action = step(steps.get(index).getAsString());
        if (action.kind().equals("wait")) {
            trace("wait",Map.of("id",machine.id,"step",index,"ticks",action.waitTicks()));
            machine.due = machine.lastStepTick + action.waitTicks();
            advance(machine, index, machine.due);
            return;
        }
        if (action.kind().equals("command") && tick < machine.commandDue) {
            machine.due = machine.commandDue;
            return;
        }
        var world = MachineFiles.level(server, string(machine.data, "runDimension", machine.data.get("dimension").getAsString()));
        ServerPlayer operator=null;
        if(!machine.remoteRun&&body.get()!=null&&body.get().landing())return;
        if(action.kind().equals("command")&&!machine.remoteRun&&body.get()!=null&&body.get().online())operator=body.get().player();
        if (action.pos()!=null&&!machine.remoteRun){
            if(tick-Math.max(machine.due,machine.lastStepTick)>3600){
                if(index==0&&!machine.data.has("pendingStep")){
                    machine.state(machine.state().equals("starting")?"stopped":"unknown");
                    machine.data.remove("runSteps");machine.readyStep=-1;
                    commit(machine);event(machine,"approach_timeout",Map.of("step",index));return;
                }
                throw new IllegalStateException("等待机器人到场超时");
            }
            if(machine.readyStep!=index)return;
            var b=body.get();if(b==null||!b.online())throw new IllegalStateException("操作员已离线");
            machine.readyStep=-1;
            operator=b.player();
            if(action.kind().equals("walk")){
                if(operator.level()!=world||!operator.blockPosition().equals(action.pos())||!operator.onGround())return;
            }else if(operator.level()!=world||!world.mayInteract(operator,action.pos())||!operator.isWithinBlockInteractionRange(action.pos(),0)
                ||!MachineAccess.stance(world,operator.blockPosition(),action.pos())||!action.contact(operator))return;
        }
        if (world == null || action.pos() != null && WorldAccess.state(world, action.pos()) == null) {
            if (machine.waitDeadline == 0) machine.waitDeadline = tick + 200;
            if (tick < machine.waitDeadline) return;
            throw new IllegalStateException("控制点区块不可用。");
        }
        machine.data.addProperty("pendingStep", index);
        commit(machine);
        applyStep(world,operator,action,machine.data.has("runAnchor")?Tools.position(machine.data,"runAnchor"):null);
        if(action.kind().equals("command"))machine.commandDue=tick+20;
        event(machine,"step",Map.of("index",index,"kind",action.kind(),"target",action.pos()==null?"":Warehouse.xyz(action.pos()),
            "feet",operator==null?"":Warehouse.xyz(operator.blockPosition()),"run",string(machine.data,"run","")));
        advance(machine, index, tick);
    }

    void applyStep(ServerLevel world,ServerPlayer operator,Step action,BlockPos anchor){
        var pose=action.pose();
        boolean sneaking=operator!=null&&operator.isShiftKeyDown();
        if(pose!=null&&operator==null)throw new IllegalStateException("需要到场执行精确操作");
        try{
        if(pose!=null){
            pose.aim(operator);
            if(!action.kind().equals("entity")&&(!(operator.pick(operator.blockInteractionRange(),1,false) instanceof net.minecraft.world.phys.BlockHitResult hit)
                    ||hit.getType()!=net.minecraft.world.phys.HitResult.Type.BLOCK||!hit.getBlockPos().equals(action.pos())))throw new IllegalStateException("精确视线未命中目标，请检查站位和遮挡");
        }
        switch (action.kind()) {
            case "walk" -> {
                if(operator==null||!operator.blockPosition().equals(action.pos())||!RecordedWalk.valid(world,action))
                    throw new IllegalStateException("路径触发点已失效");
            }
            case "entity" -> {
                var a=action.raw().split(" ");
                var e=world.getEntity(java.util.UUID.fromString(a[2]));
                if(operator==null||!action.contact(operator)||!net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equals(a[1]))
                    throw new IllegalStateException("指定实体已移动或更换");
                if(!operator.getMainHandItem().isEmpty())throw new IllegalStateException("此实体操作需要空手");
                if(!operator.interactOn(e,net.minecraft.world.InteractionHand.MAIN_HAND,new Vec3(Double.parseDouble(a[3]),Double.parseDouble(a[4]),Double.parseDouble(a[5]))).consumesAction())
                    throw new IllegalStateException("实体未接受操作");
            }
            case "command" -> {
                runCommand(world, anchor, action.command(),operator);
            }
            case "lever","toggle" -> {
                var state = WorldAccess.state(world, action.pos());
                if (!(state.getBlock() instanceof LeverBlock lever)) throw new IllegalStateException("控制点已不是拉杆。");
                boolean desired=action.kind().equals("toggle")?!state.getValue(BlockStateProperties.POWERED):action.powered();
                if (state.getValue(BlockStateProperties.POWERED) != desired) lever.pull(state, world, action.pos(), operator);
                var verified = WorldAccess.state(world, action.pos());
                if (verified == null || !verified.hasProperty(BlockStateProperties.POWERED)
                        || verified.getValue(BlockStateProperties.POWERED) != desired) throw new IllegalStateException("拉杆状态未确认。");
            }
            case "button" -> {
                var state = WorldAccess.state(world, action.pos());
                if (!(state.getBlock() instanceof ButtonBlock button)) throw new IllegalStateException("控制点已不是按钮。");
                if (state.getValue(BlockStateProperties.POWERED)) throw new IllegalStateException("按钮已激活，无法确认本次按压。");
                button.press(state, world, action.pos(), operator);
                var verified = WorldAccess.state(world, action.pos());
                if (verified == null || !verified.hasProperty(BlockStateProperties.POWERED)
                        || !verified.getValue(BlockStateProperties.POWERED)) throw new IllegalStateException("按钮状态未确认。");
            }
            case "left","right" -> {
                var p=action.pos();var state=WorldAccess.state(world,p);
                var fields=action.raw().split("\\s+");
                if(operator==null)throw new IllegalStateException("点击动作需要机器人到场");
                if(state==null||!WorldAccess.id(state).equals(fields[1])||world.getBlockEntity(p) instanceof net.minecraft.world.Container)
                    throw new IllegalStateException("目标方块已变化或属于容器");
                var face=net.minecraft.core.Direction.byName(fields[2]);
                if(pose!=null&&((net.minecraft.world.phys.BlockHitResult)operator.pick(operator.blockInteractionRange(),1,false)).getDirection()!=face)
                    throw new IllegalStateException("精确视线命中面发生变化");
                if(action.kind().equals("left"))state.attack(world,p,operator);
                else{
                    var hit=new net.minecraft.world.phys.BlockHitResult(Vec3.atCenterOf(p).relative(face,.5),face,p,false);
                    if(pose!=null)hit=(net.minecraft.world.phys.BlockHitResult)operator.pick(operator.blockInteractionRange(),1,false);
                    if(!state.useWithoutItem(world,operator,hit).consumesAction())throw new IllegalStateException("方块未接受空手交互");
                }
            }
            default -> throw new IllegalStateException("未知机器动作。");
        }
        }finally{if(pose!=null)operator.setShiftKeyDown(sneaking);}
    }

    private void advance(Machine machine, int index, long finished) {
        machine.data.addProperty("index", index + 1);
        machine.data.remove("pendingStep");
        machine.waitDeadline = 0;
        machine.lastStepTick = finished;
        commit(machine);
    }

    private void runCommand(ServerLevel world, BlockPos anchor, String command,ServerPlayer actor) {
        var result = new boolean[1];
        var origin=server.createCommandSourceStack().withLevel(world);
        if(actor!=null)origin=origin.withEntity(actor);
        if (anchor!=null) origin=origin.withPosition(Vec3.atBottomCenterOf(anchor));
        var source = origin.withSuppressedOutput()
                .withCallback((success, value) -> result[0] = success&&value>0);
        String raw = command.substring(1);
        var parsed = server.getCommands().getDispatcher().parse(raw, source);
        try { Commands.validateParseResults(parsed); }
        catch (CommandSyntaxException invalid) {
            throw new IllegalStateException("假人命令无法执行，请核对 Carpet 命令和权限。", invalid);
        }
        server.getCommands().performCommand(parsed, raw);
        if (!result[0]) throw new IllegalStateException("假人命令未返回成功。");
    }

    private static final class SupplyUnavailable extends IllegalArgumentException {
        final String code;
        final Map<String,Object> report;
        SupplyUnavailable(MachineInventory.Report stock) {
            super((stock.complete() ? "开机前确认消耗品不足 " : "补充区域未完整加载，暂无法确认消耗品 ")
                    + stock.requirements().stream().filter(row -> !row.enough()).toList());
            code=stock.complete() ? "MACHINE_SUPPLIES_SHORT" : "MACHINE_SUPPLIES_UNCONFIRMED";
            report=Map.of("inventory",stock,"reason",getMessage());
        }
    }

    private void monitor(Machine machine) {
        if (!machine.data.has("watchRules") || tick < machine.due) return;
        var rules = machine.data.getAsJsonObject("watchRules");
        if (machine.monitoringSince < 0) {
            machine.monitoringSince = tick;
            rules.entrySet().forEach(entry -> machine.watches.put(entry.getKey(), checkpoints.watch(entry.getValue().getAsJsonObject())));
        }
        boolean normals = false;
        boolean allNormal = true;
        boolean covered = true;
        boolean markers=false, markerActive=false, markerCovered=true;
        String fault = "";
        for (var entry : machine.watches.entrySet()) {
            var watch = entry.getValue();
            watch.tick(tick);
            String polarity=rules.getAsJsonObject(entry.getKey()).get("polarity").getAsString();
            if (polarity.equals("running")) {
                markers=true;
                markerActive|=watch.active();
                markerCovered&=watch.known();
            } else if (polarity.equals("normal")) {
                normals = true;
                allNormal &= watch.active();
                covered &= watch.known();
            } else if (watch.active() && fault.isEmpty()) fault = entry.getKey();
        }
        machine.seenRunningMarker|=markerActive;
        if (markers && markerCovered && !markerActive && machine.seenRunningMarker) {
            machine.state("stopped");
            machine.verified=false;
            machine.passiveResumeAt=tick+20;
            commit(machine);
            event(machine,"observed_stop",Map.of());
            return;
        }
        machine.verified = normals && allNormal && fault.isEmpty();
        int deadline = integer(machine.data, "runNormalTimeout", 0);
        if (!normals || !covered || allNormal) machine.normalMissingSince = -1;
        else if (machine.normalMissingSince < 0) machine.normalMissingSince = tick;
        if (fault.isEmpty() && deadline > 0 && machine.normalMissingSince >= 0 && tick - machine.normalMissingSince >= deadline) {
            fault = "NORMAL_TIMEOUT";
        }
        if (!fault.isEmpty() && !fault.equals(string(machine.data, "ignored", ""))) {
            var watch = machine.watches.get(fault);
            alarm(machine, fault, watch == null ? Map.of() : watch.snapshot());
        }
        if (fault.isEmpty() && machine.data.has("ignored")) {
            machine.data.remove("ignored");
            commit(machine);
        }
    }

    private void monitorExternal(Machine machine) {
        if (tick<machine.passiveResumeAt || machine.bindings().isEmpty()) {
            machine.externalRunning=false;
            machine.verified=false;
            return;
        }
        boolean marker=false, activeMarker=false, normals=false, activeNormal=false, allNormal=true;
        String fault="";
        for (var entry : machine.bindings().entrySet()) {
            var watch=checkpoints.live(entry.getKey());
            boolean active=watch!=null && watch.active();
            switch (entry.getValue().getAsString()) {
                case "running" -> { marker=true; activeMarker|=active; }
                case "normal" -> { normals=true; activeNormal|=active; allNormal&=active; }
                case "error" -> { if (active && fault.isEmpty()) fault=entry.getKey(); }
                default -> { }
            }
        }
        machine.externalRunning=marker ? activeMarker : activeNormal;
        machine.verified=machine.externalRunning && normals && allNormal && fault.isEmpty();
        if (machine.externalRunning && !fault.isEmpty() && !fault.equals(string(machine.data,"ignored",""))) {
            alarm(machine,fault,checkpoints.live(fault).snapshot());
        }
        if (fault.isEmpty() && machine.data.has("ignored") && !machine.data.has("alert")) {
            machine.data.remove("ignored");
            commit(machine);
        }
    }

    private Object acknowledge(Machine machine, String input) {
        if (!machine.data.has("alert")&&!input.strip().equals("reset")) throw new IllegalArgumentException("这台机器没有待处理故障。");
        var options = input.strip().split("\\s+", 2);
        switch (options[0]) {
            case "reset" -> {
                if(machine.transitioning())throw new IllegalArgumentException("机器正在执行操作");
                machine.state("stopped");machine.externalRunning=false;machine.readyStep=-1;
                for(String k:List.of("alert","ignored","run","runSteps","task","pendingStep","shutdownPlan","watchRules","activePlan","activeControl"))machine.data.remove(k);
                commit(machine);event(machine,"confirmed_stopped",Map.of());
            }
            case "stop" -> begin(machine, "stop", null);
            case "ignore", "handoff" -> {
                if (options[0].equals("handoff") && options.length < 2) throw new IllegalArgumentException("请填写移交对象或处理说明。");
                String note=options.length==2 ? text(options[1],120) : "";
                var alert = machine.data.getAsJsonObject("alert");
                machine.data.addProperty("ignored", alert.get("reason").getAsString());
                machine.data.remove("alert");
                alert.addProperty("resolution", options[0]);
                if (!note.isEmpty()) alert.addProperty("note", note);
                machine.data.add("lastAlert", alert);
                commit(machine);
                event(machine, "resolved", Map.of("resolution", options[0]));
            }
            default -> throw new IllegalArgumentException("用法 /aicraft machine alert <id> stop|ignore|handoff <说明>。");
        }
        return status(machine);
    }

    private void alarm(Machine machine, String reason, Map<String, Object> evidence) {
        var prior = machine.data.getAsJsonObject("alert");
        if (prior != null && (prior.get("reason").getAsString().equals(reason) || machine.state().equals("running"))) return;
        machine.data.add("alert", AICraft.JSON.toJsonTree(Map.of("reason", reason, "evidence", evidence)));
        commit(machine);
        machine.nextReminder = tick;
        event(machine, "alert", Map.of("reason", reason));
    }

    private void remind(Machine machine) {
        if (!machine.data.has("alert") || tick < machine.nextReminder) return;
        var players = server.getPlayerList().getPlayers();
        for (var player : players) {
            if (server.isSingleplayerOwner(player.nameAndId())) AICraft.reply(player, "机器 " + machine.name() + " 待核实 "
                    + machine.data.getAsJsonObject("alert").get("reason").getAsString()
                    + "。按 T+C → 生产管理 → 机器，查看状态或确认已停机。");
        }
        machine.nextReminder = tick + ALERT_INTERVAL;
    }

    List<Map<String, Object>> summaries(String query, int limit) {
        String term=normalizeName(query);
        return machines.values().stream()
                .filter(machine -> machine.id.contains(term) || normalizeName(machine.name()).contains(term))
                .sorted(java.util.Comparator.comparing(machine -> !machine.data.has("alert")))
                .limit(limit).map(machine -> summary(machine)).toList();
    }

    private Map<String, Object> summary(Machine machine) {
        var missing=missing(machine);
        var summary=new LinkedHashMap<String,Object>();
        summary.put("id",machine.id);
        summary.put("name",machine.name());
        summary.put("dimension",machine.data.get("dimension"));
        if (machine.data.has("anchorConfirmed")) summary.put("anchor",machine.data.get("anchor"));
        summary.put("state",visibleState(machine));
        summary.put("verified",machine.verified);
        for(String field:List.of("plans","control","notes","template","activePlan"))if(machine.data.has(field))summary.put(field,machine.data.get(field));
        summary.put("zones",zones(machine.id).stream().map(z->z.role+" "+z.name+" "+z.dimension+" ["+z.a+"]–["+z.b+"] "+z.item+" "+z.mode+(z.role.equals("存入")?" "+z.method+" 接收"+z.accept:"")+(z.role.equals("运行补充")?" 最低"+z.minimum+" 补至"+z.target:"")).toList());
        summary.put("registered",machine.data.has("nameConfirmed"));
        summary.put("automationReady",missing.isEmpty());
        summary.put("missing",missing);
        summary.put("alert",machine.data.has("alert") ? machine.data.getAsJsonObject("alert").get("reason").getAsString() : "");
        return summary;
    }

    private static String visibleState(Machine machine) { return machine.externalRunning && !machine.transitioning() ? "observed_running" : machine.state(); }

    private static List<String> missing(Machine machine) {
        var missing=new ArrayList<String>();
        if (!machine.data.has("nameConfirmed")) missing.add("机器名称");
        if(!Warehouse.storage(machine.data)&&Warehouse.plans(machine.data).isEmpty()&&!Set.of("自动运行","玩家操作").contains(Warehouse.control(machine.data))){
            if(machine.data.getAsJsonArray("on").isEmpty())missing.add("开机步骤");
            if(machine.data.getAsJsonArray("off").isEmpty()&&!Warehouse.control(machine.data).equals("一键启动"))missing.add("关机步骤");
        }
        return List.copyOf(missing);
    }

    private Map<String, Object> status(Machine machine) {
        var result = new LinkedHashMap<>(summary(machine));
        result.put("revision", machine.data.get("revision"));
        result.put("step", stepIndex(machine));
        if (machine.transitioning() || machine.state().equals("running") && machine.monitoringSince < 0) {
            result.put("waitTicks",Math.max(0,machine.due-tick));
        }
        result.put("hasStart", !machine.data.getAsJsonArray("on").isEmpty());
        result.put("hasStop", !machine.data.getAsJsonArray("off").isEmpty());
        result.put("bindings", machine.bindings());
        var monitoring = new LinkedHashMap<String, Object>();
        if (machine.state().equals("running")) machine.watches.forEach((id, watch) -> monitoring.put(id, watch.snapshot()));
        else machine.bindings().keySet().forEach(id -> {
            var watch=checkpoints.live(id);
            if (watch!=null) monitoring.put(id,watch.snapshot());
        });
        result.put("checks", monitoring);
        for (String zone : List.of("supplies","products")) {
            result.put(zone,hasZone(machine,zone) ? machine.data.getAsJsonObject(zone) : machine.data.has(zone) ? "none" : "unspecified");
        }
        if (machine.data.has("alert")) result.put("fault", machine.data.getAsJsonObject("alert"));
        if (machine.data.has("lastAlert")) result.put("lastResolution", machine.data.getAsJsonObject("lastAlert"));
        return result;
    }

    private void event(Machine machine, String kind, Map<String, ?> details) {
        var data = new LinkedHashMap<String, Object>(details);
        data.put("id", machine.id);
        data.put("name", machine.name());
        data.put("state", machine.state());
        trace(kind,data);
        journal.append("machine/" + kind, string(machine.data, "task", ""), data);
        if (kind.equals("alert")) SessionFeed.publish(null, "machine/alert", "机器故障 · " + machine.name() + " · " + details.get("reason"));
    }

    private static String text(String value, int maximum) {
        String clean = value.strip();
        if (clean.isEmpty() || clean.length() > maximum) throw new IllegalArgumentException("文本长度须在 1 至 " + maximum + " 字之间。");
        return clean;
    }

    private static int ticks(String value, boolean zero) {
        int number = Integer.parseInt(value);
        if (number < (zero ? 0 : 1) || number > 72000) throw new IllegalArgumentException("时间超出允许范围。");
        return number;
    }

    private static BlockPos position(String value) {
        var fields = value.split("\\s+");
        if (fields.length != 3) throw new IllegalArgumentException("请填写三个整型坐标 x y z。");
        return new BlockPos(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), Integer.parseInt(fields[2]));
    }

    static Step step(String input) {
        String value = text(input, 480);
        if(value.startsWith("pose ")){
            int index=value.indexOf(" | ");
            if(index<0||value.indexOf(" | ",index+3)>=0)throw new IllegalArgumentException("站位格式错误");
            var inner=step(value.substring(index+3));
            if(inner.pos()==null||inner.kind().equals("walk"))throw new IllegalArgumentException("此步骤不支持站位");
            var step=new Step(inner.kind(),0,inner.pos(),inner.powered(),"",value);
            step.pose();
            return step;
        }
        if(value.startsWith("/player "))value="command "+value;
        var split = value.split("\\s+", 3);
        if (split.length < 2) throw new IllegalArgumentException("步骤须指定 wait、lever、button 或 command。");
        return switch (split[0]) {
            case "wait" -> new Step("wait", ticks(value.substring(5).strip(), false), null, false, "", value);
            case "left","right" -> {
                var fields=value.split("\\s+",4);
                if(fields.length!=4||net.minecraft.core.Direction.byName(fields[2])==null
                    ||net.minecraft.resources.Identifier.tryParse(fields[1])==null)
                    throw new IllegalArgumentException("点击步骤需要方块 ID、操作面及目标坐标");
                yield new Step(split[0],0,position(fields[3]),false,"",value);
            }
            case "entity" -> {
                var a=value.split(" ",7);
                if(a.length!=7||!Set.of("minecraft:armor_stand","minecraft:item_frame","minecraft:glow_item_frame").contains(a[1]))throw new IllegalArgumentException("实体操作目标无效");
                java.util.UUID.fromString(a[2]);
                for(int i=3;i<=5;i++)if(!(Math.abs(Double.parseDouble(a[i]))<4))throw new IllegalArgumentException("实体命中点无效");
                yield new Step("entity",0,position(a[6]),false,"",value);
            }
            case "walk" -> {
                if(split.length!=3||net.minecraft.resources.Identifier.tryParse(split[1])==null)
                    throw new IllegalArgumentException("路径需要方块类型和坐标");
                yield new Step("walk",0,position(split[2]),false,"",value);
            }
            case "button" -> new Step("button", 0, position(value.substring(7).strip()), false, "", value);
            case "lever" -> {
                if (split.length != 3 || !Set.of("on", "off","toggle").contains(split[1])) {
                    throw new IllegalArgumentException("拉杆步骤用 lever on|off|toggle x y z。");
                }
                yield new Step(split[1].equals("toggle")?"toggle":"lever", 0, position(split[2]), split[1].equals("on"), "", value);
            }
            case "command" -> {
                String raw = value.substring(8).strip();
                if (!raw.matches("/player\\s+[A-Za-z0-9_]{1,16}\\s+[^\\r\\n]+")) {
                    throw new IllegalArgumentException("假人步骤用 command /player <名称> <原始命令>。");
                }
                yield new Step("command", 0, null, false, raw, value);
            }
            default -> throw new IllegalArgumentException("未知机器步骤 " + split[0]);
        };
    }

    record Step(String kind, int waitTicks, BlockPos pos, boolean powered, String command, String text) {
        String raw(){return text.startsWith("pose ")?text.substring(text.indexOf(" | ")+3):text;}
        String prefix(){return text.substring(0,text.length()-raw().length());}
        Pose pose(){
            if(!text.startsWith("pose "))return null;
            var a=prefix().split(" ");
            if(a.length!=8)throw new IllegalArgumentException("精确站位无效");
            return new Pose(new Vec3(Double.parseDouble(a[1]),Double.parseDouble(a[2]),Double.parseDouble(a[3])),
                Float.parseFloat(a[4]),Float.parseFloat(a[5]),Boolean.parseBoolean(a[6]));
        }
        boolean contact(ServerPlayer actor){
            if(kind.equals("entity")){
                var e=actor.level().getEntity(java.util.UUID.fromString(raw().split(" ")[2]));
                return e!=null&&e.blockPosition().equals(pos)&&actor.isWithinEntityInteractionRange(e,0)&&actor.hasLineOfSight(e);
            }
            return WorldAccess.contact(actor,actor.getEyePosition(),pos,null)!=null;
        }
    }
    record Pose(Vec3 feet,float yaw,float pitch,boolean sneak){
        Pose{
            if(!Double.isFinite(feet.lengthSqr())||!Float.isFinite(yaw)||!(Math.abs(pitch)<=90))throw new IllegalArgumentException("站位或视角无效");
        }
        boolean reached(ServerPlayer p){return p.position().distanceToSqr(feet)<=.12*.12;}
        // Final sub-block positioning uses normal movement; never teleport to the recorded point.
        boolean align(RobotBody body){
            var actor=body.player();
            body.stop();
            if(!actor.onGround())return false;
            if(reached(actor))return actor.getDeltaMovement().horizontalDistanceSqr()<.0004;
            var delta=feet.subtract(actor.position());
            if(Math.abs(delta.y)>.12)return false;
            body.lookAt(feet.add(0,actor.getEyeHeight(),0));
            body.input((float)Math.min(1,delta.horizontalDistance()*3),0,false,true,false,false,false);
            return false;
        }
        void aim(ServerPlayer p){
            if(!reached(p))throw new IllegalStateException("录制的精确站位无法到达 "+feet);
            p.setYRot(yaw);p.setYHeadRot(yaw);p.setXRot(pitch);p.setShiftKeyDown(sneak);
        }
    }

    private static int integer(JsonObject data, String key, int fallback) { return data.has(key) ? data.get(key).getAsInt() : fallback; }
    private static String string(JsonObject data, String key, String fallback) { return data.has(key) ? data.get(key).getAsString() : fallback; }
    private static int stepIndex(Machine machine) { return integer(machine.data, "index", 0); }
    private Path path(String id) { return directory.resolve("machine-" + id + ".json"); }
    private void commit(Machine machine) { MachineFiles.write(path(machine.id), machine.data); }

    private Machine require(String id) {
        var machine = match(id,id);
        if (machine == null) throw new IllegalArgumentException("找不到机器 " + id);
        return machine;
    }

    private Machine match(String id,String name) {
        var byId=machines.get(normalizeName(id));
        String normalized=normalizeName(name);
        var matches=machines.values().stream().filter(machine -> machine.data.has("nameConfirmed") && !normalized.isEmpty()
                && normalizeName(machine.name()).equals(normalized)).toList();
        if (matches.size()>1 && byId==null) throw new IllegalArgumentException("存在同名机器，请按机器 ID 选择。");
        var byName=matches.size()==1 ? matches.getFirst() : null;
        if (byId!=null && byName!=null && byId!=byName) throw new IllegalArgumentException("机器 ID 和中文名分别对应不同的记录。");
        if (byId!=null && byId.data.has("nameConfirmed") && !normalized.isEmpty() && !normalized.equals(normalizeName(id))
                && !normalizeName(byId.name()).equals(normalized)) throw new IllegalArgumentException("已登记的机器名称为 "+byId.name()+"，请确认对应机器。");
        return byId!=null ? byId : byName;
    }

    private static String machineName(String name) {
        return text(name.strip().replaceFirst("^[\"“「『＂]","").replaceFirst("[\"”」』＂]$",""),80);
    }

    private static String normalizeName(String name) {
        return java.text.Normalizer.normalize(name.strip().replaceFirst("^[\"“「『＂]","").replaceFirst("[\"”」』＂]$",""),
                java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
    }

    private static final class Machine {
        final String id;
        JsonObject data;
        final Map<String, MachineCheckpoints.Watch> watches = new LinkedHashMap<>();
        long due, commandDue, waitDeadline, lastStepTick, nextReminder, passiveResumeAt, monitoringSince = -1, normalMissingSince = -1;
        boolean remoteRun;
        int readyStep=-1;
        boolean verified, externalRunning, seenRunningMarker;

        Machine(String id, JsonObject data) { this.id = id; this.data = data; }
        String name() { return data.get("name").getAsString(); }
        String state() { return data.get("state").getAsString(); }
        void state(String state) { data.addProperty("state", state); }
        boolean transitioning() { return state().equals("starting") || state().equals("stopping"); }
        JsonObject bindings() { return data.getAsJsonObject("checkpoints"); }
    }
}
