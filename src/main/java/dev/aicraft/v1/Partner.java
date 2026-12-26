package dev.aicraft.v1;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

/** Single writer for one body. Player messages and completed jobs wake the scheduler at action boundaries. */
final class Partner {
    private record PlayerMessage(UUID owner,String text,JsonObject scene,long seq) {}
    static final Set<String> RECOVERABLE_WRITES = Set.of(EmergencyInput.TOOL,"pack.organize","world.interact","world.fish","world.descend","world.excavate","world.cast_obsidian","facility.recover","pack.clean","world.use_item","world.traverse","body.set_spawn","world.open_loot","combat.attack","combat.shoot","inventory.take","inventory.put","inventory.move","inventory.configure","pack.portable_move",TransferWork.TOOL,
        "world.act","world.goto","world.collect","mine.prospect",ResourceGoal.TOOL,"pack.select_tool","pack.restock_slot","pack.equip","storage.restock","farm.harvest_replant","redstone.set_lever",
        "build.place_on","redstone.press","redstone.configure","redstone.interact","redstone.frame","craft.execute","travel.go","route.go","route.back","route.resume","route.cross","combat.engage","skills.run","machine.run","machine.assemble","pack.service","pack.unbundle","machine.deposit","machine.withdraw","logistics.fetch","machine.feed","items.obtain","trade.buy","pack.drop","pack.give","combat.clear","world.sweep","body.wait","companion.move");
    private static final Set<String> TRANSFER_LOOKUPS=Set.of("route.list","memory.recall","world.find","world.block","inventory.inspect");
    private final MinecraftServer server;
    final FacilityManager facilities;
    private final Tools tools = new Tools();
    private final SkillBook skills;
    private final Journal journal;
    private final GoalLedger ledger;
    private final PortableStorage portableStorage;
    private final Map<String,ObservationWait> suspendedWaits=new LinkedHashMap<>();
    private final MachineRuntime machines;
    final ProjectDesk engineering;
    private final RouteBook routes;
    private final LocalSurvival survival=new LocalSurvival();
    private final EmergencyInput.Gate emergency=new EmergencyInput.Gate();
    private RobotBody body;
    private UUID owner;
    private Model.Planner planner=Model.LIVE_PLANNER;
    private CompletableFuture<Model.Reply> request;
    private CompletableFuture<TaskMessageRouter.Decision> messageRouting;
    private final ArrayDeque<PlayerMessage> inbox=new ArrayDeque<>();
    private final String messageRoutingSession=UUID.randomUUID().toString();
    private final String transferSession=UUID.randomUUID().toString();
    private Work work;
    private FetchWork suspendedFetch;
    private String suspendedJob="";
    private JsonObject call;
    private int generation, delay, errors, repeats;
    private String lastAttempt = "";
    private final CacheUsage cacheUsage=new CacheUsage();
    private final SessionContext sessionContext=new SessionContext();
    private final ArrayDeque<Long> recentRequests=new ArrayDeque<>();
    private Runnable heldDecision;
    private boolean reviewAfterDefense;
    private boolean closed;
    private int runningTicks;
    private String runningDimension;
    private RouteBook.Location motionStart;
    private final List<List<Integer>> motionVia=new ArrayList<>();
    private LocalDefense defense;
    private String defenseGoal;
    private boolean defensePaused;
    private int safeTicks,landingTicks,lastSafetyTick,foodNotice,nextSpawnTick,foodServiceAfter;
    private boolean dead,waterHandoff;
    private record WaterEntry(String dimension,net.minecraft.core.BlockPos feet,long tick,int count){}
    private final java.util.ArrayDeque<WaterEntry> wetEntries=new java.util.ArrayDeque<>();
    private Map<String,Integer> lastInventory=Map.of();
    private long nextDefense;
    private final TravelContinuity continuity=new TravelContinuity();
    private PortalCrossing clearingPortal;

    Partner(MinecraftServer server) {
        this.server=server;
        SessionFeed.clear();
        var dir=server.getWorldPath(LevelResource.ROOT).resolve("aicraft");
        RobotLook.load(dir);
        facilities=new FacilityManager(dir);
        journal=new Journal(dir);
        machines=new MachineRuntime(server,journal,dir,tools.knowledge);
        machines.body=()->body;
        machines.register(tools);
        routes=new RouteBook(dir);
        routes.register(tools);

        tools.register("memory.recall","检索本存档的地点。query 默认检索地标；kind=experience 配合 query 检索本维度历史方法、操作、施工和风险，结果仅供复查。坐标历史支持 kind=block|stand|survey、near、dimension、block。limit 1..24。freshness=block_confirmed 指方块类型复核通过，support_only 仅核对脚下，未加载历史结果不作现存证明。","","near block surveys limit kind dimension query",
            (robot,args) -> {
                var actor = robot.player();
                String current=WorldAccess.dimension(actor.level());
                String dimension=Tools.optionalId(args,"dimension");
                int limit=args.has("limit") ? Tools.integer(args.get("limit"),"limit",1,24) : 8;
                if (args.has("query")) {
                    String query=Tools.string(args,"query",64);
                    if("experience".equals(Warehouse.get(args,"kind",""))){
                        String dim=dimension==null?current:dimension;
                        return Work.immediate(()->Work.Receipt.verified(Map.of("historical",true,"dimension",dim,
                                "kind","experience","results",journal.continuity.search(java.util.Objects.toString(activeTask(),""),dim,query,limit,true))));
                    }
                    return Work.immediate(()->Work.Receipt.verified(Map.of("historical",true,"kind","landmark",
                            "results",routes.landmarks(query,dimension).stream().limit(limit).toList())));
                }
                String selectedDimension=dimension==null?current:dimension;
                if (!current.equals(selectedDimension) && !args.has("near")) throw new IllegalArgumentException("CROSS_DIMENSION_RECALL_REQUIRES_NEAR");
                var near = args.has("near") ? Tools.position(args,"near") : actor.blockPosition();
                String kind=args.has("kind")?Tools.string(args,"kind",12):"";
                if (!Set.of("","block","stand","survey").contains(kind)) throw new IllegalArgumentException("UNKNOWN_PLACE_KIND");
                if (args.has("surveys") && Tools.bool(args,"surveys")) {
                    if (!kind.isEmpty() && !kind.equals("survey")) throw new IllegalArgumentException("CONFLICTING_PLACE_KIND");
                    kind="survey";
                }
                String block=Tools.optionalId(args,"block");
                String recordKind=kind;
                return Work.immediate(() -> Work.Receipt.verified(Map.of("historical",true,"dimension",selectedDimension,
                        "results",journal.places.checked(MachineFiles.level(actor.level().getServer(),selectedDimension),selectedDimension,near,block,recordKind,limit))));
            });
        Adventure.register(tools);
        skills=new SkillBook(dir,tools);
        engineering=new ProjectDesk(dir,server,machines,routes,tools,journal,skills);
        machines.desk=engineering;
        VillagerTrade.register(tools,machines);
        ObtainWork.register(tools,engineering);
        tools.register("facility.recover","回收附近本次会话中机器人自行部署且已空闲的临时工作台、熔炉，保留受保护或有物资的设施。","","pendingOnly",
                (b,args)->facilities.recovery(b,args.has("pendingOnly")&&Tools.bool(args,"pendingOnly")));
        ledger=new GoalLedger(dir);
        tools.register("pack.organize","合并堆叠并在随身扩容内寄存多余普通工具、富余石料或指定杂物，不抛弃。freeSlots 预期空槽 1..27，默认6。自主任务可用 allowPlaceChest=true 允许在附近安全放置普通箱并继续寄存普通石料，各步单独结算。","","freeSlots allowPlaceChest",
                (robot,args)->Work.immediate(()->{
                    int n=args.has("freeSlots")?Tools.integer(args.get("freeSlots"),"freeSlots",1,27):6;
                    var changes=engineering.logistics.organize(robot,this::reservedMaterial,n);
                    var pressure=engineering.logistics.pressure(robot.player());
                    var ev=new LinkedHashMap<String,Object>();
                    ev.put("changes",changes);ev.put("pressure",pressure);
                    if(pressure.get("freeSlots").getAsInt()<n)
                        ev.put("storage",engineering.logistics.storageFacts(robot,this::reservedMaterial,n));
                    return pressure.get("freeSlots").getAsInt()>=n?Work.Receipt.verified(ev):
                            changes.isEmpty()?Work.Receipt.blocked("NO_SAFE_STORAGE",ev):Work.Receipt.partial("SPACE_STILL_NEEDED",ev);
                }));
        tools.register("pack.clean","自主任务可在主背包空槽≤4时丢弃无存入区的普通余料，amount=1..64。禁止货物、装备、特殊及目标物品。","item amount","",
                (robot,args)->Work.immediate(()->{
                    if(activeTask()==null||call==null||!ledger.id().equals(Warehouse.get(call,"tracked",""))||!"pack.clean".equals(Warehouse.get(call,"tool",""))
                            ||!autonomous()||defensePaused||defense!=null||ledger.goal.has("transfer")||ledger.goal.has("manualPause")
                            ||ledger.goal.has("unreadUpdate")||!LocalDefense.threats(robot,null).isEmpty())return Work.Receipt.blocked("CLEAN_NOT_AUTHORIZED");
                    return engineering.logistics.clean(robot,args,this::reservedMaterial);
                }));
        portableStorage=new PortableStorage(dir);
        if (ledger.goal!=null) owner=UUID.fromString(ledger.goal.get("owner").getAsString());
        if (ledger.state().equals("active") && (transfer()!=null||FetchWork.TOOL.equals(Warehouse.get(ledger.goal.getAsJsonObject("action"),"tool","")))) {
            ledger.goal.addProperty("manualPause",true);
            ledger.state("paused");
        }
    }
    private ServerPlayer player() { return owner==null?null:server.getPlayerList().getPlayer(owner); }
    boolean idleForDiscard(){return !defensePaused && defense==null && (ledger.goal==null||ledger.finished()) && ledger.tasks().isEmpty()
            && body!=null && body.online() && body.player().isAlive() && !body.player().isFallFlying() && LocalDefense.threats(body,null).isEmpty();}
    boolean reservedMaterial(String id){
        if(ledger.transferHoldsCargo())return true;
        return ledger.reservedMaterial(id,tools.knowledge);
    }
    boolean safeMaterial(net.minecraft.world.item.ItemStack s){
        return !engineering.logistics.protectedMaterial(s)&&!reservedMaterial(WorldAccess.item(s));
    }
    private void tell(String text) { AICraft.reply(player(),text); }
    private void ensure(ServerPlayer p) {
        owner=p.getUUID();
        if (body!=null && body.online()) return;
        if (body!=null) body.remove();
        landingTicks=0;
        survival.reset();
        body=RobotBody.spawn(p,portableStorage,ledger::transferReservesSlot,routes);
        lastInventory=Progress.inventory(body.player());
        dead=false;safeTicks=0;nextSpawnTick=0;
    }
    private boolean ensureForTick() {
        if(body!=null && body.online())return true;
        if(server.getTickCount()<nextSpawnTick)return false;
        boolean first=nextSpawnTick==0;
        nextSpawnTick=server.getTickCount()+200;
        try {ensure(player());return true;}
        catch(IllegalStateException e){
            if(!"NO_STANDABLE_SPAWN".equals(e.getMessage()))throw e;
            if(first){
                AICraft.LOG.warn("event=spawn_deferred task={} reason=NO_STANDABLE_SPAWN",ledger.id());
                tell("附近没有安全落脚点，稍后自动重试。可移到安全地面附近。");
            }
            return false;
        }
    }
    ControlService console(){
        return new ControlService(this,body,ledger,portableStorage,skills,machines,routes,tools,
                work==null?"":call.get("tool").getAsString(),transfer()==null?"":transferProgress(transfer()));
    }
    void spawn(ServerPlayer p) { ensure(p); defensePaused=false; tell("机器人已在线。"); }
    void portableStatus(ServerPlayer p) {
        ensure(p);
        AICraft.reply(p,AICraft.JSON.toJson(portableStorage.status(body.player(),false)));
    }
    void portableEnabled(ServerPlayer p,boolean enabled) {
        portableStorage.enabled(enabled);
        AICraft.reply(p,enabled ? "随身扩容已开启。" : "随身扩容已关闭，原库存和装备绑定已保留。");
    }
    void portableBind(ServerPlayer p,PortableStorage.Pocket pocket,int slot) {
        if (work!=null || ledger.transferHoldsCargo()) throw new IllegalStateException("请先结算当前作业和在途货物。");
        ensure(p);
        portableStorage.bind(body.player(),pocket,slot);
        portableStatus(p);
    }
    void portableRelease(ServerPlayer p,PortableStorage.Pocket pocket) {
        if (work!=null || ledger.transferHoldsCargo()) throw new IllegalStateException("请先结算当前作业和在途货物。");
        ensure(p);
        portableStorage.release(body.player(),pocket);
        portableStatus(p);
    }
    void status(ServerPlayer p) {
        AICraft.reply(p,ledger.state()+" "+(body==null?"离线":WorldAccess.body(body.player())));
        var transfer=transfer();
        if (transfer!=null && !ledger.finished()) AICraft.reply(p,transferProgress(transfer));
    }
    void tasks(ServerPlayer p) {
        var rows=ledger.tasks();
        if (rows.isEmpty()) AICraft.reply(p,"当前没有任务。");
        for (var task : rows) AICraft.reply(p,task.get("state")+" "+task.get("id")+" "+task.get("instruction"));
        var transfer=transfer();
        if (transfer!=null && !ledger.finished()) AICraft.reply(p,transferProgress(transfer));
    }
    Map<String,String> taskSuggestions(boolean queuedOnly) {
        var result=new LinkedHashMap<String,String>();
        for (var task : ledger.tasks()) {
            if (queuedOnly && ledger.goal!=null && task.get("id").equals(ledger.id())) continue;
            String instruction=task.get("instruction").replace('\n',' ').replace('\r',' ');
            result.put(task.get("id"),instruction.length()>120 ? instruction.substring(0,119)+"…" : instruction);
        }
        return result;
    }
    Map<String,String> machineSuggestions() { return machines.suggestions(); }
    Map<String,String> checkpointSuggestions() { return machines.checkpointSuggestions(); }
    Map<String,String> boundCheckpointSuggestions(String machine) { return machines.boundCheckpointSuggestions(machine); }
    List<String> itemSuggestions(String query) { return tools.knowledge.itemSuggestions(query); }
    Map<String,String> toolSuggestions() {
        var result=new TreeMap<>(tools.descriptions());
        result.put("task.stop","暂停当前任务");
        result.put("skills.read","读取存档技能");
        result.put("skills.run","运行存档技能");
        result.put("skills.reload","重新读取存档技能");
        result.put("catalog.search","按用途搜索工具与存档技能");
        result.put("catalog.describe","查询工具的必填和可选参数");
        skills.describe().keySet().forEach(id -> result.put("local."+id,"执行存档技能 "+id));
        return result;
    }
    void promoteTask(String id) {
        ledger.promote(id);
        journal.append("goal/promoted",id,Map.of());
        if (cancellationPending()) return;
        if (ledger.goal==null || !ledger.goal.has("priority")) wakeWait();
        if(work==null && defense==null && ledger.activate(null,true)) {
            invalidateRequest();
            switched();
        }
    }
    void removeTask(String id) {
        suspendedWaits.remove(id);
        if(ledger.goal!=null&&id.equals(ledger.id()))suspendedFetch=null;
        if(ledger.goal!=null && id.equals(ledger.id()) && !ledger.finished()) {
            invalidateRequest();
            interrupt("TASK_REMOVED");
            if (ledger.transferHoldsCargo()) tell("已取消搬运，作业可能仍有货物留在机器人背包，请核对原货位和背包。");
            if (defense!=null) { defense.cancel(); defense=null; }
            survival.reset();
            finishCancellation(false);
            startLanding("正在安全降落 · 原任务已移除");
            machines.cancelTask(id);
        } else {
            journal.append("goal/cancelled",id,ledger.removeQueued(id));
            machines.cancelTask(id);
        }
    }
    private boolean cancellationPending() { return ledger.goal!=null && ledger.goal.has("cancelRequested"); }
    private void finishCancellation(boolean pauseQueue) {
        journal.append("goal/cancelled",ledger.id(),ledger.goal);
        ledger.finishCancellation(pauseQueue);
    }
    private void startLanding(String message) {
        if(body==null||!body.online())return;
        if(!body.landing()&&body.player().isFallFlying())body.handoff(null,"TASK_CANCELLED");
        if(body.landing()&&landingTicks==0)SessionFeed.publish(null,"job/landing",message);
    }
    void checkpoints(ServerPlayer player,String input) { AICraft.reply(player,AICraft.JSON.toJson(machines.checkpointCommand(player,input))); }
    void machines(ServerPlayer player,String input) { AICraft.reply(player,AICraft.JSON.toJson(machines.command(player,input))); }
    void enqueue(ServerPlayer p,String text,boolean urgent) {
        enqueue(p,text,urgent,false);
    }
    private void enqueue(ServerPlayer p,String text,boolean urgent,boolean learning) {
        if(text.isBlank() || text.length()>4000) throw new IllegalArgumentException("请检查任务长度。");
        ensure(p);
        if(!learning&&tryQuick(p,text.strip()))return;
        enqueueAt(p,text,urgent,learning,messageAnchor(p));
    }

    private JsonObject order(String text,JsonObject scene){
        return FetchOrder.parse(text,tools.knowledge,machines,ledger.history,Warehouse.get(scene,"dimension",WorldAccess.dimension(body.player().level())));
    }
    private void enqueueAt(ServerPlayer p,String text,boolean urgent,boolean learning,JsonObject anchor) {
        var fetch=learning?null:order(text,anchor);
        if(fetch!=null)anchor.add("localOrder",fetch);
        if(text.isBlank() || text.length()>4000 || !planner.available() && fetch==null && (learning || LocalRoute.parse(text,routes)==null))
            throw new IllegalArgumentException("请检查任务内容和模型密钥。");
        defensePaused=false;
        if (ledger.goal==null || ledger.finished() && work==null && defense==null && ledger.tasks().isEmpty()) {
            ledger.begin(text,anchor,p.getUUID().toString(),learning);
            journal.append("player",ledger.id(),Map.of("text",text,"scene",anchor));
            switched();
            return;
        }
        String id=ledger.enqueue(text,anchor,p.getUUID().toString(),urgent,learning);
        journal.append("player",id,Map.of("text",text,"scene",anchor));
        journal.append("goal/queued",id,Map.of("instruction",text,"urgent",urgent,"scene",anchor));
        if (urgent) {
            invalidateRequest();
            wakeWait();
            if (work==null && defense==null && !cancellationPending() && ledger.activate(null,true)) switched();
        }
        AICraft.reply(p,"任务已登记 "+id);
    }
    void replyTask(ServerPlayer player,String id,String text) {
        if (text.isBlank() || text.length()>4000) throw new IllegalArgumentException("消息长度须为 1..4000");
        ensure(player);
        appendReply(player,id,text,messageAnchor(player),false);
    }

