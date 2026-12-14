package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/** The real goal and verified quantities survive planning rounds. Never repeat an unacknowledged write. */
final class TaskPlan {
    static final String FIELD="objective", QUEUE="nextOperations";
    private static final Set<String> CHAINABLE=Set.of("inventory.inspect","pack.count","craft.plan","craft.execute",
            "inventory.put","inventory.take","world.goto","world.collect","world.find","world.block","route.go",
            ResourceGoal.TOOL,"world.act","world.sweep","mine.prospect","logistics.fetch","machine.withdraw","machine.deposit","inventory.wait_processing","inventory.wait_item","trade.buy","items.obtain");
    static JsonObject declaration(JsonObject decision,JsonObject goal,ServerPlayer actor){
        if(!decision.has(FIELD))return null;
        var spec=SkillBook.object(decision,FIELD);
        if(!Set.of("items","dimension","pos").containsAll(spec.keySet()))throw new IllegalArgumentException("UNKNOWN_OBJECTIVE_FIELD");
        var items=SkillBook.object(spec,"items");
        if(items.isEmpty()||items.size()>32)throw new IllegalArgumentException("EXPECTED_OBJECTIVE_ITEMS");
        var clean=new JsonObject();
        var normalized=new JsonObject();
        for(var row:items.entrySet()){
            var id=Identifier.tryParse(row.getKey());
            if(id==null||!BuiltInRegistries.ITEM.containsKey(id)||normalized.has(id.toString())||id.toString().equals("minecraft:air"))
                throw new IllegalArgumentException("INVALID_OBJECTIVE_ITEM");
            normalized.addProperty(id.toString(),Tools.integer(row.getValue(),"amount",1,100000));
        }
        clean.add("items",normalized);
        if(spec.has("pos")){
            clean.add("pos",AICraft.JSON.toJsonTree(WorldAccess.coords(Tools.position(spec,"pos"))));
            String dim=Warehouse.get(spec,"dimension",WorldAccess.dimension(actor.level()));
            if(MachineFiles.level(actor.level().getServer(),dim)==null)throw new IllegalArgumentException("INVALID_OBJECTIVE_DIMENSION");
            clean.addProperty("dimension",dim);
        }
        var current=goal.getAsJsonObject(FIELD);
        if(current!=null&&!current.equals(clean))throw new IllegalArgumentException("OBJECTIVE_LOCKED_UNTIL_PLAYER_UPDATE");
        return clean;
    }
    static JsonObject decision(String response){
        String text=response.strip();
        if(text.startsWith("```") && text.endsWith("```") && text.contains("\n")
                && Set.of("```","```json").contains(text.substring(0,text.indexOf('\n')).strip().toLowerCase(Locale.ROOT)))
            text=text.substring(text.indexOf('\n')+1,text.length()-3).strip();
        var parsed=JsonParser.parseString(text);
        if(parsed.isJsonObject()){
            var reply=parsed.getAsJsonObject();
            if(reply.has("stages") && !reply.has("tool") && !reply.has("then")){
                var steps=reply.remove("stages");
                if(!steps.isJsonArray() || steps.getAsJsonArray().isEmpty() || steps.getAsJsonArray().size()>13
                        || !Set.of("objective","checkpoint","planSummary").containsAll(reply.keySet()))
                    throw new IllegalArgumentException("EXPECTED_1_TO_13_STAGES");
                var rows=steps.getAsJsonArray();
                var first=rows.remove(0).getAsJsonObject();
                if(!first.keySet().equals(Set.of("tool","args")) || !CHAINABLE.contains(Tools.string(first,"tool",64)))
                    throw new IllegalArgumentException("EXPECTED_EXECUTABLE_STAGE");
                reply.add("tool",first.get("tool"));
                reply.add("args",first.get("args"));
                reply.add("then",rows);
            }
            return reply;
        }
        if(!parsed.isJsonArray() || parsed.getAsJsonArray().isEmpty() || parsed.getAsJsonArray().size()>13)
            throw new IllegalArgumentException("EXPECTED_DECISION_OBJECT");
        var steps=parsed.getAsJsonArray();
        for(var el:steps)if(!el.isJsonObject()||!el.getAsJsonObject().keySet().equals(Set.of("tool","args")))
            throw new IllegalArgumentException("EXPECTED_TOOL_STEP");
        var first=steps.remove(0).getAsJsonObject();
        if(!steps.isEmpty())first.add("then",steps);
        return first;
    }
    static void normalize(String tool,JsonObject args){
        if(tool.equals("world.act") && args.has("op") && "mine".equals(Tools.string(args,"op",8)))args.addProperty("op","break");
        if(tool.equals("world.act") && !args.has("toolMode") && args.has("mode")
                && Set.of("auto","fortune","held","silk_touch").contains(Tools.string(args,"mode",16)))args.add("toolMode",args.remove("mode"));
    }
    static JsonArray chain(JsonObject reply,Tools tools){
        if(!reply.has("then"))return null;
        var rows=reply.getAsJsonArray("then");
        if(rows.size()>12)throw new IllegalArgumentException("CHAIN_LIMIT_12");
        for(var el:rows){
            var op=el.getAsJsonObject();
            String tool=Tools.string(op,"tool",64);
            if(!CHAINABLE.contains(tool)||!op.keySet().equals(Set.of("tool","args")))throw new IllegalArgumentException("UNSUPPORTED_CHAIN_STEP "+tool);
            var args=SkillBook.object(op,"args");
            normalize(tool,args);
            tools.validateShape(tool,args.keySet());
            if(tool.equals("world.act")){
                Tools.position(args,"pos");
                String action=Tools.string(args,"op",8);
                if(!Set.of("break","use","place").contains(action))throw new IllegalArgumentException("EXPECTED_USE_BREAK_PLACE");
                if(action.equals("place") && (!args.has("face")||!args.has("item")))throw new IllegalArgumentException("PLACE_REQUIRES_FACE_AND_ITEM");
            }
            if(tool.equals(ResourceGoal.TOOL))Tools.integer(args.get("target"),"target",1,256);
        }
        return rows.deepCopy();
    }
    static boolean destination(JsonObject spec,JsonObject args,String dim){
        return spec!=null&&spec.has("pos")&&spec.get("pos").equals(args.get("pos"))&&dim.equals(Warehouse.get(spec,"dimension",""));
    }
    static JsonObject missing(JsonObject spec,JsonObject delivery,ServerPlayer actor){
        var result=new JsonObject();
        for(var row:spec.getAsJsonObject("items").entrySet()){
            String key=row.getKey();
            int n=row.getValue().getAsInt();
            if(!spec.has("pos"))n-=Prospecting.carried(actor,BuiltInRegistries.ITEM.getValue(Identifier.parse(key)),key);
            else if(delivery!=null&&destination(spec,delivery,Warehouse.get(delivery,"dimension",""))){
                var totals=delivery.getAsJsonObject("deposited");
                if(totals.has(key))n-=totals.get(key).getAsInt();
            }
            if(n>0)result.addProperty(key,n);
        }
        return result;
    }
    static JsonObject nextDelivery(JsonObject goal,ServerPlayer actor){
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null||!spec.has("pos")||goal.has("deliveryBlocked")||goal.has("action")||goal.has("unreadUpdate")
                ||goal.has("transfer")||goal.has(QUEUE)||goal.has(ProspectBatch.FIELD))return null;
        var d=goal.getAsJsonObject(DeliveryProof.FIELD);
        if(d!=null&&(d.has("pendingPut")||d.has("verifiedBy")&&destination(spec,d,Warehouse.get(d,"dimension",""))))return null;
        var missing=missing(spec,d,actor);
        if(missing.isEmpty())return null;
        for(var e:missing.entrySet()){
            int have=Prospecting.carried(actor,BuiltInRegistries.ITEM.getValue(Identifier.parse(e.getKey())),e.getKey());
            if(have<e.getValue().getAsInt())return null;
        }
        var args=new JsonObject();args.add("pos",spec.get("pos"));
        var op=new JsonObject();op.add("args",args);
        if(!destination(spec,args,WorldAccess.dimension(actor.level()))||Tools.position(spec,"pos").distSqr(actor.blockPosition())>144){
            op.addProperty("tool","route.go");args.add("dimension",spec.get("dimension"));
        }else{
            var e=missing.entrySet().iterator().next();
            op.addProperty("tool","inventory.put");args.addProperty("item",e.getKey());args.add("amount",e.getValue());
        }
        return op;
    }
    static void verify(JsonObject goal,ServerPlayer actor){
        if(goal.has(QUEUE))throw new IllegalArgumentException("CHAIN_NOT_FINISHED");
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null)return;
        var d=goal.getAsJsonObject(DeliveryProof.FIELD);
        var missing=missing(spec,d,actor);
        if(!missing.isEmpty())throw new IllegalArgumentException("OBJECTIVE_REMAINING "+missing);
        if(spec.has("pos")&&(d==null||!d.has("verifiedBy")))throw new IllegalArgumentException("EXPECTED_CURRENT_DELIVERY_EVIDENCE");
    }
    // A changed tool set or a new working face reopens the corresponding option.
    private static String approach(String tool,JsonObject args,ServerPlayer actor,boolean equipment){
        String dimension=WorldAccess.dimension(actor.level());
        if(equipment){
            var gear=new TreeSet<String>();
            for(var stack:actor.getInventory().getNonEquipmentItems())if(stack.isDamageableItem())
                gear.add(WorldAccess.item(stack)+stack.getEnchantments());
            return dimension+"|"+tool+"|"+args.get("block")+"|"+args.get("item")+"|"+args.get("drop")+"|"+gear.hashCode();
        }
        return dimension+"|"+actor.blockPosition().asLong()+"|"+tool+"|"+args.get("pos")+"|"+args.get("op")+"|"+args.get("block");
    }
    static void rememberFailure(JsonObject goal,JsonObject call,Work.Receipt result,ServerPlayer actor){
        String tool=call.get("tool").getAsString();
        boolean equipment=Set.of("mine.prospect",ResourceGoal.TOOL).contains(tool);
        boolean stance=tool.equals("world.act") && result.code().equals("NO_INTERACTION_STANCE");
        if(!stance && !(equipment && Set.of("SILK_TOUCH_TOOL_UNAVAILABLE","SHEARS_TOOL_UNAVAILABLE",
                "LEAF_HARVEST_TOOL_UNAVAILABLE","NO_SUITABLE_TOOL").contains(result.code())))return;
        var failed=goal.getAsJsonObject("failedApproaches");
        if(failed==null)goal.add("failedApproaches",failed=new JsonObject());
        String key=approach(tool,call.getAsJsonObject("args"),actor,equipment);
        failed.add(key,AICraft.JSON.toJsonTree(Map.of("code",result.code(),"until",actor.level().getGameTime()+(equipment?2400:200))));
        if(failed.size()>8)failed.remove(failed.keySet().iterator().next());
    }
    static void avoidFailed(JsonObject goal,String tool,JsonObject args,ServerPlayer actor){
        var failed=goal.getAsJsonObject("failedApproaches");
        if(failed==null||!Set.of("world.act","mine.prospect",ResourceGoal.TOOL).contains(tool))return;
        var constraint=failed.getAsJsonObject(approach(tool,args,actor,!tool.equals("world.act")));
        if(constraint!=null && actor.level().getGameTime()<constraint.get("until").getAsLong())
            throw new IllegalArgumentException("CHANGE_APPROACH "+constraint.get("code").getAsString()+
                    " 普通掉落请用 resource.gather，矿石本体需换工具，站位失败请改路线。");
    }
    static void count(JsonObject goal,String key,long n){
        var stats=goal.getAsJsonObject("metrics");
        if(stats==null)goal.add("metrics",stats=new JsonObject());
        stats.addProperty(key,n+(stats.has(key)?stats.get(key).getAsLong():0));
    }
}
