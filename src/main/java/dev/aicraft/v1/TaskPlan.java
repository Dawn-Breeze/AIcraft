package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/** The real goal and verified quantities survive planning rounds. Never repeat an unacknowledged write. */
final class TaskPlan {
    static final String FIELD="objective", QUEUE="nextOperations";
    private static final Set<String> CHAINABLE=Set.of("pack.organize","world.interact","world.fish","world.await","world.wait_block","world.excavate","pack.clean","build.place_on","facility.recover","body.status","pack.equip","world.use_item","world.entities","body.wait","world.traverse","inventory.move","body.set_spawn","inventory.inspect","pack.count","craft.plan","craft.execute",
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
            if(reply.has("steps")&&!reply.has("tool")&&!reply.has("stages")&&!reply.has("goals"))
                reply.add("stages",reply.remove("steps"));
            if(reply.has("stages") && !reply.has("tool") && !reply.has("then")){
                var steps=reply.remove("stages");
                if(!steps.isJsonArray() || steps.getAsJsonArray().isEmpty() || steps.getAsJsonArray().size()>13
                        || !Set.of("objective","checkpoint","planSummary","stage").containsAll(reply.keySet()))
                    throw new IllegalArgumentException("EXPECTED_1_TO_13_STAGES");
                var rows=steps.getAsJsonArray();
                // Accept grouped steps under either label only when the entire shape
                // is unambiguous. GoalScheduler validates each step and condition.
                if(rows.asList().stream().allMatch(e->e instanceof JsonObject o&&o.has("name")&&o.has("steps")&&!o.has("tool"))){
                    reply.add("goals",rows);
                    return reply;
                }
                var first=rows.remove(0).getAsJsonObject();
                if(!first.has("args")&&first.keySet().equals(Set.of("tool")))first.add("args",new JsonObject());
                if(!first.keySet().equals(Set.of("tool","args")) || !rows.isEmpty()&&!CHAINABLE.contains(Tools.string(first,"tool",64)))
                    throw new IllegalArgumentException("EXPECTED_EXECUTABLE_STAGE 首步仅含 tool 和 args，单独调用工具请直接返回顶层 tool 和 args");
                reply.add("tool",first.get("tool"));
                reply.add("args",first.get("args"));
                if(!rows.isEmpty())reply.add("then",rows);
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
        boolean maySkip=false;
        for(var el:rows){
            var op=el.getAsJsonObject();
            if(maySkip&&op.has("posFrom"))throw new IllegalArgumentException("POSITION_REQUIRES_UNCONDITIONAL_PREVIOUS_STEP");
            maySkip=op.has("unless")||op.has("ifMissing");
            String tool=Tools.string(op,"tool",64);
            if(!CHAINABLE.contains(tool)||!Set.of("tool","args","ifMissing","repeat","posFrom","unless").containsAll(op.keySet()))throw new IllegalArgumentException("UNSUPPORTED_CHAIN_STEP "+tool);
            var args=SkillBook.object(op,"args");
            if(op.has("unless"))new LocalCycle.Condition(SkillBook.object(op,"unless"),null);
            if(op.has("ifMissing")){
                var condition=new JsonObject();condition.add("targets",op.get("ifMissing"));
                CraftBatch.requested(condition);
            }
            if(op.has("repeat")){
                Tools.integer(op.get("repeat"),"repeat",1,8);
                if(!op.has("ifMissing")||!Set.of("resource.gather","items.obtain","craft.execute","world.sweep").contains(tool))
                    throw new IllegalArgumentException("REPEAT_REQUIRES_FINAL_COUNT_AND_IF_MISSING");
            }
            if(op.has("posFrom")){
                if(!Set.of("world.goto","world.block","route.go").contains(tool)||args.has("pos")
                        ||!Tools.string(op,"posFrom",96).matches("[a-zA-Z0-9_/]+"))throw new IllegalArgumentException("EXPECTED_PREVIOUS_POSITION_PATH");
                var fields=new HashSet<>(args.keySet());fields.add("pos");
                tools.validateShape(tool,fields);continue;
            }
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
    /** Resolve references only against verified results in this task. Never derive a write target. */
    static JsonObject resolveNext(JsonObject goal,JsonArray queue,ServerPlayer actor,Journal journal,int revision){
        while(!queue.isEmpty()){
            var source=queue.remove(0).getAsJsonObject();
            if(source.has("unless")&&new LocalCycle.Condition(SkillBook.object(source,"unless"),null).met(actor)){
                count(goal,"conditionsSkipped",1);continue;
            }
            if(source.has("ifMissing")){
                var condition=new JsonObject();condition.add("targets",source.get("ifMissing"));
                var needed=CraftBatch.requested(condition);
                var pack=actor.getInventory();
                for(int i=0;i<36;i++){
                    var stack=pack.getItem(i);
                    if(CraftBatch.usable(stack))needed.computeIfPresent(WorldAccess.item(stack),(k,n)->n<=stack.getCount()?null:n-stack.getCount());
                }
                if(needed.isEmpty()){count(goal,"conditionsSkipped",1);continue;}
            }
            var op=source.deepCopy();
            op.remove("unless");op.remove("ifMissing");op.remove("repeat");
            if(source.has("posFrom")){
                var last=goal.getAsJsonObject("lastResult");
                // A verified observation may guide movement without proving task completion.
                // The model-facing summary can omit coordinates, so use the full local receipt.
                var row=last==null||!last.has("job")?null:journal.receipt(last.get("job").getAsString());
                var data=row==null?null:row.getAsJsonObject("data");
                var death=goal.getAsJsonObject("lastDeath");
                if(data==null||!goal.get("id").equals(data.get("tracked"))||data.has("returnFor")
                        ||!data.has("intentRevision")||data.get("intentRevision").getAsInt()!=revision
                        ||death!=null&&death.has("sequence")&&row.get("seq").getAsLong()<=death.get("sequence").getAsLong()
                        ||!WorldAccess.dimension(actor.level()).equals(Warehouse.get(data,"dimension",""))
                        ||!"verified".equals(Warehouse.get(data.getAsJsonObject("receipt"),"state","")))
                    throw new IllegalArgumentException("NO_CURRENT_RESULT_POSITION");
                JsonElement ref=data.getAsJsonObject("receipt").get("evidence");
                for(String part:op.remove("posFrom").getAsString().split("/")){
                    if(ref instanceof JsonObject object)ref=object.get(part);
                    else if(ref instanceof JsonArray list && part.matches("[0-9]{1,4}") && Integer.parseInt(part)<list.size())
                        ref=list.get(Integer.parseInt(part));
                    else throw new IllegalArgumentException("RESULT_PATH_UNAVAILABLE");
                }
                if(!(ref instanceof JsonArray values)||values.size()!=3)throw new IllegalArgumentException("EXPECTED_RESULT_POSITION");
                op.getAsJsonObject("args").add("pos",values.deepCopy());
                Tools.position(op.getAsJsonObject("args"),"pos");
            }
            if(source.has("repeat")&&source.get("repeat").getAsInt()>1){
                source.addProperty("repeat",source.get("repeat").getAsInt()-1);
                queue.asList().add(0,source);
            }
            return op;
        }
        return null;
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
        return dimension+"|"+actor.blockPosition().asLong()+"|stance|"+tool+"|"+args.get("pos")+"|"+args.get("face")+"|"+args.get("item");
    }
    static void rememberFailure(JsonObject goal,JsonObject call,Work.Receipt result,ServerPlayer actor){
        String tool=call.get("tool").getAsString();
        boolean equipment=Set.of("mine.prospect",ResourceGoal.TOOL).contains(tool);
        String cause=result.code();
        if(cause.equals("BREAK_INCOMPLETE")){
            var failed=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject().getAsJsonArray("failed");
            if(failed!=null&&!failed.isEmpty())cause=Warehouse.get(failed.get(0).getAsJsonObject(),"state",cause);
        }
        boolean stance=call.getAsJsonObject("args").has("pos")&&Set.of("world.interact","world.act","world.goto").contains(tool) && Set.of("NO_INTERACTION_STANCE","NO_ROUTE").contains(cause);
        if(!stance && !(equipment && Set.of("SILK_TOUCH_TOOL_UNAVAILABLE","SHEARS_TOOL_UNAVAILABLE",
                "LEAF_HARVEST_TOOL_UNAVAILABLE","NO_SUITABLE_TOOL").contains(result.code())))return;
        var failed=goal.getAsJsonObject("failedApproaches");
        if(failed==null)goal.add("failedApproaches",failed=new JsonObject());
        String key=approach(tool,call.getAsJsonObject("args"),actor,equipment);
        failed.add(key,AICraft.JSON.toJsonTree(Map.of("code",cause,"until",actor.level().getGameTime()+(equipment?2400:400))));
        if(failed.size()>8)failed.remove(failed.keySet().iterator().next());
    }
    static void avoidFailed(JsonObject goal,String tool,JsonObject args,ServerPlayer actor){
        var failed=goal.getAsJsonObject("failedApproaches");
        if(failed==null||!Set.of("world.act","world.interact","world.goto","mine.prospect",ResourceGoal.TOOL).contains(tool))return;
        if(tool.equals("world.interact")&&!args.has("pos"))return;
        if(tool.equals("world.goto")&&!"touch".equals(Warehouse.get(args,"mode","feet")))return;
        var constraint=failed.getAsJsonObject(approach(tool,args,actor,Set.of("mine.prospect",ResourceGoal.TOOL).contains(tool)));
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
