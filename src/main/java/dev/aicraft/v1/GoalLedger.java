package dev.aicraft.v1;
import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Durable scheduling state, separate from append-only evidence and vanilla world saves. */
final class GoalLedger {
    record ReplyTarget(String id,String instruction,String state,String question,String kind,long askedAt,long repliedAt) {
        long focusAt() { return Math.max(askedAt,repliedAt); }
    }
    final Path file;
    final java.util.ArrayDeque<JsonObject> history=new java.util.ArrayDeque<>();
    // Keep bounded semantic context, separate from recovery receipts and permissions.
    private void remember(){
        if(goal.get("learning").getAsBoolean())return;
        var row=new JsonObject();
        row.addProperty("request",clip(instruction(),160));
        var updates=goal.getAsJsonArray("updates");
        if(!updates.isEmpty())row.addProperty("lastUpdate",clip(Warehouse.get(updates.get(updates.size()-1).getAsJsonObject(),"text",""),100));
        var last=goal.getAsJsonObject("lastResult");
        if(last!=null&&last.has("receipt")&&"verified".equals(Warehouse.get(last.getAsJsonObject("receipt"),"state",""))){
            row.add("tool",last.get("tool"));
            if(FetchWork.TOOL.equals(Warehouse.get(last,"tool",""))){
                var evidence=last.getAsJsonObject("receipt").get("evidence");
                if(evidence!=null&&evidence.isJsonObject())for(String k:List.of("sources","delivered","reused"))
                    if(evidence.getAsJsonObject().has(k)&&evidence.getAsJsonObject().get(k).toString().length()<160)
                        row.add(k,evidence.getAsJsonObject().get(k));
            }
            var args=last.getAsJsonObject("args");
            if(args!=null)for(String k:List.of("item","id","amount","pos","zone","dimension","delivery","boxes","source","destination","units"))
                if(args.has(k)&&args.get(k).toString().length()<100)row.add(k,args.get(k).deepCopy());
        }
        if(goal.has("produced")){
            var made=goal.getAsJsonObject("produced");
            var spec=goal.getAsJsonObject(TaskPlan.FIELD);
            var actual=new JsonObject();
            if(spec!=null)row.add("planned",spec.get("items").deepCopy());
            for(var e:made.entrySet())if(spec==null||spec.getAsJsonObject("items").has(e.getKey()))actual.add(e.getKey(),e.getValue());
            row.add("produced",actual);
        }
        var delivery=goal.getAsJsonObject(DeliveryProof.FIELD);
        if(delivery!=null&&delivery.has("verifiedBy")){
            row.add("deliveredTo",delivery.get("pos"));row.add("dimension",delivery.get("dimension"));
        }
        history.addFirst(row);
        while(history.size()>12)history.removeLast();
        if(history.size()>5)for(var old:history.stream().skip(5).toList()){
            old.remove("lastUpdate");old.addProperty("request",clip(Warehouse.get(old,"request",""),56));
        }
    }
    private static String clip(String s,int n){return s.length()<=n?s:s.substring(0,n)+"…";}
    JsonObject goal;
    private final List<JsonObject> backlog = new ArrayList<>();
    private int saveFailures, retryTicks;
    GoalLedger(Path dir) {
        file = dir.resolve("active-goal-v3.json");
        try {
            if (Files.exists(file)) {
                goal = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                var previous=goal.remove("completedHistory");
                if(previous!=null)for(var row:previous.getAsJsonArray()){
                    history.add(row.getAsJsonObject());recent.add(Warehouse.get(row.getAsJsonObject(),"request",""));
                }
                var saved = goal.remove("backlog");
                if (saved != null) for (var task : saved.getAsJsonArray()) backlog.add(task.getAsJsonObject());
                if(!finished()) migrate(goal);
                backlog.forEach(GoalLedger::migrate);
            }
        } catch(IOException e) { throw new IllegalStateException("GOAL_READ_FAILED",e); }
        publish();
    }
    String id() { return goal.get("id").getAsString(); }
    int revision() { return goal.getAsJsonArray("updates").size(); }
    int revision(String id) { return id.equals(id()) ? revision() : queued(id).getAsJsonArray("updates").size(); }
    String state() { return goal == null ? "idle" : goal.get("state").getAsString(); }
    boolean finished() { return state().equals("complete") || state().equals("cancelled"); }
    boolean queuePaused() { return goal!=null && goal.has("queuePaused"); }
    boolean transferHoldsCargo() {
        var transfer = activeTransfer();
        return transfer != null && (transfer.has("carry") || transfer.has("pending")
                || transfer.has("extraCargo")&&!transfer.getAsJsonObject("extraCargo").isEmpty());
    }
    private final Map<String,java.util.Set<String>> mentioned=new java.util.LinkedHashMap<>();
    private boolean mentions(String text,String id,Knowledge knowledge){
        if(text.isBlank())return false;
        if(text.contains(id)||text.contains(id.substring(id.indexOf(':')+1)))return true;
        if(mentioned.size()>=128)mentioned.clear();
        return mentioned.computeIfAbsent(text,k->{
            var ids=new java.util.HashSet<String>();
            for(var group:knowledge.hints(k).groups())for(var hit:group.matches())for(var term:hit.candidates())
                if(term.kinds().contains("item"))ids.add(term.id());
            return ids;
        }).contains(id);
    }
    boolean reservedMaterial(String id,Knowledge knowledge){
        if(goal!=null&&!finished()&&reserved(goal,id,knowledge))return true;
        for(var task:backlog)if(reserved(task,id,knowledge))return true;
        return false;
    }
    private boolean reserved(JsonObject task,String id,Knowledge knowledge){
        for(String field:List.of(TaskPlan.FIELD,DeliveryProof.FIELD,TaskPlan.QUEUE,GoalScheduler.PENDING,GoalScheduler.ACTIVE,ProspectBatch.FIELD,ProspectBatch.REMAINING,
                Prospecting.DEFERRED,"stage","stageObjective","checkpoint","transfer","uncertainWrite"))
            if(task.has(field)&&task.get(field).toString().contains(id))return true;
        if(mentions(task.get("instruction").getAsString(),id,knowledge))return true;
        for(var update:task.getAsJsonArray("updates"))if(mentions(Warehouse.get(update.getAsJsonObject(),"text",""),id,knowledge))return true;
        return false;
    }
    boolean transferReservesSlot(int slot) {
        var transfer = activeTransfer();
        if (transfer == null) return false;
        var pending = transfer.getAsJsonObject("pending");
        return transfer.has("carry") && transfer.has("carrySlot") && transfer.get("carrySlot").getAsInt() == slot
                || transfer.has("extraCargo") && transfer.getAsJsonObject("extraCargo").has(Integer.toString(slot))
                || pending != null && pending.get("packSlot").getAsInt() == slot;
    }
    private JsonObject activeTransfer() { return goal == null || finished() ? null : goal.getAsJsonObject("transfer"); }
    void begin(String text, JsonObject anchor, String owner, boolean learning) {
        begin(text,anchor,owner,learning,new JsonArray());
    }
    void begin(String text, JsonObject anchor, String owner, boolean learning, JsonArray updates) {
        goal = create(text,anchor,owner,learning,updates);
        save();
    }
    private JsonObject create(String text,JsonObject anchor,String owner,boolean learning,JsonArray updates) {
        var task = new JsonObject();
        task.addProperty("id",UUID.randomUUID().toString());
        task.addProperty("instruction",text);
        // Resolve an unqualified reference once, before later goals can change history.
        if(text.matches("(?s).*(把|将)(刚才|刚刚|上次|上一批|之前)?(做的|制作的|合成的|的)?(全部|所有)?(成品|产物)(都|全部)?(交付|存|放|送|投入).*")){
            var prior=history.stream().filter(row->row.has("produced")&&!row.getAsJsonObject("produced").isEmpty()).findFirst();
            prior.ifPresent(row->task.add("referencedProducts",row.get("produced").deepCopy()));
        }
        task.addProperty("owner",owner);
        task.addProperty("learning",learning);
        task.add("messageScene",anchor);
        task.add("updates",updates);
        task.addProperty("state","active");
        return task;
    }

