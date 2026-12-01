package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The saved catalog is replaced as one unit. Runs keep their selected immutable definition. */
final class SkillBook {
    private final Path file;
    private final Tools tools;
    private JsonObject data;

    SkillBook(Path folder, Tools tools) {
        file = folder.resolve("skills.json");
        this.tools = tools;
        try {
            data = Files.exists(file) ? JsonParser.parseString(Files.readString(file)).getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("SKILL_CATALOG_UNREADABLE", e);
        }
    }

    Map<String, Object> describe() {
        var entries = new LinkedHashMap<String, Object>();
        data.entrySet().forEach(entry -> {
            var record = entry.getValue().getAsJsonObject();
            var versions = record.getAsJsonArray("versions");
            int active = record.get("active").getAsInt();
            int current = active > 0 ? active : versions.size();
            var definition = versions.get(current - 1).getAsJsonObject();
            entries.put(entry.getKey(), Map.of("active", active, "latest", versions.size(),
                    "description", definition.get("description").getAsString(), "parameters", definition.get("params")));
        });
        return entries;
    }

    Work.Receipt save(JsonObject definition, String source) {
        String id = id(definition);
        String description = Tools.string(definition, "description", 280);
        var params = object(definition, "params");
        var list = definition.get("steps");
        if (params.size() > 12 || list == null || !list.isJsonArray() || list.getAsJsonArray().isEmpty()
                || list.getAsJsonArray().size() > 12) throw new IllegalArgumentException("INVALID_SKILL_SIZE");
        for (String name : params.keySet()) {
            if (!name.matches("[a-z][a-zA-Z0-9]{0,23}") || !List.of("position", "integer", "boolean", "string").contains(Tools.string(params, name, 12))) {
                throw new IllegalArgumentException("INVALID_PARAMETER " + name);
            }
        }
        var steps = new JsonArray();
        for (JsonElement raw : list.getAsJsonArray()) {
            if (!raw.isJsonObject()) throw new IllegalArgumentException("EXPECTED_STEP_OBJECT");
            var step = raw.getAsJsonObject();
            String tool = Tools.string(step, "tool", 64);
            var arguments = object(step, "args");
            tools.validateShape(tool, arguments.keySet());
            resolve(arguments, params);
            var copy = new JsonObject();
            copy.addProperty("tool", tool); copy.add("args", arguments.deepCopy());
            steps.add(copy);
        }
        var next = data.deepCopy();
        var row = next.getAsJsonObject(id);
        if (row == null) {
            if (next.size() >= 100) throw new IllegalArgumentException("SKILL_CATALOG_LIMIT");
            row = new JsonObject(); row.addProperty("active", 0); row.add("versions", new JsonArray()); next.add(id, row);
        }
        var versions = row.getAsJsonArray("versions");
        int revision = versions.size() + 1;
        var candidate = new JsonObject();
        candidate.addProperty("description", description); candidate.add("params", params.deepCopy());
        candidate.add("steps", steps); candidate.addProperty("source", source);
        versions.add(candidate);
        commit(next);
        return Work.Receipt.verified(Map.of("id", id, "revision", revision, "status", "candidate"));
    }

    Work.Receipt activate(JsonObject args) {
        String id = id(args);
        var next = data.deepCopy();
        var row = require(next, id);
        int revision = Tools.integer(args.get("revision"), "revision", 0, row.getAsJsonArray("versions").size());
        row.addProperty("active", revision);
        commit(next);
        return Work.Receipt.verified(Map.of("id", id, "active", revision));
    }