    private void appendReply(ServerPlayer player,String id,String text,JsonObject scene,boolean recheck) {
        if (recheck && ledger.goal!=null && id.equals(ledger.id()) && transfer()!=null && !ledger.goal.has("unreadUpdate")) {
            resume(player,id);
            return;
        }
        if (recheck) text="请根据我现在的位置和最新现场重新检查刚才等待的条件。玩家原话："+text;
        boolean paused=id.equals(ledger.id()) && ledger.state().equals("paused");
        String instruction=ledger.supplement(id,player.getUUID().toString(),text,scene);
        suspendedWaits.remove(id);
        if(id.equals(ledger.id()))suspendedFetch=null;
        journal.append("goal/supplemented",id,Map.of("text",text,"scene",scene,"intentRevision",ledger.revision(id)));
        if (id.equals(ledger.id())) {
            invalidateRequest();
            if (work!=null && id.equals(call.get("tracked").getAsString())) {
                if (work instanceof TransferWork) interrupt("TRANSFER_UPDATED");
                else if (work instanceof ObservationWait wait) settle(Work.Receipt.partial("WAIT_UPDATED",wait.progress()));
                else if (runningTicks==0) settle(Work.Receipt.partial("TASK_REVISED_BEFORE_EXECUTION",Map.of()));
                else if (!call.get("tool").getAsString().equals("machine.run")) interrupt("TASK_REVISED");
            }
            if (paused && ledger.state().equals("active")) audit("task/resumed",Map.of("by","supplement","revision",ledger.revision()));
            errors=0; repeats=0; delay=0; lastAttempt="";
        }
        AICraft.reply(player,(paused?(ledger.state().equals("active")?"已补充并继续 · ":"已补充，仍暂停 · "):"已补充 · ")+instruction.substring(0,Math.min(60,instruction.length())));
    }
    private void switched() {
        owner=UUID.fromString(ledger.goal.get("owner").getAsString());
        errors=0; repeats=0; delay=0; lastAttempt="";
    }
    private void wakeWait() {
        if (work instanceof ObservationWait wait && !call.get("tracked").getAsString().isEmpty()) {
            settle(Work.Receipt.partial("WOKEN_BY_MESSAGE",wait.progress()));
        }
    }
    void skills(ServerPlayer p) { AICraft.reply(p,tools.descriptions().keySet()+" "+skills.describe()); }
    void terms(ServerPlayer p,String text) { AICraft.reply(p,AICraft.JSON.toJson(tools.knowledge.hints(text))); }
    void audit(String kind,Object data){journal.append(kind,ledger.goal==null?null:ledger.id(),data);}
    PlaceMemory places(){return journal.places;}
    boolean owns(ServerPlayer actor){return body!=null&&body.player()==actor;}
    void recordDefeat(ServerPlayer actor,net.minecraft.world.entity.LivingEntity victim){
        if(activeTask()==null||!owns(actor)||actor==victim||ledger.goal.has("defeatProof"))return;
        var spec=ledger.goal.getAsJsonObject(TaskPlan.FIELD);
        if(spec==null||!spec.has("defeat"))return;
        String type=net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(victim.getType()).toString();
        if(!spec.get("defeat").getAsString().equals(type))return;
        var proof=new JsonObject();
        proof.addProperty("task",ledger.id());
        proof.addProperty("revision",ledger.revision());
        proof.addProperty("type",type);
        proof.addProperty("victim",victim.getStringUUID());
        proof.addProperty("actor",actor.getStringUUID());
        proof.addProperty("dimension",victim.level().dimension().identifier().toString());
        proof.addProperty("tick",victim.level().getGameTime());
        ledger.goal.add("defeatProof",proof);
        GoalScheduler.advanceRoot(ledger.goal);
        ledger.saveCheckpoint();
        try{journal.append("task/defeat",ledger.id(),proof);}
        catch(IllegalStateException failure){AICraft.LOG.warn("event=defeat_journal_failed task={}",ledger.id(),failure);}
    }
    void recordBreak(ServerPlayer actor,BlockPos pos,String block) {
        if(!owns(actor))return;
        body.recordBreak(pos);
        journal.append("body/break",ledger.goal==null?"":ledger.id(),Map.of("pos",WorldAccess.coords(pos),"dimension",WorldAccess.dimension(actor.level()),"block",block,"tool",call==null?"":Warehouse.get(call,"tool","")));
    }
    void say(ServerPlayer p, String text) {
        if (Set.of("在吗", "在么", "你好", "嗨", "hi", "hello").contains(
                text.strip().replaceAll("[？?！!。]+$", "").toLowerCase(Locale.ROOT))) {
            AICraft.reply(p, "在。");
            return;
        }
        if(text.strip().matches("(?is)^(注册机器|登记机器|补充机器|教你(?:操作|使用)?机器).*")){
            AICraft.reply(p,"请按 T+C，进入生产管理的机器页面登记或编辑。");return;
        }
        receive(p,text,false);
    }
    private boolean tryQuick(ServerPlayer p,String clean){
        if(work==null&&request==null&&defense==null&&!cancellationPending()&&ledger.tasks().isEmpty()&&(ledger.goal==null||ledger.finished())
                &&messageRouting==null&&inbox.isEmpty()&&!ledger.transferHoldsCargo()){
            ensure(p);
            var quick=CompanionActions.quick(clean,tools.knowledge,p,body);
            if(quick!=null){
                defensePaused=false;
                var job=direct(p,quick.tool(),quick.args());
                journal.append("message/quick",null,Map.of("text",clean,"tool",quick.tool(),"job",job));
                AICraft.reply(p,"已开始 · "+clean);return true;
            }
        }
        return false;
    }
    void newGoal(ServerPlayer p,String text) {
        if(text.length()<=4000&&!text.isBlank()&&!cancellationPending()&&tryQuick(p,text.strip()))return;
        if(text.isBlank() || text.length()>4000) throw new IllegalArgumentException("请检查目标长度。");
        if(cancellationPending()) throw new IllegalStateException("当前任务正在结束，请稍后建立新任务。");
        if(ledger.goal!=null && (ledger.goal.has("action") || work!=null || transfer()!=null && !ledger.finished()))
            throw new IllegalStateException("请先完成、取消或结算当前任务。");
        ensure(p);
        var scene=messageAnchor(p);
        var fetch=order(text,scene);
        if(fetch!=null)scene.add("localOrder",fetch);
        else if(Model.key().isBlank())throw new IllegalArgumentException("请检查模型密钥。");
        defensePaused=false;
        stopRouting();
        invalidateRequest();
        if(ledger.goal!=null) journal.append("goal/archived",ledger.id(),ledger.goal);
        ledger.begin(text,scene,p.getUUID().toString(),false);
        errors=0; repeats=0; delay=0; lastAttempt="";
    }
    void learn(ServerPlayer p) { receive(p,"用 skills.study 从最近的实际回执总结可复用规律，source=observed，保存为候选。",true); }
    void teach(ServerPlayer p,String text) { receive(p,"保存本存档教学。使用 skills.study，机器档案只能由玩家编辑。玩家原话："+text,true); }
    private JsonObject messageAnchor(ServerPlayer p) {
        var scene=Perception.anchor(p);
        scene.addProperty("role","speaker");
        scene.add("robotAtMessage",Perception.snapshot(body.player()));
        scene.addProperty("afterSeq",journal.sequence());
        return scene;
    }
    private void receive(ServerPlayer p,String text,boolean learning) {
        if(text.isBlank() || text.length()>4000) throw new IllegalArgumentException("消息长度须为 1..4000");
        if(text.strip().equals("取消当前任务")) {
            if (ledger.goal==null || ledger.finished()) { AICraft.reply(p,"当前没有任务。"); return; }
            removeTask(ledger.id()); return;
        }
        if(Set.of("停止","停下","暂停","别跟了","停止跟随","不要跟了","原地待命").contains(text.strip().replaceAll("[。！!]+$",""))) { stop(p); return; }
        if (!learning && machines.respond(p,text)) return;
        String clean=text.strip();
        if (!learning && Set.of("继续","继续任务").contains(clean)) { resume(p); return; }
        if (!learning && Set.of("进度","当前进度","走到哪了","任务列表").contains(clean.replaceAll("[？?。]+$",""))) {
            tasks(p);
            if (work!=null) AICraft.reply(p,AICraft.JSON.toJson(work.progress()));
            return;
        }
        if (!learning && Set.of("我的位置","查看我的位置","你调用我的位置").contains(clean.replaceAll("[？?。]+$",""))) {
            AICraft.reply(p,"你在 "+WorldAccess.dimension(p.level())+" "+WorldAccess.coords(p.blockPosition()));
            return;
        }
        if (learning) {
            enqueue(p,clean,false,true);
            return;
        }
        ensure(p);
        if(tryQuick(p,clean))return;
        var scene=messageAnchor(p);
        long sequence=journal.sequence()+1;
        var message=new PlayerMessage(p.getUUID(),clean,scene,sequence);
        journal.append("message/inbound",null,Map.of("text",clean,"scene",scene));
        if (inbox.size()>=16) {
            unassigned(p,message,List.of(),"已有多条消息正在判定归属");
            return;
        }
        inbox.addLast(message);
        routeMessages();
    }

    private void routeMessages() {
        if (closed || messageRouting!=null) return;
        while (!inbox.isEmpty()) {
            var message=inbox.removeFirst();
            var player=server.getPlayerList().getPlayer(message.owner());
            if (player==null) continue;
            var targets=ledger.replyTargets(message.owner().toString());
            var local=TaskMessageRouter.local(message.text(),targets);
            if(local==null&&order(message.text(),message.scene())!=null)
                local=new TaskMessageRouter.Decision(TaskMessageRouter.Kind.NEW,null);
            if (local!=null) {
                applyRoute(player,message,targets,local);
                continue;
            }
            var candidates=targets.stream().limit(8).toList();
            if (Model.key().isBlank()) {
                unassigned(player,message,candidates,"语义判断需要配置模型");
                continue;
            }
            CompletableFuture<TaskMessageRouter.Decision> routing;
            try {
                routing=TaskMessageRouter.classify(message.text(),candidates,messageRoutingSession,ledger.history);
            } catch (RuntimeException invalid) {
                unassigned(player,message,candidates,"暂时无法判断消息归属");
                continue;
            }
            messageRouting=routing;
            routing.whenComplete((decision,error)->server.execute(()->{
                if (closed || messageRouting!=routing) return;
                messageRouting=null;
                if (server.getPlayerList().getPlayer(message.owner())==player) {
                    if (error==null) applyRoute(player,message,candidates,decision);
                    else unassigned(player,message,candidates,"暂时无法判断消息归属");
                }
                routeMessages();
            }));
            return;
        }
    }

    private void applyRoute(ServerPlayer player,PlayerMessage message,List<GoalLedger.ReplyTarget> candidates,
                            TaskMessageRouter.Decision decision) {
        var target=decision.target();
        if (target!=null && !ledger.acceptsReply(message.owner().toString(),target)) {
            unassigned(player,message,ledger.replyTargets(message.owner().toString()),"原任务的问题已经变化");
            return;
        }
        try {
            switch (decision.kind()) {
                case NEW -> enqueueAt(player,message.text().replaceFirst("^新任务[：:]\\s*",""),false,false,message.scene());
                case REPLY, RECHECK -> appendReply(player,target.id(),message.text(),message.scene(),
                        decision.kind()==TaskMessageRouter.Kind.RECHECK);
                case REPEAT -> {
                    if (!target.question().isEmpty())
                        appendReply(player,target.id(),message.text(),message.scene(),true);
                    else {
                        ledger.retryAutomaticPause(target.id());
                        if (ledger.goal!=null && target.id().equals(ledger.id())) switched();
                        AICraft.reply(player,"已沿用原任务 · "+title(target.instruction()));
                    }
                }
                case STATUS -> {
                    tasks(player);
                    if (work!=null) AICraft.reply(player,AICraft.JSON.toJson(work.progress()));
                }
                case UNCLEAR -> { unassigned(player,message,candidates,"还不能确定这句话属于哪项任务"); return; }
            }
            journal.append("message/routed",target==null?null:target.id(),
                    Map.of("messageSeq",message.seq(),"kind",decision.kind().name()));
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            AICraft.reply(player,rejected.getMessage());
        }
    }

    private void unassigned(ServerPlayer player,PlayerMessage message,List<GoalLedger.ReplyTarget> targets,String reason) {
        journal.append("message/unassigned",null,Map.of("messageSeq",message.seq(),"reason",reason,
                "candidates",targets.stream().map(GoalLedger.ReplyTarget::id).toList()));
        var notice=Component.literal("[机器人] "+reason+"。");
        for (var task:targets.stream().limit(3).toList())
            notice.append(routeChoice("补充 "+title(task.instruction()),"/aicraft tasks reply "+task.id()+" ",message.text()));
        notice.append(routeChoice("新任务","/aicraft queue ",message.text()));
        player.sendSystemMessage(notice);
    }

    private static Component routeChoice(String label,String prefix,String text) {
        var command=prefix+text.replace('\n',' ').replace('\r',' ');
        return Component.literal(" ["+label+"]").withStyle(style->style.withClickEvent(
                new ClickEvent.SuggestCommand(command.length()<=256?command:prefix)));
    }

    private static String title(String instruction) {
        return instruction.length()<=32?instruction:instruction.substring(0,31)+"…";
    }

    private void stopRouting() {
        inbox.clear();
        var routing=messageRouting;
        messageRouting=null;
        if (routing!=null) routing.cancel(true);
    }
    void resume(ServerPlayer p) { resume(p,null); }
    void resume(ServerPlayer p,String id) {
        if (cancellationPending()) throw new IllegalStateException("当前任务正在结束，请稍后继续其他任务。");
        if("active".equals(ledger.state()) && (id==null||id.equals(ledger.id())) && !defensePaused
                && !ledger.goal.has("manualPause") && !ledger.goal.has("queuePaused")){
            AICraft.reply(p,"任务正在执行，保留当前动作和规划请求。");return;
        }
        defensePaused=false;
        if (id!=null && ledger.goal!=null && !id.equals(ledger.id())) {
            if (canParkProspecting() && ledger.hasNext(id,false)) interrupt("PROSPECT_YIELDED_TO_TASK");
            if (work!=null || ledger.goal.has("action")) throw new IllegalStateException("当前动作需要先结算或复核。");
            if (!ledger.activate(id,false)) throw new IllegalStateException("找不到该任务");
            invalidateRequest(); switched();
            journal.append("goal/resumed", ledger.id(), Map.of("instruction",ledger.instruction()));
            return;
        }
        if (ledger.goal==null || ledger.finished()) {
            if (!ledger.activate(id,false)) throw new IllegalStateException("没有可继续的任务");
            invalidateRequest(); switched();
            journal.append("goal/resumed", ledger.id(), Map.of("instruction",ledger.instruction()));
            AICraft.reply(p,"继续任务："+ledger.instruction());
            return;
        }
        if (ledger.state().equals("waiting_input")) {
            AICraft.reply(p,ledger.goal.getAsJsonObject("question").get("text").getAsString());
            return;
        }
        ensure(p); errors=0; repeats=0; delay=0;
        if(ledger.state().equals("paused"))PlanningWatch.resume(ledger.goal);
        ledger.goal.remove("manualPause");
        ledger.state("active");
        journal.append("goal/resumed", ledger.id(), Map.of("instruction",ledger.instruction()));
    }
    String direct(ServerPlayer p,String tool,JsonObject args) {
        if(tool.equals("task.stop")) { stop(p); return null; }
        if(work!=null || request!=null || defense!=null || clearingPortal!=null || body!=null&&body.landing() || ledger.state().equals("active")) throw new IllegalStateException("机器人正在执行或收尾。");
        if (ledger.transferHoldsCargo() && worldAction(tool)) throw new IllegalStateException("背包有在途货物或搬运写入待复核，请先恢复或取消该任务。");
        ensure(p);
        if (TransferWork.TOOL.equals(tool)) {
            if (ledger.goal!=null && !ledger.finished() || !ledger.tasks().isEmpty())
                throw new IllegalStateException("请先完成现有任务，再用命令建立搬运任务。");
            validateTransfer(args,true);
            ledger.begin("定量搬运",messageAnchor(p),p.getUUID().toString(),false);
            defensePaused=false;
            switched();
            start(tool,args,true, null, true);
        } else start(tool,args,false);
        return call.get("job").getAsString();
    }

    void transferAmount(ServerPlayer player,int amount) {
        reviseTransfer(ownedTransfer(player),amount);
    }

    void transferDestination(ServerPlayer player,BlockPos destination) {
        transferDestination(player,destination,player.level());
    }
    void transferDestination(ServerPlayer player,BlockPos destination,ServerLevel level) {
        redirectTransfer(ownedTransfer(player),destination,WorldAccess.dimension(level));
    }

    private TransferWork.State ownedTransfer(ServerPlayer player) {
        var state=transfer();
        if (state==null || ledger.finished() || cancellationPending()
                || !player.getUUID().toString().equals(ledger.goal.get("owner").getAsString()))
            throw new IllegalStateException("当前没有可修改的搬运任务。");
        return state;
    }

    private void reviseTransfer(TransferWork.State state,int amount) {
        if (amount<state.delivered) throw new IllegalArgumentException("新总量不能小于已交付的 "+state.delivered+" 件");
        if (state.pending!=null) throw new IllegalArgumentException("请先恢复并核对未结算的槽位，再修改总量。");
        if (state.amount!=amount) { state.amount=amount; state.revision++; }
        resumeTransferRevision(state,"TRANSFER_AMOUNT_CHANGED");
    }

    private void redirectTransfer(TransferWork.State state,BlockPos destination,String dimension) {
        if (!TransferWork.traversable(state.spec.dimension(),dimension)
                || !TransferWork.traversable(state.spec.toDimension(),dimension))
            throw new IllegalArgumentException(TransferWork.pauseMessage("TRANSFER_END_TRANSIT_UNSUPPORTED"));
        var endpoint=new TransferWork.Endpoint(dimension,destination);
        checkTransferBounds(endpoint);
        state.requestDestination(endpoint);
        resumeTransferRevision(state,"TRANSFER_DESTINATION_REQUESTED");
    }

    private void resumeTransferRevision(TransferWork.State state,String reason) {
        if (work instanceof TransferWork) interrupt(reason);
        invalidateRequest();
        ledger.goal.remove("unreadUpdate");
        ledger.goal.remove("reason");
        ledger.goal.remove("manualPause");
        ledger.goal.remove("question");
        ledger.goal.addProperty("state","active");
        defensePaused=false;
        saveTransfer(state);
        journal.append("transfer/revised",ledger.id(),state.summary());
        tell(transferProgress(state));
    }

    private TransferWork.State transfer() {
        return ledger.goal==null ? null : AICraft.JSON.fromJson(ledger.goal.get("transfer"),TransferWork.State.class);
    }

    private void saveTransfer(TransferWork.State state) {
        var previous=ledger.goal.getAsJsonObject("transfer");
        var current=AICraft.JSON.toJsonTree(state).getAsJsonObject();
        boolean changedDestination=previous!=null && previous.has("requestedDestination") && state.requestedDestination==null
                && !AICraft.JSON.fromJson(previous.get("spec"),TransferWork.Spec.class).endpoint(false).equals(state.spec.endpoint(false));
        ledger.goal.add("transfer",current);
        ledger.save();
        if (changedDestination) journal.append("transfer/destination_changed",ledger.id(),state.summary());
    }

    private TransferWork.Spec validateTransfer(JsonObject args,boolean manual) {
        tools.validateShape(TransferWork.TOOL,args.keySet());
        Tools.integer(args.get("amount"),"amount",1,TransferWork.MAX_AMOUNT);
        var spec=TransferWork.Spec.read(args,WorldAccess.dimension(body.player().level()),manual);
        checkTransferBounds(spec.endpoint(true));
        checkTransferBounds(spec.endpoint(false));
        return spec;
    }

    private void checkTransferBounds(TransferWork.Endpoint endpoint) {
        var level=MachineFiles.level(server,endpoint.dimension());
        if (level==null || level.isOutsideBuildHeight(endpoint.pos()) || !level.getWorldBorder().isWithinBounds(endpoint.pos()))
            throw new IllegalArgumentException("搬运坐标超出目标维度范围。");
    }

