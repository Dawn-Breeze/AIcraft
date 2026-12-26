package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class Journal {
    final Continuity continuity=new Continuity();
    record Danger(String dimension,net.minecraft.core.BlockPos feet,long tick){}
    final ArrayDeque<Danger> dangers=new ArrayDeque<>();
    final PlaceMemory places = new PlaceMemory();
    private final Path file;
    private final ArrayDeque<JsonObject> history = new ArrayDeque<>();
    private final Map<String, JsonObject> receipts = new LinkedHashMap<>();
    private final Map<String, Long> receiptOffsets = new HashMap<>();
    private final Map<String, JsonObject> pending = new LinkedHashMap<>();
    private final Map<String, JsonObject> uncertainty = new LinkedHashMap<>();
    private final Map<String, JsonObject> observations = new LinkedHashMap<>();
    private final Map<String, JsonObject> goals = new LinkedHashMap<>();
    private long sequence;
    private JsonObject trackedTask;
    private JsonObject lastDeclaration;
    // Legacy declarations did not persist their scope. Only downgrade a declaration
    // when its original decision is still attributable and did not specify final.
    private final Map<String,JsonObject> implicitObjectives=new LinkedHashMap<>();
    private JsonObject recentDecision;
    boolean implicitObjective(String task,JsonObject spec){
        return spec.equals(implicitObjectives.get(task));
    }
    private final Map<String,JsonObject> rejectedDeclarations=new LinkedHashMap<>();

    // Older builds persisted a declaration before validating its first action.
    // Only consider a consecutive, same-task rejection of that exact declaration.
    boolean rejectedDeclaration(String task,JsonObject objective){
        return objective!=null&&objective.equals(rejectedDeclarations.get(task));
    }

    Journal(Path folder) {
        file = folder.resolve("events.jsonl");
        try {
            Files.createDirectories(folder);
            if (Files.exists(file)) {
                try (var reader = new BufferedInputStream(Files.newInputStream(file))) {
                    var line=new ByteArrayOutputStream();
                    long offset=0;
                    while (readLine(reader,line)) {
                        try {
                            var event = JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject();
                            sequence = Math.max(sequence, event.get("seq").getAsLong());
                            remember(event,offset);
                        } catch (RuntimeException malformed) {
                            AICraft.LOG.warn("event=journal_unreadable_line path={}", file);
                        }
                        offset+=line.size()+1L;
                    }
                }
                try (var stream = Files.newByteChannel(file)) {
                    if (stream.size() > 0) {
                        var tail = java.nio.ByteBuffer.allocate(1);
                        stream.position(stream.size() - 1);
                        if (stream.read(tail) == 1 && tail.get(0) != '\n') {
                            Files.writeString(file, "\n", StandardOpenOption.APPEND);
                        }
                    }
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("JOURNAL_UNAVAILABLE", error);
        }
    }

    void append(String kind, String task, Object data) {
        var row = new JsonObject();
        row.addProperty("seq", ++sequence);
        row.addProperty("at", Instant.now().toString());
        row.addProperty("kind", kind);
        if (task != null) row.addProperty("task", task);
        row.add("data", AICraft.JSON.toJsonTree(data));
        try (var stream=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.WRITE,StandardOpenOption.APPEND)) {
            long offset=stream.size();
            var bytes=ByteBuffer.wrap((AICraft.JSON.toJson(row)+"\n").getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) stream.write(bytes);
            remember(row,offset);
        } catch (IOException error) {
            throw new IllegalStateException("JOURNAL_UNAVAILABLE", error);
        }
        if (Set.of("player","answer","task/tracked","goal/queued","goal/interrupted","goal/completed",
                "goal/archived","goal/superseded","goal/resumed","goal/promoted","goal/cancelled",
                "tool/call","tool/result","model/request","model/result","model/rejected","model/plan",
                "job/interrupted","job/reconciled","defense/result","defense/start","goal/supplemented","goal/question",
                "route/transit").contains(kind)) {
            var payload=row.get("data");
            SessionFeed.publish(task,kind,feedText(kind,payload.isJsonObject()?payload.getAsJsonObject():null));
        }
    }

    private static String feedText(String kind, JsonObject data) {
        if (data == null) return kind;
        try {
            switch (kind) {
                case "player" -> { return "玩家 · " + feedString(data, "text"); }
                case "answer" -> { return "答复 · " + feedString(data, "text"); }
                case "task/tracked" -> { return "任务 · " + feedString(data, "instruction"); }
                case "goal/queued" -> { return "登记 · " + feedString(data, "instruction"); }
                case "goal/supplemented" -> { return "补充 · " + feedString(data, "text"); }
                case "goal/question" -> { return "等补充 · " + feedString(data, "text"); }
                case "goal/interrupted" -> { return "插队 · " + feedString(data, "instruction"); }
                case "goal/completed" -> { return "完成 · " + feedString(data, "instruction"); }
                case "goal/archived" -> { return "归档 · " + feedString(data, "instruction"); }
                case "goal/superseded" -> { return "替换任务"; }
                case "goal/resumed" -> { return "续接 · " + feedString(data, "instruction"); }
                case "goal/promoted" -> { return "已提高任务优先级"; }
                case "goal/cancelled" -> { return "已删除 · " + feedString(data, "instruction"); }
                case "tool/call" -> {
                    String args = data.has("args") ? clip(data.get("args").toString(), 110) : "";
                    return "调用 " + feedString(data, "tool") + (args.equals("{}") ? "" : " " + args);
                }
                case "tool/result" -> {
                    var receipt = data.getAsJsonObject("receipt");
                    if (receipt == null) return "回执 · " + feedString(data, "tool");
                    String state = receipt.has("state") ? receipt.get("state").getAsString() : "";
                    String code = receipt.has("code") ? receipt.get("code").getAsString() : "";
                    String mark = state.equals("verified") ? "✓" : state.equals("partial") ? "…" : "✗";
                    return mark + " " + feedString(data, "tool") + (code.isBlank() ? "" : " · " + code);
                }
                case "model/request" -> { return (data.has("thinkingRequested") && data.get("thinkingRequested").getAsBoolean()
                        ? "请求深度思考 · " : "思考 · ") + feedString(data,"model"); }
                case "model/plan" -> { return "计划 · " + feedString(data,"text"); }
                case "model/result" -> {
                    String elapsed = data.has("elapsedMs") ? data.get("elapsedMs").getAsString() : "?";
                    return "返回 · " + elapsed + " ms";
                }
                case "model/rejected" -> { return "拒绝 · " + feedString(data, "reason"); }
                case "job/interrupted" -> { return "作业中断 · " + feedString(data, "reason"); }
                case "job/reconciled" -> { return "作业复核完成"; }
                case "defense/start" -> { return "开始本地防御"; }
                case "route/transit" -> { return "穿门抵达 · "+feedString(data,"dimension"); }
                case "defense/result" -> {
                    var observed=data.getAsJsonObject("evidence");
                    return "防御 · "+feedString(data,"code")+(observed==null?"": " · "+feedString(observed,"threat")
                            +" · 命中 "+feedString(observed,"hits"));
                }
                default -> { return kind; }
            }
        } catch (RuntimeException malformed) {
            return kind;
        }
    }

    private static String feedString(JsonObject data, String key) {
        return data != null && data.has(key) ? clip(data.get(key).getAsString(), 120) : "";
    }

    private static String clip(String text, int limit) {
        if (text == null) return "";
        String plain = text.replace('\n', ' ').replace('\r', ' ').strip();
        return plain.length() <= limit ? plain : plain.substring(0, limit - 1) + "…";
    }

    private static boolean readLine(InputStream input,ByteArrayOutputStream line) throws IOException {
        line.reset();
        int value;
        while ((value=input.read())!=-1 && value!='\n') line.write(value);
        return value!=-1 || line.size()>0;
    }

    private void remember(JsonObject row,long offset) {
        String kind = row.get("kind").getAsString();
        var prior=lastDeclaration;
        lastDeclaration=null;
        if(row.has("task")){
            String task=row.get("task").getAsString();
            if(kind.equals("task/objective")||kind.equals("goal/supplemented")||kind.equals("task/objective_recovered"))
                rejectedDeclarations.remove(task);
            if(kind.equals("model/decision"))recentDecision=row;
            if(kind.equals("goal/supplemented")||kind.equals("task/objective_recovered")){
                implicitObjectives.remove(task);recentDecision=null;
            }
            if(kind.equals("task/objective")){
                lastDeclaration=row;
                implicitObjectives.remove(task);
                if(recentDecision!=null&&row.get("task").equals(recentDecision.get("task"))
                        &&row.get("seq").getAsLong()-recentDecision.get("seq").getAsLong()<=5
                        &&recentDecision.get("data") instanceof JsonObject decisionData
                        &&decisionData.get("decision") instanceof JsonObject reply&&!reply.has("objectiveScope")
                        &&row.get("data") instanceof JsonObject declared&&declared.equals(reply.get("objective")))
                    retain(implicitObjectives,task,declared,48);
                recentDecision=null;
            }
            if(prior!=null&&kind.equals("model/rejected")&&row.get("task").equals(prior.get("task"))
                    &&row.get("seq").getAsLong()==prior.get("seq").getAsLong()+1
                    &&row.get("data") instanceof JsonObject rejection&&rejection.get("decision") instanceof JsonObject decision
                    &&prior.get("data") instanceof JsonObject spec&&spec.equals(decision.get(TaskPlan.FIELD)))
                retain(rejectedDeclarations,task,spec,48);
        }
        if (!row.has("data") || !row.get("data").isJsonObject()) return;
        var data = row.getAsJsonObject("data");
        if(kind.equals("body/death")&&Set.of("lava","inFire","onFire","fall").contains(Warehouse.get(data,"lastDamage",""))
                &&data.has("dimension")&&data.has("tick")&&data.has("feet")){
            for(String key:List.of("feet","hazardEntry"))if(data.has(key)){
                dangers.addFirst(new Danger(data.get("dimension").getAsString(),Tools.position(data,key),data.get("tick").getAsLong()));
                if(dangers.size()>16)dangers.removeLast();
            }
        }
        continuity.observe(row,kind,data);
        if (kind.equals("world/placement")) places.placement(data);
        if (kind.equals("task/tracked")) {
            trackedTask = data;
            retain(goals, data.get("id").getAsString(), data, 48);
        }
        if (data != null && data.has("job")) {
            String job = data.get("job").getAsString();
            if (kind.equals("tool/call") && data.has("worldAction") && data.get("worldAction").getAsBoolean()) pending.put(job, row);
            if (kind.equals("tool/result")) {
                var started = pending.remove(job);
                var receipt = data.getAsJsonObject("receipt");
                if (started != null && Set.of("BODY_CHANGED", "TRANSFER_NOT_VERIFIED", "EFFECT_UNCONFIRMED")
                        .contains(receipt.get("code").getAsString())) {
                    retain(uncertainty, job, row, 32);
                }
                retain(receipts, job, row, 512);
                receiptOffsets.put(job,offset);
                places.observe(row);
                recordObservation(row, data);
            }
            if (kind.equals("job/interrupted") && pending.remove(job) != null) retain(uncertainty, job, row, 32);
            if (kind.equals("job/reconciled")) {
                pending.remove(job);
                uncertainty.remove(job);
            }
        }
        if (!Set.of("player", "answer", "tool/result", "job/interrupted", "body/respawn", "task/tracked").contains(kind)) return;
        if (history.size() == 64) history.removeFirst();
        history.addLast(row);
    }

    JsonObject trackedTask() { return trackedTask == null ? null : trackedTask.deepCopy(); }
    JsonObject goal(String id) { return goals.containsKey(id) ? goals.get(id).deepCopy() : null; }

    List<JsonObject> recentGoals() {
        return bounded(new ArrayList<>(goals.values()), 6, 6000);
    }

    JsonObject receipt(String job) {
        var recent=receipts.get(job);
        if (recent!=null) return recent;
        var offset=receiptOffsets.get(job);
        if (offset==null) return null;
        try (var stream=FileChannel.open(file,StandardOpenOption.READ);
             var reader=new BufferedInputStream(Channels.newInputStream(stream.position(offset)))) {
            var line=new ByteArrayOutputStream();
            if (!readLine(reader,line)) return null;
            var row=JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject();
            return row.get("kind").getAsString().equals("tool/result")
                    && row.getAsJsonObject("data").get("job").getAsString().equals(job) ? row : null;
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("JOURNAL_RECEIPT_READ_FAILED",error);
        }
    }
    long sequence() { return sequence; }

    List<JsonObject> taskReceipts(String id) {
        return bounded(receipts.values().stream().filter(entry -> refersTo(entry, id))
                .map(Journal::receiptSummary).toList(), 12, 12_000);
    }

    List<JsonObject> completionEvidence(String id) {
        return new ArrayList<>(receipts.values()).reversed().stream()
                .filter(row -> Partner.validCompletionReceipt(row,id)).limit(4)
                .map(row -> {
                    var data = row.getAsJsonObject("data");
                    var summary = new JsonObject();
                    for (String field : List.of("job","tool","intentRevision"))
                        if (data.has(field)) summary.add(field,data.get(field));
                    if (data.has("deliveryProof")) summary.add("confirmedDeposits",data.getAsJsonObject("deliveryProof").get("deposited"));
                    var raw = data.getAsJsonObject("receipt").get("evidence");
                    var effect = new JsonObject();
                    if (raw != null && raw.isJsonObject()) {
                        var evidence = raw.getAsJsonObject();
                        for (String field : List.of("item","output","position","fromDimension","toDimension","amount",
                                "delivered","remaining","inTransit","deliveries","crafted","stored","ejected","moved","feet",
                                "collected","placed","opened","spawn","entity","observedDamage","defeated","dropped","adjacentChange")) {
                            var value = evidence.get(field);
                            if (value != null && value.toString().length() <= 500) effect.add(field,value);
                        }
                    }
                    if (!effect.isEmpty()) summary.add("effect",effect);
                    return summary;
                }).toList();
    }

    List<JsonObject> memory(String dimension) {
        return bounded(observations.values().stream()
                .filter(entry -> dimension.equals(entry.get("dimension").getAsString())).toList(), 8, 8_000);
    }

    List<JsonObject> unresolved(String id) {
        var rows = new ArrayList<>(uncertainty.values());
        rows.addAll(pending.values());
        return bounded(rows.stream().filter(entry -> refersTo(entry, id)).toList(), 12, 8_000);
    }

    JsonObject unresolved(String id, String job) {
        var entry = pending.getOrDefault(job, uncertainty.get(job));
        return entry != null && refersTo(entry, id) ? entry : null;
    }

    boolean hasUnresolved(String id) {
        return uncertainty.values().stream().anyMatch(row -> refersTo(row, id))
                || pending.values().stream().anyMatch(row -> refersTo(row, id));
    }

    private static boolean refersTo(JsonObject row, String id) {
        var data = row.getAsJsonObject("data");
        return data.has("tracked") && id.equals(data.get("tracked").getAsString());
    }

    private static JsonObject receiptSummary(JsonObject row) {
        if (row.toString().length() <= 4200) return row;
        var data = row.getAsJsonObject("data");
        return compact(data);
    }

    static JsonObject compact(JsonObject data) {
        var receipt = data.getAsJsonObject("receipt");
        var summary = new JsonObject();
        for (String field : List.of("job", "tool", "args", "dimension","scope","gameTime","intentRevision","returnFor","produced","harvestBlock","slowMining")) {
            if (data.has(field)) summary.add(field, data.get(field));
        }
        if (receipt==null) {
            summary.addProperty("state","interrupted");
            if (data.has("reason")) summary.add("code",data.get("reason"));
            return summary;
        }
        summary.add("state", receipt.get("state"));
        summary.add("code", receipt.get("code"));
        summary.addProperty("detailTool", "detail.read");
        if (receipt.get("evidence").isJsonObject()) {
            var source = receipt.getAsJsonObject("evidence");
            var e = new JsonObject();
            for (String key : List.of("changed","equipped","slot","completedSteps","position","entity","min","max","dimension","loaded","kind","block","properties",
                    "spawn","set","pos","opened","accepted","before","after","adjacentChange","stackChanged","heldItemAfter","newNearby",
                    "placed","dropped","freeBefore","freeAfter","observedDamage","defeated","removed","ticksWithoutGain","repeatedFooting",
                    "processing","gameTime","throughGameTime","matched","observedCells","scanComplete","unknownInventories",
                    "truncated","slotCount","emptySlots","itemTotalsScope","moved","count","item","totals",
                    "inspectedCells","paletteSkippedSections","target","clicked","fromFeet","feet","blocksMoved","prefixEnd","blocker",
                    "unloadedChunks","lastPathIssue","groundResult","rejectedLegs","candidates","approach",
                    "nextCursor","scannedChunks","unavailableCursors","truncatedCursors","found","collected","requested","remaining","targetCount","excavated",
                    "nutrition","harmfulEffects","availableScope","missingCount","distributedAcrossStacks","largestStackCount",
                    "resumePoint","checkpoint","lastSafeFeet","supportBlock","footingIssue","footingRetries","approachIssue","lastObstacle",
                    "approachBlocked","sourceHeightGap","sourceHorizontalGap","failedSources","contactChecks","rayMisses",
                    "candidate","shellGaps","problem","role","coolingCell","shellPlaced","requestedFace","availableFace","stance","advice","supplies","bucketSource","sourceInReach","footingRecovery","produced","storage","stances","batchCounts","deficits","missingMaterials","lastResult","obtained","emeraldsSpent","workstation","passage","pendingTargets","newTargets","knownTargets","pendingCount","primaryFailure","reusedChunks",
                    "air","health","food","submerged","inWater","localSearch","mineEntrance","availableCount","portable")) {
                if (source.has(key) && source.get(key).toString().length()<700) e.add(key,source.get(key));
            }
            if (!e.has("pendingTargets") && source.get("pendingTargets") instanceof com.google.gson.JsonArray targets) {
                var sample=new com.google.gson.JsonArray();
                for (var target:targets) {
                    if (sample.size()>=3) break;
                    sample.add(target);
                }
                e.add("pendingTargets",sample);
                e.addProperty("pendingSample",true);
            }
            if (source.get("passageExit") instanceof JsonObject passage && passage.get("exit") instanceof JsonObject exit) {
                var brief=new JsonObject();
                brief.add("code",passage.get("code"));
                for (String key:List.of("feet","method","steps","excavationSteps","excavated","searchBudgetReached","reconnectAttempted"))
                    if (exit.has(key)) brief.add(key,exit.get(key));
                e.add("passageExit",brief);
            }
            if (source.has("detail") && source.get("detail").isJsonObject()) {
                var detail=source.getAsJsonObject("detail");
                for (String key : List.of("prefixEnd","blocker","unloadedChunks","lastPathIssue")) {
                    if (!e.has(key) && detail.has(key) && detail.get(key).toString().length()<700) e.add(key,detail.get(key));
                }
            }
            if("world.cast_obsidian".equals(Warehouse.get(data,"tool",""))){
                for(String key:List.of("stage","problem","shellGaps","shellPlaced","missing","generated","waterCollected","cause"))
                    if(source.has(key)&&source.get(key).toString().length()<700)e.add(key,source.get(key));
            }
            if("world.fish".equals(Warehouse.get(data,"tool",""))){
                for(String key:List.of("catchCount","inventoryIncrease","netChange","available","reason","scan"))
                    if(source.has(key)&&source.get(key).toString().length()<700)e.add(key,source.get(key));
            }
            summary.add("evidence",e);
        }
        return summary;
    }

    private void recordObservation(JsonObject row, JsonObject data) {
        String tool = data.get("tool").getAsString();
        if (!Set.of("world.find", "world.block", "inventory.inspect").contains(tool)) return;
        var receipt = data.getAsJsonObject("receipt");
        if (receipt == null || !"verified".equals(receipt.get("state").getAsString())) return;
        var value = receipt.get("evidence");
        if (value == null || !value.isJsonObject()) return;
        var evidence = value.getAsJsonObject();
        if (!evidence.has("dimension") || evidence.has("loaded") && !evidence.get("loaded").getAsBoolean()) return;
        var summary = new JsonObject();
        summary.add("at", row.get("at"));
        summary.add("job", data.get("job"));
        summary.add("args", data.get("args"));
        summary.addProperty("tool", tool);
        for (String key : List.of("dimension", "position", "block", "matched", "min", "max", "scanComplete", "truncated",
                "unloadedChunks", "itemTotals", "totals", "emptySlots", "throughGameTime", "gameTime", "unknownInventories")) {
            if (evidence.has(key)) summary.add(key, evidence.get(key));
        }
        if (evidence.has("results")) {
            var sample = new com.google.gson.JsonArray();
            var results = evidence.getAsJsonArray("results");
            for (int i = 0; i < Math.min(8, results.size()); i++) sample.add(results.get(i));
            summary.add("sample", sample);
        }
        if (evidence.has("inventory")) {
            var inventory = evidence.getAsJsonObject("inventory");
            if (inventory.has("totals")) summary.add("totals", inventory.get("totals"));
            if (inventory.has("status")) summary.add("inventoryStatus", inventory.get("status"));
        }
        retain(observations, evidence.get("dimension") + tool + data.get("args"), summary, 160);
    }

    private static <T> void retain(Map<String, T> index, String key, T value, int limit) {
        index.remove(key);
        index.put(key, value);
        if (index.size() > limit) index.remove(index.keySet().iterator().next());
    }

    List<JsonObject> context() {
        return bounded(new ArrayList<>(history), 14, 11_000);
    }

    private static List<JsonObject> bounded(List<JsonObject> rows, int limit, int maxChars) {
        var result = new ArrayList<JsonObject>();
        int remaining = maxChars;
        for (var iterator = rows.reversed().iterator(); iterator.hasNext() && result.size() < limit;) {
            var row = iterator.next();
            int size = row.toString().length();
            if (size > remaining) continue;
            result.add(row);
            remaining -= size;
        }
        return List.copyOf(result.reversed());
    }
}
