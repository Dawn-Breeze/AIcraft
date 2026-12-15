package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** Independent stage goals may be reordered. Ordered dependencies stay inside a stage. */
final class GoalScheduler {
    static final String PENDING="pendingGoals", ACTIVE="executingGoal", RESULTS="stageResults";
    private static final List<String> PRIORITIES=List.of("required","support","optional");
    static void schedule(JsonObject goal,JsonObject reply,Tools tools){
        if(goal.has("action")||goal.has("uncertainWrite")||goal.has("transfer")||goal.has(TaskPlan.QUEUE)
                ||goal.has(PENDING)||goal.has(ACTIVE)||goal.get("learning").getAsBoolean()
                ||!Set.of("goals","planSummary","checkpoint").containsAll(reply.keySet()))
            throw new IllegalArgumentException("FINISH_OR_RECONCILE_CURRENT_GOAL");
        var input=reply.getAsJsonArray("goals");
        if(input.isEmpty()||input.size()>8)throw new IllegalArgumentException("EXPECTED_1_TO_8_GOALS");
        var sorted=new ArrayList<JsonObject>();
        for(var row:input){
            var spec=row.getAsJsonObject().deepCopy();
            Tools.string(spec,"name",120);
            if(!Set.of("name","priority","steps").containsAll(spec.keySet()))throw new IllegalArgumentException("GOAL_EXPECTS_NAME_PRIORITY_STEPS");
            String priority=Warehouse.get(spec,"priority","required");
            if(!PRIORITIES.contains(priority))throw new IllegalArgumentException("INVALID_GOAL_PRIORITY");
            spec.addProperty("priority",priority);
            var validation=new JsonObject();validation.add("then",spec.get("steps"));
            var ops=TaskPlan.chain(validation,tools);
            if(ops==null||ops.isEmpty()||ops.get(0).getAsJsonObject().has("posFrom"))throw new IllegalArgumentException("GOAL_NEEDS_INDEPENDENT_START");
            spec.add("steps",ops);sorted.add(spec);
        }
        sorted.sort(Comparator.comparingInt(s->PRIORITIES.indexOf(s.get("priority").getAsString())));
        var pending=new JsonArray();sorted.forEach(pending::add);
        goal.add(PENDING,pending);
        goal.remove("unreadUpdate");goal.remove("lastError");
        TaskPlan.count(goal,"goalsAccepted",pending.size());
    }
    static boolean open(JsonObject goal){return goal.has(PENDING)||goal.has(ACTIVE);}
    static void advance(JsonObject goal){
        if(goal.has(TaskPlan.QUEUE))return;
        if(goal.has(ACTIVE))end(goal,"verified","STEPS_MET",true);
        if(!goal.has(PENDING))return;
        var queue=goal.getAsJsonArray(PENDING);
        var stage=queue.remove(0).getAsJsonObject();
        if(queue.isEmpty())goal.remove(PENDING);
        goal.add(TaskPlan.QUEUE,stage.remove("steps"));
        goal.add(ACTIVE,stage);
        Progress.stage(goal,stage.get("name").getAsString());
    }
    static void failed(JsonObject goal,Work.Receipt result){
        if(!goal.has(ACTIVE))return;
        boolean safe=result.state().equals("blocked")&&!Set.of("EFFECT_UNCONFIRMED","TRANSFER_NOT_VERIFIED","BODY_CHANGED",
                "THREAT_PERSISTS","BODY_UNAVAILABLE").contains(result.code());
        end(goal,result.state(),result.code(),safe);
    }
    static void end(JsonObject goal,String state,String code,boolean keep){
        if(!keep)goal.remove(PENDING);
        if(!goal.has(ACTIVE))return;
        var entry=goal.remove(ACTIVE).getAsJsonObject();
        entry.addProperty("state",state);entry.addProperty("code",code);
        var outcomes=goal.getAsJsonArray(RESULTS);
        if(outcomes==null)goal.add(RESULTS,outcomes=new JsonArray());
        outcomes.add(entry);
        while(outcomes.size()>12)outcomes.remove(0);
        TaskPlan.count(goal,state.equals("verified")?"goalsMet":"goalsBlocked",1);
    }
}
