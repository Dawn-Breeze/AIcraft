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
    }
    String id() { return goal.get("id").getAsString(); }
    String state() { return goal == null ? "idle" : goal.get("state").getAsString(); }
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
        var task=create(text,anchor,owner,learning,new JsonArray());
        task.addProperty("state",urgent ? "urgent" : "queued");
        if (urgent) task.addProperty("priority",true);
        backlog.add(task);
        save();
        return task.get("id").getAsString();
    }

    boolean activate(String id, boolean urgentOnly) {
        if (goal != null && goal.has("action")) return false;
        if (urgentOnly && goal!=null && goal.has("priority") && state().equals("active")) return false;
        var next=backlog.stream().filter(t -> {
            if (id != null) return id.equals(t.get("id").getAsString());
            String state=t.get("state").getAsString();
            return urgentOnly ? state.equals("urgent") : !state.equals("paused");
        }).min(java.util.Comparator.comparing(t -> !t.get("state").getAsString().equals("urgent"))).orElse(null);
        if (next==null) return false;
        backlog.remove(next);
        if (goal!=null && !state().equals("complete")) {
            if (!state().equals("paused")) goal.addProperty("state","suspended");
            backlog.add(0,goal);
        }
        goal=next;
        goal.addProperty("state","active");
        save();
        return true;
    }
    String readyWhileWaiting() {
        for (var task : backlog) {
            if (!task.has("deferredWait") && !task.get("state").getAsString().equals("paused"))
                return task.get("id").getAsString();
        }
        return null;
    }

    List<Map<String,String>> tasks() {
        var items=new ArrayList<Map<String,String>>();
        if (goal!=null) items.add(summary(goal));
        backlog.forEach(t -> items.add(summary(t)));
        return items;
    }
    private static Map<String,String> summary(JsonObject t) {
        return Map.of("id",t.get("id").getAsString(),"instruction",t.get("instruction").getAsString(),"state",t.get("state").getAsString());
    }
    void state(String state) { goal.addProperty("state",state); save(); }
    void save() {
        try {
            var temp=file.resolveSibling("active-goal-v3.pending");
            var saved=goal.deepCopy();
            if (!backlog.isEmpty()) saved.add("backlog",AICraft.JSON.toJsonTree(backlog));
            Files.writeString(temp,saved.toString());
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } catch(IOException e) { throw new IllegalStateException("GOAL_SAVE_FAILED",e); }
    }
}
