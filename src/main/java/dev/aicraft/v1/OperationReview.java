package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;

/** Reconcile current holdings without manufacturing a receipt for an interrupted job. */
final class OperationReview {
    private OperationReview(){}
    static JsonElement blockTarget(JsonObject operation){
        var args=operation.getAsJsonObject("args");
        return switch(Warehouse.get(operation,"tool","")){
            case "world.act","world.interact","world.cast_obsidian" -> args.get("pos");
            case "build.place_on" -> AICraft.JSON.toJsonTree(WorldAccess.coords(
                    Tools.position(args,"support").relative(RedstoneSkills.face(args))));
            default -> null;
        };
    }
    // Only interruptible terrain work without a transfer or an outstanding write intent.
    static boolean terrain(JsonObject operation){
        return operation!=null&&!operation.has("writeIntent")&&operation.has("job")
                &&operation.get("args") instanceof JsonObject&&operation.has("dimension")
                &&Set.of("world.excavate","world.descend","mine.prospect",ResourceGoal.TOOL)
                    .contains(Warehouse.get(operation,"tool",""))
                &&!Set.of("EFFECT_UNCONFIRMED","TRANSFER_NOT_VERIFIED").contains(Warehouse.get(
                        operation.get("receipt") instanceof JsonObject r?r:operation,"code",""));
    }
    static JsonObject abandonTerrain(JsonObject operation,ServerPlayer actor){
        var record=Journal.compact(operation);
        record.addProperty("outcome","abandoned_unknown");
        record.addProperty("observedAt",actor.level().getGameTime());
        record.addProperty("currentDimension",WorldAccess.dimension(actor.level()));
        record.add("feet",AICraft.JSON.toJsonTree(WorldAccess.coords(actor.blockPosition())));
        record.add("inventoryNow",AICraft.JSON.toJsonTree(Progress.inventory(actor)));
        var args=record.getAsJsonObject("args");
        if(args.has("pos")&&record.get("dimension").equals(record.get("currentDimension"))){
            var pos=Tools.position(args,"pos");
            record.add("targetNow",AICraft.JSON.toJsonTree(WorldAccess.block(actor.level(),pos,false)));
        }
        record.addProperty("next","旧作业已终止，实际改变范围未知。只认当前持有量和新观察。不得假定成功或原样重发，按剩余缺口重新选路。");
        return record;
    }
    static boolean inventory(JsonObject previous){
        if(previous==null||previous.has("writeIntent")||!(previous.get("args") instanceof JsonObject args))return false;
        if(Set.of("TRANSFER_NOT_VERIFIED","EFFECT_UNCONFIRMED").contains(Warehouse.get(previous,"code","")))return false;
        if(previous.get("receipt") instanceof JsonObject receipt
                &&Set.of("TRANSFER_NOT_VERIFIED","EFFECT_UNCONFIRMED").contains(Warehouse.get(receipt,"code","")))return false;
        return switch(Warehouse.get(previous,"tool","")){
            case "items.obtain" -> args.has("targets");
            case "craft.execute" -> "inventory".equals(Warehouse.get(args,"delivery","inventory"))
                    &&(args.has("targets")||args.has("output"));
            default -> false;
        };
    }
    static boolean inspect(JsonObject previous,JsonObject read,RobotBody body){
        var actor=body.player();
        if(!"inventory.inspect".equals(Warehouse.get(read,"tool",""))||!read.getAsJsonObject("args").isEmpty()
                ||!actor.getUUID().toString().equals(Warehouse.get(read,"body",""))
                ||!(read.getAsJsonObject("receipt").get("evidence") instanceof JsonObject evidence)
                ||!evidence.has("backpack"))return false;
        var stock=CraftBatch.stock(body,true);
        var args=previous.getAsJsonObject("args");
        var review=new JsonObject();
        if(args.get("targets") instanceof JsonObject targets){
            var missing=new JsonObject();
            for(var entry:targets.entrySet()){
                String id=net.minecraft.resources.Identifier.parse(entry.getKey()).toString();
                int need=entry.getValue().getAsInt()-stock.getOrDefault(id,0);
                if(need>0)missing.addProperty(id,need);
            }
            review.add("missingNow",missing);
        }else{
            String id=net.minecraft.resources.Identifier.parse(args.get("output").getAsString()).toString();
            review.addProperty("heldNow",stock.getOrDefault(id,0));
        }
        review.addProperty("next","只证明当前持有量。按缺口重新规划，制作量只认已记录产出，不重放整单。");
        previous.add("inventoryReview",review);
        return true;
    }
    static boolean fixedDeposit(JsonObject previous,JsonObject goal){
        return previous!=null && previous.get("writeIntent") instanceof JsonObject intent
                && "inventory.put".equals(Warehouse.get(intent,"type",""))
                && intent.get("before") instanceof JsonObject before && before.has("position")
                && goal.get(DeliveryProof.FIELD) instanceof JsonObject batch && batch.has("identity")
                && before.get("position").equals(batch.get("pos")) && Objects.equals(before.get("dimension"),batch.get("dimension"));
    }
    static JsonObject storage(JsonObject previous,JsonObject goal){
        if(fixedDeposit(previous,goal))return goal.getAsJsonObject(DeliveryProof.FIELD);
        if(previous==null||!(previous.get("writeIntent") instanceof JsonObject intent)
                ||!Set.of("inventory.put","inventory.take").contains(Warehouse.get(intent,"type",""))
                ||!(intent.get("before") instanceof JsonObject before)||!before.has("identity")
                ||!before.has("position")||!before.has("dimension")||goal.has(DeliveryProof.FIELD))return null;
        var bound=new JsonObject();
        bound.add("pos",before.get("position"));bound.add("dimension",before.get("dimension"));
        bound.add("identity",before.get("identity"));
        return bound;
    }
    static boolean inspectStorage(JsonObject goal,JsonObject previous,JsonObject read,ServerPlayer actor){
        var bound=storage(previous,goal);
        if(bound==null||!"inventory.inspect".equals(Warehouse.get(read,"tool",""))
                ||!DeliveryProof.current(bound,actor.level())
                ||!bound.get("pos").equals(read.getAsJsonObject("args").get("pos"))
                ||!(read.getAsJsonObject("receipt").get("evidence") instanceof JsonObject ev)
                ||!bound.get("pos").equals(ev.get("position"))||!bound.get("dimension").equals(ev.get("dimension"))
                ||!(ev.get("totals") instanceof JsonObject totals))return false;
        if(fixedDeposit(previous,goal))return DeliveryProof.reconcilePut(goal,previous,read,actor);
        var intent=previous.getAsJsonObject("writeIntent");
        var before=intent.getAsJsonObject("before");
        String item=before.get("item").getAsString();
        int delta=TaskPlan.value(totals,item)-before.get("container").getAsInt();
        int moved="inventory.put".equals(Warehouse.get(intent,"type",""))?delta:-delta;
        if(moved<0||moved>before.get("amount").getAsInt()
                ||before.get("held").getAsInt()-DeliveryProof.held(actor,item)!=delta)return false;
        previous.addProperty("observedTransfer",moved);
        return true;
    }
    static boolean needsProof(JsonObject previous){
        return previous.has("writeIntent")||Set.of("inventory.put","inventory.move","inventory.take",
                "machine.deposit","machine.feed","machine.withdraw","machine.assemble","craft.execute","items.obtain")
                .contains(Warehouse.get(previous,"tool",""));
    }
}