    String enqueue(String text, JsonObject anchor, String owner, boolean urgent) {
        return enqueue(text,anchor,owner,urgent,false);
    }
    String enqueue(String text, JsonObject anchor, String owner, boolean urgent,boolean learning) {
        if (backlog.size()>=20) throw new IllegalArgumentException("任务队列已满（20 条）。");
        var task=create(text,anchor,owner,learning,new JsonArray());
        task.addProperty("state",urgent ? "urgent" : "queued");
        if (urgent) task.addProperty("priority",true);
        backlog.add(task);
        save();
        return task.get("id").getAsString();
    }

    List<ReplyTarget> replyTargets(String owner) {
        var pending = new ArrayList<JsonObject>();
        if (currentVisible()) pending.add(goal);
        pending.addAll(backlog);
        return pending.stream().filter(task -> owner.equals(task.get("owner").getAsString()) && !task.has("cancelRequested"))
                .map(GoalLedger::replyTarget)
                .sorted(java.util.Comparator.<ReplyTarget>comparingLong(t->-t.focusAt())
                        .thenComparingInt(t->!t.question().isEmpty()?0:t.state().equals("active")?1:2))
                .toList();
    }

    private static ReplyTarget replyTarget(JsonObject task) {
        var question=task.getAsJsonObject("question");
        var updates=task.getAsJsonArray("updates");
        var reply=updates==null || updates.isEmpty()?null:updates.get(updates.size()-1).getAsJsonObject().getAsJsonObject("scene");
        return new ReplyTarget(task.get("id").getAsString(),task.get("instruction").getAsString(),
                task.get("state").getAsString(), question==null?"":question.get("text").getAsString(),
                question==null?"":question.get("kind").getAsString(),
                question!=null && question.has("seq")?question.get("seq").getAsLong():0,
                reply!=null && reply.has("afterSeq")?reply.get("afterSeq").getAsLong()+1:0);
    }

