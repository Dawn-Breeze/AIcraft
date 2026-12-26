package dev.aicraft.v1;

import com.google.gson.JsonObject;

public final class PlanningWatchChecks {
    private PlanningWatchChecks() {
    }

    public static void main(String[] args) {
        resumedWindowKeepsEvidenceButAllowsNewWork();
        verifiedSourceAndTechnicalRetryLimits();
        progressGrantsKnownRegionAllowanceOnce();
        progressRejectsNonProgressCalls();
        rejectsChurnAndFailedWork();
        resumeUsesNoProgressRemainingSchedule();
        recoveryRequiresActiveProjectAndPriorAllowance();
        recoveryRejectsBlockers();
        recoveryCanOnlySucceedOnceAndLeavesFourRounds();
        stageAdvancedClearsStalled();
        JsonObject g = goal(100);
        PlanningWatch.stalled(g);
        for (int i=1;i<=4;i++){
            requests(g,114+6*i);
            assertInt(14+6*i-6*Math.min(3,i),observe(g,knownExcavation("0,64,0","0,64,"+i)),"bounded distinct works");
        }
        requests(g,138);
        assertTrue(PlanningWatch.tryRecovery(g),"recovery once");
        requests(g,142);
        assertInt(20,observe(g,knownExcavation("0,64,0","0,65,6")),"recovery cannot grant itself extensions");
        assertFalse(PlanningWatch.tryRecovery(g.deepCopy()),"no second recovery after reload");
        GoalScheduler.advanceRoot(g);
        assertInt(0,PlanningWatch.stalled(g),"root advance resets");
        requests(g,162);
        assertInt(20,PlanningWatch.stalled(g),"no stale credits");
        assertFalse(PlanningWatch.tryRecovery(g),"no stale recovery");
    }

    private static void resumedWindowKeepsEvidenceButAllowsNewWork(){
        var g=goal(100);
        PlanningWatch.stalled(g);
        for(int i=1;i<=3;i++){
            requests(g,100+6*i);
            observe(g,knownExcavation("0,64,0","0,64,"+i));
        }
        requests(g,138);
        g.addProperty("pauseCode","NO_PROGRESS");
        assertInt(12,resumeRemaining(g),"fresh allowance on explicit resume");
        requests(g,150);
        assertInt(20,observe(g,knownExcavation("0,64,0","0,64,3")),"no duplicate from old window");
        assertInt(14,observe(g,knownExcavation("0,64,0","0,64,4")),"new passage after three old grants");
        assertInt(14,PlanningWatch.stalled(g.deepCopy()),"reload preserves allowance");
        assertInt(1,TaskPlan.value(PlanningWatch.diagnostics(g),"grants"),"window independent of history");
    }

    private static void verifiedSourceAndTechnicalRetryLimits(){
        var g=goal(100);
        PlanningWatch.stalled(g);
        requests(g,120);
        var c=knownExcavation("0,80,0","4,65,4");
        var at=com.google.gson.JsonParser.parseString("[6,65,4]");
        c.addProperty("activity","arrivals");
        c.getAsJsonObject("args").add("bucketSource",at);
        var evidence=c.getAsJsonObject("receipt").getAsJsonObject("evidence");
        evidence.addProperty("excavated",0);
        evidence.addProperty("sourceInReach",true);
        evidence.add("bucketSource",at);
        assertInt(14,observe(g,c),"verified reachable source via reused passage");
        requests(g,121);
        c.addProperty("tool","world.interact");
        c.addProperty("activity","changes");
        var last=new JsonObject();
        last.add("affected",at);
        var delta=new JsonObject();
        delta.addProperty("minecraft:bucket",-1);
        delta.addProperty("minecraft:lava_bucket",1);
        last.add("inventoryDelta",delta);
        c.getAsJsonObject("receipt").add("evidence",new JsonObject());
        c.getAsJsonObject("receipt").getAsJsonObject("evidence").add("last",last);
        assertInt(9,observe(g,c),"bucket from the verified contact");
        requests(g,122);
        assertInt(10,observe(g,c),"same receipt cannot renew allowance");
        PlanningWatch.retry(g,"decision");
        assertInt(10,PlanningWatch.stalled(g),"strategy failures still count");
        PlanningWatch.retry(g,"format");
        requests(g,123);
        PlanningWatch.retry(g,"format");
        assertInt(10,PlanningWatch.stalled(g),"one correction per window");
        for(int i=124;i<=128;i++){requests(g,i);PlanningWatch.retry(g,"connection");}
        assertInt(13,PlanningWatch.stalled(g),"bounded technical retry credit");
    }

