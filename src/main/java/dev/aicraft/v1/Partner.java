package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** Single writer for one body. Player messages and completed jobs wake the scheduler at action boundaries. */
final class Partner {
    static final Set<String> RECOVERABLE_WRITES = Set.of("inventory.take","inventory.put","inventory.move","inventory.configure",
        "world.act","world.goto","pack.select_tool","pack.restock_slot","pack.equip","storage.restock","farm.harvest_replant","redstone.set_lever",
        "build.place_on","redstone.press","redstone.configure","redstone.interact","redstone.frame","craft.execute","travel.go","route.go","skills.run");
    private final MinecraftServer server;
    private final Tools tools = new Tools();
    private final SkillBook skills;
    private final Journal journal;
    private final GoalLedger ledger;
    private RobotBody body;
    private UUID owner;
    private CompletableFuture<String> request;
    private Work work;
    private JsonObject call;
    private int generation, delay, errors, repeats;
    private String lastAttempt = "";
    private boolean closed;
    private int runningTicks;
    private String runningDimension;
    private LocalDefense defense;
    private String defenseGoal;

    Partner(MinecraftServer server) {
        this.server=server;
        var dir=server.getWorldPath(LevelResource.ROOT).resolve("aicraft");
        journal=new Journal(dir);
        new RouteBook(dir).register(tools);
        tools.register("memory.recall","按当前维度及距离检索本存档已观察地点。near 默认机器人脚位；block 可指定方块 ID；surveys=true 只找区域测量；limit 1..24。历史记录需在操作前复核。","","near block surveys limit",
            (robot,args) -> Work.immediate(() -> {
                var actor = robot.player();
                var near = args.has("near") ? Tools.position(args,"near") : actor.blockPosition();
                var hits = journal.places.recall(WorldAccess.dimension(actor.level()),near,Tools.optionalId(args,"block"),
                    args.has("surveys") && Tools.bool(args,"surveys"),args.has("limit") ? Tools.integer(args.get("limit"),"limit",1,24) : 8);
                return Work.Receipt.verified(Map.of("historical",true,"results",hits));
            }));
        skills=new SkillBook(dir,tools);
        ledger=new GoalLedger(dir);
        if (ledger.goal!=null) owner=UUID.fromString(ledger.goal.get("owner").getAsString());
    }
    private ServerPlayer player() { return owner==null?null:server.getPlayerList().getPlayer(owner); }
    private void tell(String text) { AICraft.reply(player(),text); }
    private void ensure(ServerPlayer p) {
        owner=p.getUUID();
        if (body!=null && body.online()) return;
        if (body!=null) body.remove();
        body=RobotBody.spawn(p);
    }
    void spawn(ServerPlayer p) { ensure(p); tell("机器人已在线。"); }
    void status(ServerPlayer p) { AICraft.reply(p,ledger.state()+" "+(body==null?"离线":WorldAccess.body(body.player()))); }
    void tasks(ServerPlayer p) {
        var rows=ledger.tasks();
        if (rows.isEmpty()) AICraft.reply(p,"当前没有任务。");
        for (var task : rows) AICraft.reply(p,task.get("state")+" "+task.get("id")+" "+task.get("instruction"));
    }
    void enqueue(ServerPlayer p,String text,boolean urgent) {
        if(text.isBlank() || text.length()>4000 || Model.key().isBlank()) throw new IllegalArgumentException("请检查任务长度和模型密钥。");
        if (ledger.goal==null || ledger.state().equals("complete")) { newGoal(p,text); return; }
        ensure(p);
        var anchor=messageAnchor(p);
        String id=ledger.enqueue(text,anchor,p.getUUID().toString(),urgent);
        journal.append("goal/queued",id,Map.of("instruction",text,"urgent",urgent,"scene",anchor));
        if (urgent) {
            invalidateRequest();
            wakeWait();
            if (work==null && defense==null && ledger.activate(null,true)) switched();
        }
        AICraft.reply(p,"任务已登记 "+id);
    }
    private void switched() {
        owner=UUID.fromString(ledger.goal.get("owner").getAsString());
        errors=0; repeats=0; delay=0; lastAttempt="";
    }
    private void wakeWait() {
        if (work!=null && Set.of("inventory.wait_item","world.wait_block").contains(call.get("tool").getAsString())
                && !call.get("tracked").getAsString().isEmpty()) settle(Work.Receipt.partial("WOKEN_BY_MESSAGE",Map.of("elapsedTicks",runningTicks)));
    }
    void skills(ServerPlayer p) { AICraft.reply(p,tools.descriptions().keySet()+" "+skills.describe()); }
    void terms(ServerPlayer p,String text) { AICraft.reply(p,AICraft.JSON.toJson(tools.knowledge.hints(text))); }
    void recordBreak(ServerPlayer actor,BlockPos pos) { if(body!=null && body.player()==actor) body.recordBreak(pos); }
    void say(ServerPlayer p, String text) {
        if (Set.of("在吗", "在么", "你好", "嗨", "hi", "hello").contains(
                text.strip().replaceAll("[？?！!。]+$", "").toLowerCase(Locale.ROOT))) {
            AICraft.reply(p, "在。");
            return;
        }
        receive(p,text,false);
    }
    void newGoal(ServerPlayer p,String text) {
        if(text.isBlank() || text.length()>4000 || Model.key().isBlank()) throw new IllegalArgumentException("请检查目标长度和模型密钥。");
        if(ledger.goal!=null && (ledger.goal.has("action") || work!=null)) throw new IllegalStateException("请先让当前动作结算或完成中断复核。");
        ensure(p);
        invalidateRequest();
        if(ledger.goal!=null) journal.append("goal/archived",ledger.id(),ledger.goal);
        ledger.begin(text,messageAnchor(p),p.getUUID().toString(),false);
        errors=0; repeats=0; delay=0; lastAttempt="";
    }
    void learn(ServerPlayer p) { receive(p,"用 skills.study 从最近的实际回执总结可复用规律，source=observed，保存为候选。",true); }
    void teach(ServerPlayer p,String text) { receive(p,"用 skills.study 保存本存档教学，source=taught。玩家原话："+text,true); }
    private JsonObject messageAnchor(ServerPlayer p) {
        var scene=Perception.anchor(p);
        scene.addProperty("role","speaker");
        scene.add("robotAtMessage",Perception.snapshot(body.player()));
        scene.addProperty("afterSeq",journal.sequence());
        return scene;
    }
    private void receive(ServerPlayer p,String text,boolean learning) {
        if(text.isBlank() || text.length()>4000) throw new IllegalArgumentException("消息长度须为 1..4000");
        if(Set.of("停止","停下","暂停","取消当前任务").contains(text.strip())) { stop(p); return; }
        if(Model.key().isBlank()) throw new IllegalStateException("请使用 /aicraft config 设置模型密钥。");
        ensure(p);
        var scene=messageAnchor(p);
        invalidateRequest();
        wakeWait();
        if (learning && ledger.goal!=null && !ledger.state().equals("complete")) {
            String id=ledger.enqueue(text,scene,p.getUUID().toString(),true,true);
            journal.append("player",id,Map.of("text",text,"scene",scene));
            if (work==null && defense==null && ledger.activate(null,true)) switched();
            return;
        }
        if (ledger.goal==null || ledger.state().equals("complete")) ledger.begin(text,scene,p.getUUID().toString(),learning);
        else {
            var update=new JsonObject();
            update.addProperty("text",text);
            update.add("scene",scene);
            ledger.goal.getAsJsonArray("updates").add(update);
            ledger.state("active");
        }
        journal.append("player",ledger.id(),Map.of("text",text,"scene",scene));
        errors=0; repeats=0; delay=0;
    }
    void resume(ServerPlayer p) { resume(p,null); }
    void resume(ServerPlayer p,String id) {
        if (id!=null && ledger.goal!=null && !id.equals(ledger.id())) {
            if (work!=null || ledger.goal.has("action")) throw new IllegalStateException("当前动作需要先结算或复核。");
            if (!ledger.activate(id,false)) throw new IllegalStateException("找不到该任务");
            invalidateRequest(); switched();
        }
        if(ledger.goal==null || ledger.state().equals("complete")) throw new IllegalStateException("没有对应的未完成目标");
        ensure(p); errors=0; repeats=0; delay=0; ledger.state("active");
    }
    void direct(ServerPlayer p,String tool,JsonObject args) {
        if(tool.equals("task.stop")) { stop(p); return; }
        if(work!=null || request!=null || ledger.state().equals("active")) throw new IllegalStateException("有活动目标，先用 /aicraft stop 暂停");
        ensure(p); start(tool,args,false);
    }
    private Work create(String tool,JsonObject args,boolean agent) {
        if (tool.startsWith("local.")) return skills.local(body,tool.substring(6),args);
        return switch(tool) {
            case "catalog.describe" -> Work.immediate(()->{
                String id=Tools.string(args,"id",64);
                Object description=tools.describe(id);
                if(description==null) description=skills.describe().get(id.startsWith("local.") ? id.substring(6) : id);
                return description==null?Work.Receipt.blocked("UNKNOWN_SKILL"):Work.Receipt.verified(description);
            });
            case "recovery.read" -> Work.immediate(()->{
                if(ledger.goal==null || !ledger.goal.has("recoveryScene")) return Work.Receipt.blocked("NO_RECOVERY");
                return page(ledger.goal.get("recoveryScene").toString(),args);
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
            default -> tools.create(body,tool,args);
        };
    }
    private static Work.Receipt page(String raw,JsonObject args) {
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,raw.length()):0;
        int end=Math.min(raw.length(),offset+1200);
        return Work.Receipt.verified(Map.of("text",raw.substring(offset,end),"nextOffset",end==raw.length()?-1:end));
    }
    private void start(String tool,JsonObject args,boolean agent) {
        boolean writes=worldAction(tool);
        if(agent && ledger.goal.get("learning").getAsBoolean() && (writes || tool.equals("skills.activate"))) throw new IllegalArgumentException("REVIEW_ONLY");
        if(writes && ledger.goal!=null && ledger.goal.has("action")) throw new IllegalArgumentException("RECONCILE_FIRST");
        Work next=create(tool,args,agent);
        call=new JsonObject();
        call.addProperty("job",UUID.randomUUID().toString());
        call.addProperty("tool",tool);
        call.addProperty("scope",ObservationReport.scope(tool));
        call.add("args",args.deepCopy());
        call.addProperty("tracked",agent?ledger.id():"");
        call.addProperty("dimension",WorldAccess.dimension(body.player().level()));
        call.addProperty("body",body.player().getUUID().toString());
        call.addProperty("worldAction",agent && writes);
        var targets=new LinkedHashSet<>(next.recoveryTargets());
        if(args.has("pos")) targets.add(WorldAccess.coords(Tools.position(args,"pos")));
        call.add("targets",AICraft.JSON.toJsonTree(targets));
        var entities = new LinkedHashSet<>(next.recoveryEntities());
        if (args.has("entity")) entities.add(UUID.fromString(args.get("entity").getAsString()).toString());
        call.add("entities",AICraft.JSON.toJsonTree(entities));
        if(agent && writes) {
            ledger.goal.remove("deferredWait");
            ledger.goal.remove("recoveryScene");
            ledger.goal.add("action",call.deepCopy());
            ledger.save();
        }
        if (agent && tool.equals("inventory.wait_item")) {
            var waiting=new JsonObject();
            waiting.add("args",args.deepCopy());
            waiting.add("dimension",call.get("dimension"));
            waiting.addProperty("until",body.player().level().getGameTime()+args.get("timeoutTicks").getAsInt());
            ledger.goal.add("deferredWait",waiting);
            ledger.save();
        }
        journal.append("tool/call",agent?ledger.id():null,call);
        generation=body.generation();
        runningDimension=call.get("dimension").getAsString();
        runningTicks=0;
        work=next;
    }
    void tick() {
        try {
            if(body!=null) body.tick();
            if(tickDefense()) return;
            if(work!=null) {
                if(!body.online() || !body.player().isAlive()) { interrupt("BODY_CHANGED"); return; }
                var dimension=WorldAccess.dimension(body.player().level());
                if(body.generation()!=generation || !runningDimension.equals(dimension)) {
                    if(!body.player().getUUID().toString().equals(call.get("body").getAsString()) ||
                            !work.allowsTransit(dimension)) { interrupt("BODY_CHANGED"); return; }
                    generation=body.generation();
                    runningDimension=dimension;
                }
                if (yieldSlotWait()) return;
                var receipt=work.tick();
                if(receipt!=null) settle(receipt);
                else if (++runningTicks % 20 == 0 && call.get("worldAction").getAsBoolean()) {
                    var progress=AICraft.JSON.toJsonTree(work.progress());
                    var pending=ledger.goal.getAsJsonObject("action");
                    if (!progress.equals(pending.get("progress"))) {
                        pending.add("progress",progress);
                        ledger.save();
                    }
                }
                return;
            }
            if(closed || request!=null) return;
            if (ledger.goal!=null && ledger.goal.has("action") && body!=null && body.online()
                    && body.player().isFallFlying()) return;
            if (ledger.state().equals("complete") && ledger.activate(null,false)) switched();
            if (ledger.state().equals("active") && ledger.activate(null,true)) switched();
            if(!ledger.state().equals("active") || player()==null) return;
            if(delay>0) { delay--; return; }
            ensure(player());
            if(!body.player().isAlive()) return;
            if (ledger.goal.has("deferredWait") && ledger.goal.getAsJsonArray("updates").isEmpty()) {
                var saved=ledger.goal.getAsJsonObject("deferredWait");
                var args=saved.getAsJsonObject("args").deepCopy();
                long left=saved.get("until").getAsLong()-body.player().level().getGameTime();
                if (left>0 && WorldAccess.dimension(body.player().level()).equals(saved.get("dimension").getAsString())) {
                    args.addProperty("timeoutTicks",(int)Math.min(left,12000));
                    start("inventory.wait_item",args,true);
                } else {
                    ledger.goal.addProperty("waitStatus","后台期间等待期限已到或维度改变，请重新观察目标");
                    ledger.goal.remove("deferredWait");
                    ledger.save();
                }
                if (work!=null) return;
            }
            plan();
        } catch(RuntimeException ex) {
            if(work!=null) interrupt("WORK_ERROR");
            if(ledger.state().equals("active")) pause("执行异常："+ex.getMessage());
            else tell("执行异常："+ex.getMessage());
        }
    }
    private boolean yieldSlotWait() {
        if (!call.get("tool").getAsString().equals("inventory.wait_item") || call.get("tracked").getAsString().isEmpty()
                || ledger.goal.has("action") || runningTicks<1 || !ledger.goal.getAsJsonArray("updates").isEmpty()) return false;
        String next=ledger.readyWhileWaiting();
        if (next==null) return false;
        settle(Work.Receipt.partial("WAIT_DEFERRED_FOR_TASK",Map.of("next",next)));
        if (ledger.activate(next,false)) switched();
        return true;
    }
    private boolean tickDefense() {
        if(defense==null) {
            if(body==null || !body.online() || !body.player().isAlive() || !ledger.state().equals("active")
                    || LocalDefense.threats(body).isEmpty()) return false;
            if(work!=null && (body.generation()!=generation || !work.yieldForDefense())) return false;
            invalidateRequest();
            defense=new LocalDefense(body);
            defenseGoal=ledger.id();
        }
        var result=defense.tick();
        if(result==null) return true;
        defense.cancel();
        defense=null;
        journal.append("defense/result",defenseGoal,result);
        if (!defenseGoal.equals(ledger.id())) return true;
        ledger.goal.add("lastDefense",AICraft.JSON.toJsonTree(result));
        ledger.save();
        if(result.code().equals("THREAT_PERSISTS")) {
            interrupt("THREAT_PERSISTS");
            ledger.state("paused");
            tell("附近威胁尚未解除，任务进度已保存。");
        }
        return true;
    }
    private void settle(Work.Receipt result) {
        work.cancel(); work=null;
        boolean agent=!call.get("tracked").getAsString().isEmpty();
        var actor=body.player();
        call.addProperty("gameTime",actor.level().getGameTime());
        var landed=Perception.snapshot(actor);
        if (landed.has("support")) call.add("robotSupport",landed.get("support"));
        call.add("receipt",AICraft.JSON.toJsonTree(result));
        journal.append("tool/result",agent?ledger.id():null,call);
        if(agent) {
            if (call.get("tool").getAsString().equals("inventory.wait_item") && !Set.of("WAIT_DEFERRED_FOR_TASK","WOKEN_BY_MESSAGE").contains(result.code()))
                ledger.goal.remove("deferredWait");
            if (result.state().equals("verified") && result.evidence() instanceof Map<?,?> ev
                    && (Boolean.TRUE.equals(ev.get("changed")) || Boolean.TRUE.equals(ev.get("replanted"))
                    || ev.get("moved") instanceof Number moved && moved.intValue()>0
                    || ev.get("delivered") instanceof Number delivered && delivered.intValue()>0)) repeats=0;
            if(call.get("worldAction").getAsBoolean() && !Set.of("TRANSFER_NOT_VERIFIED","EFFECT_UNCONFIRMED").contains(result.code())) ledger.goal.remove("action");
            var last=call.deepCopy();
            if(last.toString().length()>3500) {
                last=Journal.compact(call);
            }
            ledger.goal.add("lastResult",last);
            if (result.state().equals("verified") && !Set.of("catalog.describe", "detail.read", "recovery.read")
                    .contains(call.get("tool").getAsString()))
                ledger.goal.add("verifiedJob",call.get("job"));
            ledger.save();
        } else tell(AICraft.JSON.toJson(result));
        call=null;
    }
    private void plan() {
        var scene=Perception.nearby(body.player());
        if (Model.key().isBlank()) { pause("请设置模型密钥后恢复目标。"); return; }
        if (ledger.goal.has("action")) {
            var observation=Perception.recovery(body.player(),ledger.goal.getAsJsonObject("action"));
            ledger.goal.add("recoveryScene",observation);
        }
        var messages=PlanningContext.build(ledger.goal,scene,tools,skills,journal);
        var invocation=Model.request(messages,ledger.id(),PlanningContext.complexity(ledger.goal,journal));
        var pending=invocation.result();
        var started=System.nanoTime();
        journal.append("model/request",ledger.id(),invocation.metadata());
        request=pending;
        pending.whenComplete((text,error)->server.execute(()->{
            if(closed || request!=pending) return;
            request=null;
            journal.append("model/result",ledger.id(),Map.of("elapsedMs",(System.nanoTime()-started)/1_000_000,
                    "received",error==null));
            if (error != null) {
                var cause = error.getCause() == null ? error : error.getCause();
                retry("MODEL_REQUEST_FAILED", Map.of("error", cause.getClass().getSimpleName(),
                        "message", String.valueOf(cause.getMessage())));
                return;
            }
            JsonObject decision = null;
            try {
                decision = JsonParser.parseString(text).getAsJsonObject();
                dispatch(decision);
                errors = 0;
                if (ledger.goal.has("lastError")) {
                    ledger.goal.remove("lastError");
                    ledger.save();
                }
            } catch (RuntimeException invalid) {
                retry(String.valueOf(invalid.getMessage()), decision == null ? Map.of() : Map.of("decision", decision));
            }
        }));
    }
    private void dispatch(JsonObject reply) {
        if (reply.has("schedule")) {
            String mode=Tools.string(reply,"schedule",16);
            if (!Set.of("queue","urgent").contains(mode)) throw new IllegalArgumentException("SCHEDULE_EXPECTED_QUEUE_OR_URGENT");
            var updates=ledger.goal.getAsJsonArray("updates");
            if (updates.isEmpty()) throw new IllegalArgumentException("SCHEDULE_REQUIRES_PLAYER_UPDATE");
            var update=updates.remove(0).getAsJsonObject();
            String instruction=update.get("text").getAsString();
            String id=ledger.enqueue(instruction,update.getAsJsonObject("scene"),owner.toString(),mode.equals("urgent"));
            journal.append("goal/queued",id,Map.of("instruction",instruction,"parent",ledger.id(),"mode",mode));
            return;
        }
        if (reply.has("supersede")) {
            var updates=ledger.goal.getAsJsonArray("updates");
            if (updates.isEmpty() || ledger.goal.has("action")) throw new IllegalArgumentException("SUPERSEDE_REQUIRES_PLAYER_UPDATE_AND_SETTLED_ACTION");
            int index=Tools.integer(reply.get("supersede"),"supersede",0,Math.min(2,updates.size()-1));
            var replacement=updates.get(index).getAsJsonObject();
            var remaining=new JsonArray();
            for (int i=index+1;i<updates.size();i++) remaining.add(updates.get(i));
            journal.append("goal/superseded",ledger.id(),ledger.goal);
            ledger.begin(replacement.get("text").getAsString(),replacement.getAsJsonObject("scene"),owner.toString(),false,remaining);
            repeats=0; lastAttempt="";
            return;
        }
        if(reply.has("tool")) {
            String tool=Tools.string(reply,"tool",64);
            var args=SkillBook.object(reply,"args");
            String signature=tool+args.toString();
            int nextRepeats=signature.equals(lastAttempt) ? repeats+1 : 0;
            if(nextRepeats>=4) { pause("同一操作连续重复，请查看最近回执。"); return; }
            start(tool,args,true);
            repeats=nextRepeats;
            lastAttempt=signature;
            return;
        }
        if(reply.has("blocked")) { pause(Tools.string(reply,"blocked",1200)); return; }
        if(reply.has("checkpoint")) {
            String summary=Tools.string(reply,"checkpoint",2000);
            boolean reconciling=reply.has("reconcile") && ledger.goal.has("action");
            if(reconciling) reconcile(reply);
            if(ledger.goal.has("checkpoint") && ledger.goal.get("checkpoint").getAsString().equals(summary)) throw new IllegalArgumentException("CHECKPOINT_UNCHANGED");
            ledger.goal.addProperty("checkpoint",summary);
            var updates=ledger.goal.getAsJsonArray("updates");
            if (!updates.isEmpty() && !reply.has("reconcile")) {
                ledger.goal.remove("deferredWait");
                updates.remove(0);
            }
            ledger.save(); return;
        }
        if(reply.has("reply")) {
            var updates = ledger.goal.getAsJsonArray("updates");
            if (updates.isEmpty()) throw new IllegalArgumentException("REPLY_REQUIRES_UNANSWERED_SIDE_QUESTION; use done for a standalone question");
            String message=answerText(reply,"reply",updates.get(0).getAsJsonObject().getAsJsonObject("scene"));
            var answered = updates.remove(0);
            ledger.goal.remove("sideReply");
            ledger.save();
            journal.append("answer", ledger.id(), Map.of("text", message, "answeredUpdate", answered));
            tell(message);
            return;
        }
        if (!ledger.goal.getAsJsonArray("updates").isEmpty()) {
            if(reply.has("facts") && !reply.has("evidence")) {
                var answer=reply.deepCopy();
                answer.add("reply",answer.remove("done"));
                dispatch(answer);
                return;
            }
            throw new IllegalArgumentException("HANDLE_PENDING_UPDATES_BEFORE_DONE");
        }
        String message=answerText(reply,"done",ledger.goal.getAsJsonObject("messageScene"));
        if(ledger.goal.has("action")) throw new IllegalArgumentException("RECONCILE_FIRST");
        if(reply.has("evidence") || !reply.has("facts") && !reply.has("unknown") && (ledger.goal.has("verifiedJob") || ledger.goal.has("lastResult"))) {
            var row=journal.receipt(Tools.string(reply,"evidence",64));
            if(row==null) throw new IllegalArgumentException("EXPECTED_GOAL_EVIDENCE");
            var data=row.getAsJsonObject("data");
            if(!ledger.id().equals(data.get("tracked").getAsString()) || !"verified".equals(data.getAsJsonObject("receipt").get("state").getAsString())
                    || !worldAction(data.get("tool").getAsString()) && !data.get("tool").getAsString().startsWith("skills."))
                throw new IllegalArgumentException("EXPECTED_VERIFIED_GOAL_EVIDENCE");
        }
        ledger.state("complete"); journal.append("answer",ledger.id(),Map.of("text",message)); tell(message);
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
    private void reconcile(JsonObject reply) {
        var action=ledger.goal.getAsJsonObject("action");
        if(action==null || !action.get("job").equals(reply.get("reconcile"))) throw new IllegalArgumentException("UNKNOWN_INTERRUPTED_JOB");
        if(!ledger.goal.has("recoveryScene")) throw new IllegalArgumentException("OBSERVE_RECOVERY_FIRST");
        if(!ledger.goal.getAsJsonObject("recoveryScene").get("covered").getAsBoolean()) throw new IllegalArgumentException("RECOVERY_TARGET_UNAVAILABLE");
        journal.append("job/reconciled",ledger.id(),Map.of("job",action.get("job"),"snapshot",ledger.goal.get("recoveryScene")));
        ledger.goal.remove("action"); ledger.goal.remove("recoveryScene");
    }
    private void retry(String reason, Map<String, ?> details) {
        var rejection = new LinkedHashMap<String, Object>(details);
        rejection.put("goal", ledger.id());
        rejection.put("reason", reason);
        journal.append("model/rejected", ledger.id(), rejection);
        var feedback = new JsonObject();
        feedback.addProperty("reason", reason);
        if (details.get("decision") instanceof JsonObject decision && decision.has("tool")) {
            feedback.add("tool", decision.get("tool"));
            if (decision.get("tool").isJsonPrimitive()) feedback.add("signature",AICraft.JSON.toJsonTree(tools.describe(decision.get("tool").getAsString())));
            if (decision.has("args") && decision.get("args").toString().length() <= 1600) feedback.add("args", decision.get("args"));
        }
        ledger.goal.add("lastError", feedback);
        ledger.save();
        if(++errors>=4) pause("连续四次未能生成有效操作，进度已保存。可用 /aicraft resume 继续。");
        else delay=reason.equals("MODEL_REQUEST_FAILED") ? 20*(1<<errors) : 1;
    }
    private void pause(String reason) {
        ledger.goal.addProperty("reason",reason);
        ledger.state("paused"); tell(reason);
        if (ledger.activate(null,false)) switched();
    }
    static boolean worldAction(String tool) { return tool.startsWith("local.") || RECOVERABLE_WRITES.contains(tool); }
    private void invalidateRequest() { var old=request; request=null; if(old!=null) old.cancel(true); }
    private void interrupt(String reason) {
        if(work==null) return;
        call.add("progress",AICraft.JSON.toJsonTree(work.progress())); call.addProperty("reason",reason);
        work.cancel(); work=null;
        journal.append("job/interrupted",call.get("tracked").getAsString(),call);
        if(call.get("worldAction").getAsBoolean()) { ledger.goal.add("action",call.deepCopy()); ledger.save(); }
        call=null;
    }
    void stop(ServerPlayer p) {
        if(defense!=null) { defense.cancel(); defense=null; }
        invalidateRequest(); interrupt("PLAYER_STOP");
        if(body!=null) body.stop();
        if(ledger.goal!=null && !ledger.state().equals("complete")) ledger.state("paused");
        AICraft.reply(p,"已暂停，进度已记录。");
    }
    void dismiss(ServerPlayer p) { stop(p); if(body!=null) body.remove(); body=null; }
    void close() { closed=true; if(defense!=null) defense.cancel(); invalidateRequest(); interrupt("WORLD_CLOSED"); if(body!=null) body.remove(); }
}