    boolean acceptsReply(String owner,ReplyTarget target) {
        return replyTargets(owner).stream().anyMatch(candidate->candidate.id().equals(target.id())
                && candidate.askedAt()==target.askedAt() && candidate.repliedAt()==target.repliedAt()
                && candidate.question().equals(target.question()));
    }

    private static void migrate(JsonObject t){
        t.remove("conditionSince");t.remove("conditionTick");
        if(!t.has("pauseCode") && !t.has("manualPause") && "paused".equals(Warehouse.get(t,"state",""))
                && "附近威胁尚未解除，任务进度已保存。".equals(Warehouse.get(t,"reason",""))){
            t.addProperty("pauseCode","THREAT_PERSISTS");
            t.addProperty("resumeOnThreatClear",true);
        }
        // Old review requests have no effects. Recheck the underlying evidence on completion.
        t.remove("openEnded");
        if(t.has(DeliveryProof.FIELD)&&!t.getAsJsonObject(DeliveryProof.FIELD).has("required")&&!t.getAsJsonObject(DeliveryProof.FIELD).has("pendingPut"))
            t.remove(DeliveryProof.FIELD);
        t.remove("completionReview");
    }
    private static boolean waitingForSafety(JsonObject t){
        return t!=null && "paused".equals(Warehouse.get(t,"state","")) && t.has("resumeOnThreatClear")
                && t.get("resumeOnThreatClear").getAsBoolean() && !t.has("question") && !t.has("cancelRequested")
                && !t.has("manualPause") && !t.has("transfer") && "THREAT_PERSISTS".equals(Warehouse.get(t,"pauseCode",""));
    }
    boolean needsSafetyCheck(){
        return !queuePaused() && goal!=null && !goal.has("manualPause") && (waitingForSafety(goal)||backlog.stream().anyMatch(GoalLedger::waitingForSafety));
    }
    private static void clearPause(JsonObject t){
        t.remove("reason");t.remove("pauseCode");t.remove("resumeOnThreatClear");
    }
    List<String> restoreSafety(){
        var restored=new ArrayList<String>();
        boolean current=waitingForSafety(goal);
        if(current){restored.add(id());clearPause(goal);goal.addProperty("state","active");}
        for(var t:backlog)if(waitingForSafety(t)){
            restored.add(t.get("id").getAsString());
            clearPause(t);
            t.addProperty("state",t.has("priority")?"urgent":"queued");
            t.addProperty("nonPreempting",true);
        }
        save();return restored;
    }
    void bodyLost(JsonObject death){
        if(goal!=null&&!finished())Progress.bodyLost(goal,death);
        for(var task:backlog)Progress.bodyLost(task,death);
        if(goal!=null)saveCheckpoint();
    }
    void respawned(JsonObject death){
        for(var task:backlog)if(task.has("lastDeath") && !task.getAsJsonObject("lastDeath").has("after"))task.add("lastDeath",death.deepCopy());
        if(goal!=null && goal.has("lastDeath") && !goal.getAsJsonObject("lastDeath").has("after"))goal.add("lastDeath",death.deepCopy());
        if(goal!=null)saveCheckpoint();
    }
    JsonObject pendingDeath(){
        if(goal!=null && goal.has("lastDeath") && !goal.getAsJsonObject("lastDeath").has("after"))return goal.getAsJsonObject("lastDeath");
        for(var task:backlog)if(task.has("lastDeath")&&!task.getAsJsonObject("lastDeath").has("after"))return task.getAsJsonObject("lastDeath");
        return null;
    }
    void retryAutomaticPause(String id) {
        var task=currentVisible() && id.equals(id())?goal:queued(id);
        if (!task.get("state").getAsString().equals("paused") || task.has("manualPause") || task.has("action") || waitingForSafety(task)) return;
        PlanningWatch.resume(task);
        task.addProperty("state",task==goal?"active":task.has("priority")?"urgent":"queued");
        clearPause(task);
        save();
    }

