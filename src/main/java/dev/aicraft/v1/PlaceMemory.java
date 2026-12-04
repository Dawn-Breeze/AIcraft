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
        String observedDimension=e.has("dimension") && e.get("dimension").isJsonPrimitive() && !data.get("tool").getAsString().equals("memory.recall")
                ? e.get("dimension").getAsString() : data.get("dimension").getAsString();
        var support = e.get("support");
        if (support != null && support.isJsonArray() && support.getAsJsonArray().size()==2) {
            var pair = support.getAsJsonArray();
            stand(row,observedDimension,e.get("feet"),pair.get(0),pair.get(1));
        }
        if (data.has("robotSupport")) {
            var s = data.getAsJsonObject("robotSupport");
            String dim=s.has("dimension")?s.get("dimension").getAsString():observedDimension;
            stand(row,dim,s.has("feet")?s.get("feet"):e.get("feet"),s.get("position"),s.get("block"));
        }
        if (!receipt.get("state").getAsString().equals("verified")) return;
        String tool = data.get("tool").getAsString();
        switch (tool) {
            case "world.block" -> point(row,observedDimension,e.get("position"),e.get("block"));
            case "world.act","world.goto","build.place_on" -> {
                var detail=e.has("detail") && e.get("detail").isJsonObject()?e.getAsJsonObject("detail"):e;
                point(row,observedDimension,detail.get("target"),detail.get("targetBlock"));
            }
            case "inventory.inspect" -> {
                if (!e.has("entity")) point(row,observedDimension,e.get("position"),e.get("kind"));
            }
            case "world.find", "world.tally" -> {
                var hits = e.getAsJsonArray(tool.equals("world.find") ? "results" : "nonEmpty");
                if (hits != null) for (var hit : hits) {
                    var item = hit.getAsJsonObject();
                    point(row,observedDimension,item.get("position"),item.get("block"));
                }
            }
            case "world.survey" -> {
                var summary = new JsonObject();
                for (String field : List.of("min","max","observedCells","scanComplete","throughGameTime"))
                    summary.add(field,e.get(field));
                summary.add("filter",data.get("args"));
                store(row,observedDimension,e.get("position"),"survey:"+data.getAsJsonObject("args"),summary);
            }
        }
    }

    private void point(JsonObject row,String dimension,JsonElement pos,JsonElement block) {
        if (block == null || !block.isJsonPrimitive()) return;
        var summary = new JsonObject();
        summary.add("block",block);
        store(row,dimension,pos,"block",summary);
    }

    private void stand(JsonObject row,String dimension,JsonElement feet,JsonElement support,JsonElement block) {
        if (block==null || !block.isJsonPrimitive() || !isPosition(support)) return;
        var summary=new JsonObject();
        summary.add("block",block);
        summary.add("support",support);
        if (isPosition(feet)) summary.add("feet",feet);
        store(row,dimension,isPosition(feet)?feet:support,"stand",summary);
    }

    private static boolean isPosition(JsonElement value) {
        return value!=null && value.isJsonArray() && value.getAsJsonArray().size()==3;
    }

    private void store(JsonObject row,String dim,JsonElement pos,String kind,JsonObject value) {
        if (pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size()!=3) return;
        var data = row.getAsJsonObject("data");
        value.add("position",pos);
        var xyz = pos.getAsJsonArray();
        BlockPos location = new BlockPos(xyz.get(0).getAsInt(),xyz.get(1).getAsInt(),xyz.get(2).getAsInt());
        var key = new Key(dim,location,kind);
        places.remove(key);
        if (kind.equals("block") && value.has("block") && value.get("block").isJsonPrimitive()) {
            for (var feet : BlockPos.betweenClosed(location.offset(-1,0,-1),location.offset(1,2,1))) {
                var standKey=new Key(dim,feet,"stand");
                var stand=places.get(standKey);
                if (stand!=null && pos.equals(stand.get("support")) && !value.get("block").equals(stand.get("block"))) {
                    places.remove(standKey);
                }
            }
        }
        if (value.has("block") && java.util.Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air")
                .contains(value.get("block").getAsString())) return;
        value.addProperty("kind",kind.startsWith("survey:")?"survey":kind);
        value.addProperty("dimension",dim);
        value.add("at",row.get("at"));
        value.add("job",data.get("job"));
        value.add("source",data.get("tool"));
        if (data.has("gameTime")) value.add("gameTime",data.get("gameTime"));
        value.add("seq",row.get("seq"));
        places.put(key,value);
        if (places.size()>8192) places.remove(places.keySet().iterator().next());
    }

    List<JsonObject> recall(String dimension,BlockPos near,String block,String kind,int limit) {
        return places.entrySet().stream().filter(entry -> entry.getKey().dimension.equals(dimension))
                .filter(entry -> kind.isEmpty() || kind.equals(entry.getValue().get("kind").getAsString()))
                .filter(entry -> block == null || entry.getValue().has("block") &&
                        block.equals(entry.getValue().get("block").getAsString()))
                .sorted(Comparator.<java.util.Map.Entry<Key,JsonObject>>comparingDouble(entry -> entry.getKey().pos.distSqr(near))
                        .thenComparingLong(entry -> -entry.getValue().get("seq").getAsLong()))
                .limit(limit).map(java.util.Map.Entry::getValue).toList();
    }
}
