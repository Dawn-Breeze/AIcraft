package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;

/** Historical locations, reconstructed from the world's journal, including older receipts. */
final class PlaceMemory {
    private record Key(String dimension, BlockPos pos, String kind) {}
    private final LinkedHashMap<Key,JsonObject> places = new LinkedHashMap<>();

    void observe(JsonObject row) {
        var data = row.getAsJsonObject("data");
        if (!data.has("dimension")) return;
        var receipt = data.getAsJsonObject("receipt");
        if (receipt == null || !receipt.get("evidence").isJsonObject()) return;
        var e = receipt.getAsJsonObject("evidence");
        var support = e.get("support");
        if (support != null && support.isJsonArray() && support.getAsJsonArray().size()==2) {
            var pair = support.getAsJsonArray();
            point(row,pair.get(0),pair.get(1));
        }
        if (data.has("robotSupport")) {
            var s = data.getAsJsonObject("robotSupport");
            point(row,s.get("position"),s.get("block"));
        }
        if (!receipt.get("state").getAsString().equals("verified")) return;
        String tool = data.get("tool").getAsString();
        switch (tool) {
            case "world.block" -> point(row,e.get("position"),e.get("block"));
            case "world.act","world.goto","build.place_on" -> point(row,e.get("target"),e.get("targetBlock"));
            case "inventory.inspect" -> {
                if (!e.has("entity")) point(row,e.get("position"),e.get("kind"));
            }
            case "world.find", "world.tally" -> {
                var hits = e.getAsJsonArray(tool.equals("world.find") ? "results" : "nonEmpty");
                if (hits != null) for (var hit : hits) {
                    var item = hit.getAsJsonObject();
                    point(row,item.get("position"),item.get("block"));
                }
            }
            case "world.survey" -> {
                var summary = new JsonObject();
                for (String field : List.of("min","max","observedCells","scanComplete","throughGameTime"))
                    summary.add(field,e.get(field));
                summary.add("filter",data.get("args"));
                store(row,e.get("position"),"survey:"+data.getAsJsonObject("args"),summary);
            }
        }
    }

    private void point(JsonObject row, JsonElement pos, JsonElement block) {
        if (block == null || !block.isJsonPrimitive()) return;
        var summary = new JsonObject();
        summary.add("block",block);
        store(row,pos,"block",summary);
    }

    private void store(JsonObject row, JsonElement pos, String kind, JsonObject value) {
        if (pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size()!=3) return;
        var data = row.getAsJsonObject("data");
        String dim = data.get("dimension").getAsString();
        value.add("position",pos);
        var xyz = pos.getAsJsonArray();
        BlockPos location = new BlockPos(xyz.get(0).getAsInt(),xyz.get(1).getAsInt(),xyz.get(2).getAsInt());
        var key = new Key(dim,location,kind);
        places.remove(key);
        if (value.has("block") && value.get("block").getAsString().equals("minecraft:air")) return;
        value.addProperty("dimension",dim);
        value.add("at",row.get("at"));
        value.add("job",data.get("job"));
        value.add("source",data.get("tool"));
        if (data.has("gameTime")) value.add("gameTime",data.get("gameTime"));
        value.add("seq",row.get("seq"));
        places.put(key,value);
        if (places.size()>8192) places.remove(places.keySet().iterator().next());
    }

    List<JsonObject> recall(String dimension, BlockPos near, String block, boolean surveys, int limit) {
        return places.entrySet().stream().filter(entry -> entry.getKey().dimension.equals(dimension))
                .filter(entry -> !surveys || entry.getValue().has("observedCells"))
                .filter(entry -> block == null || entry.getValue().has("block") &&
                        block.equals(entry.getValue().get("block").getAsString()))
                .sorted(Comparator.<java.util.Map.Entry<Key,JsonObject>>comparingDouble(entry -> entry.getKey().pos.distSqr(near))
                        .thenComparingLong(entry -> -entry.getValue().get("seq").getAsLong()))
                .limit(limit).map(java.util.Map.Entry::getValue).toList();
    }
}
