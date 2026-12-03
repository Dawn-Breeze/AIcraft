package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class Journal {
    final PlaceMemory places = new PlaceMemory();
    private final Path file;
    private final ArrayDeque<JsonObject> history = new ArrayDeque<>();
    private final Map<String, JsonObject> receipts = new LinkedHashMap<>();
    private final Map<String, JsonObject> pending = new LinkedHashMap<>();
    private final Map<String, JsonObject> uncertainty = new LinkedHashMap<>();
    private final Map<String, JsonObject> observations = new LinkedHashMap<>();
    private final Map<String, JsonObject> goals = new LinkedHashMap<>();
    private long sequence;
    private JsonObject trackedTask;

    Journal(Path folder) {
        file = folder.resolve("events.jsonl");
        try {
            Files.createDirectories(folder);
            if (Files.exists(file)) {
                try (var reader = Files.newBufferedReader(file)) {
                    for (String line; (line = reader.readLine()) != null;) {
                        try {
                            var event = JsonParser.parseString(line).getAsJsonObject();
                            sequence = Math.max(sequence, event.get("seq").getAsLong());
                            remember(event);
                        } catch (RuntimeException malformed) {
                            AICraft.LOG.warn("event=journal_unreadable_line path={}", file);
                        }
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
        try {
            Files.writeString(file, AICraft.JSON.toJson(row) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            remember(row);
        } catch (IOException error) {
            throw new IllegalStateException("JOURNAL_UNAVAILABLE", error);
        }
    }

    private void remember(JsonObject row) {
        String kind = row.get("kind").getAsString();
        var data = row.getAsJsonObject("data");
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

    JsonObject receipt(String job) { return receipts.get(job); }
    long sequence() { return sequence; }

    List<JsonObject> taskReceipts(String id) {
        return bounded(receipts.values().stream().filter(entry -> refersTo(entry, id))
                .map(Journal::receiptSummary).toList(), 12, 12_000);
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
        for (String field : List.of("job", "tool", "args", "dimension","scope","gameTime")) {
            if (data.has(field)) summary.add(field, data.get(field));
        }
        summary.add("state", receipt.get("state"));
        summary.add("code", receipt.get("code"));
        summary.addProperty("detailTool", "detail.read");
        if (receipt.get("evidence").isJsonObject()) {
            var source = receipt.getAsJsonObject("evidence");
            var e = new JsonObject();
            for (String key : List.of("position","entity","min","max","dimension","loaded","kind","block","properties",
                    "processing","gameTime","throughGameTime","matched","observedCells","scanComplete","unknownInventories",
                    "truncated","slotCount","emptySlots","itemTotalsScope","moved","count","item","totals")) {
                if (source.has(key) && source.get(key).toString().length()<700) e.add(key,source.get(key));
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