    static boolean resumesOnSupplement(JsonObject task) {
        return "paused".equals(Warehouse.get(task,"state",""))
            && List.of("MODEL_BLOCKED","INVALID_DECISIONS","MODEL_UNAVAILABLE","MODEL_CONNECTION","FETCH_BLOCKED","NO_PROGRESS").contains(Warehouse.get(task,"pauseCode",""))
            && List.of("manualPause","queuePaused","action","uncertainWrite","transfer","cancelRequested","resumeOnThreatClear").stream().noneMatch(task::has);
    }

    String supplement(String id, String owner, String text, JsonObject scene) {
        boolean current = currentVisible() && id.equals(id());
        var task = current ? goal : queued(id);
        if (!owner.equals(task.get("owner").getAsString()) || task.has("cancelRequested"))
            throw new IllegalArgumentException("当前无法补充这条任务。");
        var update = new JsonObject();
        update.addProperty("text", text);
        update.add("scene", scene);
        if (task.has("question")) update.add("answerTo", task.remove("question"));
        var updates = task.getAsJsonArray("updates");
        updates.add(update);
        ProjectPlan.invalidate(task);
        PlanningWatch.reset(task);
        task.remove("needsFinalScope");task.remove("projectCorrection");task.remove("completionBlock");
        var checkpoint=task.remove("checkpoint");
        if (checkpoint!=null) {
            var previous=new JsonObject();
            previous.addProperty("revision",updates.size()-1);
            previous.add("text",checkpoint);
            task.add("previousCheckpoint",previous);
        }
        // A revision invalidates pending intent, but previously delivered items are still in the world.
        var proof=task.getAsJsonObject(DeliveryProof.FIELD);
        if(proof!=null&&!proof.getAsJsonArray("writes").isEmpty()){
            var previous=proof.deepCopy();
            for(String key:List.of("pendingPut","approachJob","outOfRangeJob","inspect"))previous.remove(key);
            previous.addProperty("revision",updates.size()-1);
            task.add("previousDelivery",previous);
        }
        if(task.has(TaskPlan.FIELD)){
            task.add("previousObjective",task.remove(TaskPlan.FIELD));
            if(task.has("machineReceived")){
                task.add("previousMachineReceived",task.get("machineReceived").deepCopy());
                task.add("previousMachineRevision",task.get("machineRevision"));
            }
        }
        for(String key:List.of("conditionSince","conditionTick","machineReceived","machineRevision","unmetStages"))task.remove(key);
        task.remove(TaskPlan.QUEUE);
        for(String key:List.of(GoalScheduler.ACTIVE,GoalScheduler.PENDING,GoalScheduler.RESULTS,"materialBlocks","recentQuestions"))task.remove(key);
        task.remove("deliveryBlocked");
        task.remove(DeliveryProof.FIELD);
        task.remove(ProspectBatch.FIELD);
        task.remove(ProspectBatch.REMAINING);
        task.remove("lastError");
        task.remove("connectionRetries");
        task.remove("failedApproaches");
        for(String k:List.of("spaceRecovery","fieldBlock","recentRoutes"))task.remove(k);
        task.addProperty("lastRootRequest",GoalScheduler.metric(task,"requests"));
        for(String field:List.of("decisionBaseline","decisionCooldown","recoveryCycles","bestRemaining","activityLog","stage","stageHistory","completionReview","idleRounds","replan","stalled"))task.remove(field);
        if (!queuePaused() && (resumesOnSupplement(task) || "waiting_input".equals(Warehouse.get(task,"state","")) && !task.has("manualPause"))) {
            clearPause(task);
            task.addProperty("state", current ? "active" : task.has("priority") ? "urgent" : "queued");
        }
        task.addProperty("unreadUpdate", true);
        task.remove("deferredWait");
        save();
        return task.get("instruction").getAsString();
    }

