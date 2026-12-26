package dev.aicraft.v1;

import com.google.gson.*;

/** Counts paid planning turns independently of parsing success and action retries. */
final class PlanningWatch {
    static final String FIELD="planningWatch";
    private PlanningWatch(){}
    static void reset(JsonObject goal){
        goal.remove(FIELD);
        goal.remove("castReview");
        goal.remove("planningWarning");
    }
    static void notePause(JsonObject goal,net.minecraft.server.level.ServerPlayer actor){
        stalled(goal);
        var watch=goal.getAsJsonObject(FIELD);
        var feet=actor.blockPosition();
        var w=actor.level();
        var last=goal.getAsJsonObject("lastResult");
        String code=Warehouse.get(last!=null && last.get("receipt") instanceof JsonObject r?r:last,"code","");
        if(goal.get("lastError") instanceof JsonObject error)code=Warehouse.get(error,"reason",code);
        int scene=java.util.Objects.hash(WorldAccess.dimension(w),feet.getX()>>2,feet.getY()>>2,feet.getZ()>>2,
                Progress.inventory(actor),goal.has("updates")?goal.getAsJsonArray("updates").size():0,code);
        scene=31*scene+String.valueOf(WorldAccess.state(w,feet)).hashCode();
        for(var dir:net.minecraft.core.Direction.values())
            scene=31*scene+String.valueOf(WorldAccess.state(w,feet.relative(dir))).hashCode();
        if(!new JsonPrimitive(scene).equals(watch.get("pauseScene")))watch.remove("resumes");
        watch.addProperty("pauseScene",scene);
    }
    static void resume(JsonObject goal){
        if(!"NO_PROGRESS".equals(Warehouse.get(goal,"pauseCode","")))return;
        stalled(goal);
        var watch=goal.getAsJsonObject(FIELD);
        int count=watch.has("resumes")?watch.get("resumes").getAsInt()+1:1;
        watch.addProperty("resumes",Math.min(4,count));
        // Give a bounded observation/replan window. Keep previously visited positions.
        int budget=switch(count){case 1->12;case 2->6;default->4;};
        // A user restart opens a bounded window, not a new milestone. Keep deduplication across reloads.
        for(String key:java.util.List.of("bonus","grants","retryCredit","retryAt","formatCredit","supportAt",
                "supportTool","supportSeq","recoveryUsed","denied","readyForContact"))watch.remove(key);
        watch.addProperty("grants",0);
        watch.addProperty("at",GoalScheduler.metric(goal,"requests")-20+budget);
        goal.addProperty("planningWarning","恢复后先检查现场变化，避开已经失败的做法。");
    }
    // A migrated movement lock may have spent the remaining turns on impossible proof requests.
    // Only the one-time migration gets a small review window, never a milestone or a fresh budget.
    static void recoveredLegacyMotion(JsonObject goal){
        int used=stalled(goal);
        if(used>14){
            var watch=goal.getAsJsonObject(FIELD);
            watch.addProperty("at",GoalScheduler.metric(goal,"requests")-bonus(watch)-14);
        }
    }
    // Count every request for accounting. Only a bounded number of technical retries
    // can be excluded from a window, never an invalid strategic decision.
    static void retry(JsonObject goal,String category){
        var w=goal.getAsJsonObject(FIELD);
        if(w==null||w.has("recoveryUsed"))return;
        long request=GoalScheduler.metric(goal,"requests");
        if(w.has("retryAt")&&w.get("retryAt").getAsLong()==request)return;
        int credits=TaskPlan.value(w,"retryCredit");
        if(credits>=3 || turns(goal,w)==0)return;
        if("format".equals(category)){
            if(w.has("formatCredit"))return;
            w.addProperty("formatCredit",true);
        }else if(!"connection".equals(category))return;
        w.addProperty("retryAt",request);
        w.addProperty("retryCredit",credits+1);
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
        if(goal.has(ProjectPlan.FIELD)||goal.has("stageObjective")){
            // Local work can buy a bounded extension, never a project milestone.
            supportProgress(goal,watch,call);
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
            // Entering another region is not proof of an unmet stock requirement.
            if(goal.get("stageObjective") instanceof JsonObject stage&&stage.has("items")
                    &&TaskPlan.value(watch,"stageRemaining")>0)return;
            // Moving between candidate molds cannot reset a stalled production stage.
            if(goal.get("castReview") instanceof JsonObject review && review.get("attempts").getAsInt()>=2
                    && review.get("dimension").equals(support.get("dimension"))
                    && java.util.Objects.equals(review.get("intentRevision"),call.get("intentRevision"))
                    && call.has("gameTime") && call.get("gameTime").getAsLong()<review.get("until").getAsLong())return;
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

    private static void supportProgress(JsonObject goal,JsonObject watch,JsonObject call){
        if(goal.has("transfer")||watch.has("recoveryUsed"))return;
        boolean contact="world.excavate".equals(Warehouse.get(call,"tool","")) &&
                !call.get("feetBefore").equals(call.get("feetAfter")) && call.has("args") &&
                call.getAsJsonObject("args").has("bucketSource");
        if(!contact&&!"changes".equals(Warehouse.get(call,"activity","")))return;
        var receipt=call.getAsJsonObject("receipt");
        if(!"verified".equals(Warehouse.get(receipt,"state",""))||
                !(receipt.get("evidence") instanceof JsonObject ev))return;
        String tool=Warehouse.get(call,"tool","");
        String location=Warehouse.get(call,"dimension","")+"/"+Warehouse.get(call,"feetAfter","");
        String key;
        var step=TaskActivity.interaction(ev);
        String dim=Warehouse.get(call,"dimension","");
        boolean ready=contact&&new JsonPrimitive(true).equals(ev.get("sourceInReach"))&&ev.has("bucketSource");
        if(ready){
            // Adjacent cells of one pool share an allowance, even when the requested source changes.
            var source=Tools.position(ev,"bucketSource");
            key="contact/"+dim+"/"+(source.getX()>>4)+"/"+(source.getY()>>3)+"/"+(source.getZ()>>4);
            watch.addProperty("sourceTarget",dim+"/"+ev.get("bucketSource"));
        }
        else if(("world.interact".equals(tool)||"world.use_item".equals(tool))
                && step.get("inventoryDelta") instanceof JsonObject delta && TaskPlan.value(delta,"minecraft:bucket")<0
                && step.has("affected") && (dim+"/"+step.get("affected")).equals(Warehouse.get(watch,"sourceTarget",""))
                && (TaskPlan.value(delta,"minecraft:lava_bucket")>0 || TaskPlan.value(delta,"minecraft:water_bucket")>0)){
            watch.remove("sourceTarget");
            key="supply/"+(TaskPlan.value(delta,"minecraft:lava_bucket")>0?"lava":"water");
        }
        else if(TaskActivity.positive(ev,"excavated")&&!call.get("feetBefore").equals(call.get("feetAfter")))
            key="passage/"+location;
        else if(tool.equals("world.cast_obsidian") && ev.get("generated") instanceof JsonObject generated
                && "minecraft:obsidian".equals(Warehouse.get(generated,"block","")) && generated.has("pos"))
            key="cast/"+Warehouse.get(call,"dimension","")+"/"+generated.get("pos");
        else if(tool.equals("build.place_on") && call.get("args") instanceof JsonObject args
                && !new JsonPrimitive(true).equals(args.get("temporary")) && ev.has("target")
                && ev.has("before")&&ev.has("after")&&!ev.get("before").equals(ev.get("after")))
            key="build/"+Warehouse.get(call,"dimension","")+"/"+ev.get("target");
        else if(TaskActivity.positive(ev,"catchCount")||TaskActivity.positive(ev,"collected")
                || tool.equals("items.obtain") && ev.get("lastResult") instanceof JsonObject last
                && TaskActivity.positive(last,"increase")
                || tool.equals("craft.execute") && ev.get("produced") instanceof JsonObject gain
                && gain.keySet().stream().anyMatch(k->TaskActivity.positive(gain,k)))
            key="produce/"+tool;
        else return;
        var keys=watch.getAsJsonArray("supportKeys");
        if(keys==null)watch.add("supportKeys",keys=new JsonArray());
        var stamp=new JsonPrimitive(key);
        long now=GoalScheduler.metric(goal,"requests");
        int grants=watch.has("grants")?TaskPlan.value(watch,"grants"):Math.min(3,keys.size());
        String denied=keys.contains(stamp)?"DUPLICATE":grants>=3?"WINDOW_LIMIT":
                keys.size()>=128?"STAGE_LIMIT":watch.has("supportAt")&&watch.get("supportAt").getAsLong()==now?"SAME_TURN":null;
        if(denied!=null){watch.addProperty("denied",denied);return;}
        // Do not bank unused turns above a full window or spend more on cold contexts.
        int grant=Math.min(turns(goal,watch),coldContext(goal)?3:6);
        if(grant==0)return;
        keys.add(stamp);
        watch.remove("denied");
        watch.addProperty("grants",grants+1);
        watch.addProperty("readyForContact",ready);
        if(call.has("requestId"))watch.add("supportSeq",call.get("requestId"));
        else watch.remove("supportSeq");
        watch.addProperty("supportAt",now);
        watch.addProperty("bonus",bonus(watch)+grant);
        watch.addProperty("supportTool",tool);
    }
    private static boolean coldContext(JsonObject goal){
        return goal.get("cacheWindow") instanceof JsonArray w && w.size()>=4 && !CacheUsage.warm(goal);
    }
    private static int bonus(JsonObject watch){
        return watch.has("bonus")?watch.get("bonus").getAsInt():0;
    }
    // Called only on exhaustion of the ordinary planning window, never on a settlement failure.
    static boolean tryRecovery(JsonObject goal){
        if(!"active".equals(Warehouse.get(goal,"state",""))||!goal.has(ProjectPlan.FIELD)
                ||java.util.List.of("manualPause","queuePaused","action","uncertainWrite","transfer",
                "cancelRequested","resumeOnThreatClear","question","unreadUpdate","completionBlock","lastError")
                .stream().anyMatch(goal::has))return false;
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null||!recoveryIssue(goal,watch).isEmpty()||stalled(goal)<20)return false;
        watch.addProperty("recoveryUsed",true);
        watch.remove("bonus");
        watch.addProperty("at",GoalScheduler.metric(goal,"requests")-16-TaskPlan.value(watch,"retryCredit"));
        return true;
    }
    private static String recoveryIssue(JsonObject goal,JsonObject w){
        if(w.has("recoveryUsed"))return "ALREADY_USED";
        if(!w.has("supportAt"))return "NO_NEW_SUPPORT";
        if(bonus(w)==0)return "NO_ALLOWANCE";
        if(GoalScheduler.metric(goal,"requests")-w.get("supportAt").getAsLong()>12)return "STALE_SUPPORT";
        if(coldContext(goal))return "COLD_CONTEXT";
        return "";
    }
    static String pauseSummary(JsonObject goal){
        var d=diagnostics(goal);
        if(!d.has("stalled"))return "";
        return " 停滞 "+d.get("stalled")+"/20，本轮延期 "+TaskPlan.value(d,"grants")+" 次"
                +(d.has("stageRemaining")?"，阶段缺口 "+d.get("stageRemaining"):"")
                +(d.has("supportAge")?"，最近有效作业 "+Warehouse.get(d,"supportTool","")+" 距今 "+d.get("supportAge")+" 次请求":"")
                +(d.has("denied")?"，延期受限 "+Warehouse.get(d,"denied",""):"")+"。";
    }
    static JsonObject diagnostics(JsonObject goal){
        var out=new JsonObject();
        if(goal.get(FIELD) instanceof JsonObject w){
            for(String k:java.util.List.of("at","resumes","pauseScene","bonus","supportAt","supportTool","supportSeq","recoveryUsed",
                    "grants","denied","retryCredit","stageRemaining","readyForContact"))
                if(w.has(k))out.add(k,w.get(k));
            out.addProperty("stalled",turns(goal,w));
            if(turns(goal,w)>=20){
                var issue=recoveryIssue(goal,w);
                out.addProperty("recoveryGate",issue.isEmpty()?"CHECK_TASK_GUARDS":issue);
            }
            if(w.has("supportAt"))out.addProperty("supportAge",GoalScheduler.metric(goal,"requests")-w.get("supportAt").getAsLong());
            out.addProperty("remaining",Math.max(0,20-turns(goal,w)));
        }
        return out;
    }

    static void stageAdvanced(JsonObject goal){
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null)return;
        for(String k:java.util.List.of("resumes","bonus","supportAt","supportTool","supportKeys","recoveryUsed","retryCredit","retryAt","formatCredit","grants","denied","supportSeq","readyForContact","sourceTarget"))watch.remove(k);
        watch.addProperty("at",GoalScheduler.metric(goal,"requests"));
        goal.remove("planningWarning");
    }