    private static String transferProgress(TransferWork.State state) {
        String progress="搬运 · 已交付 "+state.delivered+"/"+state.amount+" · 在途 "+state.inTransit()+" · 剩余 "+(state.amount-state.delivered);
        if (state.requestedDestination!=null) progress+=" · 待改送 "+state.requestedEndpoint().dimension()+" "+state.requestedDestination;
        var deliveries=state.deliveries();
        if (deliveries.size()>1) progress+=" · "+String.join("，",deliveries.stream()
                .map(delivery -> delivery.dimension()+" "+delivery.position()+" 已收 "+delivery.delivered()).toList());
        return progress;
    }
    JsonObject directReceipt(String job) { return journal.receipt(job); }
    private Work create(String tool,JsonObject args,boolean agent) {
        if (tool.startsWith("local.")) return skills.local(body,tool.substring(6),args);
        return switch(tool) {
            case EmergencyInput.TOOL -> {
                tools.validateShape(tool,args.keySet());
                if(!agent||!emergency.ready(ledger,body,server.getTickCount(),survival.stranded()))
                    throw new IllegalArgumentException("EMERGENCY_NOT_READY 仅限近期现场受阻或持续卡水");
                var input=new EmergencyInput(body,args);
                emergency.consume(server.getTickCount());
                yield input;
            }
            case "catalog.search" -> Work.immediate(() -> PlanningCatalog.search(tools,skills,args));
            case "catalog.describe" -> Work.immediate(()->{
                String id=Tools.string(args,"id",64);
                Object description=tools.describe(id);
                if(description==null) description=PlanningCatalog.describe(id);
                if(description==null) description=skills.describe().get(id.startsWith("local.") ? id.substring(6) : id);
                return description==null?Work.Receipt.blocked("UNKNOWN_SKILL"):Work.Receipt.verified(description);
            });
            case "recovery.read" -> Work.immediate(()->{
                if(ledger.goal==null || !ledger.goal.has("recoveryScene")) return Work.Receipt.blocked("NO_RECOVERY");
                return page(ledger.goal.get("recoveryScene").toString(),args);
            });
            case "task.update" -> Work.immediate(()->{
                if (!agent || ledger.revision()==0) return Work.Receipt.blocked("NO_TASK_UPDATE");
                int revision=Tools.integer(args.get("revision"),"revision",1,ledger.revision());
                var row=ledger.goal.getAsJsonArray("updates").get(revision-1).getAsJsonObject().deepCopy();
                row.addProperty("revision",revision);
                return page(row.toString(),args);
            });
            case "detail.read","history.receipt" -> Work.immediate(()->{
                var row=journal.receipt(Tools.string(args,"job",64));
                if(row==null || agent && !ledger.id().equals(row.getAsJsonObject("data").get("tracked").getAsString())) return Work.Receipt.blocked("UNKNOWN_JOB");
                return page(row.toString(),args);
            });
            case "skills.save" -> Work.immediate(()->skills.save(args,agent?"chat":"manual"));
            case "skills.study" -> Work.immediate(()->skills.study(args,journal,agent?ledger.goal:null,body.player().level()));
            case "skills.read" -> Work.immediate(()->skills.read(args));
            case "skills.reload" -> Work.immediate(skills::reload);
            case "skills.activate" -> Work.immediate(()->skills.activate(args));
            case "skills.run" -> skills.run(body,args);
            case "route.mark" -> {
                tools.validateShape(tool,args.keySet());
                var values=args.deepCopy();
                var intent=agent?LandmarkGoal.from(ledger.instruction()):null;
                if (intent!=null && !values.has("source") && !values.has("pos") && !values.has("anchor") && !values.has("job"))
                    values.addProperty("source",intent.arrival()?"arrival":"speaker");
                var context=markContext(values,agent);
                yield Work.immediate(()->routes.mark(body,values,context));
            }
            case "machine.run" -> {
                tools.validateShape(tool,args.keySet());
                boolean canStopFault=!agent || ledger.instruction().matches("(?is).*(关闭|关掉|停机|关机|停止|turn off|shut down).*");
                yield machines.operation(Tools.string(args,"id",80),Tools.string(args,"operation",12),agent?ledger.id():null,canStopFault,Warehouse.get(args,"plan",""));
            }
            default -> tools.create(body,tool,args);
        };
    }
    private RouteBook.MarkContext markContext(JsonObject args,boolean agent) {
        JsonObject observed=null;
        String job=null;
        if (args.has("job")) {
            job=Tools.string(args,"job",64);
            var row=journal.receipt(job);
            if (row!=null) {
                var data=row.getAsJsonObject("data");
                if ((!agent || ledger.id().equals(data.get("tracked").getAsString())) && validArrival(data))
                    observed=arrivalProof(data);
            }
            if (observed==null) throw new IllegalArgumentException("VERIFIED_LANDMARK_ARRIVAL_REQUIRED");
        } else if (agent && ledger.goal.has("landmarkArrival")) {
            observed=ledger.goal.getAsJsonObject("landmarkArrival");
            job=observed.get("job").getAsString();
        }
        return new RouteBook.MarkContext(agent?ledger.goal.getAsJsonObject("messageScene"):null,observed,job,agent);
    }
    private static boolean validArrival(JsonObject data) {
        return data.has("robotSupport") && data.has("receipt")
                && data.getAsJsonObject("robotSupport").has("feet") && data.getAsJsonObject("robotSupport").has("dimension")
                && "verified".equals(data.getAsJsonObject("receipt").get("state").getAsString())
                && pureMotion(data.get("tool").getAsString());
    }
    private static JsonObject arrivalProof(JsonObject data) {
        var support=data.getAsJsonObject("robotSupport");
        var observed=new JsonObject();
        observed.add("feet",support.get("feet"));
        observed.add("dimension",support.get("dimension"));
        observed.add("support",support);
        observed.add("job",data.get("job"));
        return observed;
    }
    private static Work.Receipt page(String raw,JsonObject args) {
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,raw.length()):0;
        if (offset<raw.length() && Character.isLowSurrogate(raw.charAt(offset))) throw new IllegalArgumentException("PAGE_OFFSET_SPLITS_CHARACTER");
        int end=Math.min(raw.length(),offset+1200);
        if (end<raw.length() && Character.isLowSurrogate(raw.charAt(end))) end--;
        return Work.Receipt.verified(Map.of("text",raw.substring(offset,end),"nextOffset",end==raw.length()?-1:end));
    }
    private void start(String tool,JsonObject args,boolean agent) {
        start(tool,args,agent,null);
    }
    private void start(String tool,JsonObject args,boolean agent,JsonObject resumeWait) {
        start(tool,args,agent,resumeWait,false);
    }
    private void start(String tool,JsonObject args,boolean agent,JsonObject resumeWait,boolean manualTransfer) {
        start(tool,args,agent,resumeWait,manualTransfer,null);
    }
    private void start(String tool,JsonObject args,boolean agent,JsonObject resumeWait,boolean manualTransfer,Navigation descent) {
        if(body!=null&&body.landing())throw new IllegalStateException("LANDING_IN_PROGRESS");
        if(agent&&tool.equals(FetchWork.TOOL)&&"toss".equals(Warehouse.get(args,"delivery",""))
                &&!ledger.instruction().matches("(?s).*(丢给我|扔给我|抛给我).*"))throw new IllegalArgumentException("需要明确指定向玩家抛出");
        if(agent&&autonomous()&&tool.equals("world.use_item")&&!args.has("waitForCatch")&&args.has("look")
                &&"minecraft:fishing_rod".equals(Warehouse.get(args,"item",""))&&body.player().fishing==null){
            var target=WorldAccess.state(body.player().level(),Tools.position(args,"look"));
            if(target!=null&&target.getFluidState().is(net.minecraft.tags.FluidTags.WATER)){
                args=args.deepCopy();args.addProperty("waitForCatch",true);
            }
        }
        if(agent&&"pack.drop".equals(tool)&&!Kit.dropRequested(ledger.goal))
            throw new IllegalArgumentException("DROP_REQUIRES_PLAYER_ORDER 使用本地整理或授权寄存，禁止以抛出代替清包");
        if(agent&&"machine.feed".equals(tool))args=MachineFeed.resolveRefill(ledger.goal,machines,args);
        if(agent&&"craft.execute".equals(tool))args=TaskPlan.productionTargets(ledger.goal,body,args);
        if(agent&&ledger.goal.has("referencedProducts")&&!ledger.goal.has(TaskPlan.FIELD)
                &&Set.of("inventory.put","inventory.move","machine.deposit","machine.feed",TransferWork.TOOL,"pack.drop","pack.give").contains(tool))
            throw new IllegalArgumentException("EXPECTED_ACTUAL_PRODUCT_BATCH");
        if(agent&&resumeWait==null&&ledger.goal.get("terrainReview") instanceof JsonObject prior
                &&tool.equals(Warehouse.get(prior,"tool",""))&&args.equals(prior.get("args"))
                &&prior.get("dimension").getAsString().equals(WorldAccess.dimension(body.player().level()))
                &&body.player().level().getGameTime()-prior.get("observedAt").getAsLong()<1200)
            throw new IllegalArgumentException("TERRAIN_REPLAY_BLOCKED 旧作业影响未知，改走其他路线或根据现场重新指定剩余目标");
        boolean writes=descent!=null||worldAction(tool);
        boolean prospecting=agent && (tool.equals("mine.prospect") || tool.equals(ResourceGoal.TOOL));
        boolean resumeProspect=prospecting && resumeWait!=null;
        if(agent&&writes&&!ledger.goal.has("transfer"))
            DeliveryProof.authorize(ledger.goal,tool,args,WorldAccess.dimension(body.player().level()),machines);
        if(agent&&resumeWait==null&&descent==null&&autonomous())FieldRecovery.check(ledger.goal,body,tool,args);
        if(agent&&tool.equals("inventory.put"))InventoryRoles.beforePut(body,args,ledger.goal,engineering,this::reservedMaterial);
        if(Set.of("world.act","build.place_on").contains(tool)&&args.has("temporary")&&Tools.bool(args,"temporary")
                && (!(tool.equals("build.place_on")||"place".equals(Warehouse.get(args,"op","")))
                ||!Set.of("minecraft:crafting_table","minecraft:furnace").contains(Warehouse.get(args,"item",""))))
            throw new IllegalArgumentException("TEMPORARY_STATION_ONLY");
        if(agent && ledger.goal.get("learning").getAsBoolean() && (writes || tool.equals("skills.activate"))) throw new IllegalArgumentException("REVIEW_ONLY");
        boolean recoveryTravel=agent && (ledger.goal.has("action")||ledger.goal.has("uncertainWrite")) && recoveryMove(tool)
                && !ledger.goal.has("transfer") && (!ledger.goal.has("action")||!FetchWork.TOOL.equals(Warehouse.get(ledger.goal.getAsJsonObject("action"),"tool","")));
        if(writes && ledger.goal!=null && ledger.goal.has("action") && !resumeProspect && !recoveryTravel) throw new IllegalArgumentException("RECONCILE_FIRST");
        if(agent && writes && ledger.goal.has("uncertainWrite") && !recoveryMove(tool))
            throw new IllegalArgumentException("UNCERTAIN_WRITE_INSPECT_FIRST");
        boolean transferring=TransferWork.TOOL.equals(tool);
        String job=UUID.randomUUID().toString();
        Work next;
        if(descent!=null){
            next=descent;
        }else if (transferring) {
            var state=transfer();
            if (state==null) {
                var spec=validateTransfer(args,manualTransfer);
                state=new TransferWork.State(spec,args.get("amount").getAsInt(),transferSession,job);
                saveTransfer(state);
            }
            job=state.job;
            next=new TransferWork(body,routes,state,transferSession,this::saveTransfer);
        } else if (prospecting) {
            tools.validateShape(tool,args.keySet());
            var checkpoint=resumeProspect?AICraft.JSON.fromJson(resumeWait.get("checkpoint"),Prospecting.Checkpoint.class):null;
            var resolved=tool.equals(ResourceGoal.TOOL)?ResourceGoal.expand(body.player(),args):args;
            var prospect=new Prospecting(body,resolved,ledger.goal,checkpoint,routes,this::saveProspectSample);
            if (tool.equals(ResourceGoal.TOOL)) {
                args=args.deepCopy();
                args.add("center",resolved.get("center"));
            }
            var saved=new JsonObject();
            saved.addProperty("job",job);
            saved.addProperty("tool",tool);
            saved.addProperty("dimension",WorldAccess.dimension(body.player().level()));
            saved.addProperty("revision",ledger.revision());
            saved.add("args",args.deepCopy());
            saved.add("checkpoint",AICraft.JSON.toJsonTree(prospect.checkpoint()));
            saveProspectFooting(saved);
            ledger.goal.add(Prospecting.DEFERRED,saved);
            next=prospect;
        } else {
            var alternatives=agent&&autonomous()&&Set.of("craft.execute","items.obtain").contains(tool)
                    ?Kit.unnecessary(body,ledger.goal,args):Map.of();
            next=alternatives.isEmpty()?create(tool,args,agent):
                    Work.immediate(()->Work.Receipt.blocked("CAPABILITY_ALREADY_AVAILABLE",Map.of("substitutes",alternatives)));
        }
        if(next instanceof CraftBatch || next instanceof ObtainWork)next=facilities.wrap(body,next);
        body.miningFeedback.reset();
        call=new JsonObject();
        call.addProperty("job",job);
        call.addProperty("startTick",server.getTickCount());
        call.addProperty("feetBefore",body.player().blockPosition().toShortString());
        if(tool.equals("world.fish"))call.add("fishCenter",args.has("pos")?args.get("pos"):
                AICraft.JSON.toJsonTree(WorldAccess.coords(body.player().blockPosition())));
        if(agent){
            TaskPlan.count(ledger.goal,"operations",1);
            var baseline=ledger.goal.getAsJsonObject("decisionBaseline");
            if(baseline!=null)call.add("requestId",baseline.get("requestId"));
        }
        if (resumeProspect) call.add("resumedFrom",resumeWait.get("job"));
        call.addProperty("tool",tool);
        if(agent)call.addProperty("stateBefore",TaskActivity.fingerprint(body.player()));
        call.addProperty("scope",ObservationReport.scope(tool));
        call.add("args",args.deepCopy());
        call.addProperty("tracked",agent?ledger.id():"");
        if (agent) call.addProperty("intentRevision",ledger.revision());
        call.addProperty("dimension",WorldAccess.dimension(body.player().level()));
        call.addProperty("body",body.player().getUUID().toString());
        call.addProperty("worldAction",agent && writes && !transferring && !recoveryTravel);
        if(recoveryTravel)call.add("returnFor",ledger.goal.getAsJsonObject(ledger.goal.has("action")?"action":"uncertainWrite").get("job"));
        motionStart=Set.of("world.goto","travel.go").contains(tool) && body.player().onGround()
                ?RouteBook.location(body.player()):null;
        motionVia.clear();
        var targets=new LinkedHashSet<>(next.recoveryTargets());
        if(args.has("pos")) targets.add(WorldAccess.coords(Tools.position(args,"pos")));
        call.add("targets",AICraft.JSON.toJsonTree(targets));
        var entities = new LinkedHashSet<>(next.recoveryEntities());
        if (args.has("entity")) entities.add(UUID.fromString(args.get("entity").getAsString()).toString());
        call.add("entities",AICraft.JSON.toJsonTree(entities));
        if(agent && writes && !transferring && !recoveryTravel) {
            if(Set.of(EmergencyInput.TOOL,"world.interact","world.fish","world.use_item","world.act","pack.clean","combat.shoot","body.set_spawn").contains(tool))
                call.add("inventoryBefore",AICraft.JSON.toJsonTree(Progress.inventory(body.player())));
            ledger.goal.remove("deferredWait");
            ledger.goal.remove("recoveryScene");
            ledger.goal.add("action",call.deepCopy());
            ledger.save();
        }
        if (agent && next instanceof ObservationWait wait) {
            if (resumeWait!=null) {
                wait.restore(resumeWait.get("until").getAsLong(),resumeWait.getAsJsonObject("state"),suspendedWaits.remove(ledger.id()));
            }
            var waiting=new JsonObject();
            waiting.addProperty("tool",tool);
            waiting.add("args",args.deepCopy());
            waiting.add("dimension",call.get("dimension"));
            waiting.addProperty("until",wait.deadline());
            waiting.add("state",wait.checkpoint());
            ledger.goal.add("deferredWait",waiting);
            ledger.save();
        }
        journal.append("tool/call",agent?ledger.id():null,call);
        generation=body.generation();
        runningDimension=call.get("dimension").getAsString();
        runningTicks=0;
        if(next instanceof ProjectWork)defensePaused=false;
        if(agent)body.operations=new OperationLog(call,ledger);
        work=next;
    }
    private void finishOperations(){
        if(body!=null&&body.operations!=null){
            body.operations.attach();
            body.operations=null;
        }
    }
    private BlockPos hazardEntry;
    private ServerLevel hazardLevel;
    static dev.aicraft.baritone.utils.pathing.Favoring avoidDanger(ServerLevel world,
            dev.aicraft.baritone.utils.pathing.Favoring weights){
        var partner=AICraft.partner(world.getServer());
        if(partner==null)return weights;
        String dim=WorldAccess.dimension(world);
        for(var entry:partner.wetEntries){
            long age=world.getGameTime()-entry.tick();
            if(!entry.dimension().equals(dim)||age<0||age>600)continue;
            var pos=entry.feet();
            var s=WorldAccess.state(world,pos);
            if(s==null||!s.getFluidState().is(net.minecraft.tags.FluidTags.WATER))continue;
            weights.penalize(pos.getX(),pos.getY(),pos.getZ(),entry.count()>1?64.0:10.0);
        }
        for(var danger:partner.journal.dangers){
            long age=world.getGameTime()-danger.tick();
            if(!dim.equals(danger.dimension())||age<0||age>432000)continue;
            var pos=danger.feet();
            for(int x=-3;x<=3;x++)for(int z=-3;z<=3;z++)for(int y=-2;y<=2;y++){
                int distance=x*x+y*y+z*z;
                if(distance<=9)weights.penalize(pos.getX()+x,pos.getY()+y,pos.getZ()+z,
                        1.0+(10-distance)*(1.0-age/432001.0));
            }
        }
        return weights;
    }
    private void checkBody(){
        var p=body.player();
        if(!p.isDeadOrDying()){
            if(!p.isInLava()&&!p.isOnFire()){hazardEntry=null;hazardLevel=null;}
            else if(hazardEntry==null||hazardLevel!=p.level()){
                hazardEntry=p.blockPosition().immutable();hazardLevel=p.level();
            }
        }
        if(p.isDeadOrDying()){
            if(dead)return;
            dead=true;safeTicks=0;invalidateRequest();survival.reset();
            if(defense!=null){defense.cancel();defense=null;}
            body.endLanding();landingTicks=0;
            var event=new JsonObject();
            event.addProperty("sequence",journal.sequence());
            event.addProperty("dimension",WorldAccess.dimension(p.level()));
            event.addProperty("tick",p.level().getGameTime());
            event.add("feet",AICraft.JSON.toJsonTree(WorldAccess.coords(p.blockPosition())));
            if(hazardEntry!=null&&hazardLevel==p.level())
                event.add("hazardEntry",AICraft.JSON.toJsonTree(WorldAccess.coords(hazardEntry)));
            hazardEntry=null;hazardLevel=null;
            event.add("before",AICraft.JSON.toJsonTree(lastInventory));
            var damage=p.getLastDamageSource();
            if(damage!=null){
                event.addProperty("lastDamage",damage.getMsgId());
                if(damage.getEntity()!=null)event.addProperty("attacker",damage.getEntity().getStringUUID());
                if(damage.getDirectEntity()!=null)event.addProperty("direct",damage.getDirectEntity().getStringUUID());
            }
            if(call!=null){event.add("tool",call.get("tool"));event.add("job",call.get("job"));}
            if(work!=null)interrupt("BODY_UNAVAILABLE");
            suspendedWaits.clear();
            ledger.bodyLost(event);journal.append("body/death",activeTask(),event);
            return;
        }
        if(!body.online())return;
        if(dead){
            dead=false;safeTicks=0;survival.reset();
            if(activeTask()!=null && ledger.goal.has("transfer"))pause("CARGO_CHANGED","换体后需要核对货物。");
        }
        var event=ledger.pendingDeath();
        if(event!=null){
            Progress.afterRespawn(event,p);ledger.respawned(event);journal.append("body/respawn",activeTask(),event);
            lastInventory=Progress.inventory(p);
        }
        if(server.getTickCount()%10==0)lastInventory=Progress.inventory(p);
    }
    private void checkSafety(){
        int now=server.getTickCount();
        if(!ledger.needsSafetyCheck() || defensePaused || defense!=null || body==null || !body.online() || player()==null
                || work!=null && !ledger.state().equals("active") || ledger.transferHoldsCargo() || body.player().isInLava() || body.player().isOnFire()
                || !body.player().isAlive() || body.player().isUsingItem() || body.player().isFallFlying()
                || body.player().containerMenu!=body.player().inventoryMenu || survival.rescuing()
                || !LocalDefense.threats(body,continuity.screened(body)).isEmpty()){safeTicks=0;return;}
        if(lastSafetyTick!=now-1)safeTicks=0;
        lastSafetyTick=now;
        if(++safeTicks<40)return;
        safeTicks=0;
        var restored=ledger.restoreSafety();
        String current=ledger.id();
        if(restored.contains(current)){invalidateRequest();switched();}
        for(String id:restored)journal.append("task/threat_cleared",id,Map.of("current",id.equals(current),"safeTicks",40));
    }
    void tick() {
        try{tickPartner();}
        finally{
            if(survival.stranded()&&!survival.rescuing()&&body!=null&&body.online()
                    &&body.player().isAlive()&&body.player().isInWater()&&(work==null||!work.needsShore()))
                body.floatAtSurface();
            GuideFeed.publish(body);
        }
    }
    private void tickPartner() {
        try {
            ledger.retryCheckpoint();
            routes.retrySave();
            machines.tick();
            engineering.surveyTick();
            try{engineering.stock.tick(engineering);}
            catch(RuntimeException e){if(server.getTickCount()%100==0)AICraft.LOG.warn("库存索引刷新异常",e);}
            if(!defensePaused && player()!=null && ledger.needsSafetyCheck() && work==null)ensureForTick();
            if(body!=null) {
                body.tick();
                checkBody();
                if(body.online()&&body.player().isAlive()&&ledger.state().equals("active"))TaskPlan.sample(ledger.goal,body.player());
                int totemSlot = body.online() ? HandInventory.refillTotem(body.player(), ledger::transferReservesSlot) : -1;
                if (totemSlot >= 0) journal.append("gear/totem_refill", ledger.state().equals("active") ? ledger.id() : null,
                        Map.of("sourceSlot", totemSlot, "offhand", WorldAccess.item(body.player().getOffhandItem())));
                var arrival=body.capturePortal();
                if (arrival!=null) onPortalArrival(arrival);
            }
            if(body!=null&&body.online()&&body.player().isAlive()&&work==null&&!body.landing()&&body.player().isFallFlying())
                startLanding("正在接管滑翔");
            if(body!=null&&body.landing()){
                var progress=body.landingProgress();
                String status=body.land();
                if(++landingTicks==1||landingTicks%240==0){
                    journal.append("body/landing",activeTask(),Map.of("ticks",landingTicks,"flight",progress));
                    if(landingTicks==240)tell("仍未确认落地，继续控制滑翔，暂缓其他动作。");
                }
                if(status==null)return;
                landingTicks=0;
                SessionFeed.publish(null,"job/landing","降落收尾 · "+status);
                if(!status.equals("WATER_HANDOFF"))return;
                waterHandoff=true;
            }
            if(cancellationPending()) { removeTask(ledger.id()); return; }
            if (clearingPortal!=null) {
                if (!body.online() || !body.player().isAlive()) {
                    clearingPortal.cancel();
                    clearingPortal=null;
                } else {
                    var cleared=clearingPortal.tick();
                    if (cleared==null) return;
                    routes.clearedPortal(body,body.latestPortal());
                    journal.append("route/clear",ledger.state().equals("active")?ledger.id():null,cleared);
                    clearingPortal.cancel();
                    clearingPortal=null;
                    if (!cleared.state().equals("verified") && ledger.state().equals("active")) {
                        pause("已抵达另一侧，传送门出口尚未确认安全。");
                        return;
                    }
                }
            }
            if (body!=null && body.online()) {
                var equipped=body.flightGear().maintain(body);
                if (!equipped.isEmpty()) journal.append("gear/armor",activeTask(),equipped);
            }
            // WaterWork already owns a reversible dive. Other work can unexpectedly fall in.
            boolean managedDive=work!=null && work.needsShore();
            if(waterHandoff&&(body==null||!body.online()||!body.player().isInWater()&&!survival.rescuing()))waterHandoff=false;
            if ((!defensePaused||waterHandoff||survival.stranded()) && !managedDive && (survival.rescuing() || survival.stranded() || work!=null || activeTask()!=null || body!=null&&body.online()&&body.player().isInWater())
                    && survival.rescueTick(body,server.getTickCount(),this::suspendForWater,this::survivalEvent)) return;
            if (work instanceof TransferWork && !ledger.transferHoldsCargo() && ledger.activate(null,true)) {
                interrupt("TRANSFER_YIELDED_TO_URGENT_TASK");
                switched();
                return;
            }
            if (canParkProspecting() && ledger.hasNext(null,true)) {
                interrupt("PROSPECT_YIELDED_TO_TASK");
                if (ledger.activate(null,true)) switched();
                return;
            }
            if(tickDefense()) return;
            checkSafety();
            if (!defensePaused && survival.tick(body,server.getTickCount(),() -> work==null || work.yieldForDefense(),this::survivalEvent)) {
                if(request!=null)reviewAfterDefense=true;
                return;
            }
            if(work!=null) {
                if(!body.online() || !body.player().isAlive()) {
                    if (motionCall()) settle(Work.Receipt.partial("BODY_UNAVAILABLE",work.progress()));
                    else interrupt("BODY_UNAVAILABLE");
                    return;
                }
                if(runningTicks>=200 && runningTicks%20==0 && server.getTickCount()>=foodNotice && activeTask()!=null && autonomous()
                        && (trackedProspecting() || pureMotion(Warehouse.get(call,"tool",""))) && !managedDive
                        && body.player().onGround() && body.player().getFoodData().getFoodLevel()<=12
                        && LocalSurvival.chooseFood(body.player(),body.cargoSlot())<0 && work.yieldForDefense()){
                    String food=engineering.logistics.pullMeal(body,this::reservedMaterial);
                    if(!food.isEmpty()){
                        audit("local/food",Map.of("source","portable","item",food,"continueJob",call.get("job")));
                        return;
                    }
                    foodNotice=server.getTickCount()+1200;
                    var p=body.player();
                    // A journey may itself be the way back to food.
                    boolean suspend=(p.getFoodData().getFoodLevel()<=5 || p.getHealth()<=6)&&trackedProspecting();
                    audit("local/food_risk",Map.of("food",p.getFoodData().getFoodLevel(),"health",p.getHealth(),
                            "job",call.get("job"),"suspend",suspend,"feet",WorldAccess.coords(p.blockPosition())));
                    if(suspend){
                        settle(Work.Receipt.partial("FOOD_RESERVE_EMPTY",work.progress()));
                        Progress.replan(ledger.goal,"FOOD_RESERVE_EMPTY");ledger.saveCheckpoint();return;
                    }
                }
                var dimension=WorldAccess.dimension(body.player().level());
                if(body.generation()!=generation || !runningDimension.equals(dimension)) {
                    if(!body.player().getUUID().toString().equals(call.get("body").getAsString()) ||
                            !work.allowsTransit(dimension)) {
                        if (motionCall()) settle(Work.Receipt.partial("BODY_CHANGED",work.progress()));
                        else interrupt("BODY_CHANGED");
                        return;
                    }
                    generation=body.generation();
                    runningDimension=dimension;
                }
                Work.Receipt receipt;
                try {
                    if(call.has("intentRevision")&&(!call.get("tracked").getAsString().equals(ledger.id())
                            ||call.get("intentRevision").getAsInt()!=ledger.revision())&&!(work instanceof TransferWork))
                        receipt=Work.Receipt.partial("TASK_REVISION_CHANGED",work.progress());
                    else receipt=work.tick();
                }
                catch(RuntimeException failed) {
                    if(body.operations!=null&&body.operations.pending())throw failed;
                    if(runningTicks>0) throw failed;
                    AICraft.LOG.warn("event=task_execution_failed task={} tool={}",activeTask(),
                            call==null?null:call.get("tool").getAsString(),failed);
                    receipt=Work.Receipt.blocked("TOOL_FAILED",Map.of(
                            "error",failed.getClass().getSimpleName(),
                            "message",String.valueOf(failed.getMessage())));
                }
                if(receipt!=null) settle(receipt);
                else {
                    runningTicks++;
                    if (motionStart!=null && runningTicks%20==0 && motionVia.size()<24 && body.player().onGround()) {
                        var location=RouteBook.location(body.player());
                        if (location.dimension().equals(motionStart.dimension()) && location.pos().distSqr(motionStart.pos())>=16*16
                                && (motionVia.isEmpty() || !motionVia.getLast().equals(location.feet())))
                            motionVia.add(location.feet());
                    }
                    if (work instanceof ObservationWait wait && !call.get("tracked").getAsString().isEmpty()) {
                        if (runningTicks==1 || runningTicks%20==0) saveWaitSample(wait);
                        if (yieldObservationWait(wait)) return;
                    } else if (runningTicks%20==0 && call.get("worldAction").getAsBoolean()) {
                        var progress=AICraft.JSON.toJsonTree(work.progress());
                        var pending=ledger.goal.getAsJsonObject("action");
                        if (!progress.equals(pending.get("progress"))) {
                            pending.add("progress",progress);
                            if (Set.of("craft.execute","items.obtain").contains(call.get("tool").getAsString())){
                                pending.add("targets",AICraft.JSON.toJsonTree(work.recoveryTargets()));
                                pending.add("entities",AICraft.JSON.toJsonTree(work.recoveryEntities()));
                            }
                            if (work instanceof Prospecting && ledger.goal.has(Prospecting.DEFERRED)) saveProspectSample();
                            else ledger.saveCheckpoint();
                        }
                    }
                }
                return;
            }
            if(heldDecision!=null&&defense==null&&!survival.rescuing()){
                var resume=heldDecision;heldDecision=null;resume.run();return;
            }
            if(closed || request!=null) return;
            if(!defensePaused&&player()!=null&&body!=null&&body.online()&&body.player().isAlive()&&!ledger.transferHoldsCargo()
                    &&(ledger.goal==null||ledger.finished())&&ledger.tasks().isEmpty()&&engineering.running==null&&!engineering.analyzing&&engineering.pending.isEmpty()
                    &&engineering.logistics.needed(body.player())){
                start("pack.service",new JsonObject(),false);return;
            }
            boolean canAdvance=ledger.finished() || ledger.state().equals("waiting_input")
                    || ledger.state().equals("paused") && !defensePaused && !ledger.goal.has("manualPause");
            if (canAdvance && !ledger.queuePaused() && ledger.activate(null,false)) switched();
            if (ledger.state().equals("active") && ledger.activate(null,true)) switched();
            if(!ledger.state().equals("active") || player()==null) return;
            if(ledger.goal.has("decisionCooldown")){
                long now=server.overworld().getGameTime();
                long until=ledger.goal.get("decisionCooldown").getAsLong();
                if(!ledger.goal.has("unreadUpdate")&&now<until&&until-now<=6000)return;
                ledger.goal.remove("decisionCooldown");
                audit("local/retry_ready",Map.of("scheduledTick",until,"tick",now));
                ledger.save();
            }
            if(delay>0) { delay--; return; }
            if(!ensureForTick())return;
            if(!body.player().isAlive()) return;
            if((ledger.goal.has("replan")||ledger.goal.has("uncertainWrite"))&&!ledger.goal.has("transfer")){plan();return;}
            if (ledger.goal.has("transfer") && !ledger.goal.has("unreadUpdate")) {
                start(TransferWork.TOOL,new JsonObject(),true);
                return;
            }
            if (ledger.goal.has("deferredWait") && !ledger.goal.has("unreadUpdate")) {
                var saved=ledger.goal.getAsJsonObject("deferredWait");
                if (WorldAccess.dimension(body.player().level()).equals(saved.get("dimension").getAsString())) {
                    String tool=saved.has("tool") ? saved.get("tool").getAsString() : "inventory.wait_item";
                    start(tool,saved.getAsJsonObject("args").deepCopy(),true,saved);
                } else {
                    ledger.goal.addProperty("waitStatus","等待时机器人维度改变，请重新观察目标");
                    ledger.goal.remove("deferredWait");
                    suspendedWaits.remove(ledger.id());
                    ledger.save();
                }
                if (work!=null) return;
            }
            if (resumeProspecting()) return;
            if (ledger.goal.has(ProspectBatch.FIELD) && !ledger.goal.has("action") && !ledger.goal.has("unreadUpdate")) {
                var next=ProspectBatch.next(ledger.goal,body.player());
                if (next==null || ledger.goal.getAsJsonArray(ProspectBatch.FIELD).isEmpty()) ledger.goal.remove(ProspectBatch.FIELD);
                if (next!=null) {
                    journal.append("local/site_continue",ledger.id(),next);
                    start("mine.prospect",next,true);
                    return;
                }
                ledger.save();
            }
            var delivery=ledger.goal.getAsJsonObject(DeliveryProof.FIELD);
            if (delivery!=null && delivery.has("pendingPut") && !ledger.goal.has("action") && !ledger.goal.has("unreadUpdate")
                    && delivery.get("dimension").getAsString().equals(WorldAccess.dimension(body.player().level()))) {
                var last=ledger.goal.getAsJsonObject("lastResult");
                if (last!=null && last.has("job") && last.get("job").equals(delivery.get("outOfRangeJob"))) {
                    var route=new JsonObject();
                    route.add("pos",delivery.get("pos"));
                    PlannerArguments.applyFlightBudget("route.go",route,ledger.goal,body);
                    start("route.go",route,true);
                    delivery.remove("outOfRangeJob");
                    delivery.add("approachJob",call.get("job"));
                    ledger.save();
                    return;
                }
                if (last!=null && last.has("job") && last.get("job").equals(delivery.get("approachJob"))
                        && last.get("job").equals(ledger.goal.get("verifiedJob"))
                        && body.player().blockPosition().distSqr(Tools.position(delivery,"pos"))<=16*16) {
                    delivery.remove("approachJob");
                    start("inventory.put",delivery.getAsJsonObject("pendingPut").deepCopy(),true);
                    return;
                }
            }
            if (delivery!=null && delivery.has("inspect") && !ledger.goal.has("action")
                    && !ledger.goal.has("unreadUpdate") && delivery.get("dimension").getAsString().equals(WorldAccess.dimension(body.player().level()))) {
                delivery.remove("inspect");
                ledger.save();
                var inspect=new JsonObject();
                inspect.add("pos",delivery.get("pos"));
                start("inventory.inspect",inspect,true);
                return;
            }
            if(!continuePlan())plan();
        } catch(RuntimeException ex) {
            AICraft.LOG.warn("event=task_execution_failed task={} tool={}",activeTask(),
                    call==null?null:call.get("tool").getAsString(),ex);
            if(work!=null) interrupt("WORK_ERROR");
            if(ledger.state().equals("active")) pause("EXECUTION_ERROR","执行异常："+ex.getMessage()+"。可用 /aicraft resume 继续。");
            else tell("执行异常："+ex.getMessage());
        }
    }
    private void onPortalArrival(PortalTransit.Arrival arrival) {
        var evidence=routes.observedPortal(body,arrival);
        var departure=arrival.departure();
        routes.observedMovement(new RouteBook.Passage(
                new RouteBook.Location(WorldAccess.dimension(departure.world()),WorldAccess.coords(departure.entry())),
                new RouteBook.Location(WorldAccess.dimension(arrival.world()),WorldAccess.coords(arrival.feet())),
                departure.mode(),0,call==null?null:call.get("job").getAsString(),List.of()));
        var goalId=ledger.state().equals("active") ? ledger.id() : null;
        journal.append("route/transit",goalId,evidence);
        invalidateRequest();
        repeats=0;
        lastAttempt="";
        if (goalId!=null) {
            ledger.goal.add("lastTransit",AICraft.JSON.toJsonTree(evidence));
            ledger.save();
        }
        String dimension=WorldAccess.dimension(arrival.world());
        if (work!=null && work.allowsTransit(dimension)) return;
        if (work!=null && motionCall())
            settle(Work.Receipt.partial("PORTAL_TRANSIT",evidence));
        else if (work!=null && !runningDimension.equals(dimension)) interrupt("PORTAL_TRANSIT");
        if (arrival.departure().mode().equals("nether")) {
            if (clearingPortal!=null) clearingPortal.cancel();
            clearingPortal=new PortalCrossing(body,arrival);
        }
    }
    private boolean yieldObservationWait(ObservationWait wait) {
        if (ledger.goal.has("action") || ledger.goal.has("unreadUpdate")) return false;
        String next=ledger.readyWhileWaiting();
        if (next==null) return false;
        settle(Work.Receipt.partial("WAIT_DEFERRED_FOR_TASK",Map.of("next",next,"observation",wait.progress())));
        if (ledger.activate(next,false)) switched();
        return true;
    }

    private boolean trackedProspecting() {
        return work instanceof Prospecting && ledger.goal!=null && ledger.goal.has(Prospecting.DEFERRED)
                && ledger.id().equals(call.get("tracked").getAsString());
    }

    private boolean canParkProspecting() {
        return trackedProspecting() && body.online() && body.player().onGround() && !((Prospecting)work).needsShore();
    }

    private void saveProspectSample() {
        if (!trackedProspecting()) return;
        var saved=ledger.goal.getAsJsonObject(Prospecting.DEFERRED);
        saved.add("checkpoint",AICraft.JSON.toJsonTree(((Prospecting)work).checkpoint()));
        saveProspectFooting(saved);
        ledger.saveCheckpoint();
    }

    private void saveProspectFooting(JsonObject saved) {
        var actor=body.player();
        if (actor!=null && actor.onGround() && WorldAccess.dimension(actor.level()).equals(saved.get("dimension").getAsString())
                && SafeExcavation.safeStanding(actor.level(),actor,actor.blockPosition()))
            saved.add("feet",AICraft.JSON.toJsonTree(WorldAccess.coords(actor.blockPosition())));
    }

    private boolean resumeProspecting() {
        var saved=ledger.goal.getAsJsonObject(Prospecting.DEFERRED);
        if (saved==null) return false;
        var action=ledger.goal.getAsJsonObject("action");
        if (action!=null && !saved.get("job").equals(action.get("job"))) return false;
        if (!ledger.goal.has("unreadUpdate") && ledger.revision()==saved.get("revision").getAsInt()) {
            var actor=body.player();
            var dimension=saved.get("dimension").getAsString();
            boolean sameDimension=WorldAccess.dimension(actor.level()).equals(dimension);
            boolean near=!saved.has("feet") || actor.blockPosition().distSqr(Tools.position(saved,"feet"))<=64*64;
            if (sameDimension && (near || saved.has("returnAttempt"))) {
                start(Warehouse.get(saved,"tool","mine.prospect"),saved.getAsJsonObject("args").deepCopy(),true,saved);
                return true;
            }
            if (saved.has("feet") && !saved.has("returnAttempt")) {
                var args=new JsonObject();
                args.add("pos",saved.get("feet").deepCopy());
                args.addProperty("dimension",dimension);
                saved.addProperty("returnAttempt",true);
                ledger.goal.remove("action");
                ledger.save();
                start("route.go",args,true);
                return true;
            }
        }
        ledger.goal.remove(Prospecting.DEFERRED);
        if (action!=null && saved.get("job").equals(action.get("job"))) ledger.goal.remove("action");
        ledger.save();
        return false;
    }
    private void saveWaitSample(ObservationWait wait) {
        var saved=ledger.goal.getAsJsonObject("deferredWait");
        if (saved==null) return;
        var progress=wait.checkpoint();
        var prior=saved.getAsJsonObject("state");
        if (prior!=null) {
            var compared=progress.deepCopy();
            compared.add("samples",prior.get("samples"));
            if (compared.equals(prior)) return;
        }
        saved.add("state",progress);
        ledger.saveCheckpoint();
    }
    private void parkWait(ObservationWait wait) {
        var saved=ledger.goal.getAsJsonObject("deferredWait");
        if (saved==null) return;
        saved.add("state",wait.checkpoint());
        var ids=ledger.tasks().stream().map(task -> task.get("id")).collect(java.util.stream.Collectors.toSet());
        suspendedWaits.keySet().retainAll(ids);
        suspendedWaits.put(ledger.id(),wait);
    }
    private void suspendForWater() {
        if(request!=null)reviewAfterDefense=true;
        if (defense!=null) {
            defense.cancel();
            defense=null;
        }
        if (work==null) return;
        if (trackedProspecting()) interrupt("WATER_ESCAPE");
        else if (motionCall())
            settle(Work.Receipt.partial("WATER_ESCAPE",work.progress()));
        else if (!work.yieldForDefense()) interrupt("WATER_ESCAPE");
    }

    private boolean tickDefense() {
        if(defense==null) {
            if(cancellationPending() || defensePaused || server.getTickCount()<nextDefense) return false;
            if(body==null || !body.online() || !body.player().isAlive()) return false;
            var screened=continuity.screened(body);
            var threats=LocalDefense.threats(body,screened);
            if(threats.isEmpty()){continuity.clearPassing();return false;}
            if(work!=null && call!=null && Set.of("world.goto","travel.go","route.go","route.back","companion.move")
                    .contains(Warehouse.get(call,"tool","")) && continuity.passing(body.player(),threats,server.getTickCount()))return false;
            if(work instanceof EmergencyInput && body.generation()==generation){
                settle(Work.Receipt.partial("DEFENSE_INTERRUPTED_INPUT",work.progress()));
                return true;
            }
            if(work!=null && (body.generation()!=generation || !work.yieldForDefense())) return false;
            // Keep the inference in flight. Only consume the answer after the local reflex has ended.
            if(request!=null)reviewAfterDefense=true;
            survival.yieldToDefense();
            defense=new LocalDefense(body,screened);
            defense.continuation(continuity.begin(body,threats,server.getTickCount()),continuity.rejected);
            defenseGoal=ledger.state().equals("active") ? ledger.id() : null;
            journal.append("defense/start",defenseGoal,Map.of("idle",defenseGoal==null,"repeat",continuity.rounds,
                    "feet",WorldAccess.coords(body.player().blockPosition()),
                    "dimension",WorldAccess.dimension(body.player().level()),"threats",threats.size()));
        }
        var result=defense.tick();
        if(result==null) return true;
        continuity.finish(body,result);
        defense.cancel();
        defense=null;
        journal.append("defense/result",defenseGoal,result);
        nextDefense=server.getTickCount()+(result.code().equals(LocalDefense.THREAT_OBSTRUCTED)?0L:20L);
        if(defenseGoal==null&&ledger.goal!=null&&autonomous()&&continuity.rounds>=2
                &&result.code().equals("THREAT_PERSISTS")&&ledger.state().equals("paused")
                &&"THREAT_PERSISTS".equals(Warehouse.get(ledger.goal,"pauseCode",""))
                &&ledger.goal.has(TaskPlan.QUEUE)&&!ledger.goal.has("action")&&!ledger.goal.has("transfer")
                &&!ledger.goal.has("uncertainWrite")&&!ledger.goal.has("manualPause")&&!ledger.goal.has("unreadUpdate")){
            // The second unsuccessful defense often takes place while the task is
            // paused. Do not let its parked route restart after safety is restored.
            ledger.goal.add("lastDefense",AICraft.JSON.toJsonTree(result));
            Progress.replan(ledger.goal,"REPEATED_THREAT_CHANGE_ROUTE");
            audit("local/replan",Map.of("reason","REPEATED_THREAT_CHANGE_ROUTE","rounds",continuity.rounds));
            ledger.saveCheckpoint();
        }
        if (defenseGoal==null || ledger.goal==null || !defenseGoal.equals(ledger.id())) return true;
        ledger.goal.add("lastDefense",AICraft.JSON.toJsonTree(result));
        ledger.saveCheckpoint();
        if(result.code().equals("THREAT_PERSISTS")) {
            boolean changeRoute=autonomous()&&continuity.rounds>=2&&!ledger.goal.has("transfer")
                    &&!ledger.goal.has("uncertainWrite")&&!ledger.goal.has("unreadUpdate");
            if(work!=null && call!=null && activeTask()!=null && !ledger.goal.has("unreadUpdate")
                    && Set.of("world.goto","route.go").contains(Warehouse.get(call,"tool","")) && !call.has("returnFor")&&!changeRoute){
                var op=new JsonObject();op.add("tool",call.get("tool"));op.add("args",call.get("args").deepCopy());
                var tail=ledger.goal.getAsJsonArray(TaskPlan.QUEUE);
                var resume=new JsonArray();resume.add(op);
                if(tail!=null)resume.addAll(tail);
                settle(Work.Receipt.partial("THREAT_PERSISTS",work.progress()));
                ledger.goal.add(TaskPlan.QUEUE,resume);
                audit("activity/suspend_route",op);
            }else if (work!=null && motionCall()) settle(Work.Receipt.partial("THREAT_PERSISTS",work.progress()));
            else interrupt("THREAT_PERSISTS");
            if(changeRoute&&!ledger.goal.has("action")&&!ledger.goal.has("transfer")&&!ledger.goal.has("uncertainWrite")){
                Progress.replan(ledger.goal,"REPEATED_THREAT_CHANGE_ROUTE");
                audit("local/replan",Map.of("reason","REPEATED_THREAT_CHANGE_ROUTE","rounds",continuity.rounds));
            }
            safeTicks=0;
            pause("THREAT_PERSISTS","附近威胁尚未解除，任务进度已保存。");
        }
        return true;
    }

    private String activeTask() { return ledger.state().equals("active") ? ledger.id() : null; }

    private void survivalEvent(String event,Map<String,Object> state) {
        String task=activeTask();
        journal.append(event,task,state);
        if(event.equals("survival/water_escape")&&body!=null&&body.online()){
            var actor=body.player();
            var at=actor.blockPosition().immutable();
            var dim=WorldAccess.dimension(actor.level());
            long now=actor.level().getGameTime();
            int repeats=1;
            for(var prev:wetEntries)if(prev.dimension().equals(dim)&&prev.feet().equals(at)
                    &&now>=prev.tick()&&now-prev.tick()<=600)repeats=Math.min(3,prev.count()+1);
            wetEntries.removeIf(prev->prev.dimension().equals(dim)&&prev.feet().equals(at));
            wetEntries.addLast(new WaterEntry(dim,at,now,repeats));
            if(wetEntries.size()>12)wetEntries.removeFirst();
            if(task!=null&&repeats>=2&&!ledger.goal.has("transfer")&&!ledger.goal.has("action")&&!ledger.goal.has("uncertainWrite"))Progress.replan(ledger.goal,"REPEATED_WATER_ENTRY "+at.toShortString()+" 换岸或沿干地绕行，避免重复入水。");
        }
        if (task!=null && (event.equals("survival/recovered") || event.equals("survival/water_result"))) {
            ledger.goal.add("lastSurvival",AICraft.JSON.toJsonTree(state));
            ledger.saveCheckpoint();
            if("WATER_ESCAPE_STALLED".equals(state.get("code")) && autonomous() && !ledger.goal.has("transfer")){
                if(work!=null)interrupt("WATER_ESCAPE_STALLED");
                Progress.replan(ledger.goal,"WATER_ESCAPE_STALLED");ledger.saveCheckpoint();
            }
            if ("WATER_INLET_UNSEALED".equals(state.get("code"))) {
                if (work!=null) interrupt("WATER_INLET_UNSEALED");
                pause("已到达下方落脚点，但水道入口封堵未确认，暂停后续作业。");
            }
        }
    }
    private void settle(Work.Receipt result) {
        boolean agent=!call.get("tracked").getAsString().isEmpty();
        boolean transferring=work instanceof TransferWork;
        boolean prospecting=trackedProspecting();
        if (prospecting) ledger.goal.remove(Prospecting.DEFERRED);
        if (agent && work instanceof ObservationWait wait) {
            if (Set.of("WAIT_DEFERRED_FOR_TASK","WOKEN_BY_MESSAGE").contains(result.code())) parkWait(wait);
            else {
                ledger.goal.remove("deferredWait");
                suspendedWaits.remove(ledger.id());
            }
        }
        if (call.get("tool").getAsString().equals("route.cross") && result.state().equals("verified"))
            routes.clearedPortal(body,body.latestPortal());
        if(agent&&body.operations!=null&&body.operations.pending()&&!result.code().equals("TRANSFER_NOT_VERIFIED"))
            result=Work.Receipt.partial("EFFECT_UNCONFIRMED",Map.of("cause",result));
        finishOperations();
        work.cancel(); work=null;
        startLanding("作业结束，正在确认落地");
        var actor=body.player();
        call.addProperty("gameTime",actor.level().getGameTime());
        call.addProperty("elapsedTicks",runningTicks);
        call.addProperty("feetAfter",actor.blockPosition().toShortString());
        if(agent&&!result.state().equals("verified")){
            boolean suspended="THREAT_PERSISTS".equals(result.code())&&Set.of("world.goto","route.go").contains(call.get("tool").getAsString());
            TaskPlan.count(ledger.goal,"exceptions",1);
            if(Set.of("NO_ROUTE","NO_SAFE_DESCENT","DESCENT_OPEN_FAILED","DESCENT_NOT_CENTERED",
                    "DESCENT_UNSAFE_START","NO_INTERACTION_STANCE","NO_REACHABLE_ROUTE","NAVIGATION_STALLED",
                    "WATER_RETREAT_BLOCKED","NO_LOCAL_WATER_EXIT","UNSAFE_OR_LOST_MINING_STANCE","CONTACT_LOST",
                    "NAVIGATION_TIMEOUT","DESCENT_PATH_CHANGED").contains(result.code()))
                emergency.arm(ledger,body,server.getTickCount());
            TaskPlan.rememberFailure(ledger.goal,call,result,actor);
            var remaining=ledger.goal.remove(TaskPlan.QUEUE);
            if(!suspended)GoalScheduler.failed(ledger.goal,result);
            if(ledger.goal.has(TaskPlan.QUEUE))audit("chain/fallback",Map.of("job",call.get("job"),"reason",result.code()));
            if(remaining!=null&&!suspended)audit("chain/replan",Map.of("failedJob",call.get("job"),"reason",result.code(),"skipped",remaining));
            if("delivery".equals(Warehouse.get(call,"execution","")))ledger.goal.addProperty("deliveryBlocked",result.code());
        }
        var landed=Perception.snapshot(actor);
        if (landed.has("support")) {
            var support=landed.getAsJsonObject("support");
            support.add("dimension",landed.get("dimension"));
            support.add("feet",landed.get("feet"));
            call.add("robotSupport",support);
        }
        call.add("receipt",AICraft.JSON.toJsonTree(result));
        if(agent){
            body.miningFeedback.report(ledger.goal,call);
            InventoryRoles.record(ledger.goal,call,result);
            FieldRecovery.observe(ledger.goal,call,result,body);
            if(Set.of("inventory.put","inventory.take","inventory.move").contains(call.get("tool").getAsString()))facilities.observeFuel(actor,call,result);
            if(result.state().equals("verified")&&Set.of("world.act","build.place_on").contains(call.get("tool").getAsString())
                    &&new JsonPrimitive(true).equals(call.getAsJsonObject("args").get("temporary"))){
                var ev=call.getAsJsonObject("receipt").getAsJsonObject("evidence");
                if(ev.has("target"))FacilityManager.deployed(body,Tools.position(ev,"target"));
            }
            Progress.record(ledger.goal,call,result,actor);
            PlanningWatch.progress(ledger.goal,call);
            if(call.get("effect").getAsBoolean())repeats=0;
            audit("activity/step",Map.of("job",call.get("job"),"tool",call.get("tool"),"effect",call.get("effect"),"category",call.get("activity"),
                    "idle",TaskActivity.idle(ledger.goal),"outcome",result.code()));
        }
        if(agent && ledger.goal.has("uncertainWrite") && result.state().equals("verified") && checksUncertainWrite(call)){
            var previous=ledger.goal.remove("uncertainWrite").getAsJsonObject();
            previous.add("checkedBy",call.get("job"));
            previous.addProperty("checkedAt",actor.level().getGameTime());
            ledger.goal.add("lastUncertainWrite",previous);
            ledger.goal.remove("lastError");
            ledger.goal.remove("idleRounds");
            ledger.goal.remove("stalled");
            PlanningWatch.stageAdvanced(ledger.goal);
            errors=0;
            audit("local/review_complete",previous);
        }
        if (prospecting && !ResourceGoal.TOOL.equals(call.get("tool").getAsString())) ProspectBatch.record(ledger.goal,call);
        if (agent) {
            // Only objective deltas and completed required stages can advance the root.
            TaskPlan.record(ledger.goal,call,ledger.revision());
            DeliveryProof.record(ledger.goal,call,ledger.revision());
            PlanningWatch.sampleStage(ledger.goal,actor);
            TaskPlan.count(ledger.goal,"executionTicks",runningTicks);
            if(ledger.goal.has(TaskPlan.FIELD)){
                var pending=TaskPlan.missing(ledger.goal,actor);
                var best=ledger.goal.getAsJsonObject("bestRemaining");
                if(best==null)ledger.goal.add("bestRemaining",best=ledger.goal.getAsJsonObject(TaskPlan.FIELD).getAsJsonObject("items").deepCopy());
                for(var entry:best.entrySet()){
                    int remaining=pending.has(entry.getKey())?pending.get(entry.getKey()).getAsInt():0;
                    if(remaining<entry.getValue().getAsInt()){
                        entry.setValue(new JsonPrimitive(remaining));TaskPlan.count(ledger.goal,"objectiveAdvances",1);
                        GoalScheduler.advanceRoot(ledger.goal);
                        ledger.goal.remove("stalled");ledger.goal.remove("idleRounds");
                    }
                }
                audit("task/progress",Map.of("job",call.get("job"),"revision",ledger.revision(),"remaining",pending,
                        "tool",call.get("tool"),"state",result.state(),"code",result.code(),"ticks",runningTicks));
            }
        }
        journal.append("tool/result",agent?ledger.id():null,call);
        if (motionStart!=null && validArrival(call)) {
            var actual=RouteBook.location(actor);
            if (motionStart.dimension().equals(actual.dimension())) {
                var operation=call.get("tool").getAsString();
                var mode=operation.equals("travel.go")?call.getAsJsonObject("args").get("method").getAsString():"auto";
                var evidence=call.getAsJsonObject("receipt").getAsJsonObject("evidence");
                if (mode.equals("auto")) mode=evidence.has("transfers") && evidence.getAsJsonArray("transfers").isEmpty()?"walk":"mixed";
                routes.observedMovement(new RouteBook.Passage(motionStart,actual,mode,Math.max(1,runningTicks+1),
                        call.get("job").getAsString(),List.copyOf(motionVia)));
            }
        }
        motionStart=null;
        motionVia.clear();
        if(agent) {
            if (validArrival(call)) {
                var arrival=arrivalProof(call);
                ledger.goal.add("landmarkArrival",arrival);
                if (LandmarkGoal.sameStand(ledger.goal.getAsJsonObject("landmarkBinding"),arrival))
                    ledger.goal.add("landmarkMatchedArrival",arrival);
            }
            if (result.state().equals("verified") && call.get("tool").getAsString().equals("route.mark")) {
                var mark=call.getAsJsonObject("receipt").getAsJsonObject("evidence");
                var naming=LandmarkGoal.from(ledger.instruction());
                if (naming==null || namedAs(mark,naming.name()) || !ledger.goal.has("landmarkBinding")) {
                    ledger.goal.add("landmarkBinding",mark.deepCopy());
                    var arrival=ledger.goal.getAsJsonObject("landmarkArrival");
                    if (LandmarkGoal.sameStand(mark,arrival)) ledger.goal.add("landmarkMatchedArrival",arrival);
                }
            }
            if (result.state().equals("verified") && result.evidence() instanceof Map<?,?> ev
                    && (Boolean.TRUE.equals(ev.get("changed")) || Boolean.TRUE.equals(ev.get("replanted"))
                    || ev.get("moved") instanceof Number moved && moved.intValue()>0
                    || (ev.containsKey("deliveredDelta")?ev.get("deliveredDelta"):ev.get("delivered")) instanceof Number delivered && delivered.intValue()>0)) repeats=0;
            if(call.get("worldAction").getAsBoolean()){
                if(Set.of("TRANSFER_NOT_VERIFIED","EFFECT_UNCONFIRMED").contains(result.code()))ledger.goal.add("action",call.deepCopy());
                else ledger.goal.remove("action");
            }
            var last=call.deepCopy();
            if(last.toString().length()>3500) {
                last=Journal.compact(call);
            }
            ledger.goal.add("lastResult",last);
            if (result.state().equals("verified") && validCompletionReceipt(journal.receipt(call.get("job").getAsString()),ledger.id()))
                ledger.goal.add("verifiedJob",call.get("job"));
            if(!GoalScheduler.open(ledger.goal)&&!ledger.goal.has(TaskPlan.QUEUE)&&!ledger.goal.has("transfer")&&!ledger.goal.has("deferredWait")&&!ledger.goal.has(Prospecting.DEFERRED))
                delay=Math.max(delay,TaskActivity.backoff(ledger.goal));
            if (prospecting) ledger.saveCheckpoint();
            else ledger.save();
        } else {
            String tool=call.get("tool").getAsString();
            if(!tool.equals("pack.service")||!result.state().equals("verified")){
                var evidence=call.getAsJsonObject("receipt").get("evidence");
                String feedback=CompanionActions.summary(tool,result,evidence);
                tell(feedback==null?AICraft.JSON.toJson(result):feedback);
            }
        }
        boolean localFetch=agent&&FetchWork.TOOL.equals(call.get("tool").getAsString())&&ledger.revision()==0
                &&ledger.goal.getAsJsonObject("messageScene").has("localOrder");
        call=null;
        if(localFetch){
            var data=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject();
            var verb=switch(Warehouse.get(data,"delivery","")){
                case "keep"->"已留在机器人背包";case "toss"->"已向你抛出";case "container","machine"->"已存入";default->"已交给你";
            };
            var report=verb+" "+Warehouse.get(data,"delivered","0")+"/"+Warehouse.get(data,"amount","?")+" 件 "+Warehouse.get(data,"item","");
            if(data.has("remainder")&&data.get("remainder").getAsInt()>0)report+=" · 随身余料 "+data.get("remainder");
            if(!result.state().equals("verified")){
                boolean safe=Set.of("登记出口库存不足","没有空余背包空间","本趟背包已满","交付空间不足，余货留在机器人背包").contains(result.code());
                pause(safe?"FETCH_BLOCKED":"REVIEW_REQUIRED",result.code()+" · 已取 "+Warehouse.get(data,"loaded","0")+" 件 · "+report);return;
            }
            ledger.state("complete");journal.append("goal/completed",ledger.id(),Map.of("instruction",ledger.instruction(),"text",report));
            tell(report);return;
        }
        if (agent && result.code().equals("WATER_INLET_UNSEALED")) {
            pause("到达下方落脚点后未能确认入口封堵，已暂停采集。");
            return;
        }
        if (transferring) {
            var state=transfer();
            if (!result.state().equals("verified")) {
                if(agent && state.canRelease(result.code()) && ledger.state().equals("active")
                        && !ledger.goal.has("manualPause") && !ledger.goal.has("unreadUpdate")
                        && !ledger.goal.has("action") && !ledger.goal.has("uncertainWrite") && !ledger.transferHoldsCargo()){
                    ledger.goal.remove("transfer");
                    audit("transfer/auxiliary_blocked",Map.of("job",state.job,"reason",result.code(),"balance",result.evidence()));
                    ledger.save();
                    return;
                }
                var progress=transferProgress(state)+" · "+TransferWork.pauseMessage(result.code())+" · 处理后用 /aicraft resume";
                pause(progress);
            } else {
                ledger.goal.remove("transfer");
                ledger.goal.remove("reason");
                var message=transferProgress(state);
                if (state.spec.finishGoal()&&!ledger.goal.has(TaskPlan.FIELD)&&!ledger.goal.has(DeliveryProof.FIELD)
                        &&!ledger.goal.has("stageObjective")&&!ledger.goal.has("needsFinalScope")
                        &&!ledger.goal.has("uncertainWrite")
                        &&(!(ledger.goal.get("unmetStages") instanceof JsonObject unmet)||unmet.isEmpty())
                        &&!GoalScheduler.open(ledger.goal)&&!ledger.goal.has(TaskPlan.QUEUE)) {
                    ledger.state("complete");
                    journal.append("goal/completed",ledger.id(),Map.of("instruction",ledger.instruction(),"text",message,"job",state.job));
                } else ledger.save();
                tell(message);
            }
            return;
        }
        if (agent && result.evidence() instanceof Map<?,?> draft) {
            if (result.code().equals("MACHINE_DETAIL_REQUESTED")) finishTeachingQuestion(String.valueOf(draft.get("question")));
            else if (Set.of("MACHINE_TEACH_INCOMPLETE","MACHINE_IDENTITY_INCOMPLETE").contains(result.code())
                    && draft.get("missing") instanceof List<?> missing) {
                String fields=String.join("、",missing.stream().map(String::valueOf).toList());
                finishTeachingQuestion(draft.containsKey("id") ? "已保存机器 "+draft.get("id")+" 的资料。请补充 "+fields
                        +"。可用 @补充机器 "+draft.get("id")+" 回复。" : "请提供 "+fields+"，然后用 @注册机器 补充。");
            }
        }
    }
    private void finishTeachingQuestion(String question) {
        journal.append("answer",ledger.id(),Map.of("text",question));
        ledger.state("complete");
        tell(question);
    }
    private boolean localRoute() {
        var goal=ledger.goal;
        if (ledger.revision()!=0 || goal.get("learning").getAsBoolean() || goal.has("transfer")
                || goal.has("action") || goal.has("checkpoint") || goal.has("lastError") || goal.has("unreadUpdate")) return false;
        var args=LocalRoute.parse(ledger.instruction(),routes);
        if (args==null) return false;
        var last=goal.getAsJsonObject("lastResult");
        if (last!=null && (!goal.has("verifiedJob") || !goal.get("verifiedJob").equals(last.get("job"))
                || !validCompletionReceipt(journal.receipt(last.get("job").getAsString()),ledger.id()))) return false;
        var destination=routes.destination(body,args);
        var world=MachineFiles.level(body.player().level().getServer(),destination.dimension());
        if (world==null || world.isOutsideBuildHeight(destination.pos())
                || !world.getWorldBorder().isWithinBounds(destination.pos())) return false;
        var decision=LocalRoute.decision(args,destination,body,last);
        if (decision==null) return false;
        journal.append("local/route",ledger.id(),decision);
        dispatch(decision);
        return true;
    }

    private boolean autonomous(){
        return engineering.logistics.options.autonomous||Progress.delegated(ledger.instruction());
    }
    private boolean continuePlan(){
        var goal=ledger.goal;
        if(goal.has("action")||goal.has("unreadUpdate")||goal.has("transfer")||goal.has("lastError"))return false;
        GoalScheduler.advance(goal,body.player());
        var queue=goal.getAsJsonArray(TaskPlan.QUEUE);
        JsonObject op=null;
        String mode=queue==null?"delivery":"chain";
        try{
            if(queue!=null){
                if(autonomous()&&!queue.isEmpty()&&!goal.has(DeliveryProof.FIELD)
                        &&Set.of("world.fish","resource.gather","mine.prospect","items.obtain","world.sweep","craft.execute")
                            .contains(Warehouse.get(queue.get(0).getAsJsonObject(),"tool",""))
                        &&!queue.toString().contains("\"slot\"")){
                    var changes=engineering.logistics.organize(body,this::reservedMaterial,8);
                    if(!changes.isEmpty())audit("local/prepare_space",changes);
                }
                op=TaskPlan.resolveNext(goal,queue,body.player(),journal,ledger.revision());
                if(queue.isEmpty())goal.remove(TaskPlan.QUEUE);
                if(op==null){ledger.save();return true;}
            }else op=TaskPlan.nextDelivery(goal,body.player());
            if(op==null)return false;
            audit("local/"+mode,op);
            dispatch(op);
            if(call!=null)call.addProperty("execution",mode);
            ledger.save();
            return true;
        }catch(IllegalArgumentException|IllegalStateException bad){
            goal.remove(TaskPlan.QUEUE);
            if(queue!=null&&work==null&&GoalScheduler.rejectBeforeStart(goal,String.valueOf(bad.getMessage()))){
                audit("local/alternative",Map.of("reason",String.valueOf(bad.getMessage()),"pending",goal.has(GoalScheduler.PENDING)));
                ledger.save();return true;
            }
            GoalScheduler.end(goal,"blocked",String.valueOf(bad.getMessage()),false);
            if(queue==null)goal.addProperty("deliveryBlocked",String.valueOf(bad.getMessage()));
            if(op==null)op=new JsonObject();
            goal.add("lastError",AICraft.JSON.toJsonTree(Map.of("reason",String.valueOf(bad.getMessage()),"operation",op)));
            audit("local/replan",Map.of("operation",op,"reason",String.valueOf(bad.getMessage())));
            ledger.save();
            return false;
        }
    }
    // The write identity belongs to the ledger. A later navigation receipt must not replace it.
    private boolean reviewableUse(JsonObject action){
        if(action==null)return false;
        String tool=Warehouse.get(action,"tool","");
        var args=action.getAsJsonObject("args");
        if(args==null)return false;
        if(Set.of("world.fish","world.use_item","pack.organize","pack.clean","pack.select_tool",
                "pack.equip","pack.restock_slot","pack.service","pack.unbundle","world.collect","world.sweep",
                "world.traverse","combat.attack","combat.shoot","combat.engage","combat.clear").contains(tool))return true;
        var target=OperationReview.blockTarget(action);
        if(target==null||!WorldAccess.dimension(body.player().level()).equals(Warehouse.get(action,"dimension","")))return false;
        var at=new JsonObject();
        at.add("pos",target);
        var pos=Tools.position(at,"pos");
        var state=WorldAccess.state(body.player().level(),pos);
        return state!=null&&!state.hasBlockEntity()&&WorldGuard.risk(body.player().level(),pos).isEmpty();
    }
    private boolean motionCall(){
        return pureMotion(call.get("tool").getAsString()) || EmergencyInput.motion(call);
    }
    private void recoverMotion(JsonObject interrupted,String field){
        var observation=Map.of("previous",interrupted.has("state")?interrupted:Journal.compact(interrupted),
                "current",Perception.snapshot(body.player()));
        var goal=ledger.goal;
        goal.add("motionInterrupted",AICraft.JSON.toJsonTree(observation));
        goal.remove(field);
        goal.remove("recoveryScene");
        if(EmergencyInput.motion(interrupted)){
            goal.remove(TaskPlan.QUEUE);
            goal.remove("lastError");
            goal.addProperty("replan","REPLAN_FROM_CURRENT_SCENE");
            if(field.equals("uncertainWrite"))PlanningWatch.recoveredLegacyMotion(goal);
        }
        ledger.save();
        journal.append("job/motion_recovered",ledger.id(),observation);
    }
    private boolean localReview(){
        var goal=ledger.goal;
        if(goal.has("transfer")||goal.has("unreadUpdate")||goal.get("learning").getAsBoolean())return false;
        var action=goal.getAsJsonObject("action");
        var legacy=goal.getAsJsonObject("uncertainWrite");
        if(action==null && EmergencyInput.motion(legacy) && legacy.has("job")
                && "interrupted".equals(Warehouse.get(legacy,"state",""))
                && !ledger.transferHoldsCargo() && !goal.has(DeliveryProof.FIELD) && !goal.has("deferredWait")){
            recoverMotion(legacy,"uncertainWrite");
            return false;
        }
        var terrain=action!=null?action:goal.getAsJsonObject("uncertainWrite");
        if(OperationReview.terrain(terrain)&&(action==null||journal.receipt(action.get("job").getAsString())==null)
                &&!ledger.transferHoldsCargo()&&!goal.has(DeliveryProof.FIELD)
                &&!(action!=null&&goal.has("uncertainWrite"))&&!goal.has("deferredWait")){
            var record=OperationReview.abandonTerrain(terrain,body.player());
            journal.append("job/reconciled",ledger.id(),record);
            goal.add("terrainReview",record);
            goal.remove("action");
            goal.remove("uncertainWrite");
            goal.remove("recoveryScene");
            goal.remove(TaskPlan.QUEUE);
            goal.remove(ProspectBatch.FIELD);
            goal.remove(ProspectBatch.REMAINING);
            GoalScheduler.end(goal,"interrupted","TERRAIN_REVIEWED_UNKNOWN",false);
            goal.remove("lastError");
            goal.addProperty("replan","REPLAN_FROM_CURRENT_SCENE");
            // An abandoned, unverified terrain action must not buy new planning turns.
            errors=0;
            ledger.save();
            return false;
        }
        boolean inventory=OperationReview.inventory(action);
        if((reviewableUse(action)&&!action.has("writeIntent")
                ||(inventory||OperationReview.storage(action,goal)!=null)&&journal.receipt(action.get("job").getAsString())==null)
                && !goal.has("uncertainWrite") && !ledger.transferHoldsCargo()){
            var scene=Perception.recovery(body.player(),action);
            goal.add("recoveryScene",scene);
            var review=new JsonObject();
            review.add("reconcile",action.get("job"));review.addProperty("outcome","unknown");
            review.addProperty("checkpoint","作业中断，盘点现有物资，禁止直接重放");
            reconcile(review);
            goal.remove("lastError");
            goal.addProperty("replan",inventory?"REVIEW_CURRENT_STOCK":"UNVERIFIED_INTERACTION");
            ledger.save();
        }
        var uncertain=goal.getAsJsonObject("uncertainWrite");
        if(!goal.has("action")&&uncertain!=null&&!ledger.transferHoldsCargo()){
            boolean stock=OperationReview.inventory(uncertain);
            var storage=OperationReview.storage(uncertain,goal);
            if(!stock&&storage==null&&OperationReview.needsProof(uncertain)){
                pause("WRITE_PROOF_REQUIRED","中断操作 "+Warehouse.get(uncertain,"tool","")+" 缺少可自动核实的写入凭证，已禁止重放。请核对现场并处理原作业后再继续。");
                return true;
            }
            if(!uncertain.has("inspectionStarted")&&(stock||DeliveryProof.current(storage,body.player().level()))){
                var args=new JsonObject();
                if(storage!=null)args.add("pos",storage.get("pos"));
                uncertain.addProperty("inspectionStarted",true);
                audit("local/review",Map.of("job",uncertain.get("job"),"inspection","inventory.inspect","args",args));
                TaskPlan.count(goal,"localInspections",1);
                start("inventory.inspect",args,true);return true;
            }
        }
        if(!goal.has("action")&&reviewableUse(uncertain)&&!uncertain.has("localInspection")){
            String operation=Warehouse.get(uncertain,"tool","");
            boolean inspectBlock=OperationReview.blockTarget(uncertain)!=null;
            String inspection=inspectBlock?"world.block":"body.status";
            var args=new JsonObject();
            if(inspectBlock)args.add("pos",OperationReview.blockTarget(uncertain));
            uncertain.addProperty("localInspection",true);
            audit("local/review",Map.of("job",uncertain.get("job"),"operation",operation,"inspection",inspection));
            TaskPlan.count(goal,"localInspections",1);
            start(inspection,args,true);return true;
        }
        return false;
    }
    private void plan() {
        var interruptedFetch=ledger.goal.getAsJsonObject("action");
        if(interruptedFetch!=null&&suspendedFetch!=null&&suspendedJob.equals(Warehouse.get(interruptedFetch,"job",""))){
            if(!suspendedFetch.canContinue(body)||generation!=body.generation()||!WorldAccess.dimension(body.player().level()).equals(runningDimension)){
                pause("暂停期间机器人或货物已变动，请核对背包后处理原订单。");return;
            }
            work=suspendedFetch;suspendedFetch=null;
            call=interruptedFetch.deepCopy();call.remove("reason");
            journal.append("local/fetch_resumed",ledger.id(),call);return;
        }
        var root=ledger.goal.getAsJsonObject(TaskPlan.FIELD);
        if(root!=null&&root.keySet().equals(Set.of("items"))&&ledger.goal.has(ProjectPlan.FIELD)
                &&!ledger.goal.has(DeliveryProof.FIELD)&&!ledger.goal.has("transfer")&&!ledger.goal.has("action")
                &&GoalScheduler.metric(ledger.goal,"objectiveAdvances")==0&&journal.rejectedDeclaration(ledger.id(),root)){
            ledger.goal.add("stageObjective",ledger.goal.remove(TaskPlan.FIELD));
            ledger.goal.remove("bestRemaining");
            ledger.save();
            audit("task/objective_recovered",root);
        }
        if(autonomous()&&ledger.goal.has(ProjectPlan.FIELD)&&!ledger.goal.has("action")
                &&!ledger.goal.has("uncertainWrite")&&!ledger.goal.has("transfer")&&!ledger.goal.has(DeliveryProof.FIELD)
                &&!ledger.goal.has("referencedProducts")&&!ledger.goal.has("unreadUpdate")){
            var g=ledger.goal;
            boolean legacy=root!=null&&root.keySet().equals(Set.of("items","produce"))
                    &&!TaskPlan.productionOrder(g)&&journal.implicitObjective(ledger.id(),root)
                    &&g.has("projectStack")&&!GoalScheduler.open(g)&&!g.has(TaskPlan.QUEUE);
            if(legacy){
                g.remove(TaskPlan.FIELD);g.remove("bestRemaining");g.remove("remaining");
                g.remove("completionReview");g.remove("lastError");
                // Preserve the old notes for inspection, never restore their action queue.
                var oldPlan=new JsonObject();
                for(String k:List.of(ProjectPlan.FIELD,"projectStack","stageObjective","checkpoint","resumeHint"))
                    if(g.has(k))oldPlan.add(k,g.get(k));
                audit("task/legacy_plan_archived",oldPlan);
                audit("task/objective_recovered",root);
            }
            int retired=GoalScheduler.retireClosedSteps(g);
            if(legacy||retired>0){
                audit("task/plan_reconciled",Map.of("retiredSteps",retired,"implicitProduction",legacy));
                g.addProperty("replan","复核原委托及已实现成果，忽略失效的方案步骤，不要重做已经完成的前置工作。");
                if(legacy){
                    g.remove("completionBlock");g.remove("projectCorrection");
                    g.remove("projectStack");g.remove("resumeHint");
                    g.remove("stageObjective");g.remove("checkpoint");g.remove("stage");
                    g.remove(ProjectPlan.FIELD);g.remove(ProjectPlan.BASE);
                    g.addProperty("needsFinalScope",true);
                }
                ledger.save();
            }
        }
        if(localReview())return;
        if(autonomous()&&!ledger.goal.get("learning").getAsBoolean()&&!ledger.goal.has("action")
                &&!ledger.goal.has("transfer")&&!ledger.goal.has("uncertainWrite")&&!ledger.goal.has("unreadUpdate")
                &&!ledger.goal.has(TaskPlan.QUEUE)&&!GoalScheduler.open(ledger.goal)
                &&!ledger.goal.has(DeliveryProof.FIELD)&&!ledger.goal.has(Prospecting.DEFERRED)){
            if(!ledger.goal.has("deferredWait")&&!body.landing()){
                var sites=RespawnDescent.candidates(ledger.goal,body);
                if(!sites.isEmpty()){
                    var args=new JsonObject();
                    args.addProperty("candidates",sites.size());
                    start(RespawnDescent.TOOL,args,true,null,false,RespawnDescent.walk(body,sites));
                    return;
                }
            }
            var organized=engineering.logistics.organize(body,this::reservedMaterial);
            if(!organized.isEmpty()){
                audit("local/organize",organized);
                ledger.goal.add("packCare",AICraft.JSON.toJsonTree(organized));
                ledger.save();return;
            }
            if(!ledger.goal.has("deferredWait")&&!body.landing()&&!ledger.goal.has("lastError")&&!cancellationPending()
                    && !defensePaused && !ledger.transferHoldsCargo()){
                var step=FieldRecovery.next(ledger.goal,body,engineering.logistics,this::reservedMaterial);
                if(step!=null){
                    try {start(step.tool(),step.args(),true);return;}
                    catch(IllegalArgumentException rejected){
                        FieldRecovery.report(ledger.goal,body.player(),ledger.goal.getAsJsonObject("spaceRecovery"),"REJECTED");
                        ledger.goal.remove("spaceRecovery");
                        audit("local/storage_rejected",Map.of("reason",String.valueOf(rejected.getMessage())));
                    }
                }
            }
            if(server.getTickCount()>=foodServiceAfter&&engineering.logistics.canRefillFood(body)){
                foodServiceAfter=server.getTickCount()+3600;
                var service=new JsonObject();service.addProperty("foodOnly",true);
                audit("local/refill_food",Map.of("hunger",body.player().getFoodData().getFoodLevel()));
                start("pack.service",service,true);return;
            }
            if(facilities.readyForCleanup(body.player())){
                var pending=new JsonObject();pending.addProperty("pendingOnly",true);
                start("facility.recover",pending,true);return;
            }
        }
        var sceneAtOrder=ledger.goal.getAsJsonObject("messageScene");
        if(sceneAtOrder!=null&&sceneAtOrder.has("localOrder")&&ledger.revision()==0&&!ledger.goal.has("action")
                &&!ledger.goal.has("lastResult")&&!ledger.goal.has("transfer")){
            var args=sceneAtOrder.getAsJsonObject("localOrder").deepCopy();
            journal.append("local/fetch",ledger.id(),args);
            start(FetchWork.TOOL,args,true);return;
        }
        if (!ledger.goal.has("replan") && !ledger.goal.has("uncertainWrite") && localRoute()) return;
        var scene=Perception.nearby(body.player());
        scene.add("temporaryStations",facilities.summary());
        if (!planner.available()) { pause("MODEL_UNAVAILABLE","请设置模型密钥后恢复目标。"); return; }
        if (ledger.goal.has("action")) {
            var interrupted=ledger.goal.getAsJsonObject("action");
            var tool=interrupted.get("tool").getAsString();
            var saved=journal.receipt(interrupted.get("job").getAsString());
            var completed=saved==null?null:saved.getAsJsonObject("data");
            if(completed!=null&&completed.has("receipt")&&ledger.goal.get("id").equals(completed.get("tracked"))
                    &&completed.get("intentRevision").getAsInt()==ledger.revision()
                    &&!Set.of("TRANSFER_NOT_VERIFIED","EFFECT_UNCONFIRMED").contains(Warehouse.get(completed.getAsJsonObject("receipt"),"code",""))){
                TaskPlan.record(ledger.goal,completed,ledger.revision());
                DeliveryProof.record(ledger.goal,completed,ledger.revision());
                ledger.goal.remove("action");ledger.goal.remove("recoveryScene");
                ledger.goal.add("lastResult",Journal.compact(completed));
                ledger.save();
            }else if ((pureMotion(tool) || EmergencyInput.motion(interrupted)) && !interrupted.has("receipt")) {
                recoverMotion(interrupted,"action");
            } else {
                var observation=Perception.recovery(body.player(),interrupted);
                ledger.goal.add("recoveryScene",observation);
            }
        }
        if(!ledger.goal.has("lastRootRequest"))ledger.goal.addProperty("lastRootRequest",GoalScheduler.metric(ledger.goal,"requests"));
        PlanningWatch.stalled(ledger.goal);
        PlanningWatch.sampleStage(ledger.goal,body.player());
        int stalled=PlanningWatch.stalled(ledger.goal);
        String recoveryHint=FieldRecovery.recoveryHint(ledger.goal,body.player());
        if(recoveryHint.isEmpty())ledger.goal.remove("fieldBlock");
        if(stalled>=20&&!ledger.goal.has("unreadUpdate")){
            boolean pendingWrite=ledger.goal.has("uncertainWrite")||ledger.goal.has("action");
            if(!pendingWrite && autonomous() && !defensePaused && !ledger.transferHoldsCargo()
                    && !ledger.goal.has(DeliveryProof.FIELD) && !ledger.goal.get("learning").getAsBoolean()
                    && !cancellationPending() && PlanningWatch.tryRecovery(ledger.goal)){
                if(!recoveryHint.isEmpty())ledger.goal.addProperty("replan",recoveryHint);
                ledger.goal.addProperty("decisionCooldown",server.overworld().getGameTime()+1200);
                audit("local/progress_cooldown",Map.of("ticks",1200,"requests",4,"watch",PlanningWatch.diagnostics(ledger.goal)));
                ledger.save();
                return;
            }
            pause("NO_PROGRESS",pendingWrite
                    ?"连续规划未能核实中断操作，已保留保护并暂停请求。请核对作业现场后再继续。"
                    :!recoveryHint.isEmpty()?"阶段未推进，已暂停。最近阻塞 "+recoveryHint
                    :ledger.goal.getAsJsonObject(PlanningWatch.FIELD).has("supportAt")
                    ?"已有局部成果，仍未完成阶段目标，已暂停规划。请核对当前阶段并补充指令或继续。"
                    :"连续规划未取得可验证进展，已暂停请求并保存进度。可补充指令或用 /aicraft resume 继续。");
            return;
        }
        var context=ledger.goal.deepCopy();
        SiteMemory.present(context,body);
        if(!recoveryHint.isEmpty()&&(stalled>=12||context.getAsJsonObject(PlanningWatch.FIELD).has("resumes"))
                &&!context.has("action")&&!context.has("uncertainWrite")&&!context.has("transfer")&&!context.has("replan"))
            context.addProperty("replan",recoveryHint);
        if(context.get("castReview") instanceof JsonObject review && (review.get("until").getAsLong()<=body.player().level().getGameTime()
                || !WorldAccess.dimension(body.player().level()).equals(Warehouse.get(review,"dimension",""))
                || !new JsonPrimitive(ledger.revision()).equals(review.get("intentRevision"))))context.remove("castReview");
        if(context.get("recentHazards") instanceof JsonArray hazards){
            long now=body.player().level().getGameTime();
            for(int i=hazards.size()-1;i>=0;i--){
                var hazard=hazards.get(i).getAsJsonObject();
                long age=now-hazard.get("tick").getAsLong();
                if(age<0||age>24000||!WorldAccess.dimension(body.player().level()).equals(Warehouse.get(hazard,"dimension","")))hazards.remove(i);
            }
            if(hazards.isEmpty())context.remove("recentHazards");
        }
        if(emergency.ready(ledger,body,server.getTickCount(),survival.stranded()))
            context.addProperty("emergencyReady",EmergencyInput.HELP);
        var toolSnapshot=MiningFeedback.describe(body,context,scene);
        context.addProperty("autonomous",autonomous());
        {
            scene.add("slots",TaskActivity.slots(body.player()));
            scene.add("miningSupplies",MiningFeedback.supplies(body));
            scene.add("usableTools",AICraft.JSON.toJsonTree(Kit.facts(body)));
            scene.add("inventoryCounts",AICraft.JSON.toJsonTree(Progress.inventory(body.player())));
            scene.add("packPressure",engineering.logistics.planningPressure(body,this::reservedMaterial));
            int nutrition=LocalSurvival.foodNutrition(body.player(),body.cargoSlot());
            scene.addProperty("safeFoodNutrition",nutrition);
            var foodRisks=new JsonObject();
            for(int i=0;i<36;i++){
                var stack=body.player().getInventory().getItem(i);
                var risk=FoodRisk.inspect(stack);
                if(!risk.isEmpty())foodRisks.add(WorldAccess.item(stack),AICraft.JSON.toJsonTree(risk));
            }
            if(!foodRisks.isEmpty())scene.add("foodRisks",foodRisks);
            if(nutrition==0&&body.player().getFoodData().getFoodLevel()<=12)
                scene.addProperty("foodPriority","无可直接食用的储备，先确认补给点和安全返程；停止向未知区域推进");
        }
        if(context.has(TaskPlan.FIELD))context.add("remaining",TaskPlan.missing(context,body.player()));
        if(context.get("stageObjective") instanceof JsonObject stage){
            stage.add("missingNow",ProjectPlan.missing(ledger.goal,body.player()));
        }
        if(context.get("updates") instanceof JsonArray updates&&!updates.isEmpty()){
            var latest=updates.get(updates.size()-1).getAsJsonObject();
            if(latest.has("text"))context.add("latestInstruction",latest.get("text"));
        }
        var review=ProjectPlan.review(context);
        if(review!=null)context.add("projectReview",review);
        context.add("rootFocus",GoalScheduler.focus(context));
        if(!ledger.history.isEmpty())context.add("completedHistory",AICraft.JSON.toJsonTree(ledger.history));
        var messages=PlanningContext.build(context,scene,tools,skills,journal,machines.summaries("",16));
        var lastError=ledger.goal.getAsJsonObject("lastError");
        boolean shorterRetry=lastError!=null && (errors>=2 || lastError.has("outputTruncated") && lastError.get("outputTruncated").getAsBoolean());
        String task=ledger.id();
        int revision=ledger.revision();
        // A scheduled progress reminder should not change the provider's inference profile.
        var budget=PlanningBudget.next(ledger.goal,revision);
        long requestId=journal.sequence()+1;
        var frame=sessionContext.prepare(task,revision,messages);
        messages=frame.messages();
        var invocation=planner.request(messages,task,budget.reason(),shorterRetry);
        var pending=invocation.result();
        var started=System.nanoTime();
        var metadata=new LinkedHashMap<>(invocation.metadata());
        metadata.put("requestId",requestId);
        metadata.put("intentRevision",revision);
        metadata.put("contextSha256",contextFingerprint(messages));
        metadata.put("snapshot",frame.reset());
        if(frame.reset())metadata.put("snapshotReason",sessionContext.resetReason());
        metadata.put("appendedChars",frame.added());
        metadata.put("contextMessages",messages.size());
        TaskPlan.count(ledger.goal,frame.reset()?"snapshots":"deltas",1);
        metadata.put("commonPrefixChars",cacheUsage.prefix(task,messages));
        metadata.put("contextChars",messages.stream().mapToInt(m->m.get("content").length()).sum());
        metadata.put("idleRounds",TaskActivity.idle(ledger.goal));
        metadata.put("rootFocus",context.get("rootFocus"));
        if(review!=null)metadata.put("projectReview",review);
        long clock=System.nanoTime();
        while(!recentRequests.isEmpty()&&clock-recentRequests.getFirst()>=60_000_000_000L)recentRequests.removeFirst();
        recentRequests.addLast(clock);
        metadata.put("requestsIn60s",recentRequests.size());
        metadata.put("decisionCause",ledger.goal.has("action")?"recovery":ledger.goal.has("lastError")?"invalid":
                ledger.goal.has("replan")?"changed_scene":ledger.goal.has("unreadUpdate")?"player_update":
                ledger.goal.has("stalled")?"stalled":ledger.goal.has("lastResult")?"work_exhausted":"initial");
        var baseline=new JsonObject();
        baseline.addProperty("requestId",requestId);
        var previous=ledger.goal.getAsJsonObject("decisionBaseline");
        var outcome=new JsonObject();
        for(String key:List.of("operations","effects","objectiveAdvances","milestones","executionTicks","exceptions","localSteps","waitMs")){
            long now=GoalScheduler.metric(ledger.goal,key);
            baseline.addProperty(key,now);
            if(previous!=null&&previous.has(key))outcome.addProperty(key,now-previous.get(key).getAsLong());
        }
        if(previous!=null){
            outcome.add("requestId",previous.get("requestId"));
            metadata.put("previousDecision",outcome);
        }
        ledger.goal.add("decisionBaseline",baseline);
        if (Boolean.getBoolean("aicraft.recordPlanning")) metadata.put("messages",messages);
        TaskPlan.count(ledger.goal,"requests",1);
        metadata.put("trigger",ledger.goal.has("lastError")?"retry":ledger.goal.has("lastResult")?"after_tool":"initial");
        journal.append("model/request",task,metadata);
        if (budget.update()!=null) {
            ledger.goal.add(PlanningBudget.FIELD,budget.update());
            ledger.save();
        }
        request=pending;
        int inputState=TaskActivity.fingerprint(body.player());
        long bodyVersion=body.generation();
        pending.whenComplete((response,error)->server.execute(()->{
            if(closed||request!=pending)return;
            long received=System.nanoTime();
            Runnable deliver=()->{
                if(closed || request!=pending) return;
                boolean recheck=reviewAfterDefense;
                reviewAfterDefense=false;
                request=null;
                if (!ledger.state().equals("active") || !task.equals(ledger.id()) || revision!=ledger.revision()) return;
                var resultMetadata=new LinkedHashMap<String,Object>();
                resultMetadata.put("requestId",requestId);
                resultMetadata.put("intentRevision",revision);
                resultMetadata.put("elapsedMs",(received-started)/1_000_000);
                if(recheck)resultMetadata.put("localInterruptionMs",(System.nanoTime()-received)/1_000_000);
                resultMetadata.put("received",error==null);
                if (response!=null) resultMetadata.putAll(response.usage());
                else if(error!=null&&(error.getCause()==null?error:error.getCause()) instanceof Model.Incomplete partial)
                    resultMetadata.putAll(partial.usage);
                TaskPlan.count(ledger.goal,"waitMs",((Number)resultMetadata.get("elapsedMs")).longValue());
                CacheUsage.record(ledger.goal,resultMetadata,frame.reset());
                journal.append("model/result",task,resultMetadata);
                if (error != null) {
                    var cause = error.getCause() == null ? error : error.getCause();
                    if(!frame.reset()&&Set.of("HTTP_400","HTTP_413","HTTP_422").contains(String.valueOf(cause.getMessage()))){
                        sessionContext.clear();
                        audit("model/snapshot_retry",Map.of("reason",String.valueOf(cause.getMessage())));
                        TaskPlan.count(ledger.goal,"snapshotRetries",1);
                        delay=20;ledger.save();return;
                    }
                    retry("MODEL_REQUEST_FAILED", Map.of("error", cause.getClass().getSimpleName(),
                            "message", String.valueOf(cause.getMessage())));
                    return;
                }
                ledger.goal.remove("connectionRetries");
                if(recheck){
                    boolean changed=body==null||!body.online()||!body.player().isAlive()||body.generation()!=bodyVersion
                            ||inputState!=TaskActivity.fingerprint(body.player())||body.player().getHealth()<=6;
                    audit("model/after_defense",Map.of("requestId",requestId,"changed",changed));
                    if(changed){ledger.save();return;}
                }
                ledger.goal.add("toolBaseline",toolSnapshot);
                ledger.goal.remove("slowMining");
                JsonObject decision = null;
                try {
                    decision = TaskPlan.decision(response.content());
                    journal.append("model/decision",task,Map.of("requestId",requestId,"intentRevision",revision,"decision",decision));
                    JsonObject project=null;
                    boolean proposedProject=decision.has(ProjectPlan.FIELD);
                    if(proposedProject){
                        try{
                            if(!decision.has("reconcile"))project=ProjectPlan.prepare(ledger.goal,decision,scene,journal::receipt);
                        }catch(IllegalArgumentException invalidNote){
                            if(ledger.goal.get(ProjectPlan.FIELD) instanceof JsonObject current&&current.has("ordered")
                                    ||decision.get(ProjectPlan.FIELD) instanceof JsonObject patch&&patch.has("ordered"))throw invalidNote;
                            ledger.goal.addProperty("projectCorrection",String.valueOf(invalidNote.getMessage()));
                            audit("project/ignored",Map.of("reason",String.valueOf(invalidNote.getMessage())));
                        }
                        decision.remove(ProjectPlan.FIELD);
                    }
                    var stageTarget=ProjectPlan.stageTarget(ledger.goal,decision,
                            proposedProject||ledger.goal.has(ProjectPlan.FIELD)||ledger.goal.has("needsFinalScope")
                                    ||(autonomous()&&decision.has("checkpoint")&&decision.has("objective")
                                    &&decision.get("objective") instanceof JsonObject obj&&obj.has("produce")),body.player());
                    ProjectPlan.checkOrder(ledger.goal,project,stageTarget,decision.has("done"),body.player());
                    dispatch(decision);
                    if((project!=null||review!=null||stageTarget!=null)&&task.equals(ledger.id())&&revision==ledger.revision()){
                        if(review!=null)ProjectPlan.resetWindow(ledger.goal);
                        if(project!=null){
                            ledger.goal.remove("projectCorrection");
                            ProjectPlan.commit(ledger.goal,project);
                        }
                        if(stageTarget!=null){
                            ledger.goal.add("stageObjective",stageTarget);
                            PlanningWatch.sampleStage(ledger.goal,body.player());
                        }
                        ledger.saveCheckpoint();
                    }
                    sessionContext.commit(frame,response);
                    if(task.equals(ledger.id()) && ledger.goal.remove("replan")!=null)ledger.save();
                    if(!decision.has("checkpoint")||decision.has("tool")||decision.has("goals"))errors=0;
                    if (task.equals(ledger.id()) && revision==ledger.revision() && ledger.goal.has("lastError")) {
                        ledger.goal.remove("lastError");
                        ledger.save();
                    }
                } catch (RuntimeException invalid) {
                    // Keep the conversational prefix for a parsed, explicitly rejected proposal.
                    // The next delta carries the rejection. No execution or proof is committed here.
                    if(decision!=null&&task.equals(ledger.id())&&revision==ledger.revision()
                            &&invalid instanceof IllegalArgumentException&&errors<3
                            &&!ledger.goal.has("action")&&!ledger.goal.has("uncertainWrite")&&!ledger.goal.has("transfer"))
                        sessionContext.commit(frame,response);
                    else if(frame.reset())sessionContext.clear();
                    retry(String.valueOf(invalid.getMessage()), decision == null ? Map.of() : Map.of("decision", decision));
                }
            };
            if(reviewAfterDefense)heldDecision=deliver;else deliver.run();
        }));
    }
    static String contextFingerprint(List<Map<String,String>> messages) {
        // Fixed field order regardless of the Java Map implementation.
        var ordered=new JsonArray();
        for (var message:messages) {
            var row=new JsonObject();
            row.addProperty("role",message.get("role"));
            row.addProperty("content",message.get("content"));
            ordered.add(row);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(ordered.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
    private JsonObject declaration(JsonObject reply){
        if(!reply.has(TaskPlan.FIELD))return null;
        var spec=SkillBook.object(reply,TaskPlan.FIELD);
        if(ledger.goal.has("referencedProducts")&&!spec.has("items"))spec.add("items",ledger.goal.get("referencedProducts").deepCopy());
        if(spec.has("machine"))spec.addProperty("machine",machines.resolveId(Tools.string(spec,"machine",80)));
        if(TaskPlan.productionOrder(ledger.goal))spec.addProperty("produce",true);
        var declared=TaskPlan.declaration(reply,ledger.goal,body.player());
        if(declared.has("machine")){
            var zones=machines.zones(declared.get("machine").getAsString()).stream()
                    .filter(z->z.name.equals(declared.get("zone").getAsString())).toList();
            if(zones.size()!=1)throw new IllegalArgumentException("UNKNOWN_OR_AMBIGUOUS_MACHINE_ZONE");
            var zone=zones.getFirst();
            if(zone.role.equals("运行补充")&&zone.target>0&&MachineFeed.ordinaryRefill(Kit.playerText(ledger.goal)))
                throw new IllegalArgumentException("REFILL_TO_REGISTERED_TARGET 请直接 machine.feed，省略 objective、amount 和 target，核对最终库存");
            boolean boxes=declared.get("unit").getAsString().equals("full_box");
            if(!Set.of("存入","投料","运行补充").contains(zone.role)
                    ||declared.getAsJsonObject("items").keySet().stream().anyMatch(item->!zone.supports(item))
                    ||(!zone.role.equals("存入")&&boxes!=zone.mode.equals("满盒"))
                    ||(zone.role.equals("存入")&&(boxes?zone.accept.equals("除标准满盒"):zone.accept.equals("仅标准满盒"))))
                throw new IllegalArgumentException("MACHINE_ZONE_ITEM_OR_UNIT_MISMATCH");
        }
        if(TaskPlan.wholeFamily(ledger.goal)&&!declared.has("recipePrefix"))throw new IllegalArgumentException("OBJECTIVE_SCOPE_UNKNOWN");
        return declared;
    }
    private void bindObjective(JsonObject declared){
        if(declared==null||ledger.goal.has(TaskPlan.FIELD))return;
        var goal=ledger.goal;
        goal.add(TaskPlan.FIELD,declared);
        var previous=goal.getAsJsonObject("previousObjective");
        if(declared.has("machine")){
            goal.addProperty("machineRevision",machines.revision(declared.get("machine").getAsString()));
            if(previous!=null&&declared.get("machine").equals(previous.get("machine"))&&declared.get("zone").equals(previous.get("zone"))
                    &&declared.get("unit").equals(previous.get("unit"))&&goal.get("machineRevision").equals(goal.get("previousMachineRevision"))
                    &&goal.has("previousMachineReceived"))goal.add("machineReceived",goal.get("previousMachineReceived").deepCopy());
        }
        var prior=goal.getAsJsonObject("previousDelivery");
        if(prior!=null&&prior.has("identity")&&prior.has("writes")&&TaskPlan.destination(declared,prior,Warehouse.get(prior,"dimension",""))){
            var desired=declared.getAsJsonObject("items");
            var restore=prior.deepCopy();
            restore.remove("verifiedBy");
            restore.add("required",desired.deepCopy());
            var totals=restore.getAsJsonObject("deposited");
            totals.keySet().removeIf(k->!desired.has(k));
            totals.entrySet().forEach(e->e.setValue(new JsonPrimitive(Math.min(e.getValue().getAsInt(),TaskPlan.value(desired,e.getKey())))));
            if(totals.equals(desired))restore.addProperty("inspect",true);
            goal.add(DeliveryProof.FIELD,restore);
        }
    }
    private void dispatch(JsonObject reply) {
        if(reply.has("done")&&reply.get(TaskPlan.FIELD) instanceof JsonObject outcome
                &&(outcome.has("defeat")||outcome.has("atDimension"))&&!ledger.goal.has(TaskPlan.FIELD))
            throw new IllegalArgumentException("DECLARE_OBJECTIVE_WITH_ACTION_FIRST");
        var planNote=reply.get("planSummary");
        if(planNote!=null && planNote.isJsonPrimitive() && planNote.getAsJsonPrimitive().isString()) {
            String plan=planNote.getAsString().strip();
            if(!plan.isEmpty() && plan.length()<=120) journal.append("model/plan",ledger.id(),Map.of("text",plan));
        }
        if(reply.has("goals")){
            if(ledger.goal.has(Prospecting.DEFERRED)||ledger.goal.has("deferredWait"))throw new IllegalArgumentException("FINISH_DEFERRED_WORK_FIRST");
            var declared=declaration(reply);
            GoalScheduler.schedule(ledger.goal,reply,tools);
            boolean fresh=declared!=null&&!ledger.goal.has(TaskPlan.FIELD);
            bindObjective(declared);
            if(fresh)audit("task/objective",declared);
            audit("goals/accepted",ledger.goal.get(GoalScheduler.PENDING));
            ledger.save();return;
        }
        String requestedTool=reply.has("tool") ? Tools.string(reply,"tool",64) : "";
        var stage=reply.has("stage")?Tools.string(reply,"stage",240):null;
        if(reply.has("tool"))ledger.goal.remove("completionReview");
        boolean readingIntent=Set.of("task.update","detail.read","catalog.search","catalog.describe").contains(requestedTool)
                || ledger.goal.has("transfer") && TRANSFER_LOOKUPS.contains(requestedTool);
        if (ledger.goal.has("transfer") && !readingIntent) {
            if (reply.has("transferTo")) {
                if (!ledger.goal.has("unreadUpdate") || reply.has("transferAmount") || reply.has("resumeTransfer"))
                    throw new IllegalArgumentException("TRANSFER_DESTINATION_REQUIRES_PLAYER_UPDATE");
                var state=transfer();
                redirectTransfer(state,Tools.position(reply,"transferTo"),TransferWork.dimension(reply,"transferToDimension",state.spec.toDimension()));
                return;
            }
            if (reply.has("transferAmount")) {
                reviseTransfer(transfer(),Tools.integer(reply.get("transferAmount"),"transferAmount",1,TransferWork.MAX_AMOUNT));
                return;
            }
            if (reply.has("resumeTransfer") && Tools.bool(reply,"resumeTransfer")) {
                ledger.goal.remove("unreadUpdate");
                ledger.goal.remove("reason");
                ledger.save();
                return;
            }
            if (!reply.has("ask") && !reply.has("blocked")) throw new IllegalArgumentException("ACTIVE_TRANSFER_REQUIRES_UPDATE_OR_RESUME");
            if (reply.has("blocked")) { pause(Tools.string(reply,"blocked",1200)); return; }
        }
        if(reply.has("ask")) {
            if (ledger.goal.has("action")) throw new IllegalArgumentException("RECONCILE_FIRST");
            String question=Tools.string(reply,"ask",1000);
            if(autonomous()){
                TaskPlan.count(ledger.goal,"questionsAvoided",1);
                audit("autonomy/question_denied",Map.of("question",question));
                throw new IllegalArgumentException("AUTONOMOUS_REPLAN 使用现场数据、存档记忆及已授权方案自行决策，禁止等待玩家。");
            }
            if (PlannerArguments.redundantRocketQuestion(ledger.goal,question)) {
                throw new IllegalArgumentException("FLIGHT_ROCKETS_ALREADY_AUTHORIZED");
            }
            String kind=reply.has("answerKind")?Tools.string(reply,"answerKind",12):"text";
            if (!Set.of("position","value","text").contains(kind)) throw new IllegalArgumentException("UNKNOWN_ANSWER_KIND");
            ledger.goal.remove("unreadUpdate");
            ledger.awaitInput(question,kind,journal.sequence()+1);
            journal.append("goal/question",ledger.id(),Map.of("text",question,"kind",kind));
            tell(question);
            return;
        }
        if (ledger.goal.has("unreadUpdate") && !readingIntent) {
            ledger.goal.remove("unreadUpdate");
            ledger.save();
        }
        if(reply.has("tool")) {
            if(!reply.has("args"))reply.add("args",new JsonObject());
            var supplied=SkillBook.object(reply,"args");
            var args=PlannerArguments.resolve(requestedTool,supplied,ledger.goal,WorldAccess.dimension(body.player().level()));
            TaskPlan.normalize(requestedTool,args);
            var declared=declaration(reply);
            var spec=declared==null?ledger.goal.getAsJsonObject(TaskPlan.FIELD):declared;
            if(requestedTool.equals("mine.prospect")) ResourceGoal.bindDrop(args,spec);
            if(!reply.has("reconcile") && !ledger.goal.has("action") && !ledger.goal.has("uncertainWrite"))
                TaskActivity.check(ledger.goal,requestedTool,args,body.player());
            TaskPlan.avoidFailed(ledger.goal,requestedTool,args,body.player());
            String extension=switch (requestedTool) {
                case "mine.prospect" -> "alsoProspect";
                case "inventory.put" -> "deliveryItems";
                default -> null;
            };
            if (extension!=null && args.has(extension)) {
                var value=args.remove(extension);
                if (reply.has(extension) && !value.equals(reply.get(extension)))
                    throw new IllegalArgumentException("CONFLICTING_FIELD "+extension);
                reply.add(extension,value);
            }
            if (requestedTool.equals("world.find")) ScanBounds.expandRepeat(body.player(),ledger.goal,args);
            PlannerArguments.applyFlightBudget(requestedTool,args,ledger.goal,body);
            if (!args.has("pos") && !args.has("targets") && (requestedTool.equals("craft.plan") || requestedTool.equals("craft.execute"))) {
                tools.validateShape(requestedTool,args.keySet());
                var actor = body.player();
                var remembered = journal.places.checked(actor.level(),WorldAccess.dimension(actor.level()), actor.blockPosition(),
                        "minecraft:crafting_table", "block", 8);
                for (var place : remembered) {
                    var pos = Tools.position(place, "position");
                    var state = WorldAccess.state(actor.level(), pos);
                    if (state == null || !state.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)
                            || pos.distSqr(actor.blockPosition()) > 64 * 64) continue;
                    if (new CraftWork(body,args).requiresTable()) args.add("pos", place.get("position"));
                    break;
                }
            }
            String checkpoint=reply.has("checkpoint") ? Tools.string(reply,"checkpoint",2000) : null;
            if (requestedTool.equals(ResourceGoal.TOOL)) ResourceGoal.verifyTotal(body.player(),args,spec,checkpoint);
            ObsidianCast.checkPreparation(body,requestedTool,args,checkpoint);
            String signature=requestedTool+args.toString();
            int nextRepeats=signature.equals(lastAttempt) ? repeats+1 : 0;
            if(nextRepeats>=4) throw new IllegalArgumentException("REPEATED_OPERATION_CHANGE_APPROACH "+requestedTool);
            if (!supplied.equals(args)) journal.append("tool/arguments_resolved",ledger.id(),Map.of("tool",requestedTool,"args",args));
            var site=requestedTool.equals("mine.prospect")?ProspectBatch.prepare(body.player(),args,reply):null;
            var chain=TaskPlan.chain(reply,tools);
            if(ledger.goal.has("action") && (declared!=null||!reply.has("reconcile") && (chain!=null || site!=null)))
                throw new IllegalArgumentException("RECONCILE_BEFORE_NEW_PLAN");
            if(reply.has("deliveryItems")&&spec!=null&&(spec.has("pos")||spec.has("machine"))
                    &&!TaskPlan.destination(spec,args,WorldAccess.dimension(body.player().level())))
                throw new IllegalArgumentException("DELIVERY_DESTINATION_CHANGED");
            if("inventory.put".equals(requestedTool)&&"stash".equals(Warehouse.get(args,"purpose",""))
                    &&(reply.has("deliveryItems")||TaskPlan.destination(spec,args,WorldAccess.dimension(body.player().level()))))
                throw new IllegalArgumentException("STASH_IS_NOT_DELIVERY");
            if(requestedTool.equals("inventory.put")&&TaskPlan.destination(spec,args,WorldAccess.dimension(body.player().level())))
                reply.add("deliveryItems",spec.get("items"));
            // A workstation may share a task with a separate final delivery.
            boolean deposit=requestedTool.equals("inventory.put") && (reply.has("deliveryItems")
                    || ledger.goal.has(DeliveryProof.FIELD) && ledger.goal.getAsJsonObject(DeliveryProof.FIELD).has("required")
                    && TaskPlan.destination(ledger.goal.getAsJsonObject(DeliveryProof.FIELD),args,WorldAccess.dimension(body.player().level())));
            if (reply.has("reconcile") && ledger.goal.has("action")) {
                reconcile(reply);
                if (checkpoint!=null) ledger.goal.addProperty("checkpoint",checkpoint);
                ledger.save();
            }
            boolean fresh=declared!=null&&!ledger.goal.has(TaskPlan.FIELD);
            var savedFields=new HashMap<String,JsonElement>();
            if(fresh||deposit)for(String name:List.of(TaskPlan.FIELD,DeliveryProof.FIELD,"machineRevision","machineReceived")){
                var old=ledger.goal.get(name);
                savedFields.put(name,old==null?null:old.deepCopy());
            }
            try{
                bindObjective(declared);
                var batch=deposit?DeliveryProof.prepare(ledger.goal,reply,args,WorldAccess.dimension(body.player().level())):null;
                if(batch!=null)ledger.goal.add(DeliveryProof.FIELD,batch);
                start(requestedTool,args,true);
            }
            catch(RuntimeException failure){
                if(work==null&&!savedFields.isEmpty()&&!ledger.goal.has("action")&&!ledger.goal.has("transfer")){
                    savedFields.forEach((name,old)->{
                        if(old==null)ledger.goal.remove(name);else ledger.goal.add(name,old);
                    });
                    ledger.saveCheckpoint();
                }
                throw failure;
            }
            if(fresh){audit("task/objective",declared);ledger.saveCheckpoint();}
            if(stage!=null){Progress.stage(ledger.goal,stage);ledger.save();}
            if(declared!=null||chain!=null){
                if(chain!=null&&!chain.isEmpty()){
                    ledger.goal.add(TaskPlan.QUEUE,chain);
                    audit("chain/accepted",Map.of("steps",chain.deepCopy()));
                }
                ledger.save();
            }
            if (site!=null && !site.isEmpty()) {
                ProspectBatch.begin(ledger.goal,args,site);
                ledger.save();
            }
            if (checkpoint!=null && (!ledger.goal.has("checkpoint") || !checkpoint.equals(ledger.goal.get("checkpoint").getAsString()))) {
                ledger.goal.addProperty("checkpoint",checkpoint);
                ledger.save();
                if (planNote==null) journal.append("model/plan",ledger.id(),Map.of("text",checkpoint));
            }
            repeats=nextRepeats;
            lastAttempt=signature;
            return;
        }
        if(reply.has("blocked")) {
            String reason=Tools.string(reply,"blocked",1200);
            // Approval depends on the actual project state, regardless of the menu shortcut or wording.
            if(autonomous() && !ledger.goal.has("transfer") && !engineering.awaitingOwner(ledger.goal.getAsJsonObject("lastResult")))
                throw new IllegalArgumentException("STAGE_BLOCKED 换方案或重新观察："+reason);
            pause("MODEL_BLOCKED",reason); return;
        }
        if(reply.has("checkpoint") && !reply.has("done")) {
            if(!Set.of("checkpoint","planSummary","stage","reconcile","outcome","objective","objectiveScope").containsAll(reply.keySet()))
                throw new IllegalArgumentException("UNKNOWN_CHECKPOINT_FIELDS 未执行动作，请用 tool 和 args");
            if(reply.has("reconcile")&&!ledger.goal.has("action"))
                throw new IllegalArgumentException("NO_PENDING_ACTION 请按当前未决操作读取原目标，不能重复 reconcile");
            String summary=Tools.string(reply,"checkpoint",2000);
            boolean reconciling=reply.has("reconcile") && ledger.goal.has("action");
            if(!reconciling && ledger.goal.has("checkpoint") && ledger.goal.get("checkpoint").getAsString().equals(summary)) throw new IllegalArgumentException("CHECKPOINT_UNCHANGED");
            if(reconciling) reconcile(reply);
            else {
                TaskPlan.count(ledger.goal,"planOnly",1);
                TaskActivity.inactive(ledger.goal);
                delay=Math.max(delay,TaskActivity.backoff(ledger.goal));
            }
            Progress.stage(ledger.goal,stage);
            ledger.goal.remove("completionReview");
            ledger.goal.addProperty("checkpoint",summary);
            ledger.save();
            if (planNote==null) journal.append("model/plan",ledger.id(),Map.of("text",summary));
            return;
        }
        if(ledger.goal.has("uncertainWrite"))throw new IllegalArgumentException("UNCERTAIN_WRITE_INSPECT_FIRST");
        if((ledger.goal.has("stageObjective")||ledger.goal.has("needsFinalScope")||autonomous()&&ledger.goal.has(ProjectPlan.FIELD))&&!ledger.goal.has(TaskPlan.FIELD))
            throw new IllegalArgumentException("FINAL_OBJECTIVE_REQUIRED 阶段物资不能结算原委托。请在下一次行动时声明原委托的最终 objective，持有目标用 objectiveScope=final");
        TaskPlan.verify(ledger.goal,body.player());
        var spec=ledger.goal.getAsJsonObject(TaskPlan.FIELD);
        if(spec!=null&&spec.has("machine")&&machines.revision(spec.get("machine").getAsString())!=ledger.goal.get("machineRevision").getAsInt())
            throw new IllegalArgumentException("MACHINE_REVISION_CHANGED");
        if(GoalScheduler.open(ledger.goal)||ledger.goal.has(TaskPlan.QUEUE) || ledger.goal.has(Prospecting.DEFERRED))
            throw new IllegalArgumentException("FINISH_QUEUED_WORK_FIRST");
        requireLandmarkCompletion();
        String message=answerText(reply,"done",ledger.goal.getAsJsonObject("messageScene"));
        if(ledger.goal.has("action")) throw new IllegalArgumentException("RECONCILE_FIRST");
        var delivery=ledger.goal.getAsJsonObject(DeliveryProof.FIELD);
        if (delivery!=null && (delivery.has("pendingPut") || delivery.getAsJsonArray("writes").isEmpty()))
            throw new IllegalArgumentException("DELIVERY_DEPOSIT_PENDING");
        if(delivery!=null&&delivery.has("verifiedBy")&&!DeliveryProof.stillDelivered(delivery,MachineFiles.level(server,Warehouse.get(delivery,"dimension",""))))
            throw new IllegalArgumentException("DELIVERY_STORAGE_OR_CONTENTS_CHANGED");
        if (delivery!=null && delivery.has("required") && !delivery.has("verifiedBy"))
            throw new IllegalArgumentException("EXPECTED_CURRENT_DELIVERY_EVIDENCE");
        if(reply.has("evidence") || !reply.has("facts") && !reply.has("unknown") && (ledger.goal.has("verifiedJob") || ledger.goal.has("lastResult"))) {
            var ids=completionJobs(reply);
            for(String job:ids){
                var row=journal.receipt(job);
                if(!validCompletionReceipt(row,ledger.id()))
                    throw new IllegalArgumentException("EXPECTED_VERIFIED_GOAL_EVIDENCE 使用本次已验证动作的 job，纯查询用 facts");
                var data=row.getAsJsonObject("data");var death=ledger.goal.getAsJsonObject("lastDeath");
                if(!data.has("intentRevision") || data.get("intentRevision").getAsInt()!=ledger.revision()
                        || death!=null && death.has("sequence") && row.get("seq").getAsLong()<=death.get("sequence").getAsLong())
                    throw new IllegalArgumentException("STALE_FINAL_EVIDENCE");
                if(data.has("deliveryProof")||delivery!=null&&delivery.has("required")){
                    if(delivery==null||ids.size()!=1||!job.equals(Warehouse.get(delivery,"verifiedBy","")))
                        throw new IllegalArgumentException("EXPECTED_CURRENT_DELIVERY_EVIDENCE");
                }
            }
        }
        if(ledger.goal.has("metrics"))audit("task/summary",ledger.goal.get("metrics"));
        ledger.state("complete"); journal.append("answer",ledger.id(),Map.of("text",message)); tell(message);
        journal.append("goal/completed",ledger.id(),Map.of("instruction",ledger.instruction(),"text",message));
        // A finished goal releases the queue so an interrupted task can continue without a command.
        if (ledger.activate(null,false)) {
            switched();
            journal.append("goal/resumed",ledger.id(),Map.of("instruction",ledger.instruction()));
        }
    }
    static List<String> completionJobs(JsonObject reply){
        var ids=java.util.Arrays.stream(Tools.string(reply,"evidence",1056).split("[,，]",-1)).map(String::strip).toList();
        if(ids.size()>16||new java.util.HashSet<>(ids).size()!=ids.size()||ids.stream().anyMatch(id->id.isBlank()||id.length()>64))
            throw new IllegalArgumentException("EXPECTED_DISTINCT_RECEIPT_IDS");
        return ids;
    }
    static boolean validCompletionReceipt(JsonObject row,String task) {
        if (row == null) return false;
        var data = row.getAsJsonObject("data");
        if (data == null || data.has("returnFor") || !data.has("tracked") || !task.equals(data.get("tracked").getAsString())) return false;
        String tool = data.get("tool").getAsString();
        return data.getAsJsonObject("receipt").get("state").getAsString().equals("verified")
                && (worldAction(tool) || tool.equals("inventory.inspect") && data.has("deliveryProof")
                    || tool.startsWith("skills.") || Set.of("route.mark","route.link","route.alias").contains(tool));
    }

    private void requireLandmarkCompletion() {
        var intent=LandmarkGoal.from(ledger.instruction());
        if (intent==null) return;
        var mark=ledger.goal.getAsJsonObject("landmarkBinding");
        if (mark==null || !namedAs(mark,intent.name()))
            throw new IllegalArgumentException("LANDMARK_REGISTRATION_REQUIRED "+intent.name());
        if (intent.arrival() && !LandmarkGoal.sameStand(mark,ledger.goal.getAsJsonObject("landmarkMatchedArrival"))
                && !LandmarkGoal.sameStand(mark,ledger.goal.getAsJsonObject("landmarkArrival")))
            throw new IllegalArgumentException("LANDMARK_ARRIVAL_REQUIRED");
    }
    private static boolean namedAs(JsonObject mark,String name) {
        return name.equalsIgnoreCase(mark.get("name").getAsString()) || name.equalsIgnoreCase(mark.get("id").getAsString())
                || mark.getAsJsonArray("aliases").asList().stream().anyMatch(a->name.equalsIgnoreCase(a.getAsString()));
    }
    private String answerText(JsonObject decision,String key,JsonObject anchor) {
        String text=Tools.string(decision,key,4000);
        if (decision.has("facts")) return ObservationReport.render(text,decision,journal,ledger.id(),
                anchor != null && anchor.has("afterSeq") ? anchor.get("afterSeq").getAsLong() : 0);
        if (decision.has("unknown")) {
            if (!Tools.bool(decision,"unknown")) throw new IllegalArgumentException("EXPECTED_UNKNOWN_TRUE");
            return "尚未确认："+text;
        }
        if (decision.has("evidence") && key.equals("done")) return text;
        if (decision.has("dialogue") && Tools.bool(decision,"dialogue")) return text;
        throw new IllegalArgumentException("WORLD_ANSWER_REQUIRES_FACTS; use dialogue:true for conversation or unknown:true for missing observations");
    }
    private static boolean recoveryMove(String tool){return Set.of("route.go","world.goto","route.cross","route.back").contains(tool);}
    private boolean checksUncertainWrite(JsonObject read){
        var previous=ledger.goal.getAsJsonObject("uncertainWrite");
        if(OperationReview.terrain(previous))return false;
        if(OperationReview.inventory(previous))return OperationReview.inspect(previous,read,body);
        if(OperationReview.needsProof(previous))return OperationReview.inspectStorage(ledger.goal,previous,read,body.player());
        var args=previous.getAsJsonObject("args");var observed=read.getAsJsonObject("args");
        var target=OperationReview.blockTarget(previous);
        if(target!=null){
            if(!"world.block".equals(Warehouse.get(read,"tool",""))||!target.equals(observed.get("pos"))
                    ||!previous.get("dimension").equals(read.get("dimension"))
                    ||!(read.getAsJsonObject("receipt").get("evidence") instanceof JsonObject seen)
                    ||!seen.has("block")||!target.equals(seen.get("position")))return false;
            if("world.cast_obsidian".equals(Warehouse.get(previous,"tool",""))){
                var center=Tools.position(args,"pos");
                var cells=new ArrayList<>(List.of(center,center.above()));
                if(new JsonPrimitive(true).equals(args.get("prepareShell")))cells.addAll(ObsidianCast.shell(center).keySet());
                var observedCells=new JsonArray();
                for(var cell:cells){
                    var state=WorldAccess.state(body.player().level(),cell);
                    if(state==null)return false;
                    observedCells.add(AICraft.JSON.toJsonTree(Map.of("pos",WorldAccess.coords(cell),"state",state.toString())));
                }
                previous.add("observedCast",observedCells);
            }
            previous.add("observedBlock",seen.get("block"));
            return true;
        }
        return switch(read.get("tool").getAsString()){
            case "body.status" -> reviewableUse(previous)&&body.player().getUUID().toString().equals(Warehouse.get(read,"body",""));
            case "pack.count" -> args.has("item") && args.get("item").equals(observed.get("item"));
            case "inventory.inspect","world.block" -> previous.get("dimension").equals(read.get("dimension")) &&
                    (args.has("pos") && args.get("pos").equals(observed.get("pos")) || args.has("entity") && args.get("entity").equals(observed.get("entity")));
            case "world.entities" -> args.has("entity") && previous.get("dimension").equals(read.get("dimension"));
            default -> false;
        };
    }
    private void reconcile(JsonObject reply) {
        if(ledger.goal.has("uncertainWrite"))throw new IllegalArgumentException("UNCERTAIN_WRITE_INSPECT_FIRST");
        var action=ledger.goal.getAsJsonObject("action");
        if(action==null || !action.get("job").equals(reply.get("reconcile")) && !new com.google.gson.JsonPrimitive("current").equals(reply.get("reconcile"))) throw new IllegalArgumentException("UNKNOWN_INTERRUPTED_JOB");
        if(!ledger.goal.has("recoveryScene")) throw new IllegalArgumentException("OBSERVE_RECOVERY_FIRST");
        var snapshot=Perception.recovery(body.player(),action);
        ledger.goal.add("recoveryScene",snapshot);
        if(action.has("writeIntent")||!snapshot.get("covered").getAsBoolean() || "unknown".equals(Warehouse.get(reply,"outcome",""))){
            if(!Set.of("reconcile","outcome","checkpoint","planSummary","stage").containsAll(reply.keySet()) || !reply.has("checkpoint") || !"unknown".equals(Warehouse.get(reply,"outcome",""))
                    || FetchWork.TOOL.equals(Warehouse.get(action,"tool","")) || ledger.transferHoldsCargo())
                throw new IllegalArgumentException("RECOVERY_TARGET_UNAVAILABLE");
            var uncertain=Journal.compact(action);
            if(action.has("writeIntent"))uncertain.add("writeIntent",action.get("writeIntent"));
            ledger.goal.add("uncertainWrite",uncertain);
            GoalScheduler.end(ledger.goal,"interrupted","UNCERTAIN_WRITE",false);
            ledger.goal.remove(TaskPlan.QUEUE);
            ledger.goal.remove(ProspectBatch.FIELD);
            if(ledger.goal.has(DeliveryProof.FIELD))ledger.goal.addProperty("deliveryBlocked","UNCERTAIN_WRITE");
        }
        journal.append("job/reconciled",ledger.id(),Map.of("job",action.get("job"),"snapshot",ledger.goal.get("recoveryScene"),"outcome",Warehouse.get(reply,"outcome","reviewed")));
        ledger.goal.remove("action"); ledger.goal.remove("recoveryScene");
    }
    private void retry(String reason, Map<String, ?> details) {
        String message=String.valueOf(details.get("message"));
        boolean transport=reason.equals("MODEL_REQUEST_FAILED")&&!message.startsWith("MODEL_INCOMPLETE");
        String category=transport?"connection":details.containsKey("decision")?"decision":"format";
        PlanningWatch.retry(ledger.goal,category);
        var rejection = new LinkedHashMap<String, Object>(details);
        rejection.put("category",category);
        rejection.put("goal", ledger.id());
        rejection.put("reason", reason);
        journal.append("model/rejected", ledger.id(), rejection);
        var feedback = new JsonObject();
        feedback.addProperty("reason", reason);
        feedback.addProperty("category",category);
        if(!transport)feedback.addProperty("recovery","只返回一个 JSON 对象，先给一项可验证操作。依据实际背包补缺，避免重复同一失败手段。");
        if(reason.startsWith("REQUIRED_STAGE_PENDING")||reason.startsWith("FINAL_OBJECTIVE_REQUIRED")
                ||reason.startsWith("PRODUCTION_ALREADY_RECORDED")||reason.startsWith("OBJECTIVE_REMAINING")){
            feedback.addProperty("correction","停止重复 done。核对用户最终要求，保留真实交付和 until 条件。临时成果不代表任务完成，下一步推进尚未满足的主线。");
            if(PlanningWatch.repeated(ledger.goal,reason)){
                ledger.goal.add("lastError",feedback);
                pause("NO_PROGRESS","重复结算缺少同一项证据，已暂停。恢复后请核对验收条件或补充要求。");
                return;
            }
        }
        if(reason.startsWith("PRODUCTION_ALREADY_RECORDED"))
            feedback.addProperty("correction","生产量已入账，不要重复制作。检查库存、交付和用户真正的最终要求。");
        if(reason.contains("GATHER_TARGET_"))feedback.addProperty("correction","target 是最终总数。已有3块补齐到10块，传 target=10。ifMissing 同一项也填10。");
        if(reason.contains("CAST_LAVA_REQUIRED"))feedback.addProperty("correction","先取得熔岩桶或确认现场已有熔岩源。不要重复布置水池。可以优先直接采集黑曜石。");
        if(reason.contains("PLACE_SUPPORT_IS_AIR"))feedback.addProperty("correction","先对目标空位调用 build.faces，使用 candidates 中的 support 和 face；不要把支撑格当成目标空位。");
        if(reason.contains("TEMPORARY_STATION_ONLY"))feedback.addProperty("correction","temporary=true 仅用于可回收工作台和熔炉。普通箱子或围挡省略 temporary，确认允许永久放置。");
        if(reason.contains("OBJECTIVE_LOCKED"))feedback.addProperty("correction","中途阶段用 resource.gather 或 craft.execute，省略 objective。");
        if ("MODEL_INCOMPLETE_length".equals(details.get("message"))) feedback.addProperty("outputTruncated",true);
        if (details.get("decision") instanceof JsonObject decision && decision.has("tool")) {
            feedback.add("tool", decision.get("tool"));
            if (decision.get("tool").isJsonPrimitive() && tools.has(decision.get("tool").getAsString())) feedback.add("signature",AICraft.JSON.toJsonTree(tools.describe(decision.get("tool").getAsString())));
            if (decision.has("args") && decision.get("args").toString().length() <= 1600) feedback.add("args", decision.get("args"));
            if (decision.get("tool").isJsonPrimitive() && "inventory.move".equals(decision.get("tool").getAsString()))
                feedback.addProperty("correction", "按物品从背包放入容器用 inventory.put，按物品从容器取入背包用 inventory.take。明确两个槽才用 inventory.move。");
            if (decision.get("tool").isJsonPrimitive() && "inventory.take".equals(decision.get("tool").getAsString()))
                feedback.addProperty("correction", "捡地上的掉落物用 world.collect {item}。取容器库存时才用 inventory.take。");
        }
        if ("DELIVERY_DEPOSIT_PENDING".equals(reason))
            feedback.addProperty("correction","目标箱仍有未完成存入。先用 route.go 到 goal.delivery.pos 附近，再 inventory.put 补交。采集和返程回执不能证明入箱。");
        if ("OUTPUT_OR_TYPE_REQUIRED".equals(reason))
            feedback.addProperty("correction","查单件传 output 物品 ID。批量制作直接 craft.execute {targets:{物品ID:最终数量}}，本地展开配方。");
        if (reason.contains("EVIDENCE") || reason.contains(" evidence") || reason.endsWith(" done")) {
            feedback.add("completionEvidence",AICraft.JSON.toJsonTree(journal.completionEvidence(ledger.id())));
            feedback.addProperty("completionFormat","不要重复被拒的 ID 或仅改写文案。优先用 goal.delivery.verifiedBy，否则从 completionEvidence 复制实际动作的 job。普通检查回执不能证明动作。缺少交付物时仅补缺口。");
        }
        if (reason.contains("FACT") && ledger.goal.has("lastResult")) {
            var last = ledger.goal.getAsJsonObject("lastResult");
            if (last != null && last.has("job")) {
                var row = journal.receipt(last.get("job").getAsString());
                if (row != null && row.has("data")) {
                    var data = row.getAsJsonObject("data");
                    var receipt = data.has("receipt") ? data.getAsJsonObject("receipt") : null;
                    if (receipt != null && receipt.has("evidence"))
                        feedback.add("factPaths", AICraft.JSON.toJsonTree(ObservationReport.samplePaths(receipt.get("evidence"))));
                    if (data.has("tool"))
                        feedback.addProperty("scope", ObservationReport.scope(data.get("tool").getAsString()));
                }
            }
            feedback.addProperty("fieldHint", "field 是相对 receipt.evidence 的路径（如 occupied/0/item、slotCount），不要带 evidence/ 前缀，值不超过 500 字符");
        }
        var pending=ledger.goal.getAsJsonObject("action");
        if(pending!=null && !ledger.goal.has("transfer")){
            feedback.addProperty("pendingOperation",Warehouse.get(pending,"tool",""));
            feedback.addProperty("pendingJob",Warehouse.get(pending,"job",""));
            feedback.addProperty("reviewHint","待核实的是 action，不是 lastResult。可用 recovery.read 查现场；未知结果单独返回 reconcile=current、outcome=unknown、checkpoint，禁止同时提交工具。");
        }
        if(ledger.goal.get("uncertainWrite") instanceof JsonObject pendingWrite){
            feedback.add("pendingJob",pendingWrite.get("job"));
            feedback.add("pendingOperation",pendingWrite.get("tool"));
            feedback.addProperty("reviewHint","仅复核原目标。容器需回原维度后 inventory.inspect 原位置，方块需 world.block 原位置，不能用无关读取解锁。");
        }
        ledger.goal.add("lastError", feedback);
        ledger.save();
        if(transport){
            int attempts=ledger.goal.has("connectionRetries")?ledger.goal.get("connectionRetries").getAsInt()+1:1;
            ledger.goal.addProperty("connectionRetries",attempts);
            TaskPlan.count(ledger.goal,"connectionErrors",1);
            if(message.matches("HTTP_4[0-9]{2}")&&!Set.of("HTTP_408","HTTP_429").contains(message) || attempts>=(autonomous()?8:5)){
                ledger.goal.remove("connectionRetries");
                pause("MODEL_CONNECTION","模型连接失败（"+(message.startsWith("HTTP_")?message:details.get("error"))+"），已保留进度。连接恢复后用 /aicraft resume 继续。");
                return;
            }
            delay=Math.min(2400,20*(1<<Math.min(7,attempts)));
        }else{
            TaskPlan.count(ledger.goal,"invalidDecisions",1);
            feedback.addProperty("attempt",++errors);
            if(reason.startsWith("UNCERTAIN_WRITE_INSPECT_FIRST")
                    &&ledger.goal.get("uncertainWrite") instanceof JsonObject unresolved){
                int denied=unresolved.has("denials")?unresolved.get("denials").getAsInt()+1:1;
                unresolved.addProperty("denials",denied);
                if(denied==3){
                    unresolved.remove("denials");
                    pause("WRITE_PROOF_REQUIRED","连续未能核实 "+Warehouse.get(unresolved,"tool","")+"，作业 "
                            +Warehouse.get(unresolved,"job","")+"。请核对原目标与背包，已保留写入保护。");
                    return;
                }
            }
            if(errors>=3){
                feedback.addProperty("recovery",errors<6?"读取已有 slots 和实际缺口，改用不同方法。不得靠重复查询、穿戴、改写阶段来重试。":"放弃本阶段失效策略，重读原委托与现场，保留未复核写入，选择不同的可执行方案。");
                GoalScheduler.end(ledger.goal,"blocked","INVALID_DECISIONS",false);
                ledger.goal.remove(TaskPlan.QUEUE);ledger.goal.remove(ProspectBatch.FIELD);
            }
            if(errors==6 && autonomous() && !ledger.goal.has("transfer")){
                sessionContext.clear();
                Progress.replan(ledger.goal,"REVIEW_CURRENT_SCENE");
                audit("local/context_reset",Map.of("reason",reason,"attempt",errors));
            }
            if(autonomous()&&errors>=10&&!ledger.goal.has("transfer")&&!ledger.transferHoldsCargo()
                    &&!ledger.goal.has("action")&&!ledger.goal.has("uncertainWrite")
                    &&!ledger.goal.has("unreadUpdate")&&!ledger.goal.has(DeliveryProof.FIELD)){
                int cycles=ledger.goal.has("recoveryCycles")?ledger.goal.get("recoveryCycles").getAsInt()+1:1;
                int sleep=Math.min(6000,600<<Math.min(4,cycles-1));
                ledger.goal.addProperty("decisionCooldown",server.overworld().getGameTime()+sleep);
                ledger.goal.addProperty("recoveryCycles",cycles);
                TaskPlan.count(ledger.goal,"recoveryBackoffs",1);
                sessionContext.clear();
                errors=7;repeats=0;lastAttempt="";
                audit("local/decision_cooldown",Map.of("reason",reason,"cycle",cycles,"ticks",sleep));
                ledger.save();return;
            }
            if(errors>=(autonomous()?10:4)){
                pause("INVALID_DECISIONS","无法继续规划，已保存进度。最近原因 "+reason.substring(0,Math.min(reason.length(),128))+"。可用 /aicraft resume 继续。");
                return;
            }
            delay=Math.max(TaskActivity.backoff(ledger.goal),errors>=4?20*errors:1);
        }
        audit("task/retry",Map.of("category",category,"delayTicks",delay,"reason",reason));
        ledger.save();
    }
    private void pause(String reason) {
        pause("REVIEW_REQUIRED",reason);
    }
    private void pause(String code,String reason) {
        if(code.equals("NO_PROGRESS")&&body!=null&&body.online()){
            var p=body.player();
            PlanningWatch.notePause(ledger.goal,p);
            reason+=PlanningWatch.pauseSummary(ledger.goal);
            boolean exposed=p.isInLava()||p.isOnFire()||p.isInWater()||p.getHealth()<=6||!LocalDefense.threats(body,null).isEmpty();
            if(exposed){
                nextDefense=0;
                audit("local/pause_risk",Map.of("feet",WorldAccess.coords(p.blockPosition()),"health",p.getHealth(),
                        "food",p.getFoodData().getFoodLevel(),"air",p.getAirSupply(),"burning",p.isOnFire(),"lava",p.isInLava()));
                reason+=" 当前身体有风险，请留意本地救援与防御。";
            }
        }
        ledger.goal.addProperty("pauseCode",code);
        if(code.equals("THREAT_PERSISTS")&&!ledger.goal.has("transfer"))ledger.goal.addProperty("resumeOnThreatClear",true);
        else ledger.goal.remove("resumeOnThreatClear");
        ledger.goal.addProperty("reason",reason);
        audit("task/paused",Map.of("code",code,"reason",reason,"revision",ledger.revision(),"metrics",
                ledger.goal.has("metrics")?ledger.goal.get("metrics"):new JsonObject(),
                "watch",PlanningWatch.diagnostics(ledger.goal)));
        ledger.state("paused");
        tell(ledger.priorityBlocked()?"优先任务「"+title(ledger.instruction())+"」已暂停，普通任务等待。"+reason:reason);
        if (!cancellationPending() && ledger.activate(null,false)) switched();
    }
    static boolean worldAction(String tool) { return tool.startsWith("local.") || tool.equals("schematic.print")
            || tool.equals("supply.prepare") || RECOVERABLE_WRITES.contains(tool); }
    private static boolean pureMotion(String tool) { return Set.of(RespawnDescent.TOOL,"world.goto","travel.go","route.go","route.back","route.resume","route.cross","companion.move","body.wait").contains(tool); }
    private void invalidateRequest() { heldDecision=null;reviewAfterDefense=false;var old=request; request=null; if(old!=null) old.cancel(true); }
    private void interrupt(String reason) {
        if(work==null) return;
        boolean prospecting=trackedProspecting();
        if (prospecting) {
            var excavation=(Prospecting)work;
            excavation.park();
            if (Set.of("TASK_REVISED","TASK_REMOVED").contains(reason)) ledger.goal.remove(Prospecting.DEFERRED);
            else {
                var saved=ledger.goal.getAsJsonObject(Prospecting.DEFERRED);
                saved.add("checkpoint",AICraft.JSON.toJsonTree(excavation.checkpoint()));
                saveProspectFooting(saved);
            }
            ledger.goal.remove("action");
            ledger.goal.remove("recoveryScene");
            body.stop();
        }
        if (work instanceof ObservationWait wait && !call.get("tracked").getAsString().isEmpty()) {
            if (Set.of("WORLD_CLOSED","PLAYER_STOP","THREAT_PERSISTS").contains(reason)) parkWait(wait);
            else {
                ledger.goal.remove("deferredWait");
                suspendedWaits.remove(ledger.id());
                if (!reason.equals("TASK_REMOVED")) ledger.goal.addProperty("waitStatus","等待已中断 "+reason);
            }
            ledger.saveCheckpoint();
        }
        if (Set.of("craft.execute","items.obtain").contains(call.get("tool").getAsString())){
            call.add("targets",AICraft.JSON.toJsonTree(work.recoveryTargets()));
            call.add("entities",AICraft.JSON.toJsonTree(work.recoveryEntities()));
        }
        if(!call.get("tracked").getAsString().isEmpty()){
            TaskPlan.count(ledger.goal,"interruptions",1);
            if(!prospecting && !(work instanceof ObservationWait && reason.equals("THREAT_PERSISTS")))
                GoalScheduler.end(ledger.goal,"interrupted",reason,false);
            if(!prospecting&&!(work instanceof ObservationWait && reason.equals("THREAT_PERSISTS"))&&ledger.goal.has(TaskPlan.QUEUE)){
                var tail=ledger.goal.remove(TaskPlan.QUEUE);
                audit("chain/interrupted",Map.of("reason",reason,"job",call.get("job"),"skipped",tail));
            }
        }
        if(work instanceof FetchWork fetch&&reason.equals("PLAYER_STOP")&&call.get("worldAction").getAsBoolean()){
            suspendedFetch=fetch;suspendedJob=call.get("job").getAsString();
        }
        finishOperations();
        call.add("progress",AICraft.JSON.toJsonTree(work.progress())); call.addProperty("reason",reason);
        if(call.has("intentRevision")&&call.get("intentRevision").getAsInt()==ledger.revision()&&!call.has("writeIntent")){
            var interrupted=call.deepCopy();
            interrupted.add("receipt",AICraft.JSON.toJsonTree(Work.Receipt.partial(reason,work.progress())));
            TaskPlan.record(ledger.goal,interrupted,ledger.revision());
        }
        work.cancel(); work=null;
        startLanding("作业结束，正在确认落地");
        journal.append("job/interrupted",call.get("tracked").getAsString(),call);
        if (prospecting) ledger.saveCheckpoint();
        else if(call.get("worldAction").getAsBoolean()) { ledger.goal.add("action",call.deepCopy()); ledger.save(); }
        call=null;
    }
    void stop(ServerPlayer p) {
        defensePaused=true;
        survival.reset();
        stopRouting();
        if (clearingPortal!=null) { clearingPortal.cancel(); clearingPortal=null; }
        if(defense!=null) { defense.cancel(); defense=null; }
        invalidateRequest(); interrupt("PLAYER_STOP");
        if(body!=null) body.stop();
        if(cancellationPending()) { machines.cancelTask(ledger.id()); finishCancellation(true); }
        else if(ledger.goal!=null && !ledger.finished()) {
            ledger.goal.remove("resumeOnThreatClear");ledger.goal.addProperty("pauseCode","PLAYER_STOP");
            ledger.goal.addProperty("reason","由玩家手动暂停。");
            ledger.goal.addProperty("manualPause",true);
            ledger.state("paused");
        }
        startLanding("任务已暂停 · 正在安全降落");
        AICraft.reply(p,"已暂停，进度已记录。");
    }
    void dismiss(ServerPlayer p) { stop(p); if(body!=null) body.remove(); body=null; }
    void close() {
        RobotLook.actor=null;
        closed=true;
        survival.reset();
        stopRouting();
        if (defense!=null) defense.cancel();
        invalidateRequest();
        try { interrupt("WORLD_CLOSED"); }
        finally { engineering.close(); ledger.flushCheckpoint(); routes.flushSave(); }
        if (body!=null) body.remove();
        SessionFeed.clear();
    }
}