    void awaitInput(String question, String kind,long sequence) {
        var data = new JsonObject();
        data.addProperty("text", question);
        data.addProperty("kind", kind);
        data.addProperty("seq",sequence);
        goal.add("question", data);
        state("waiting_input");
    }


    boolean activate(String id, boolean urgentOnly) {
        if (goal != null && (goal.has("action") || transferHoldsCargo())) return false;
        var next=nextTask(id,urgentOnly);
        if (next==null) return false;
        backlog.remove(next);
        if (goal!=null && !finished()) {
            if (!java.util.Set.of("paused","waiting_input").contains(state())) goal.addProperty("state","suspended");
            backlog.add(0,goal);
        }
        goal=next;
        if("NO_PROGRESS".equals(Warehouse.get(goal,"pauseCode","")))PlanningWatch.resume(goal);
        clearPause(goal);
        goal.remove("manualPause");goal.remove("nonPreempting");
        goal.addProperty("state","active");
        save();
        return true;
    }

    boolean hasNext(String id,boolean urgentOnly) { return nextTask(id,urgentOnly)!=null; }

    // Explicit task selection still works. Neither the pause handler nor a later tick
    // may silently replace a stalled priority order with ordinary background work.
    boolean priorityBlocked(){
        return goal!=null && goal.has("priority") && "paused".equals(state())
                && "NO_PROGRESS".equals(Warehouse.get(goal,"pauseCode",""));
    }
    private JsonObject nextTask(String id,boolean urgentOnly) {
        if(id==null && priorityBlocked())urgentOnly=true;
        final boolean onlyUrgent=urgentOnly;
        if (urgentOnly && goal!=null && goal.has("priority") && state().equals("active")) return null;
        return backlog.stream().filter(t -> {
            String state=t.get("state").getAsString();
            if (state.equals("waiting_input")) return false;
            if (id!=null) return id.equals(t.get("id").getAsString());
            return onlyUrgent?state.equals("urgent")&&!t.has("nonPreempting"):!state.equals("paused");
        }).min(java.util.Comparator.comparing(t -> !t.get("state").getAsString().equals("urgent"))).orElse(null);
    }
    String readyWhileWaiting() {
        return orderedBacklog().stream().filter(task->!task.has("deferredWait") &&
                !java.util.Set.of("paused","waiting_input").contains(task.get("state").getAsString()))
                .findFirst().map(t->t.get("id").getAsString()).orElse(null);
    }

    private List<JsonObject> orderedBacklog() {
        return backlog.stream().sorted(java.util.Comparator.comparing(t -> !t.get("state").getAsString().equals("urgent"))).toList();
    }
    private JsonObject queued(String id) {
        return backlog.stream().filter(t->id.equals(t.get("id").getAsString())).findFirst()
                .orElseThrow(()->new IllegalArgumentException("任务已变更，请查看列表。"));
    }
    void promote(String id) {
        var task=queued(id);
        task.remove("nonPreempting");
        if(waitingForSafety(task)||task.has("manualPause")){task.addProperty("priority",true);save();return;}
        if (!task.has("question")) task.addProperty("state","urgent");
        task.addProperty("priority",true);
        backlog.remove(task);
        backlog.addFirst(task);
        save();
    }
    JsonObject removeQueued(String id) {
        var task=queued(id);
        backlog.remove(task);
        save();
        return task;
    }
    void finishCancellation(boolean pauseQueue) {
        goal.remove("action");
        goal.remove("deferredWait");
        goal.remove(Prospecting.DEFERRED);
        goal.remove(ProspectSearch.FIELD);
        goal.remove("cancelRequested");
        if (pauseQueue) goal.addProperty("queuePaused",true);
        state("cancelled");
    }

