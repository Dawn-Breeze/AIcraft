package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Set;

/** A receipt for a read is actionable only when it confirms this task's actual deposits. */
final class DeliveryProof {
    static final String FIELD="delivery";
    private static final int MAX_ITEMS=32;

    private static boolean same(JsonObject batch,JsonObject args,String dimension) {
        return batch!=null && batch.get("dimension").getAsString().equals(dimension)
                && batch.get("pos").equals(args.get("pos"));
    }

    static JsonObject prepare(JsonObject goal,JsonObject reply,JsonObject args,String dimension) {
        var batch=goal.getAsJsonObject(FIELD);
        if (!args.has("pos")) {
            if (reply.has("deliveryItems")) throw new IllegalArgumentException("DELIVERY_POSITION_REQUIRED");
            return null;
        }
        if (!same(batch,args,dimension)) {
            if (batch!=null && batch.has("required") && !batch.has("verifiedBy"))
                throw new IllegalArgumentException("DELIVERY_DESTINATION_CHANGED");
            batch=new JsonObject();
            batch.addProperty("dimension",dimension);
            batch.add("pos",args.get("pos").deepCopy());
            batch.add("deposited",new JsonObject());
            batch.add("baseline",new JsonObject());
            batch.add("writes",new JsonArray());
        } else batch=batch.deepCopy();
        if (reply.has("deliveryItems")) {
            var items=SkillBook.object(reply,"deliveryItems");
            if (items.isEmpty() || items.size()>MAX_ITEMS) throw new IllegalArgumentException("EXPECTED_DELIVERY_ITEMS");
            var required=new JsonObject();
            for (var entry:items.entrySet()) {
                var id=net.minecraft.resources.Identifier.tryParse(entry.getKey());
                if (id==null || required.has(id.toString())) throw new IllegalArgumentException("INVALID_DELIVERY_ITEM");
                required.addProperty(id.toString(),Tools.integer(entry.getValue(),"deliveryItems",1,100000));
            }
            if (batch.has("required") && !batch.get("required").equals(required))
                throw new IllegalArgumentException("DELIVERY_REQUIREMENTS_CHANGED");
            batch.add("required",required);
        }
        if (batch.has("required")) {
            String item=Tools.optionalId(args,"item");
            var required=batch.getAsJsonObject("required");
            var deposited=batch.getAsJsonObject("deposited");
            if (item==null || !required.has(item)) throw new IllegalArgumentException("EXPECTED_DECLARED_DELIVERY_ITEM");
            int done=deposited.has(item)?deposited.get(item).getAsInt():0;
            if (done+Tools.integer(args.get("amount"),"amount",1,100000)>required.get(item).getAsInt())
                throw new IllegalArgumentException("DELIVERY_AMOUNT_EXCEEDED");
        }
        return batch;
    }

    static void record(JsonObject goal,JsonObject call,int revision) {
        var batch=goal.getAsJsonObject(FIELD);
        if (batch==null || call.get("intentRevision").getAsInt()!=revision) return;
        String tool=call.get("tool").getAsString();
        var args=call.getAsJsonObject("args");
        if (!same(batch,args,call.get("dimension").getAsString())) return;
        if (tool.equals("inventory.put") || tool.equals("inventory.inspect")) batch.remove("verifiedBy");
        if (Set.of("inventory.take","inventory.move").contains(tool)) {
            goal.remove(FIELD);
            return;
        }
        var receipt=call.getAsJsonObject("receipt");
        if (tool.equals("inventory.put") && receipt.get("code").getAsString().equals("TARGET_OUT_OF_RANGE")) {
            // No container interaction took place. Only this failure is safe to replay after travel.
            batch.add("pendingPut",args.deepCopy());
            batch.add("outOfRangeJob",call.get("job"));
        }
        if (!receipt.get("state").getAsString().equals("verified")
                && !(tool.equals("inventory.put") && "PARTIAL_TRANSFER".equals(Warehouse.get(receipt,"code",""))
                    && receipt.getAsJsonObject("evidence").get("moved").getAsInt()>0)) return;
        if (!tool.equals("inventory.put") && !tool.equals("inventory.inspect")) return;
        var ev=receipt.getAsJsonObject("evidence");
        if (!batch.get("pos").equals(ev.get("position")) || !batch.get("dimension").equals(ev.get("dimension"))) return;
        var totals=batch.getAsJsonObject("deposited");
        var jobs=batch.getAsJsonArray("writes");
        var baseline=batch.getAsJsonObject("baseline");
        if (tool.equals("inventory.put")) {
            var after=ev.getAsJsonObject("to").getAsJsonObject("after");
            String item=after.get("item").getAsString();
            int moved=ev.get("moved").getAsInt();
            if (moved<=0 || moved!=ev.get("removed").getAsInt() || !ev.has("itemCountBefore")) return;
            if (!baseline.has(item)) baseline.add(item,ev.get("itemCountBefore"));
            totals.addProperty(item,moved+(totals.has(item)?totals.get(item).getAsInt():0));
            jobs.add(call.get("job"));
            var pending=batch.getAsJsonObject("pendingPut");
            if (pending!=null && (!pending.has("item") || item.equals(Tools.optionalId(pending,"item")))) {
                batch.remove("pendingPut");
                batch.remove("outOfRangeJob");
                batch.remove("approachJob");
            }
            batch.add("kind",ev.get("kind"));
            if (batch.has("required") && totals.equals(batch.get("required"))) batch.addProperty("inspect",true);
            return;
        }
        if (jobs.isEmpty() || !ev.get("kind").equals(batch.get("kind")) || !ev.has("totals")
                || batch.has("required") && !totals.equals(batch.get("required"))) return;
        var actual=ev.getAsJsonObject("totals");
        for (var e:totals.entrySet()) {
            int before=baseline.get(e.getKey()).getAsInt();
            if (!actual.has(e.getKey()) || actual.get(e.getKey()).getAsInt()-before<e.getValue().getAsInt()) return;
        }
        batch.add("verifiedBy",call.get("job"));
        call.add("deliveryProof",batch.deepCopy());
    }
}
