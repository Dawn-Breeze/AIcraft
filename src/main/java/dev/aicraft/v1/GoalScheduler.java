package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** Independent stage goals may be reordered. Ordered dependencies stay inside a stage. */
final class GoalScheduler {
    static final String PENDING="pendingGoals", ACTIVE="executingGoal", RESULTS="stageResults";
    private static final List<String> PRIORITIES=List.of("required","support","optional");
    // Track decisions since a real milestone. Movement, restocking and tool changes do not reset it.
    static long metric(JsonObject g,String name){
        var m=g.getAsJsonObject("metrics");
        return m!=null&&m.has(name)?m.get(name).getAsLong():0;
    }
    static void advanceRoot(JsonObject g){
        g.addProperty("lastRootRequest",metric(g,"requests"));
        g.remove("recoveryCycles");
    }
    static long drift(JsonObject g){
        long at=g.has("lastRootRequest")?g.get("lastRootRequest").getAsLong():0;
        return Math.max(0,metric(g,"requests")-at);
    }
    static JsonObject focus(JsonObject g){
        var f=new JsonObject();
        f.addProperty("decisionsSinceMilestone",drift(g));
        if(g.has("remaining"))f.add("remaining",g.get("remaining"));
        if(g.has(ACTIVE))f.add("active",g.get(ACTIVE));
        if(drift(g)>=6)f.addProperty("next","优先推进原委托的下一项可验证结果，停止可选扩展。必要前置条件与应急处置仍可执行。");
        return f;
    }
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
        if(drift(goal)>=6){
            int before=sorted.size();
            sorted.removeIf(s->"optional".equals(Warehouse.get(s,"priority","")));
            if(sorted.isEmpty())throw new IllegalArgumentException("NEED_REQUIRED_OR_SUPPORT_STAGE");
            if(sorted.size()!=before)TaskPlan.count(goal,"optionalDeferred",before-sorted.size());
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
        stage.addProperty("initialEffects",metric(goal,"effects"));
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
        if(!goal.has(TaskPlan.FIELD)&&state.equals("verified")&&"required".equals(Warehouse.get(entry,"priority",""))
                &&entry.has("initialEffects")&&metric(goal,"effects")>entry.get("initialEffects").getAsLong())advanceRoot(goal);
        var outcomes=goal.getAsJsonArray(RESULTS);
        if(outcomes==null)goal.add(RESULTS,outcomes=new JsonArray());
        outcomes.add(entry);
        while(outcomes.size()>12)outcomes.remove(0);
        TaskPlan.count(goal,state.equals("verified")?"goalsMet":"goalsBlocked",1);
    }
}
