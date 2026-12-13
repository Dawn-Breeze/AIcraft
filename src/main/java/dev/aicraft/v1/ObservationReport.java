package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.LinkedHashSet;

/** Resolve field references in answers against the actual receipt, not the model's copy. */
final class ObservationReport {
    static String scope(String tool) {
        return switch (tool) {
            case "world.survey","world.find","world.tally","world.entities","world.locate_biome" -> "region";
            case "world.block","world.wait_block","farm.inspect","build.faces","redstone.inspect" -> "block";
            case "inventory.inspect","inventory.wait_processing" -> "container";
            case "inventory.wait_item" -> "slot";
            case "pack.count","body.status","pack.portable_inventory" -> "body";
            case "memory.recall" -> "history";
            case "craft.plan" -> "recipe";
            case "travel.assess" -> "travel";
            case "route.plan","route.list","route.mark","route.alias","route.link","route.cross","route.go","route.history","route.back","route.resume" -> "route";
            case "stock.query","machine.list","machine.status","machine.stock","machine.run","machine.teach","machine.ask" -> "machine";
            default -> tool.startsWith("knowledge.") || tool.equals("skills.read") ? "knowledge" : "operation";
        };
    }

    static String render(String template, JsonObject decision, Journal journal, String goal, long afterSeq) {
        var facts = decision.getAsJsonArray("facts");
        if (facts == null || facts.isEmpty() || facts.size()>24) throw new IllegalArgumentException("EXPECTED_1_TO_24_FACTS");
        var coverage = new LinkedHashSet<String>();
        var readings = new LinkedHashSet<String>();
        boolean missingPlaceholder=false;
        for (int i=0; i<facts.size(); i++) {
            var fact = facts.get(i).getAsJsonObject();
            String job = Tools.string(fact,"job",64);
            var row = journal.receipt(job);
            if (row == null) throw new IllegalArgumentException("UNKNOWN_FACT_JOB");
            var data = row.getAsJsonObject("data");
            String tool = data.get("tool").getAsString();
            String scope = scope(tool);
            if (!goal.equals(data.get("tracked").getAsString()) || !scope.equals(Tools.string(fact,"scope",24)))
                throw new IllegalArgumentException("FACT_GOAL_OR_SCOPE_MISMATCH");
            if (scope.equals("operation") && !Partner.worldAction(tool))
                throw new IllegalArgumentException("MANAGEMENT_RESULT_IS_NOT_OBSERVATION");
            var receipt = data.getAsJsonObject("receipt");
            var evidence = receipt.get("evidence");
            String path = Tools.string(fact,"field",200);
            JsonElement value = receipt.get("code");
            if (!path.equals("$code")) {
                if (!receipt.get("state").getAsString().equals("verified")) throw new IllegalArgumentException("FAILED_OBSERVATION_USE_CODE");
                value = evidence;
                for (String part : path.split("/",-1)) {
                    if (value != null && value.isJsonArray() && part.matches("[0-9]{1,4}")) {
                        int n = Integer.parseInt(part);
                        value = n < value.getAsJsonArray().size() ? value.getAsJsonArray().get(n) : null;
                    } else value = value != null && value.isJsonObject() ? value.getAsJsonObject().get(part) : null;
                }
            }
            if (value == null || value.isJsonNull() || value.toString().length()>500) throw new IllegalArgumentException("FACT_FIELD_ABSENT_OR_TOO_LARGE");
            String token = "{"+i+"}";
            String printed=value.isJsonPrimitive() ? value.getAsString() : value.toString();
            readings.add(factLabel(path)+" "+printed);
            if (template.contains(token)) template=template.replace(token,printed);
            else missingPlaceholder=true;
            if (scope.equals("history") || row.get("seq").getAsLong() <= afterSeq) coverage.add("引用了历史观测");
            if (evidence.isJsonObject()) {
                var e = evidence.getAsJsonObject();
                if (e.has("position")) coverage.add("观测位置 "+e.get("position"));
                if (scope.equals("region") && e.has("min") && e.has("max"))
                    coverage.add("测量范围 "+e.get("min")+" 至 "+e.get("max"));
                if (e.has("scanComplete") && !e.get("scanComplete").getAsBoolean()) coverage.add("仅覆盖已测范围");
                if (e.has("truncated") && e.get("truncated").getAsBoolean()) coverage.add("匹配列表已截断");
                if (e.has("unknownInventories") && e.get("unknownInventories").getAsInt()>0) coverage.add("有库存未读");
                if (e.has("loaded") && !e.get("loaded").getAsBoolean()) coverage.add("位置未加载或不可读");
            }
        }
        String answer=missingPlaceholder ? String.join("，",readings) : template;
        return coverage.isEmpty() ? answer : answer+"（"+String.join("；",coverage)+"）";
    }
    /** Valid field paths sampled from the latest evidence, so the model can cite a fact it can actually see. */
    static java.util.List<String> samplePaths(JsonElement evidence) {
        var out = new java.util.ArrayList<String>();
        collect(evidence, "", out, 12);
        return out;
    }
    private static void collect(JsonElement value, String prefix, java.util.List<String> out, int max) {
        if (out.size() >= max || value == null || value.isJsonNull()) return;
        if (value.isJsonPrimitive()) {
            if (prefix.isEmpty()) return;
            String printed = value.getAsString();
            String hint = prefix + " = " + printed;
            out.add(hint.length() <= 90 ? hint : prefix);
            return;
        }
        if (value.isJsonObject()) {
            for (var entry : value.getAsJsonObject().entrySet()) {
                collect(entry.getValue(), prefix.isEmpty() ? entry.getKey() : prefix + "/" + entry.getKey(), out, max);
                if (out.size() >= max) return;
            }
        } else if (value.isJsonArray()) {
            var array = value.getAsJsonArray();
            for (int i = 0; i < Math.min(array.size(), 4); i++) {
                collect(array.get(i), prefix.isEmpty() ? String.valueOf(i) : prefix + "/" + i, out, max);
                if (out.size() >= max) return;
            }
        }
    }
    private static String factLabel(String path) {
        return switch(path) {
            case "processing/remainingFuelUses" -> "剩余燃料可用次数";
            case "processing/remainingBrewTicks" -> "剩余酿造刻数";
            case "processing/brewing" -> "酿造进行中";
            case "emptySlots" -> "空槽数";
            case "slotCount" -> "总槽数";
            case "properties/has_bottle_0","properties/has_bottle_1","properties/has_bottle_2"
                    -> "瓶位 "+path.charAt(path.length()-1)+" 有瓶";
            case "$code" -> "结果";
            default -> path;
        };
    }
}