    private static void progressGrantsKnownRegionAllowanceOnce() {
        JsonObject goal = goal(100);
        assertInt(0, PlanningWatch.stalled(goal), "fresh stalled count");

        requests(goal, 120);
        JsonObject firstCall = knownExcavation("0,64,0", "0,64,1");
        assertInt(14, observe(goal, firstCall),
                "known excavation grants six rounds of allowance");
        assertInt(14, observe(goal, firstCall),
                "repeating the same location must not grant more allowance");

        requests(goal, 121);
        assertInt(15, observe(goal, knownExcavation("0,64,0", "0,64,1")),
                "same location remains deduplicated after requests advance");

        requests(goal, 126);
        assertInt(20, observe(goal, firstCall),
                "total allowance is capped at six rounds");
    }

    private static void progressRejectsNonProgressCalls() {
        JsonObject noEffect = knownExcavation("1,64,0", "1,64,1");
        noEffect.addProperty("effect", false);
        assertNoAllowance(noEffect, "effect=false");

        JsonObject protectedGoal=goal(100);
        protectedGoal.add("uncertainWrite",new JsonObject());
        PlanningWatch.stalled(protectedGoal);
        requests(protectedGoal,120);
        assertInt(20,observe(protectedGoal,knownExcavation("1,64,0","1,64,1")),"uncertain write");

        JsonObject returnFor = knownExcavation("1,64,0", "1,64,1");
        returnFor.addProperty("returnFor", "home");
        assertNoAllowance(returnFor, "returnFor");
    }

    private static void rejectsChurnAndFailedWork() {
        JsonObject call=knownExcavation("0,64,0","0,64,1");
        var r=call.getAsJsonObject("receipt");
        r.addProperty("state","partial");
        assertNoAllowance(call,"partial excavation");
        r.addProperty("state","verified");
        call.addProperty("feetAfter","0,64,0");
        assertNoAllowance(call,"stationary excavation");
        call.addProperty("tool","inventory.put");
        r.add("evidence",com.google.gson.JsonParser.parseString("{\"moved\":5}"));
        assertNoAllowance(call,"inventory churn");
        call.addProperty("tool","build.place_on");
        r.add("evidence",com.google.gson.JsonParser.parseString("{\"target\":[1,64,1],\"before\":\"air\",\"after\":\"stone\"}"));
        call.getAsJsonObject("args").addProperty("temporary",true);
        assertNoAllowance(call,"temporary work");
        call.getAsJsonObject("args").remove("temporary");
        JsonObject goal=goal(100);
        PlanningWatch.stalled(goal);
        requests(goal,120);
        assertInt(14,observe(goal,call),"real placement");
        requests(goal,121);
        assertInt(15,observe(goal,call),"repeat placement");
        call.addProperty("tool","craft.execute");
        r.add("evidence",com.google.gson.JsonParser.parseString("{\"produced\":{\"minecraft:oak_planks\":12}}"));
        assertInt(9,observe(goal,call),"confirmed production");
        assertInt(9,observe(goal,knownExcavation("0,64,0","0,64,1")),"one grant per request");
    }

    private static void resumeUsesNoProgressRemainingSchedule() {
        JsonObject goal = goal(100);
        PlanningWatch.stalled(goal);
        goal.addProperty("pauseCode", "NO_PROGRESS");

        assertInt(12, resumeRemaining(goal), "first NO_PROGRESS resume");
        assertInt(6, resumeRemaining(goal), "second NO_PROGRESS resume");
        assertInt(4, resumeRemaining(goal), "third NO_PROGRESS resume");
        assertInt(4, resumeRemaining(goal), "later NO_PROGRESS resumes");
    }

    private static void recoveryRequiresActiveProjectAndPriorAllowance() {
        JsonObject cold = goal(100);
        PlanningWatch.stalled(cold);
        requests(cold,120);
        cold.add("cacheWindow",com.google.gson.JsonParser.parseString("[[0,50000],[0,50000],[0,50000],[0,50000]]"));
        assertInt(17,observe(cold,knownExcavation("0,64,0","0,64,1")),"cold prompt cost");
        requests(cold,123);
        assertFalse(PlanningWatch.tryRecovery(cold),"cold prompt cannot auto retry");
        JsonObject early = goal(100);
        PlanningWatch.stalled(early);
        requests(early,101);
        assertInt(0,observe(early,knownExcavation("0,64,0","0,64,1")),"no negative turns");
        requests(early,121);
        assertInt(20,PlanningWatch.stalled(early),"no banking");
        assertFalse(PlanningWatch.tryRecovery(early),"stale progress cannot auto retry");
        JsonObject inactive = recoveryReadyGoal();
        inactive.addProperty("state", "paused");
        assertFalse(PlanningWatch.tryRecovery(inactive), "inactive state must reject recovery");

        JsonObject noProject = recoveryReadyGoal();
        noProject.remove(ProjectPlan.FIELD);
        assertFalse(PlanningWatch.tryRecovery(noProject), "missing project must reject recovery");

        JsonObject noAllowance = goal(100);
        PlanningWatch.stalled(noAllowance);
        requests(noAllowance, 120);
        JsonObject rejected = knownExcavation("2,64,0", "2,64,1");
        rejected.addProperty("effect", false);
        assertInt(20, observe(noAllowance, rejected),
                "prepare stalled goal without allowance");
        assertFalse(PlanningWatch.tryRecovery(noAllowance),
                "recovery requires a prior progress allowance");
    }

