package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.server.level.ServerPlayer;

/** Drives player commands against the real planner and observes the visible task list. */
final class LiveFixture {
    private final ServerPlayer owner;
    private final Partner partner;
    private final GoalLedger ledger;
    private final Field request;
    private final Field call;
    private final Map<String,String> ids = new LinkedHashMap<>();

    LiveFixture(ServerPlayer owner, Partner partner, GoalLedger ledger) {
        if (!Model.currentConfig().go() || Model.key().isBlank()) throw new IllegalStateException("OPENCODE_GO_KEY_REQUIRED");
        this.owner = owner;
        this.partner = partner;
        this.ledger = ledger;
        request = field("request");
        call = field("call");
    }

    private static Field field(String name) {
        try {
            var field = Partner.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException error) { throw new IllegalStateException("LIVE_FIXTURE_UNAVAILABLE",error); }
    }

    private Object read(Field field) {
        try { return field.get(partner); }
        catch (IllegalAccessException error) { throw new IllegalStateException("LIVE_FIXTURE_UNAVAILABLE",error); }
    }

    private void command(String action) {
        owner.level().getServer().getCommands().performPrefixedCommand(owner.createCommandSourceStack(),"aicraft " + action);
    }

    JsonObject actions(JsonObject step) {
        for (var raw : step.getAsJsonArray("actions")) {
            var action = raw.getAsJsonObject();
            String type = Tools.string(action,"type",12);
            String label = action.has("label") ? Tools.string(action,"label",40) : "";
            if (type.equals("queue")) {
                if (label.isEmpty() || ids.containsKey(label)) throw new IllegalArgumentException("INVALID_TASK_LABEL");
                var before = partner.taskSuggestions(false).keySet();
                command("queue " + Tools.string(action,"text",4000));
                var added = partner.taskSuggestions(false).keySet().stream().filter(id -> !before.contains(id)).toList();
                if (added.size() != 1) throw new IllegalStateException("EXPECTED_ONE_NEW_TASK " + label);
                ids.put(label,added.getFirst());
                continue;
            }
            if (type.equals("chat")) {
                partner.say(owner,Tools.string(action,"text",4000));
                continue;
            }
            String id = ids.get(label);
            if (id == null) throw new IllegalArgumentException("UNKNOWN_TASK_LABEL " + label);
            switch (type) {
                case "reply" -> command("tasks reply " + id + " " + Tools.string(action,"text",4000));
                case "promote", "remove" -> command("tasks " + type + " " + id);
                default -> throw new IllegalArgumentException("UNKNOWN_LIVE_ACTION " + type);
            }
        }
        return status();
    }

    JsonObject status() {
        var result = new JsonObject();
        result.addProperty("currentState",ledger.state());
        result.addProperty("modelPending",read(request) != null);
        var tool = (JsonObject)read(call);
        result.addProperty("tool",tool == null ? "" : tool.get("tool").getAsString());
        var visible = ledger.tasks();
        var tasks = new JsonObject();
        for (var entry : ids.entrySet()) {
            String id = entry.getValue();
            var match = visible.stream().filter(row -> id.equals(row.get("id"))).findFirst().orElse(null);
            var row = new JsonObject();
            row.addProperty("state",match == null ? "absent" : match.get("state"));
            if (match != null) row.addProperty("revision",ledger.revision(id));
            if (ledger.goal != null && ledger.id().equals(id)) result.addProperty("current",entry.getKey());
            tasks.add(entry.getKey(),row);
        }
        result.addProperty("taskCount",visible.size());
        result.add("tasks",tasks);
        return result;
    }

    JsonObject labels() { return AICraft.JSON.toJsonTree(ids).getAsJsonObject(); }
}