    List<Map<String,String>> tasks() {
        var items=new ArrayList<Map<String,String>>();
        if (currentVisible()) items.add(summary(goal));
        orderedBacklog().forEach(t -> items.add(summary(t)));
        return items;
    }
    private static Map<String,String> summary(JsonObject t) {
        String recent="";
        if(t.get("lastResult") instanceof JsonObject last){
            var r=last.get("receipt") instanceof JsonObject full?full:last;
            String outcome=switch(Warehouse.get(r,"state","")){
                case "verified" -> "已核验";
                case "partial" -> "部分完成";
                case "blocked" -> "受阻";
                default -> "待复核";
            };
            recent=Warehouse.get(last,"tool","")+" · "+outcome;
            if(r.get("evidence") instanceof JsonObject ev && TaskActivity.positive(ev,"excavated"))
                recent+=" · 挖掘 "+ev.get("excavated").getAsInt()+" 格";
            else if(r.get("evidence") instanceof JsonObject detail && "world.fish".equals(Warehouse.get(last,"tool",""))
                    &&detail.has("advice"))recent+=" · "+Warehouse.get(detail,"advice","");
        }
        return Map.of("id",t.get("id").getAsString(),"instruction",t.get("instruction").getAsString(),"state",t.get("state").getAsString(),
                "reason",Warehouse.get(t,"reason",""),"pauseCode",Warehouse.get(t,"pauseCode",""),
                "priority",Boolean.toString(t.has("priority")),"recentAction",recent,"stage",t.get(ProjectPlan.FIELD) instanceof JsonObject plan?ProjectPlan.summary(plan):Warehouse.get(t,"stage",""));
    }
    String instruction() { return goal.get("instruction").getAsString(); }
    final java.util.ArrayDeque<String> recent=new java.util.ArrayDeque<>();
    void state(String state) {
        if(state.equals("active"))clearPause(goal);
        else if(!state.equals("paused")){goal.remove("pauseCode");goal.remove("resumeOnThreatClear");}
        if(state.equals("complete")&&!finished()){
            remember();
            recent.addFirst(instruction());
            if(recent.size()>12)recent.removeLast();
        }
        goal.addProperty("state",state);save();
    }

    /** Commit a state transition before the caller proceeds with its effects. */
    void save() {
        if (writeSnapshot()!=null) {
            var failure=writeSnapshot();
            if (failure!=null) throw new IllegalStateException("GOAL_SAVE_FAILED",failure);
        }
        publish();
    }

    /** The live task retains its newest checkpoint while storage is temporarily unavailable. */
    void saveCheckpoint() {
        if (saveFailures==0) writeSnapshot();
        publish();
    }

    void retryCheckpoint() {
        if (saveFailures>0 && --retryTicks<=0) writeSnapshot();
    }

    void flushCheckpoint() {
        if (saveFailures>0) writeSnapshot();
    }