    private static void recoveryRejectsBlockers() {
        String[] blockers = {
                "manualPause", "queuePaused", "action", "uncertainWrite", "transfer", "cancelRequested"
        };
        for (String blocker : blockers) {
            JsonObject goal = recoveryReadyGoal();
            addBlocker(goal, blocker);
            assertFalse(PlanningWatch.tryRecovery(goal), blocker + " must reject recovery");
        }
    }

    private static void recoveryCanOnlySucceedOnceAndLeavesFourRounds() {
        JsonObject goal = recoveryReadyGoal();
        assertTrue(PlanningWatch.tryRecovery(goal), "recovery should succeed");
        assertFalse(PlanningWatch.tryRecovery(goal), "second recovery attempt must be rejected");

        JsonObject neutral = knownExcavation("3,64,0", "3,64,1");
        neutral.addProperty("effect", false);
        assertInt(16, observe(goal, neutral),
                "successful recovery leaves four of twenty rounds");
    }

    private static void stageAdvancedClearsStalled() {
        JsonObject goal = goal(100);
        PlanningWatch.stalled(goal);
        requests(goal, 120);
        JsonObject rejected = knownExcavation("4,64,0", "4,64,1");
        rejected.addProperty("effect", false);
        assertInt(20, observe(goal, rejected), "goal should be stalled before advancing");

        PlanningWatch.stageAdvanced(goal);
        assertInt(0, PlanningWatch.stalled(goal), "stageAdvanced must clear stalled");
    }

    private static JsonObject recoveryReadyGoal() {
        JsonObject goal = goal(100);
        PlanningWatch.stalled(goal);
        requests(goal, 126);
        assertInt(20, observe(goal, knownExcavation("0,64,0", "0,64,1")),
                "prepare recovery-ready stalled goal");
        return goal;
    }

    private static void assertNoAllowance(JsonObject call, String reason) {
        JsonObject goal = goal(100);
        PlanningWatch.stalled(goal);
        requests(goal, 120);
        assertInt(20, observe(goal, call), reason + " must not grant allowance");
    }

    private static JsonObject goal(int requests) {
        JsonObject goal = new JsonObject();
        goal.addProperty("state", "active");
        JsonObject metrics = new JsonObject();
        metrics.addProperty("requests", requests);
        goal.add("metrics", metrics);
        goal.add(ProjectPlan.FIELD, new JsonObject());
        return goal;
    }

    private static JsonObject knownExcavation(String feetBefore, String feetAfter) {
        JsonObject call = new JsonObject();
        call.addProperty("dimension", "overworld");
        call.addProperty("feetBefore", feetBefore);
        call.addProperty("feetAfter", feetAfter);
        call.add("args", new JsonObject());
        call.addProperty("job", "world.excavate");
        call.addProperty("effect", true);
        call.addProperty("activity", "changes");
        call.addProperty("tool", "world.excavate");

        JsonObject receipt = new JsonObject();
        receipt.addProperty("state", "verified");
        JsonObject evidence = new JsonObject();
        evidence.addProperty("excavated", 9);
        receipt.add("evidence", evidence);
        call.add("receipt", receipt);
        return call;
    }

    private static void addBlocker(JsonObject goal, String blocker) {
        if ("action".equals(blocker)) {
            JsonObject action = new JsonObject();
            action.addProperty("id", "pending");
            goal.add(blocker, action);
        } else if ("transfer".equals(blocker)) {
            JsonObject transfer = new JsonObject();
            transfer.addProperty("target", "home");
            goal.add(blocker, transfer);
        } else {
            goal.addProperty(blocker, true);
        }
    }

    private static int observe(JsonObject goal, JsonObject call) {
        PlanningWatch.progress(goal,call);
        return PlanningWatch.stalled(goal);
    }

    private static int resumeRemaining(JsonObject goal) {
        PlanningWatch.resume(goal);
        return 20 - PlanningWatch.stalled(goal);
    }

    private static void requests(JsonObject goal, int count) {
        goal.getAsJsonObject("metrics").addProperty("requests", count);
    }

    private static void assertTrue(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message + ": expected true");
        }
    }

    private static void assertFalse(boolean value, String message) {
        if (value) {
            throw new AssertionError(message + ": expected false");
        }
    }

    private static void assertInt(int expected, int actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected " + expected + " but was " + actual);
        }
    }
}
