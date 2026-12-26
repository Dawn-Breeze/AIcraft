package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/** The real goal and verified quantities survive planning rounds. Never repeat an unacknowledged write. */
final class TaskPlan {
    static final String FIELD="objective", QUEUE="nextOperations";
    private static final Set<String> CHAINABLE=Set.of("pack.portable_inventory","pack.portable_move","pack.organize","world.interact","world.fish","world.await","world.wait_block","world.excavate","world.cast_obsidian","pack.clean","build.place_on","facility.recover","body.status","pack.equip","world.use_item","world.entities","body.wait","world.traverse","inventory.move","body.set_spawn","inventory.inspect","pack.count","craft.plan","craft.execute",
            "inventory.put","inventory.take","world.goto","world.lava_survey","world.collect","world.find","world.block","route.go",
            ResourceGoal.TOOL,"world.act","world.sweep","mine.prospect","logistics.fetch","machine.withdraw","machine.deposit","machine.feed","inventory.wait_processing","inventory.wait_item","trade.buy","items.obtain");
    static JsonObject declaration(JsonObject decision,JsonObject goal,ServerPlayer actor){
        if(!decision.has(FIELD))return null;
        var spec=SkillBook.object(decision,FIELD);
        if(!Set.of("items","dimension","pos","produce","recipePrefix","machine","zone","unit","condition","stableTicks","defeat","atDimension").containsAll(spec.keySet()))throw new IllegalArgumentException("UNKNOWN_OBJECTIVE_FIELD");
        var items=spec.has("items")?SkillBook.object(spec,"items"):new JsonObject();
        if(items.isEmpty()&&!spec.has("condition")&&!spec.has("recipePrefix")&&!spec.has("defeat")&&!spec.has("atDimension")||items.size()>32)throw new IllegalArgumentException("EXPECTED_OBJECTIVE_ITEMS");
        var clean=new JsonObject();
        if(spec.has("defeat")){
            String type=Tools.optionalId(spec,"defeat");
            if(!BuiltInRegistries.ENTITY_TYPE.containsKey(Identifier.parse(type)))throw new IllegalArgumentException("UNKNOWN_ENTITY_TYPE");
            clean.addProperty("defeat",type);
        }
        if(spec.has("atDimension")){
            String dim=Tools.optionalId(spec,"atDimension");
            if(MachineFiles.level(actor.level().getServer(),dim)==null)throw new IllegalArgumentException("INVALID_OBJECTIVE_DIMENSION");
            clean.addProperty("atDimension",dim);
        }
        var normalized=new JsonObject();
        for(var row:items.entrySet()){
            var id=Identifier.tryParse(row.getKey());
            if(id==null||!BuiltInRegistries.ITEM.containsKey(id)||normalized.has(id.toString())||id.toString().equals("minecraft:air"))
                throw new IllegalArgumentException("INVALID_OBJECTIVE_ITEM");
            normalized.addProperty(id.toString(),Tools.integer(row.getValue(),"amount",1,100000));
        }
        if(goal.has("referencedProducts")){
            if(!spec.has("pos")&&!spec.has("machine"))throw new IllegalArgumentException("EXPECTED_PRODUCT_DESTINATION");
            var actual=goal.getAsJsonObject("referencedProducts");
            if(!actual.equals(normalized))throw new IllegalArgumentException("EXPECTED_ACTUAL_PRODUCT_BATCH "+actual);
        }
        if(spec.has("produce")&&Tools.bool(spec,"produce"))clean.addProperty("produce",true);
        if(spec.has("recipePrefix")){
            var prefix=Tools.optionalId(spec,"recipePrefix");
            if(!prefix.endsWith("_")||prefix.endsWith(":_"))throw new IllegalArgumentException("EXPECTED_RECIPE_FAMILY_PREFIX");
            var members=family(actor,prefix);
            for(var id:members)if(!normalized.has(id))normalized.addProperty(id,1);
            if(normalized.size()>32)throw new IllegalArgumentException("OBJECTIVE_SCOPE_TOO_LARGE");
            clean.addProperty("recipePrefix",prefix);
            clean.add("scopeMembers",AICraft.JSON.toJsonTree(members));
        }
        if(spec.has("condition")){
            var condition=SkillBook.object(spec,"condition").deepCopy();
            if(condition.has("pos")&&!condition.has("dimension"))condition.addProperty("dimension",WorldAccess.dimension(actor.level()));
            new LocalCycle.Condition(condition,null);
            clean.add("condition",condition);
            clean.addProperty("stableTicks",spec.has("stableTicks")?Tools.integer(spec.get("stableTicks"),"stableTicks",1,120000):1);
        }else if(spec.has("stableTicks"))throw new IllegalArgumentException("EXPECTED_CONDITION");
        if(spec.has("machine")){
            if(spec.has("pos")||spec.has("dimension"))throw new IllegalArgumentException("AMBIGUOUS_DESTINATION");
            clean.addProperty("machine",Tools.string(spec,"machine",80));
            clean.addProperty("zone",Tools.string(spec,"zone",128));
            var unit=Warehouse.get(spec,"unit","item");
            if(!Set.of("item","full_box").contains(unit)||unit.equals("full_box")&&clean.has("produce"))
                throw new IllegalArgumentException("INVALID_OBJECTIVE_UNIT");
            clean.addProperty("unit",unit);
        }else if(spec.has("zone")||spec.has("unit")||spec.has("dimension")&&!spec.has("pos"))throw new IllegalArgumentException("EXPECTED_OBJECTIVE_DESTINATION");
        if(normalized.isEmpty()&&(spec.has("pos")||spec.has("machine")||clean.has("produce")))throw new IllegalArgumentException("EXPECTED_OBJECTIVE_ITEMS");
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
    private static SortedSet<String> family(ServerPlayer actor,String prefix){
        var members=new TreeSet<String>();
        for(String item:new BatchRecipes(actor).recipes.keySet())if(item.startsWith(prefix))members.add(item);
        if(members.isEmpty())throw new IllegalArgumentException("OBJECTIVE_SCOPE_UNKNOWN");
        return members;
    }
    static boolean productionOrder(JsonObject goal){
        String request=Warehouse.get(goal,"instruction","").strip();
        if(goal.has("referencedProducts")||goal.has("learning")&&goal.get("learning").getAsBoolean())return false;
        return request.matches("(?is).*(制作|合成(?!器|台|表)|做出|做一批|\\bcraft\\b).*")
                &&!request.matches("(?is).*(如何|怎么|配方|查询|能否|能不能|是否|\\?).*");
    }
    static JsonObject productionTargets(JsonObject goal,RobotBody body,JsonObject args){
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null||!spec.has("produce"))return args;
        if(!args.has("targets")){
            String id=Tools.optionalId(args,"output");
            if(id==null||!spec.getAsJsonObject("items").has(id))return args;
            int left=value(spec.getAsJsonObject("items"),id)-value(goal.getAsJsonObject("produced"),id);
            if(left<=0)throw new IllegalArgumentException("PRODUCTION_ALREADY_RECORDED");
            var adjusted=args.deepCopy();
            adjusted.addProperty("amount",Math.min(left,Tools.integer(args.get("amount"),"amount",1,65536)));
            return adjusted;
        }
        var targets=CraftBatch.requested(args);
        var held=CraftBatch.stock(body,true);
        var requested=spec.getAsJsonObject("items");
        var produced=goal.getAsJsonObject("produced");
        targets.replaceAll((id,n)->{
            if(!requested.has(id))return n;
            int left=Math.max(0,value(requested,id)-value(produced,id));
            // A production task may begin with old stock. Never consume it as proof.
            if(left==0)return 0;
            if(held.getOrDefault(id,0)>=256)throw new IllegalArgumentException("USE_SINGLE_OUTPUT_FOR_PRODUCTION");
            return Math.min(256,held.getOrDefault(id,0)+Math.min(left,n));
        });
        targets.values().removeIf(n->n==0);
        if(targets.isEmpty())throw new IllegalArgumentException("PRODUCTION_ALREADY_RECORDED");
        var effective=args.deepCopy();effective.add("targets",AICraft.JSON.toJsonTree(targets));
        return effective;
    }
    static boolean wholeFamily(JsonObject goal){
        return productionOrder(goal)&&Warehouse.get(goal,"instruction","").matches("(?is).*(所有(?!的?(材料|原料|库存|物资))|全套|全部种类|每一种|每种|全系列|\\ball\\b).*");
    }
    static void record(JsonObject goal,JsonObject call,int revision){
        if(!call.has("intentRevision")||call.get("intentRevision").getAsInt()!=revision)return;
        DeliveryStage.credit(goal,call);
        if(call.has("produced")||Set.of("machine.feed","machine.deposit").contains(Warehouse.get(call,"tool",""))){
            var jobs=goal.getAsJsonArray("creditedJobs");
            if(jobs==null)goal.add("creditedJobs",jobs=new JsonArray());
            if(jobs.contains(call.get("job")))return;
            jobs.add(call.get("job"));
        }
        if(call.has("produced")){
            var totals=goal.getAsJsonObject("produced");
            if(totals==null)goal.add("produced",totals=new JsonObject());
            for(var e:call.getAsJsonObject("produced").entrySet())
                totals.addProperty(e.getKey(),value(totals,e.getKey())+e.getValue().getAsInt());
        }
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null||!spec.has("machine")||!Set.of("machine.feed","machine.deposit").contains(Warehouse.get(call,"tool","")))return;
        var receipt=call.getAsJsonObject("receipt");
        if(!receipt.get("evidence").isJsonObject())return;
        var ev=receipt.getAsJsonObject("evidence");
        if(!spec.get("machine").equals(ev.get("machine"))||!spec.get("zone").equals(ev.get("zone"))
                ||!ev.has("delivered")||!ev.has("item")||!ev.has("revision"))return;
        if(!ev.get("revision").equals(goal.get("machineRevision"))
                ||"full_box".equals(Warehouse.get(spec,"unit","item"))!="盒".equals(Warehouse.get(ev,"unit","")))return;
        int n=ev.get("delivered").getAsInt();
        if(n<=0)return;
        if(!"verified".equals(Warehouse.get(receipt,"state",""))&&!"machine.feed".equals(Warehouse.get(call,"tool",""))){
            goal.add("uncertainWrite",Journal.compact(call));return;
        }
        var amounts=goal.getAsJsonObject("machineReceived");
        if(amounts==null)goal.add("machineReceived",amounts=new JsonObject());
        if(ev.has("byItem")){
            for(var e:ev.getAsJsonObject("byItem").entrySet())
                amounts.addProperty(e.getKey(),value(amounts,e.getKey())+e.getValue().getAsInt());
        }else{
            String item=ev.get("item").getAsString();
            amounts.addProperty(item,value(amounts,item)+n);
        }
        goal.add("machineRevision",ev.get("revision"));
    }
    static int value(JsonObject counts,String key){return counts==null||!counts.has(key)?0:counts.get(key).getAsInt();}
    static void sample(JsonObject goal,ServerPlayer actor){
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null)return;
        int revision=goal.has("updates")?goal.getAsJsonArray("updates").size():0;
        if(spec.has("atDimension")&&spec.get("atDimension").getAsString().equals(WorldAccess.dimension(actor.level()))
                &&(!goal.has("dimensionReachedRevision")||goal.get("dimensionReachedRevision").getAsInt()!=revision)){
            goal.addProperty("dimensionReachedRevision",revision);GoalScheduler.advanceRoot(goal);
        }
        if(!spec.has("condition"))return;
        long now=actor.level().getGameTime();
        if(!new LocalCycle.Condition(spec.getAsJsonObject("condition"),null).met(actor)){
            goal.remove("conditionSince");goal.remove("conditionTick");return;
        }
        long last=goal.has("conditionTick")?goal.get("conditionTick").getAsLong():Long.MIN_VALUE;
        if(last!=now&&last!=now-1)goal.addProperty("conditionSince",now);
        goal.addProperty("conditionTick",now);
        int stableTicks=spec.has("stableTicks")?spec.get("stableTicks").getAsInt():1;
        if(goal.has("conditionSince")&&now-goal.get("conditionSince").getAsLong()+1>=stableTicks
                &&(!goal.has("conditionReachedRevision")||goal.get("conditionReachedRevision").getAsInt()!=revision)){
            goal.addProperty("conditionReachedRevision",revision);GoalScheduler.advanceRoot(goal);
        }
    }
    static JsonObject decision(String response){
        String text=response.strip();
        if(text.startsWith("```") && text.endsWith("```") && text.contains("\n")
                && Set.of("```","```json").contains(text.substring(0,text.indexOf('\n')).strip().toLowerCase(Locale.ROOT)))
            text=text.substring(text.indexOf('\n')+1,text.length()-3).strip();
        var parsed=JsonParser.parseString(text);
        if(parsed.isJsonObject()){
            var reply=parsed.getAsJsonObject();
            if(reply.has("tools")){
                if(reply.has("tool")||reply.has("steps")||reply.has("stages")||reply.has("then")||reply.has("goals"))
                    throw new IllegalArgumentException("AMBIGUOUS_ACTION 使用一个 tool 和 args 或 stages");
                reply.add("stages",reply.remove("tools"));
            }
            if(reply.has("steps")&&!reply.has("tool")&&!reply.has("stages")&&!reply.has("goals"))
                reply.add("stages",reply.remove("steps"));
            if(reply.has("stages") && !reply.has("tool") && !reply.has("then")){
                var steps=reply.remove("stages");
                if(!steps.isJsonArray() || steps.getAsJsonArray().isEmpty() || steps.getAsJsonArray().size()>13
                        || !Set.of("objective","objectiveScope","checkpoint","planSummary","stage",ProjectPlan.FIELD).containsAll(reply.keySet()))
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
            if(!reply.has("tool") && (reply.has("args")||reply.has("then")||reply.has("action")||reply.has("actions")
                    ||reply.has("tool_calls")||reply.has("function")||reply.has("call")))
                throw new IllegalArgumentException("EXPECTED_TOOL_AND_ARGS 未执行，请使用顶层 tool 和 args");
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
        if(tool.equals("pack.clean"))Tools.integer(args.get("amount"),"amount",1,64);
        if(tool.equals("world.cast_obsidian")&&args.has("prepareShell"))Tools.bool(args,"prepareShell");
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
                boolean take=tool.equals("world.interact")&&"bucketSource".equals(Warehouse.get(op,"posFrom",""))
                        &&args.keySet().equals(Set.of("item"))&&"minecraft:bucket".equals(Warehouse.get(args,"item",""));
                if((!take&&!Set.of("world.goto","world.block","route.go").contains(tool))||args.has("pos")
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
            if(tool.equals(ResourceGoal.TOOL)){
                int total=Tools.integer(args.get("target"),"target",1,256);
                String item=Tools.optionalId(args,"item");
                if(op.get("ifMissing") instanceof JsonObject required && item!=null && required.has(item)
                        && required.get(item).getAsInt()!=total)
                    throw new IllegalArgumentException("GATHER_TARGET_MUST_MATCH_IF_MISSING "+item);
            }
        }
        return rows.deepCopy();
    }
    /** Resolve references only against verified results in this task. Only a verified excavation may supply a fresh source to an explicit empty-bucket step. */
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
                var storage=PortableStorage.of(pack);
                if(storage!=null)needed.entrySet().removeIf(e->storage.countIn(actor,PortableStorage.Pocket.SHULKER,
                        s->CraftBatch.usable(s)&&WorldAccess.item(s).equals(e.getKey()))>=e.getValue());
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
                if("world.interact".equals(Warehouse.get(op,"tool",""))){
                    var args=op.getAsJsonObject("args");
                    if(!"world.excavate".equals(Warehouse.get(data,"tool",""))||!data.getAsJsonObject("args").has("bucketSource")
                            || !"bucketSource".equals(Warehouse.get(op,"posFrom","")) || !args.keySet().equals(Set.of("item"))
                            || !"minecraft:bucket".equals(Warehouse.get(args,"item",""))
                            || !(ref instanceof JsonObject ev)|| !new JsonPrimitive(true).equals(ev.get("sourceInReach")))
                        throw new IllegalArgumentException("NO_VERIFIED_SOURCE_CONTACT");
                    var pos=Tools.position(ev,"bucketSource");
                    var state=WorldAccess.state(actor.level(),pos);
                    var requested=Tools.position(data.getAsJsonObject("args"),"bucketSource");
                    if((!requested.equals(pos)&&!new JsonPrimitive(true).equals(data.getAsJsonObject("args").get("alternateSources")))
                            ||state==null || !state.getFluidState().isSource()
                            ||!WorldAccess.id(state).equals(Warehouse.get(ev,"sourceBlock",""))
                            ||!ev.has("stance") || !actor.blockPosition().equals(Tools.position(ev,"stance"))
                            || !SafeExcavation.safeStanding(actor.level(),actor,actor.blockPosition())
                            || PlayerUse.sourceContact(actor,pos,actor.getEyePosition())==null)
                        throw new IllegalArgumentException("SOURCE_CONTACT_CHANGED");
                    args.addProperty("block",WorldAccess.id(state));
                }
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
    static JsonObject missing(JsonObject goal,ServerPlayer actor){
        var spec=goal.getAsJsonObject(FIELD);
        var delivery=goal.getAsJsonObject(DeliveryProof.FIELD);
        var result=new JsonObject();
        for(var row:spec.getAsJsonObject("items").entrySet()){
            String key=row.getKey();
            int n=row.getValue().getAsInt();
            if(spec.has("machine"))n-=value(goal.getAsJsonObject("machineReceived"),key);
            else if(!spec.has("pos")&&spec.has("produce"))n=0;
            else if(!spec.has("pos"))n-=Prospecting.carried(actor,BuiltInRegistries.ITEM.getValue(Identifier.parse(key)),key);
            else if(delivery!=null&&destination(spec,delivery,Warehouse.get(delivery,"dimension",""))){
                var totals=delivery.getAsJsonObject("deposited");
                if(totals.has(key))n-=totals.get(key).getAsInt();
            }
            if(spec.has("produce"))n=Math.max(n,row.getValue().getAsInt()-value(goal.getAsJsonObject("produced"),key));
            if(n>0)result.addProperty(key,n);
        }
        return result;
    }
    static JsonObject nextDelivery(JsonObject goal,ServerPlayer actor){
        var spec=goal.getAsJsonObject(FIELD);
        if(spec==null||!spec.has("pos")||goal.has("deliveryBlocked")||goal.has("action")||goal.has("unreadUpdate")
                ||goal.has("transfer")||goal.has(QUEUE)||goal.has(ProspectBatch.FIELD))return null;
        var d=goal.getAsJsonObject(DeliveryProof.FIELD);
        if(spec.has("produce"))for(var e:spec.getAsJsonObject("items").entrySet())
            if(value(goal.getAsJsonObject("produced"),e.getKey())<e.getValue().getAsInt())return null;
        if(d!=null&&(d.has("pendingPut")||d.has("verifiedBy")&&destination(spec,d,Warehouse.get(d,"dimension",""))))return null;
        var missing=missing(goal,actor);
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
    static void verifyOutcome(JsonObject goal,JsonObject spec,String dimension){
        if(spec.has("atDimension")&&!spec.get("atDimension").getAsString().equals(dimension))
            throw new IllegalArgumentException("OBJECTIVE_DIMENSION_PENDING");
        if(spec.has("defeat")){
            var proof=goal.getAsJsonObject("defeatProof");
            if(proof==null||!spec.get("defeat").equals(proof.get("type"))||!goal.get("id").equals(proof.get("task"))
                    ||!proof.has("revision")||proof.get("revision").getAsInt()!=goal.getAsJsonArray("updates").size())
                throw new IllegalArgumentException("OBJECTIVE_DEFEAT_PENDING 需要本人击败目标的服务端死亡事件");
        }
    }
    static void verify(JsonObject goal,ServerPlayer actor){
        if(goal.has(QUEUE))throw new IllegalArgumentException("CHAIN_NOT_FINISHED");
        var stages=goal.getAsJsonObject("unmetStages");
        if(stages!=null)for(var stage:stages.entrySet()){
            var required=stage.getValue().getAsJsonObject();
            if(!required.has("until")||!new LocalCycle.Condition(required.getAsJsonObject("until"),null).met(actor))
                throw new IllegalArgumentException("REQUIRED_STAGE_PENDING "+stage.getKey());
        }
        var spec=goal.getAsJsonObject(FIELD);
        if(goal.has("referencedProducts")&&spec==null)throw new IllegalArgumentException("EXPECTED_ACTUAL_PRODUCT_BATCH");
        if(wholeFamily(goal)&&(spec==null||!spec.has("recipePrefix")))
            throw new IllegalArgumentException("OBJECTIVE_SCOPE_UNKNOWN 先核对配方系列，再声明完整范围");
        if(productionOrder(goal)&&(spec==null||!spec.has("produce")))
            throw new IllegalArgumentException("PRODUCTION_OBJECTIVE_REQUIRED");
        if(spec==null)return;
        verifyOutcome(goal,spec,WorldAccess.dimension(actor.level()));
        if(spec.has("recipePrefix")&&!spec.get("scopeMembers").equals(AICraft.JSON.toJsonTree(family(actor,spec.get("recipePrefix").getAsString()))))
            throw new IllegalArgumentException("OBJECTIVE_SCOPE_CHANGED");
        if(spec.has("condition")){
            sample(goal,actor);
            if(!goal.has("conditionSince")||actor.level().getGameTime()-goal.get("conditionSince").getAsLong()+1<spec.get("stableTicks").getAsInt())
                throw new IllegalArgumentException("OBJECTIVE_CONDITION_PENDING");
        }
        var d=goal.getAsJsonObject(DeliveryProof.FIELD);
        var missing=missing(goal,actor);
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
    private static String operation(String tool,JsonObject args){
        return switch(tool){
            case "inventory.put" -> "put";
            case "inventory.move" -> args.has("fromPack")&&Tools.bool(args,"fromPack")?"put":"take";
            case "inventory.take" -> "take";
            case "inventory.inspect" -> "read";
            case "world.act","world.interact","build.place_on" -> Warehouse.get(args,"op",tool.equals("build.place_on")?"place":"use");
            case "world.goto" -> "touch".equals(Warehouse.get(args,"mode","feet"))?"use":"travel";
            default -> "travel";
        };
    }
    private static long terrain(ServerPlayer actor,net.minecraft.core.BlockPos target){
        var world=actor.level();
        long hash=Double.doubleToLongBits(actor.blockInteractionRange())^Double.doubleToLongBits(actor.entityInteractionRange());
        for(var p:net.minecraft.core.BlockPos.betweenClosed(target.offset(-5,-6,-5),target.offset(5,5,5))){
            var state=WorldAccess.state(world,p);
            hash=31*hash+(state==null?0:state.hashCode());
            hash=31*hash+(MachineAccess.path(world,p)?1:0);
        }
        return hash;
    }
    private static String sharedKey(String dim,JsonObject args,String operation){
        return dim+"|target|"+args.get("pos")+"|"+operation;
    }
    static void rememberBinFailure(JsonObject goal,JsonObject call,ServerPlayer actor,JsonObject evidence,String cause){
        if(!Set.of("NO_INTERACTION_STANCE","INTERACTION_SCAN_INCOMPLETE").contains(cause))return;
        if(!evidence.has("target")||!evidence.has("stances")||!evidence.get("target").isJsonArray())return;
        var attempts=goal.getAsJsonObject("failedApproaches");
        if(attempts==null)goal.add("failedApproaches",attempts=new JsonObject());
        var args=new JsonObject();args.add("pos",evidence.get("target"));
        String dim=Warehouse.get(evidence,"dimension","");
        if(!dim.equals(WorldAccess.dimension(actor.level())))return;
        var row=new JsonObject();
        for(String key:List.of("entity","target","dimension","stances"))if(evidence.has(key))row.add(key,evidence.get(key));
        row.addProperty("code",cause);
        row.add("job",call.get("job"));
        row.addProperty("until",actor.level().getGameTime()+(cause.equals("NO_INTERACTION_STANCE")?400:40));
        row.addProperty("terrain",terrain(actor,Tools.position(args,"pos")));
        attempts.add(sharedKey(dim,args,"bin"),row);
        if(attempts.size()>16)attempts.remove(attempts.keySet().iterator().next());
    }
    static net.minecraft.core.BlockPos supportFor(String tool,JsonObject args){
        var pos=Tools.position(args,"pos");
        if(tool.equals("world.act")&&"place".equals(Warehouse.get(args,"op",""))&&args.has("face"))
            return pos.relative(RedstoneSkills.face(args).getOpposite());
        return pos.below();
    }
    private static int moldState(ServerPlayer actor,JsonObject args){
        var center=Tools.position(args,"pos");
        int hash=1;
        for(var p:net.minecraft.core.BlockPos.betweenClosed(center.offset(-1,-1,-1),center.offset(1,1,1)))
            hash=31*hash+String.valueOf(WorldAccess.state(actor.level(),p)).hashCode();
        return hash;
    }
    static void rememberFailure(JsonObject goal,JsonObject call,Work.Receipt result,ServerPlayer actor){
        String tool=call.get("tool").getAsString();
        boolean equipment=Set.of("mine.prospect",ResourceGoal.TOOL).contains(tool);
        String cause=result.code();
        if(cause.equals("BREAK_INCOMPLETE")){
            var failed=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject().getAsJsonArray("failed");
            if(failed!=null&&!failed.isEmpty())cause=Warehouse.get(failed.get(0).getAsJsonObject(),"state",cause);
        }
        var args=call.getAsJsonObject("args");
        boolean mold=tool.equals("world.cast_obsidian") && (cause.startsWith("CAST_SHELL_")||cause.equals("UNSAFE_CAST_SHELL")||cause.equals("CAST_NO_ANCHOR"));
        boolean route=Set.of("route.go","travel.go","world.goto").contains(tool) && Set.of("NO_REACHABLE_ROUTE","NO_ROUTE","WATER_ESCAPE").contains(cause);
        if((mold||route)&&args.has("pos") && WorldAccess.dimension(actor.level()).equals(Warehouse.get(call,"dimension",""))){
            var failed=goal.getAsJsonObject("failedApproaches");
            if(failed==null)goal.add("failedApproaches",failed=new JsonObject());
            var key=WorldAccess.dimension(actor.level())+"|retry|"+TaskActivity.key(tool,args);
            var pos=Tools.position(args,"pos");
            var row=new JsonObject();
            row.addProperty("code",cause);row.add("pos",args.get("pos"));
            row.addProperty("until",actor.level().getGameTime()+(mold?2400:200));
            if(mold){
                row.addProperty("mold",moldState(actor,args));
                if(AICraft.JSON.toJsonTree(result.evidence()) instanceof JsonObject ev){
                    for(String k:List.of("problem","shellGaps"))if(ev.has(k))row.add(k,ev.get(k));
                }
            }else{
                row.add("origin",AICraft.JSON.toJsonTree(WorldAccess.coords(actor.blockPosition())));
                row.addProperty("target",String.valueOf(WorldAccess.state(actor.level(),pos)));
            }
            failed.add(key,row);
            if(failed.size()>16)failed.remove(failed.keySet().iterator().next());
        }
        // Suppress only the same stale request. New args or a changed block reopen it.
        if(args.has("pos")&&Set.of("world.act","world.interact","build.place_on","world.goto").contains(tool)
                &&Set.of("PLACE_SUPPORT_IS_AIR","TARGET_IS_AIR","TARGET_CHANGED","PLACE_TARGET_NOT_REPLACEABLE","TARGET_HAS_NO_SUPPORT").contains(cause)
                &&WorldAccess.dimension(actor.level()).equals(Warehouse.get(call,"dimension",""))){
            var pos=Tools.position(args,"pos");
            var state=WorldAccess.state(actor.level(),pos);
            if(state!=null){
                var failed=goal.getAsJsonObject("failedApproaches");
                if(failed==null)goal.add("failedApproaches",failed=new JsonObject());
                String key=WorldAccess.dimension(actor.level())+"|stale|"+TaskActivity.key(tool,args);
                failed.add(key,AICraft.JSON.toJsonTree(Map.of("code",cause,"block",state.toString(),
                        "support",String.valueOf(WorldAccess.state(actor.level(),supportFor(tool,args))),
                        "until",actor.level().getGameTime()+300)));
                if(failed.size()>16)failed.remove(failed.keySet().iterator().next());
            }
        }
        if(Set.of("machine.feed","machine.deposit","machine.withdraw").contains(tool)){
            var detail=AICraft.JSON.toJsonTree(result.evidence());
            for(int depth=0;depth<4&&detail instanceof JsonObject row;depth++){
                if(row.has("target")&&row.get("target").isJsonArray()){rememberBinFailure(goal,call,actor,row,cause);break;}
                if(!(row.get("cause") instanceof JsonObject child))break;
                cause=Warehouse.get(child,"code",cause);
                detail=child.get("evidence");
            }
        }
        if(args.has("pos")&&Set.of("MACHINE_ZONE_FORBIDDEN","NO_INTERACTION_STANCE","UNSAFE_FINAL_STANCE").contains(cause)){
            String op=operation(tool,args);
            var dim=Warehouse.get(args,"dimension",Warehouse.get(call,"dimension",""));
            if(dim.equals(WorldAccess.dimension(actor.level()))){
                var failed=goal.getAsJsonObject("failedApproaches");
                if(failed==null)goal.add("failedApproaches",failed=new JsonObject());
                var pos=Tools.position(args,"pos");
                boolean permission=cause.equals("MACHINE_ZONE_FORBIDDEN");
                if(!permission||!MachineAccess.permitted(actor.level(),pos,op)){
                    var key=sharedKey(dim,args,op);
                    failed.add(key,AICraft.JSON.toJsonTree(Map.of("code",cause,"scope",permission?"permission":"stance",
                            "operation",op,"pos",args.get("pos"),"job",call.get("job"),"face",Warehouse.get(args,"face",""),
                            "terrain",permission?0:terrain(actor,pos),"until",actor.level().getGameTime()+400)));
                    if(failed.size()>16)failed.remove(failed.keySet().iterator().next());
                    return;
                }
            }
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
        if("world.act".equals(tool)&&"break".equals(Warehouse.get(args,"op",""))&&args.has("pos")){
            var pos=Tools.position(args,"pos");
            var state=WorldAccess.state(actor.level(),pos);
            if(state!=null&&state.isAir())throw new IllegalArgumentException("TARGET_IS_AIR "+pos.toShortString()+" 现场已为空气，按现状核对目标和掉落物");
        }
        var failed=goal.getAsJsonObject("failedApproaches");
        if(failed==null)return;
        if(args.has("pos")&&Set.of("world.cast_obsidian","route.go","travel.go","world.goto").contains(tool)){
            String key=WorldAccess.dimension(actor.level())+"|retry|"+TaskActivity.key(tool,args);
            if(failed.get(key) instanceof JsonObject row && args.get("pos").equals(row.get("pos"))){
                boolean mold=row.has("mold");
                if(actor.level().getGameTime()<row.get("until").getAsLong() && (mold ? moldState(actor,args)==row.get("mold").getAsInt()
                        : actor.blockPosition().distSqr(Tools.position(row,"origin"))<=4 && String.valueOf(WorldAccess.state(actor.level(),Tools.position(args,"pos"))).equals(Warehouse.get(row,"target",""))))
                    throw new IllegalArgumentException("CHANGE_APPROACH "+Warehouse.get(row,"code","")+(mold?" 检查围挡缺口与支撑，先补全或换址":" 换安全中间落点或路线"));
                failed.remove(key);
            }
        }
        if(args.has("pos")&&Set.of("world.goto","route.go","travel.go","world.act","world.interact","build.place_on",
                "inventory.put","inventory.move","inventory.take","inventory.inspect").contains(tool)){
            String dim=Warehouse.get(args,"dimension",WorldAccess.dimension(actor.level()));
            String op=operation(tool,args);
            String staleKey=dim+"|stale|"+TaskActivity.key(tool,args);
            var stale=failed.getAsJsonObject(staleKey);
            if(stale!=null&&dim.equals(WorldAccess.dimension(actor.level()))){
                var pos=Tools.position(args,"pos");
                var state=WorldAccess.state(actor.level(),pos);
                if(actor.level().getGameTime()<stale.get("until").getAsLong()&&state!=null
                        &&state.toString().equals(Warehouse.get(stale,"block",""))
                        &&String.valueOf(WorldAccess.state(actor.level(),supportFor(tool,args))).equals(Warehouse.get(stale,"support","")))
                    throw new IllegalArgumentException("CHANGE_APPROACH "+Warehouse.get(stale,"code","")+" 当前 "+state+"，核对目标与支撑后更换操作");
                failed.remove(staleKey);
            }
            if(Set.of("world.goto","route.go","travel.go").contains(tool)){
                var bin=failed.getAsJsonObject(sharedKey(dim,args,"bin"));
                if(bin!=null&&bin.get("until").getAsLong()>actor.level().getGameTime()&&dim.equals(WorldAccess.dimension(actor.level()))){
                    var p=Tools.position(args,"pos");
                    var entity=bin.has("entity")?actor.level().getEntityInAnyDimension(UUID.fromString(bin.get("entity").getAsString())):null;
                    if((!bin.has("entity")||entity!=null&&entity.level()==actor.level()&&entity.blockPosition().equals(p))
                            &&bin.get("terrain").getAsLong()==terrain(actor,p))
                        throw new IllegalArgumentException("CHANGE_APPROACH "+Warehouse.get(bin,"code","")+" 先复查机器入口和可操作站位");
                }
            }
            var target=goal.getAsJsonObject(FIELD);
            if(target==null||!target.has("pos"))target=goal.getAsJsonObject(DeliveryProof.FIELD);
            if(op.equals("travel")&&destination(target,args,dim))op="put";
            String key=sharedKey(dim,args,op);
            var known=failed.getAsJsonObject(key);
            if(known!=null){
                var world=MachineFiles.level(actor.level().getServer(),dim);
                var p=Tools.position(args,"pos");
                boolean permission="permission".equals(Warehouse.get(known,"scope",""));
                boolean expired=actor.level().getGameTime()>=known.get("until").getAsLong();
                boolean changed=world!=null&&world.isLoaded(p)&&(permission?MachineAccess.permitted(world,p,op):
                        actor.level()==world&&known.get("terrain").getAsLong()!=terrain(actor,p));
                if(expired||changed)failed.remove(key);
                else if(permission||Warehouse.get(known,"face","").equals(Warehouse.get(args,"face","")))
                    throw new IllegalArgumentException("CHANGE_APPROACH "+Warehouse.get(known,"code","")+" 请先改变目标权限或交互条件");
            }
        }
        if(!Set.of("world.act","world.interact","world.goto","mine.prospect",ResourceGoal.TOOL).contains(tool))return;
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
