package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The saved catalog is replaced as one unit. Runs keep their selected immutable definition. */
final class SkillBook {
    private final WorldSkillFiles files;
    private final Tools tools;

    SkillBook(Path folder, Tools tools) {
        files = new WorldSkillFiles(folder,tools);
        this.tools = tools;
    }

    Map<String, Object> describe() {
        var entries = new LinkedHashMap<String, Object>();
        files.refresh(false).entrySet().forEach(entry -> {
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
        return save(definition,source,null);
    }
    Work.Receipt save(JsonObject definition, String source,JsonObject provenance) {
        String id = id(definition);
        var candidate=validateDefinition(definition);
        var next = files.refresh(true).deepCopy();
        var row = next.getAsJsonObject(id);
        if (row == null) {
            if (next.size() >= 100) throw new IllegalArgumentException("SKILL_CATALOG_LIMIT");
            row = new JsonObject(); row.addProperty("active", 0); row.add("versions", new JsonArray()); next.add(id, row);
        }
        var versions = row.getAsJsonArray("versions");
        int revision = versions.size() + 1;
        candidate.addProperty("source", source);
        if (provenance!=null) candidate.add("provenance",provenance);
        versions.add(candidate);
        if (source.equals("taught")) row.addProperty("active",revision);
        files.put(id,row);
        return Work.Receipt.verified(Map.of("id", id, "revision", revision, "status", source.equals("taught")?"active":"candidate"));
    }

    JsonObject validateDefinition(JsonObject definition) {
        String description = Tools.string(definition, "description", 280);
        var params = object(definition, "params");
        var list = definition.get("steps");
        boolean hasGuide=definition.has("guide");
        if (params.size() > 12 || list == null || !list.isJsonArray() || list.getAsJsonArray().isEmpty() && !hasGuide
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
            if (tool.equals(TransferWork.TOOL)) throw new IllegalArgumentException("TRANSFER_REQUIRES_TASK");
            if (tool.equals("pack.clean")) throw new IllegalArgumentException("CLEAN_REQUIRES_DIRECT_DECISION");
            var arguments = object(step, "args");
            tools.validateShape(tool, arguments.keySet());
            resolve(arguments, params);
            var copy = new JsonObject();
            copy.addProperty("tool", tool); copy.add("args", arguments.deepCopy());
            if (step.has("expect")) {
                var check=object(step,"expect");
                Tools.string(check,"field",160);
                if (!check.has("value")) throw new IllegalArgumentException("EXPECTED_CHECK_VALUE");
                resolve(check,params);
                copy.add("expect",check.deepCopy());
            }
            steps.add(copy);
        }
        var candidate = new JsonObject();
        candidate.addProperty("description", description); candidate.add("params", params.deepCopy());
        candidate.add("steps", steps);
        if (hasGuide) candidate.addProperty("guide",Tools.string(definition,"guide",5000));
        return candidate;
    }

    Work.Receipt activate(JsonObject args) {
        String id = id(args);
        var next = files.refresh(true).deepCopy();
        var row = require(next, id);
        int revision = Tools.integer(args.get("revision"), "revision", 0, row.getAsJsonArray("versions").size());
        row.addProperty("active", revision);
        files.put(id,row);
        return Work.Receipt.verified(Map.of("id", id, "active", revision));
    }

    Work run(RobotBody body, JsonObject args) {
        String id = id(args);
        var row = require(files.refresh(false), id);
        var versions = row.getAsJsonArray("versions");
        int revision = args.has("revision") ? Tools.integer(args.get("revision"), "revision", 1, versions.size()) : row.get("active").getAsInt();
        if (revision == 0) throw new IllegalArgumentException("SKILL_HAS_NO_ACTIVE_REVISION");
        var definition = versions.get(revision - 1).getAsJsonObject();
        var provenance=definition.getAsJsonObject("provenance");
        if (provenance!=null && provenance.has("machine")) {
            var state=WorldAccess.state(body.player().level(),Tools.position(provenance,"machine"));
            if (!WorldAccess.dimension(body.player().level()).equals(provenance.get("dimension").getAsString()) ||
                    state==null || !WorldAccess.id(state).equals(provenance.get("machineBlock").getAsString()))
                return Work.immediate(() -> Work.Receipt.blocked("MACHINE_BINDING_CHANGED_OR_UNAVAILABLE",provenance));
        }
        if (definition.getAsJsonArray("steps").isEmpty()) return Work.immediate(() -> Work.Receipt.verified(
                Map.of("id",id,"revision",revision,"guide",Tools.string(definition,"guide",5000),"executed",false)));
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
            steps.add(new Call(step.get("tool").getAsString(), resolved,step.has("expect") ?
                    resolve(step.get("expect"),provided).getAsJsonObject() : null));
        }
        return new Sequence(body, id, revision, List.copyOf(steps));
    }

    Work.Receipt read(JsonObject args) {
        var row=require(files.refresh(false),id(args));
        var versions=row.getAsJsonArray("versions");
        int active=row.get("active").getAsInt();
        int revision=args.has("revision") ? Tools.integer(args.get("revision"),"revision",1,versions.size()) :
                active>0 ? active : versions.size();
        return Work.Receipt.verified(Map.of("revision",revision,"active",active,"definition",versions.get(revision-1)));
    }
    JsonObject editorCatalog() {
        return files.refresh(true).deepCopy();
    }

    void edit(JsonObject form) {
        String key=id(form);
        var current=files.refresh(true).getAsJsonObject(key);
        int count=current==null?0:current.getAsJsonArray("versions").size();
        if(count!=form.get("latest").getAsInt()) throw new IllegalArgumentException("技能已有新版本，请刷新后再编辑");
        var definition=object(form,"definition").deepCopy();
        definition.addProperty("id",key);
        var lineage=new JsonObject();
        if(current!=null) {
            int base=Tools.integer(form.get("base"),"base",1,count);
            var old=current.getAsJsonArray("versions").get(base-1).getAsJsonObject();
            if(!old.equals(form.get("original")))throw new IllegalArgumentException("技能内容已改变，请刷新后再编辑");
            if(old.has("provenance"))lineage=old.getAsJsonObject("provenance").deepCopy();
            lineage.addProperty("editedFrom",base);
        }
        save(definition,"manual",lineage);
    }

    Work.Receipt reload() {
        files.refresh(true);
        return Work.Receipt.verified(Map.of("catalog",describe(),"errors",files.errors()));
    }
    Work.Receipt study(JsonObject args, Journal journal, JsonObject goal, net.minecraft.server.level.ServerLevel world) {
        var definition=args.deepCopy();
        Tools.string(definition,"guide",5000);
        if (!definition.has("params")) definition.add("params",new JsonObject());
        if (!definition.has("steps")) definition.add("steps",new JsonArray());
        String source=Tools.string(args,"source",16);
        var provenance=new JsonObject();
        provenance.addProperty("dimension",WorldAccess.dimension(world));
        if (args.has("machine")) {
            var pos=Tools.position(args,"machine");
            var state=WorldAccess.state(world,pos);
            if (state==null || state.isAir()) return Work.Receipt.blocked("MACHINE_BINDING_UNAVAILABLE");
            provenance.add("machine",args.get("machine"));
            provenance.addProperty("machineBlock",WorldAccess.id(state));
        }
        if (source.equals("observed")) {
            var row=journal.receipt(Tools.string(args,"job",64));
            if (row==null) throw new IllegalArgumentException("UNKNOWN_OBSERVATION_JOB");
            var result=row.getAsJsonObject("data");
            String tool=result.get("tool").getAsString();
            if (!tools.has(tool) || tool.startsWith("knowledge.") || tool.equals("memory.recall") ||
                    !result.getAsJsonObject("receipt").get("state").getAsString().equals("verified"))
                throw new IllegalArgumentException("EXPECTED_VERIFIED_WORLD_OBSERVATION");
            provenance.add("observation",Journal.compact(result));
        } else if (source.equals("taught")) {
            if (goal!=null) {
                var updates=goal.getAsJsonArray("updates");
                provenance.add("instruction",updates.isEmpty() ? goal.get("instruction") : updates.get(0).getAsJsonObject().get("text"));
            }
        } else throw new IllegalArgumentException("SOURCE_EXPECTED_TAUGHT_OR_OBSERVED");
        return save(definition,source,provenance);
    }

    Work local(RobotBody body,String id,JsonObject inputs) {
        var args=new JsonObject();
        args.addProperty("id",id);
        args.add("inputs",inputs);
        return run(body,args);
    }

    private record Call(String tool, JsonObject args,JsonObject expect) {}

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
            if (step!=null) step.cancel();
            if (current.state().equals("verified") && call.expect!=null) {
                JsonElement actual=AICraft.JSON.toJsonTree(current.evidence());
                String path=call.expect.get("field").getAsString();
                if(path.startsWith("evidence/")) path=path.substring("evidence/".length());
                for (String part:path.split("/"))
                    actual=actual!=null && actual.isJsonObject() ? actual.getAsJsonObject().get(part) : null;
                if (!call.expect.get("value").equals(actual)) current=Receipt.partial("EXPECTATION_MISMATCH",
                        Map.of("expect",call.expect,"observed",current.evidence()));
            }
            effects.add(Map.of("tool", call.tool, "args", call.args, "receipt", current));
            step = null;
            if (!current.state().equals("verified")) {
                if (current.code().equals("EFFECT_UNCONFIRMED") || current.code().equals("TRANSFER_NOT_VERIFIED"))
                    return Receipt.partial(current.code(),evidence());
                return current.state().equals("partial") || effects.size()>1 ? Receipt.partial("SKILL_STEP_INCOMPLETE",evidence())
                        : Receipt.blocked("SKILL_STEP_BLOCKED",evidence());
            }
            return effects.size() == calls.size() ? Receipt.verified(evidence()) : null;
        }