    Work run(RobotBody body, JsonObject args) {
        String id = id(args);
        var row = require(data, id);
        var versions = row.getAsJsonArray("versions");
        int revision = args.has("revision") ? Tools.integer(args.get("revision"), "revision", 1, versions.size()) : row.get("active").getAsInt();
        if (revision == 0) throw new IllegalArgumentException("SKILL_HAS_NO_ACTIVE_REVISION");
        var definition = versions.get(revision - 1).getAsJsonObject();
        var parameters = object(definition, "params");
        var provided = object(args, "inputs");
        if (!provided.keySet().equals(parameters.keySet())) throw new IllegalArgumentException("EXPECTED_INPUTS " + parameters.keySet());
        for (String key : parameters.keySet()) {
            switch (parameters.get(key).getAsString()) {
                case "position" -> Tools.position(provided, key);
                case "integer" -> Tools.integer(provided.get(key), key, Integer.MIN_VALUE, Integer.MAX_VALUE);
                case "boolean" -> Tools.bool(provided, key);
                case "string" -> Tools.string(provided, key, 128);
                default -> throw new IllegalArgumentException("INVALID_PARAMETER_TYPE " + key);
            }
        }
        var steps = new ArrayList<Call>();
        for (var raw : definition.getAsJsonArray("steps")) {
            var step = raw.getAsJsonObject();
            var resolved = resolve(object(step, "args"), provided).getAsJsonObject();
            steps.add(new Call(step.get("tool").getAsString(), resolved));
        }
        return new Sequence(body, id, revision, List.copyOf(steps));
    }

    private record Call(String tool, JsonObject args) {}

    private static JsonElement resolve(JsonElement value, JsonObject provided) {
        if (value.isJsonObject()) {
            var object = value.getAsJsonObject();
            if (object.has("$arg")) {
                String key = Tools.string(object, "$arg", 24);
                if (object.size() != 1 || !provided.has(key)) throw new IllegalArgumentException("UNDECLARED_SKILL_ARGUMENT");
                return provided.get(key).deepCopy();
            }
            var result = new JsonObject();
            object.entrySet().forEach(entry -> result.add(entry.getKey(), resolve(entry.getValue(), provided)));
            return result;
        }
        if (value.isJsonArray()) {
            var result = new JsonArray();
            value.getAsJsonArray().forEach(entry -> result.add(resolve(entry, provided)));
            return result;
        }
        return value.deepCopy();
    }

    private final class Sequence implements Work {
        private final RobotBody body;
        private final String id;
        private final int revision;
        private final List<Call> calls;
        private final List<Map<String, Object>> effects = new ArrayList<>();
        private Work step;

        Sequence(RobotBody body, String id, int revision, List<Call> calls) {
            this.body = body; this.id = id; this.revision = revision; this.calls = calls;
        }

        @Override public Receipt tick() {
            var call = calls.get(effects.size());
            Receipt current;
            try {
                if (step == null) step = tools.create(body, call.tool, call.args);
                current = step.tick();
            } catch (IllegalArgumentException ex) {
                current = Receipt.blocked("INVALID_STEP_ARGUMENT", ex.getMessage());
            }
            if (current == null) return null;
            effects.add(Map.of("tool", call.tool, "args", call.args, "receipt", current));
            step = null;
            if (!current.state().equals("verified")) return Receipt.blocked("SKILL_STEP_BLOCKED", evidence());
            return effects.size() == calls.size() ? Receipt.verified(evidence()) : null;
        }

        private Map<String, Object> evidence() { return Map.of("id", id, "revision", revision, "steps", List.copyOf(effects)); }
        @Override public Object progress() { return evidence(); }
        @Override public List<List<Integer>> recoveryTargets() {
            return calls.stream().filter(call -> List.of("inventory.move", "world.act").contains(call.tool) && call.args.has("pos"))
                    .map(call -> WorldAccess.coords(Tools.position(call.args, "pos"))).distinct().toList();
        }
        @Override public void cancel() { if (step != null) step.cancel(); }
    }

    private static String id(JsonObject args) {
        String id = Tools.string(args, "id", 48);
        if (!id.matches("[a-z][a-z0-9_-]*")) throw new IllegalArgumentException("INVALID_SKILL_ID");
        return id;
    }

    private static JsonObject require(JsonObject catalog, String id) {
        var row = catalog.getAsJsonObject(id);
        if (row == null) throw new IllegalArgumentException("UNKNOWN_SKILL " + id);
        return row;
    }

    static JsonObject object(JsonObject input, String key) {
        var value = input.get(key);
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("EXPECTED_OBJECT " + key);
        return value.getAsJsonObject();
    }

    private void commit(JsonObject next) {
        try {
            var temp = file.resolveSibling("skills.pending");
            Files.writeString(temp, AICraft.JSON.toJson(next));
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            data = next;
        } catch (IOException error) {
            throw new IllegalStateException("SKILL_CATALOG_WRITE_FAILED", error);
        }
    }
}