    private IOException writeSnapshot() {
        Path temp=null;
        String stage="create_temp";
        try {
            var saved=goal.deepCopy();
            if(!history.isEmpty())saved.add("completedHistory",AICraft.JSON.toJsonTree(history));
            if (!backlog.isEmpty()) saved.add("backlog",AICraft.JSON.toJsonTree(backlog));
            temp=Files.createTempFile(file.getParent(),"active-goal-v3-",".pending");
            stage="write_temp";
            Files.writeString(temp,saved.toString());
            stage="replace_goal";
            // Windows readers may briefly prevent replacement. Reuse the completed snapshot once,
            // without sleeping on the server thread or deleting the current goal.
            try { replaceSnapshot(temp); }
            catch(java.nio.file.AccessDeniedException busy){
                try { replaceSnapshot(temp); }
                catch(IOException retry){retry.addSuppressed(busy);throw retry;}
                AICraft.LOG.info("event=goal_replace_retried task={}",id());
            }
            if (saveFailures>0) AICraft.LOG.info("event=goal_save_recovered task={} file={} failures={}",id(),file,saveFailures);
            saveFailures=0;
            retryTicks=0;
            return null;
        } catch(IOException error) {
            if (temp!=null) {
                try { Files.deleteIfExists(temp); }
                catch (IOException cleanup) { error.addSuppressed(cleanup); }
            }
            saveFailures++;
            retryTicks=Math.min(200,5 << Math.min(saveFailures-1,6));
            AICraft.LOG.warn("event=goal_save_failed task={} stage={} file={} retryTicks={} attempt={}",
                    id(),stage,file,retryTicks,saveFailures,error);
            return error;
        }
    }
    private void replaceSnapshot(Path temp) throws IOException {
        try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
    }
    private boolean currentVisible() {
        return goal!=null && !finished();
    }
    private void publish() {
        var rows=new ArrayList<SessionFeed.Task>();
        if (currentVisible()) rows.add(feedTask(goal,true));
        orderedBacklog().forEach(task->rows.add(feedTask(task,false)));
        SessionFeed.Detail detail=null;
        if(currentVisible()){
            String stage=goal.get(ProjectPlan.FIELD) instanceof JsonObject plan?ProjectPlan.summary(plan):Warehouse.get(goal,"stage","");
            String tool=goal.get("action") instanceof JsonObject a?Warehouse.get(a,"tool",""):"";
            detail=new SessionFeed.Detail(stage,tool,GoalScheduler.metric(goal,"requests"),GoalScheduler.metric(goal,"inputTokens"),
                    GoalScheduler.metric(goal,"outputTokens"),GoalScheduler.metric(goal,"cacheMeasuredInput"),GoalScheduler.metric(goal,"cacheMeasuredHits"));
        }
        SessionFeed.goal(rows,progress(),detail);
    }
    String progress(){
        if(!currentVisible())return "";
        var tr=activeTransfer();
        if(tr!=null){
            int count=0;
            if(tr.has("carry"))count=tr.getAsJsonObject("carry").get("count").getAsInt();
            if(tr.has("extraCargo"))for(var e:tr.getAsJsonObject("extraCargo").entrySet())count+=e.getValue().getAsJsonObject().get("count").getAsInt();
            return "已交付 "+tr.get("delivered")+" / "+tr.get("amount")+"   ·   在途 "+count;
        }
        if(!goal.has("action")&&state().equals("active")&&goal.get(ProjectPlan.FIELD) instanceof JsonObject plan)
            return clip(ProjectPlan.summary(plan),80);
        if(!goal.has("action"))return state().equals("active")?"正在规划或等待调度":"";
        var a=goal.getAsJsonObject("action");String tool=Warehouse.get(a,"tool","");
        var label=switch(tool){
            case "inventory.take","machine.withdraw","logistics.fetch"->"取货";
            case "inventory.put"->"存入物品";
            case "machine.feed"->"补充机器物资";
            case "machine.run"->"操作机器";
            case "route.go","travel.go"->"前往目的地";
            case ResourceGoal.TOOL,"mine.prospect"->"采集资源";
            case "craft.execute"->"批量合成";
            default->tool;
        };
        if(a.has("progress")&&a.get("progress").isJsonObject()){
            var p=a.getAsJsonObject("progress");
            if(tool.equals(FetchWork.TOOL)&&p.has("loaded"))return "已取 "+p.get("loaded")+" / "+p.get("amount")+"    已交付 "+p.get("delivered");
            for(String k:List.of("taken","delivered","done","collected","crafted","completed"))
                if(p.has(k)&&p.get(k).isJsonPrimitive())return label+"    "+p.get(k).getAsString()+" / "+List.of("goal","amount","target","total").stream().filter(key->p.has(key)&&p.get(key).isJsonPrimitive()).map(key->p.get(key).getAsString()).findFirst().orElse("?");
        }
        return label;
    }
    private static SessionFeed.Task feedTask(JsonObject task,boolean current) {
        return new SessionFeed.Task(task.get("id").getAsString(),task.get("instruction").getAsString(),
                task.has("cancelRequested")?"cancelling":task.get("state").getAsString(),current);
    }
}
