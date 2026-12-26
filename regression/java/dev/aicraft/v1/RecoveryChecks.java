package dev.aicraft.v1;

import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;

public final class RecoveryChecks {
    public static void main(String[] args) {
        var move=JsonParser.parseString("""
            {"job":"old","tool":"body.emergency","state":"interrupted","code":"WATER_ESCAPE",
             "args":{"op":"move","forward":1,"jump":true,"ticks":20}}
            """).getAsJsonObject();
        if(!EmergencyInput.motion(move))throw new AssertionError("lost interrupted movement");
        for(String op:java.util.List.of("left","right","unknown")){
            var write=move.deepCopy();write.getAsJsonObject("args").addProperty("op",op);
            if(EmergencyInput.motion(write))throw new AssertionError("unsafe movement classification: "+op);
        }
        for(String key:java.util.List.of("writeIntent","receipt")){
            var write=move.deepCopy();write.add(key,new com.google.gson.JsonObject());
            if(EmergencyInput.motion(write))throw new AssertionError("lost write proof: "+key);
        }
        var legacy=JsonParser.parseString("""
            {"metrics":{"requests":4398},"planningWatch":{"at":4380},"lastRootRequest":4034}
            """).getAsJsonObject();
        PlanningWatch.recoveredLegacyMotion(legacy);
        if(PlanningWatch.stalled(legacy)!=14 || GoalScheduler.metric(legacy,"milestones")!=0)
            throw new AssertionError("legacy migration budget");
        var placement=JsonParser.parseString("""
            {"op":"place","pos":[1,64,1],"face":"down"}
            """).getAsJsonObject();
        if(!TaskPlan.supportFor("world.act",placement).equals(new BlockPos(1,65,1)))throw new AssertionError("support above");
        placement.addProperty("face","north");
        if(!TaskPlan.supportFor("world.act",placement).equals(new BlockPos(1,64,2)))throw new AssertionError("support south");
        var clean=JsonParser.parseString("{\"amount\":78}").getAsJsonObject();
        try{TaskPlan.normalize("pack.clean",clean);throw new AssertionError("discard overflow");}
        catch(IllegalArgumentException expected){if(!expected.getMessage().contains("amount"))throw expected;}
        clean.addProperty("amount",64);TaskPlan.normalize("pack.clean",clean);
        var edge=new BlockPos(2,10,2);
        var shell=ObsidianCast.shell(edge);
        if(shell.size()!=9||!shell.containsKey(edge.below())||shell.containsKey(edge)||shell.containsKey(edge.above()))
            throw new AssertionError("cast shell geometry");
        if(!SafeExcavation.adjacentSupport(edge,edge.north())
                ||SafeExcavation.adjacentSupport(edge,edge.above())
                ||SafeExcavation.adjacentSupport(edge,edge)
                ||SafeExcavation.adjacentSupport(edge,edge.south().east())
                ||SafeExcavation.adjacentSupport(edge,edge.west(2)))throw new AssertionError("ledge geometry");
        var data=JsonParser.parseString("""
            {"tool":"world.excavate","receipt":{"state":"blocked","code":"EXCAVATION_NEEDS_SAFE_START",
             "evidence":{"checkpoint":[2,10,1],"supportBlock":[2,9,1],"footingIssue":"UNSAFE_SUPPORT",
                         "approachIssue":"RESUME_TIMEOUT","footingRetries":2}}}
            """).getAsJsonObject();
        var ev=data.getAsJsonObject("receipt").getAsJsonObject("evidence");
        if(!ev.equals(Journal.compact(data).get("evidence")))throw new AssertionError("lost recovery evidence");
        data.addProperty("tool","world.fish");
        ev=JsonParser.parseString("""
            {"inventoryIncrease":{"cod":2},"available":{"cod":0},"netChange":{"cod":-1}}
            """).getAsJsonObject();
        data.getAsJsonObject("receipt").add("evidence",ev);
        if(!ev.equals(Journal.compact(data).get("evidence")))throw new AssertionError("lost settlement");
        data.addProperty("tool","world.cast_obsidian");
        ev=JsonParser.parseString("""
            {"stage":"PREPARE","problem":{"pos":[1,63,1],"state":"air"},"shellGaps":[[1,63,1]],"shellPlaced":[[2,64,1]]}
            """).getAsJsonObject();
        data.getAsJsonObject("receipt").add("evidence",ev);
        if(!ev.equals(Journal.compact(data).get("evidence")))throw new AssertionError("lost mold evidence");
        var goal=JsonParser.parseString("""
            {"activityLog":[{"key":"take","code":"SOURCE_FACE_MISMATCH"},{"key":"eat","code":"UNSAFE_FOOD"}]}
            """).getAsJsonObject();
        if(!TaskActivity.repeatHint(goal,"take").contains("availableFace")
                ||TaskActivity.repeatHint(goal,"other").contains("availableFace"))
            throw new AssertionError("hint scope");
    }
}
