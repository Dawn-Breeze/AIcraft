package dev.aicraft.v1;

import com.google.gson.*;

/** Counts paid planning turns independently of parsing success and action retries. */
final class PlanningWatch {
    static final String FIELD="planningWatch";
    private PlanningWatch(){}
    static void reset(JsonObject goal){
        goal.remove(FIELD);
        goal.remove("planningWarning");
    }
    static void resume(JsonObject goal){
        if(!"NO_PROGRESS".equals(Warehouse.get(goal,"pauseCode","")))return;
        stalled(goal);
        var watch=goal.getAsJsonObject(FIELD);
        int count=watch.has("resumes")?watch.get("resumes").getAsInt()+1:1;
        watch.addProperty("resumes",Math.min(4,count));
        // Give a bounded observation/replan window. Keep previously visited positions.
        watch.addProperty("at",GoalScheduler.metric(goal,"requests")-20+Math.max(3,12/Math.min(4,count)));
        goal.addProperty("planningWarning","恢复后先检查现场变化，避开已经失败的做法。");
    }
    static boolean repeated(JsonObject g,String cause){
        var block=g.getAsJsonObject("completionBlock");
        long progress=GoalScheduler.metric(g,"milestones");
        if(block==null||!cause.equals(Warehouse.get(block,"cause",""))||block.get("progress").getAsLong()!=progress){
            block=new JsonObject();g.add("completionBlock",block);
            block.addProperty("cause",cause);block.addProperty("progress",progress);block.addProperty("count",0);
        }
        int count=block.get("count").getAsInt()+1;
        block.addProperty("count",count);
        return count>=3;
    }
    static void progress(JsonObject goal,JsonObject call){
        if(!call.get("effect").getAsBoolean()||goal.has("uncertainWrite")||call.has("returnFor"))return;
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null)return;
        if(goal.has(ProjectPlan.FIELD)){
            // A project can explore new regions without mistaking work inside an
            // already visited region or changes to incidental inventory for progress.
            var support=call.getAsJsonObject("robotSupport");
            if(support==null||!support.has("feet")||!support.has("dimension"))return;
            if(call.get("feetBefore").equals(call.get("feetAfter"))&&call.get("dimension").equals(support.get("dimension")))return;
            var pos=Tools.position(support,"feet");
            var region=new JsonPrimitive(support.get("dimension").getAsString()+"/"+(pos.getX()>>4)+","+(pos.getY()>>4)+","+(pos.getZ()>>4));
            var regions=watch.getAsJsonArray("regions");
            if(regions==null)watch.add("regions",regions=new JsonArray());
            if(regions.contains(region))return;
            regions.add(region);
            if(regions.size()>128)regions.remove(0);
            stageAdvanced(goal);
            return;
        }
        // Returning to the same few positions must not buy unlimited new turns.
        if("arrivals".equals(Warehouse.get(call,"activity",""))){
            var recent=watch.getAsJsonArray("arrivals");
            var location=new JsonPrimitive(call.get("dimension").getAsString()+"/"+call.get("feetAfter").getAsString());
            if(recent.contains(location))return;
            recent.add(location);
            if(recent.size()>16)recent.remove(0);
        }else if(!"changes".equals(Warehouse.get(call,"activity","")))return;
        stageAdvanced(goal);
    }

    static void stageAdvanced(JsonObject goal){
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null)return;
        watch.remove("resumes");watch.addProperty("at",GoalScheduler.metric(goal,"requests"));
        goal.remove("planningWarning");
    }

    static void sampleStage(JsonObject goal,net.minecraft.server.level.ServerPlayer actor){
        var stage=goal.getAsJsonObject("stageObjective");
        var watch=goal.getAsJsonObject(FIELD);
        if(stage==null||watch==null||!stage.has("items"))return;
        var stock=Progress.inventory(actor);
        var baseline=stage.getAsJsonObject("baseline");
        var produced=goal.getAsJsonObject("produced");
        int remaining=0;
        for(var entry:stage.getAsJsonObject("items").entrySet()){
            String id=entry.getKey();
            int actual=stage.has("produce")?Math.max(0,TaskPlan.value(produced,id)-TaskPlan.value(baseline,id)):stock.getOrDefault(id,0);
            remaining+=Math.max(0,entry.getValue().getAsInt()-actual);
        }
        if(!stage.equals(watch.get("stageTarget"))){
            watch.add("stageTarget",stage.deepCopy());watch.addProperty("stageRemaining",remaining);
        }else if(remaining<watch.get("stageRemaining").getAsInt()){
            watch.addProperty("stageRemaining",remaining);stageAdvanced(goal);
        }
    }
    static int stalled(JsonObject goal){
        long now=GoalScheduler.metric(goal,"requests");
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null){
            goal.add(FIELD,watch=new JsonObject());
            watch.addProperty("at",now);
            watch.add("arrivals",new JsonArray());
        }
        long baseline=Math.max(watch.get("at").getAsLong(),goal.has("lastRootRequest")?goal.get("lastRootRequest").getAsLong():0);
        int turns=(int)Math.max(0,now-baseline);
        if(turns>=6)goal.addProperty("planningWarning",goal.has("uncertainWrite")||goal.has("action")
                ?"仅复核未决操作。不得重复执行，改写计划不能解除保护。"
                :"连续规划未取得新进展。核对主线，执行可验证的下一步或用已有证据完成。");
        else goal.remove("planningWarning");
        return turns;
    }
}
