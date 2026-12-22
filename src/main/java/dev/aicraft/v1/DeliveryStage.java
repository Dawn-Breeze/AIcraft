package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** Only an exact, same-dimension container transfer can be completed by equivalent receipts. */
final class DeliveryStage {
    static void describe(JsonArray steps,JsonObject evidence){
        var take=new JsonObject();var put=new JsonObject();
        JsonElement from=null,to=null,check=null;
        for(var row:steps){
            var op=row.getAsJsonObject();
            if(op.size()!=2)return;
            var args=op.getAsJsonObject("args");
            String tool=op.get("tool").getAsString();
            var pos=args.get("pos");
            if(pos==null||!pos.isJsonArray()||args.has("dimension"))return;
            if(tool.equals("world.goto"))continue;
            if(tool.equals("world.block")&&check==null){check=pos;continue;}
            boolean taking=tool.equals("inventory.take");
            if(!taking&&!tool.equals("inventory.put")||!args.keySet().equals(Set.of("pos","item","amount")))return;
            if(taking){if(from!=null&&!from.equals(pos))return;from=pos;}
            else{if(to!=null&&!to.equals(pos))return;to=pos;}
            var totals=taking?take:put;
            String id=Tools.optionalId(args,"item");
            totals.addProperty(id,TaskPlan.value(totals,id)+Tools.integer(args.get("amount"),"amount",1,100000));
        }
        if(from==null||to==null||from.equals(to)||!take.equals(put)||check!=null&&!check.equals(from))return;
        evidence.add("from",from.deepCopy());evidence.add("to",to.deepCopy());evidence.add("required",take);
        evidence.add("taken",new JsonObject());evidence.add("sent",new JsonObject());evidence.add("jobs",new JsonArray());
        if(check!=null)evidence.addProperty("checkSource",true);
    }
    static void credit(JsonObject goal,JsonObject call){
        var stages=goal.getAsJsonObject("unmetStages");
        if(stages==null||stages.isEmpty()||goal.has("uncertainWrite")||!call.has("receipt")||!call.has("job"))return;
        var receipt=call.getAsJsonObject("receipt");
        if(!"verified".equals(Warehouse.get(receipt,"state",""))||!(receipt.get("evidence") instanceof JsonObject ev))return;
        var args=call.getAsJsonObject("args");
        String tool=Warehouse.get(call,"tool","");
        if(!Set.of("inventory.take","inventory.put","world.block","machine.deposit").contains(tool))return;
        for(var name:List.copyOf(stages.keySet())){
            var stage=stages.getAsJsonObject(name);
            if(!stage.has("required")||stage.getAsJsonArray("jobs").contains(call.get("job")))continue;
            boolean taking=tool.equals("inventory.take");
            String dim=Warehouse.get(ev,"dimension",Warehouse.get(call,"dimension",""));
            if(dim.isBlank()||!dim.equals(Warehouse.get(stage,"dimension",taking?dim:"")))continue;
            var required=stage.getAsJsonObject("required");
            if(tool.equals("machine.deposit")){
                var positions=ev.getAsJsonArray("positions");
                if(positions==null||positions.size()!=1||!positions.get(0).equals(stage.get("to"))
                        ||!"件".equals(Warehouse.get(ev,"unit",""))||!ev.has("byItem"))continue;
                for(var e:ev.getAsJsonObject("byItem").entrySet())add(stage,false,e.getKey(),e.getValue().getAsInt());
            }else if(tool.equals("world.block")){
                if(!stage.has("checkSource")||!stage.get("from").equals(args.get("pos"))||!required.equals(stage.get("taken")))continue;
                stage.remove("checkSource");
            }else{
                if(!stage.get(taking?"from":"to").equals(ev.get("position"))||!ev.has("moved"))continue;
                String item=Tools.optionalId(args,"item");
                if(item==null||!required.has(item))continue;
                stage.addProperty("dimension",dim);
                add(stage,taking,item,ev.get("moved").getAsInt());
            }
            stage.getAsJsonArray("jobs").add(call.get("job"));
            if(!stage.has("checkSource")&&required.equals(stage.get("taken"))&&required.equals(stage.get("sent")))
                stages.remove(name);
            return;
        }
    }
    private static void add(JsonObject stage,boolean take,String item,int n){
        int max=TaskPlan.value(stage.getAsJsonObject(take?"required":"taken"),item);
        var counts=stage.getAsJsonObject(take?"taken":"sent");
        if(max>0&&n>0)counts.addProperty(item,Math.min(max,TaskPlan.value(counts,item)+n));
    }
}