        private Map<String, Object> evidence() { return Map.of("id", id, "revision", revision, "steps", List.copyOf(effects)); }
        @Override public Object progress() { return evidence(); }
        @Override public List<String> recoveryEntities() {
            return calls.stream().filter(c -> Partner.RECOVERABLE_WRITES.contains(c.tool) && c.args.has("entity"))
                    .map(c -> java.util.UUID.fromString(c.args.get("entity").getAsString()).toString()).distinct().toList();
        }
        @Override public List<List<Integer>> recoveryTargets() {
            return calls.stream().filter(call -> Partner.RECOVERABLE_WRITES.contains(call.tool))
                    .flatMap(call -> {
                        if (call.tool.equals("build.place_on")) {
                            var support=Tools.position(call.args,"support");
                            return java.util.stream.Stream.of(WorldAccess.coords(support),
                                    WorldAccess.coords(support.relative(RedstoneSkills.face(call.args))));
                        }
                        return (call.tool.equals("storage.restock") ? List.of("source","destination") : List.of("pos")).stream()
                                .filter(call.args::has).map(key -> WorldAccess.coords(Tools.position(call.args,key)));
                    })
                    .distinct().toList();
        }
        @Override public void cancel() { if (step != null) step.cancel(); }
        @Override public boolean allowsTransit(String dimension) { return step!=null && step.allowsTransit(dimension); }
        @Override public boolean yieldForDefense() { return step==null || step.yieldForDefense(); }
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

}