    static void sampleStage(JsonObject goal,net.minecraft.server.level.ServerPlayer actor){
        var stage=goal.getAsJsonObject("stageObjective");
        var watch=goal.getAsJsonObject(FIELD);
        if(stage==null||watch==null||!stage.has("items"))return;
        var missing=ProjectPlan.missing(goal,actor);
        int remaining=missing.entrySet().stream().mapToInt(e->e.getValue().getAsInt()).sum();
        if(!stage.equals(watch.get("stageTarget"))){
            watch.add("stageTarget",stage.deepCopy());watch.addProperty("stageRemaining",remaining);
        }else if(remaining<watch.get("stageRemaining").getAsInt()){
            goal.remove("castReview");
            watch.addProperty("stageRemaining",remaining);
            if(goal.has(TaskPlan.FIELD))stageAdvanced(goal);
            else GoalScheduler.advanceRoot(goal);
        }
    }
    private static int turns(JsonObject goal,JsonObject watch){
        long baseline=Math.max(watch.get("at").getAsLong(),goal.has("lastRootRequest")?goal.get("lastRootRequest").getAsLong():0);
        return (int)Math.max(0,GoalScheduler.metric(goal,"requests")-baseline-bonus(watch)-TaskPlan.value(watch,"retryCredit"));
    }
    static int stalled(JsonObject goal){
        long now=GoalScheduler.metric(goal,"requests");
        var watch=goal.getAsJsonObject(FIELD);
        if(watch==null){
            goal.add(FIELD,watch=new JsonObject());
            watch.addProperty("at",now);
            watch.add("arrivals",new JsonArray());
        }
        int turns=turns(goal,watch);
        if(turns>=6)goal.addProperty("planningWarning",goal.has("uncertainWrite")||goal.has("action")
                ?"仅复核未决操作。不得重复执行，改写计划不能解除保护。"
                :(watch.has("recoveryUsed")?"已冷却复核。":"")+"本轮剩余"+Math.max(0,20-turns)+"次规划。优先补齐主线证据，换方法处理阻塞，勿重复查询。");
        else if(watch.has("resumes"))goal.addProperty("planningWarning","同一现场恢复后预算有限，请换方法或确认环境变化。");
        else goal.remove("planningWarning");
        return turns;
    }
}
