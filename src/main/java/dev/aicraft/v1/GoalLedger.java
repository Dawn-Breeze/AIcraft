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
    final Path file;
    JsonObject goal;
    private final List<JsonObject> backlog = new ArrayList<>();
    GoalLedger(Path dir) {
        file = dir.resolve("active-goal-v3.json");
        try {
            if (Files.exists(file)) {
                goal = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                var saved = goal.remove("backlog");
                if (saved != null) for (var task : saved.getAsJsonArray()) backlog.add(task.getAsJsonObject());
            }
        } catch(IOException e) { throw new IllegalStateException("GOAL_READ_FAILED",e); }
        publish();
    }
    String id() { return goal.get("id").getAsString(); }
    String state() { return goal == null ? "idle" : goal.get("state").getAsString(); }
    boolean finished() { return state().equals("complete") || state().equals("cancelled"); }
    boolean queuePaused() { return goal!=null && goal.has("queuePaused"); }
    void begin(String text, JsonObject anchor, String owner, boolean learning) {
        begin(text,anchor,owner,learning,new JsonArray());
    }
    void begin(String text, JsonObject anchor, String owner, boolean learning, JsonArray updates) {
        goal = create(text,anchor,owner,learning,updates);
        save();
    }
    private static JsonObject create(String text,JsonObject anchor,String owner,boolean learning,JsonArray updates) {
        var task = new JsonObject();
        task.addProperty("id",UUID.randomUUID().toString());
        task.addProperty("instruction",text);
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

    List<String> awaiting(String owner, String kind) {
        var pending = new ArrayList<JsonObject>();
        if (currentVisible()) pending.add(goal);
        pending.addAll(backlog);
        return pending.stream().filter(task -> owner.equals(task.get("owner").getAsString()) && task.has("question")
                        && (kind.equals(task.getAsJsonObject("question").get("kind").getAsString()) || kind.equals("any")))
                .map(task -> task.get("id").getAsString()).toList();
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
        if (task.get("state").getAsString().equals("waiting_input"))
            task.addProperty("state", current ? "active" : task.has("priority") ? "urgent" : "queued");
        task.addProperty("unreadUpdate", true);
        task.remove("deferredWait");
        save();
        return task.get("instruction").getAsString();
    }

    void awaitInput(String question, String kind) {
        var data = new JsonObject();
        data.addProperty("text", question);
        data.addProperty("kind", kind);
        goal.add("question", data);
        state("waiting_input");
    }


    boolean activate(String id, boolean urgentOnly) {
        if (goal != null && goal.has("action")) return false;
        if (urgentOnly && goal!=null && goal.has("priority") && state().equals("active")) return false;
        var next=backlog.stream().filter(t -> {
            String state=t.get("state").getAsString();
            if (state.equals("waiting_input")) return false;
            if (id != null) return id.equals(t.get("id").getAsString());
            return urgentOnly ? state.equals("urgent") : !state.equals("paused");
        }).min(java.util.Comparator.comparing(t -> !t.get("state").getAsString().equals("urgent"))).orElse(null);
        if (next==null) return false;
        backlog.remove(next);
        if (goal!=null && !finished()) {
            if (!java.util.Set.of("paused","waiting_input").contains(state())) goal.addProperty("state","suspended");
            backlog.add(0,goal);
        }
        goal=next;
        goal.addProperty("state","active");
        save();
        return true;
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
        return Map.of("id",t.get("id").getAsString(),"instruction",t.get("instruction").getAsString(),"state",t.get("state").getAsString());
    }
    String instruction() { return goal.get("instruction").getAsString(); }
    void state(String state) { goal.addProperty("state",state); save(); }
    void save() {
        try {
            var temp=file.resolveSibling("active-goal-v3.pending");
            var saved=goal.deepCopy();
            if (!backlog.isEmpty()) saved.add("backlog",AICraft.JSON.toJsonTree(backlog));
            Files.writeString(temp,saved.toString());
            try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
        } catch(IOException e) { throw new IllegalStateException("GOAL_SAVE_FAILED",e); }
        publish();
    }
    private boolean currentVisible() {
        return goal!=null && !finished();
    }
    private void publish() {
        var rows=new ArrayList<SessionFeed.Task>();
        if (currentVisible()) rows.add(feedTask(goal,true));
        orderedBacklog().forEach(task->rows.add(feedTask(task,false)));
        SessionFeed.goal(rows);
    }
    private static SessionFeed.Task feedTask(JsonObject task,boolean current) {
        return new SessionFeed.Task(task.get("id").getAsString(),task.get("instruction").getAsString(),
                task.has("cancelRequested")?"cancelling":task.get("state").getAsString(),current);
    }
}
