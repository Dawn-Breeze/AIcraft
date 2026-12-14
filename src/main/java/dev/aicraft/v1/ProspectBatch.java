package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Items;

/** Remaining resources at one site. Every subtask retains its normal checkpoint and receipt. */
final class ProspectBatch {
    static final String FIELD="siteQueue";

    static JsonArray prepare(ServerPlayer actor,JsonObject first,JsonObject reply) {
        var extra=reply.get("alsoProspect");
        if (extra==null) return null;
        if (!extra.isJsonArray() || extra.getAsJsonArray().size()>5) throw new IllegalArgumentException("EXPECTED_SITE_TARGETS");
        var items=new HashSet<String>();
        items.add(Tools.optionalId(first,"block"));
        var queue=new JsonArray();
        for (var entry:extra.getAsJsonArray()) {
            if (!entry.isJsonObject() || !Set.of("block","amount").equals(entry.getAsJsonObject().keySet()))
                throw new IllegalArgumentException("EXPECTED_SITE_BLOCK_AMOUNT");
            var next=entry.getAsJsonObject();
            String block=Tools.optionalId(next,"block");
            int amount=Tools.integer(next.get("amount"),"amount",1,16);
            var id=Identifier.parse(block);
            var type=BuiltInRegistries.BLOCK.getValue(id);
            if (!BuiltInRegistries.BLOCK.containsKey(id) || type.asItem()==Items.AIR
                    || type.defaultBlockState().hasBlockEntity() || !items.add(block))
                throw new IllegalArgumentException("INVALID_OR_DUPLICATE_SITE_BLOCK");
            String item=BuiltInRegistries.ITEM.getKey(type.asItem()).toString();
            var row=new JsonObject();
            row.addProperty("block",block);
            row.addProperty("item",item);
            row.addProperty("amount",amount);
            row.addProperty("baseline",Prospecting.carried(actor,type.asItem(),item));
            queue.add(row);
        }
        return queue;
    }

    static final String REMAINING="siteRemaining";

    static void record(JsonObject goal,JsonObject call) {
        var requested=call.getAsJsonObject("args");
        var evidence=call.getAsJsonObject("receipt").getAsJsonObject("evidence");
        if (evidence==null || !evidence.has("collected")) return;
        var gaps=goal.getAsJsonObject(REMAINING);
        String block=Tools.optionalId(requested,"block");
        if (gaps==null || !gaps.has(block)) return;
        int left=gaps.get(block).getAsInt()-evidence.get("collected").getAsInt();
        if (left>0) gaps.addProperty(block,left);
        else gaps.remove(block);
        if (gaps.isEmpty()) goal.remove(REMAINING);
    }

    static void begin(JsonObject goal,JsonObject first,JsonArray queue) {
        var gaps=goal.getAsJsonObject(REMAINING);
        if (gaps==null) gaps=new JsonObject();
        gaps.add(Tools.optionalId(first,"block"),first.get("amount"));
        for (var entry:queue) {
            var row=entry.getAsJsonObject();
            gaps.add(row.get("block").getAsString(),row.get("amount"));
        }
        goal.add(REMAINING,gaps);
        goal.add(FIELD,queue);
    }

    static JsonObject next(JsonObject goal,ServerPlayer actor) {
        var queue=goal.getAsJsonArray(FIELD);
        if (queue==null) return null;
        var last=goal.getAsJsonObject("lastResult");
        if (last==null || !last.get("tool").getAsString().equals("mine.prospect")
                || !last.get("dimension").getAsString().equals(WorldAccess.dimension(actor.level()))) return null;
        var result=last.has("receipt")?last.getAsJsonObject("receipt"):last;
        if (!result.get("state").getAsString().equals("verified")) {
            if (!Set.of("PROSPECT_REGION_EXHAUSTED","PROSPECT_TARGETS_PENDING","PROSPECT_CHUNKS_UNAVAILABLE",
                    "SILK_TOUCH_TOOL_UNAVAILABLE","SHEARS_TOOL_UNAVAILABLE","LEAF_HARVEST_TOOL_UNAVAILABLE",
                    "EXCAVATION_SEARCH_BUDGET","EXCAVATION_NEEDS_SAFE_START","SEARCH_BUDGET")
                    .contains(result.get("code").getAsString()) || !actor.onGround() || actor.isInWater()
                    || !SafeExcavation.safeStanding(actor.level(),actor,actor.blockPosition())) return null;
        }
        var args=last.getAsJsonObject("args").deepCopy();
        var evidence=result.getAsJsonObject("evidence");
        if (evidence==null || !evidence.has("excavated")) return null;
        int remaining=(args.has("maxDig")?args.get("maxDig").getAsInt():3000)-evidence.get("excavated").getAsInt();
        while (!queue.isEmpty()) {
            var next=queue.remove(0).getAsJsonObject();
            String item=next.get("item").getAsString();
            int carried=Prospecting.carried(actor,BuiltInRegistries.ITEM.getValue(Identifier.parse(item)),item);
            int needed=next.get("amount").getAsInt()-Math.max(0,carried-next.get("baseline").getAsInt());
            var gaps=goal.getAsJsonObject(REMAINING);
            if (gaps!=null) {
                String block=next.get("block").getAsString();
                if (needed>0) gaps.addProperty(block,needed);
                else gaps.remove(block);
                if (gaps.isEmpty()) goal.remove(REMAINING);
            }
            if (needed<=0) continue;
            args.remove("drop");
            args.add("block",next.get("block"));
            args.addProperty("amount",needed);
            args.addProperty("maxDig",Math.max(0,remaining));
            return args;
        }
        return null;
    }
}
