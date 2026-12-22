package dev.aicraft.v1;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

/** Offline planner contracts. No game world, provider configuration or API calls. */
public final class PlanningChecks {
    private static int checked;
    private static void expect(boolean ok,String label){
        if(!ok)throw new AssertionError(label);
        checked++;
    }
    private static void reject(String code,Runnable action){
        try{action.run();}
        catch(IllegalArgumentException ex){
            expect(ex.getMessage().startsWith(code),code+" got "+ex.getMessage());return;
        }
        throw new AssertionError("expected "+code);
    }
    private static JsonObject json(String text){return JsonParser.parseString(text).getAsJsonObject();}
    private static JsonObject goal(){
        return json("{id:'task',owner:'owner',state:'active',instruction:'探索',updates:[],learning:false}");
    }
    private static JsonObject scene(){return json("{dimension:'minecraft:overworld',feet:[3,70,-5]}");}
    private static JsonObject receipt(){
        return json("{seq:14,data:{tracked:'task',intentRevision:0,job:'j1',receipt:{state:'verified'}}}");
    }
    private static JsonObject update(JsonObject g,String patch){
        return ProjectPlan.prepare(g,json("{tool:'body.status',project:"+patch+"}"),scene(),id->receipt());
    }
    private static void start(JsonObject g){
        ProjectPlan.commit(g,update(g,"{milestones:['找到入口','查明出口'],checks:['核对位置','记录坐标'],exit:'确认入口'}"));
    }
    private static void project(){
        var g=goal();
        var reply=TaskPlan.decision("{project:{milestones:['找入口']},stages:[{tool:'body.status'}]}");
        expect(reply.has("project")&&reply.has("tool"),"chain keeps plan");
        expect(ProjectPlan.prepare(g,reply,scene(),id->null)!=null&&!g.has("project"),"no commit on failed dispatch");
        reject("PROJECT_WITH_TOOL",()->update(g,"{milestones:['x'],objective:{}}"));
        reject("PROJECT_NEEDS_ACTIVE",()->update(g,"{checks:['x']}"));
        reject("PROJECT_DUPLICATE",()->update(g,"{milestones:['a','a']}"));
        reject("PROJECT_EXPECTS_LIST",()->update(g,"{milestones:[1,2,3,4,5,6,7,8,9]}"));
        start(g);
        var plan=update(g,"{detour:'换工具后返回'}");
        ProjectPlan.commit(g,plan);
        expect(plan.getAsJsonObject("returnTo").equals(scene()),"anchor recorded");
        var before=plan.deepCopy();
        var shifted=scene();shifted.add("feet",json("{p:[7,1,2]}").get("p"));
        var modified=ProjectPlan.prepare(g,json("{tool:'world.goto',project:{detour:'补给后返回'}}"),shifted,id->null);
        expect(modified.get("returnTo").equals(scene())&&before.equals(g.get("project")),"keep first anchor, no speculative mutation");
        Progress.replan(g,"NO_ROUTE");
        expect(before.equals(g.get("project")),"invalid queue preserves outcomes");
        g.remove("replan");
        var resumed=update(g,"{detour:'',method:'尝试另一条道路'}");
        expect(!resumed.has("returnTo")&&resumed.get("checks").equals(before.get("checks")),"resume");
        for(String key:List.of("tracked","intentRevision","receipt")){
            var stale=receipt();stale.getAsJsonObject("data").remove(key);
            reject("PROJECT_NEEDS_CURRENT",()->ProjectPlan.prepare(g,json("{tool:'body.status',project:{achieved:'j1'}}"),scene(),id->stale));
        }
        g.add("lastDeath",json("{sequence:14}"));
        reject("PROJECT_NEEDS_CURRENT",()->update(g,"{achieved:'j1'}"));
        g.remove("lastDeath");
        var advanced=update(g,"{achieved:'j1'}");
        expect(!advanced.has("checks")&&!advanced.has("detour")&&!advanced.has("exit")&&
                ProjectPlan.summary(advanced).equals("查明出口"),"advance cleans stage-local notes");
        ProjectPlan.commit(g,advanced);
        reject("PROJECT_JOB_ALREADY_USED",()->update(g,"{achieved:'j1'}"));
        expect(!g.has("objective")&&GoalScheduler.metric(g,"milestones")==0,"notes cannot certify a goal");
    }
    private static void persistence() throws Exception{
        var dir=Files.createTempDirectory("aicraft-planning-");
        try{
            var ledger=new GoalLedger(dir);ledger.goal=goal();ledger.save();
            ledger=new GoalLedger(dir);
            expect(!ledger.goal.has("project"),"legacy ledger");
            start(ledger.goal);ledger.save();
            var restored=new GoalLedger(dir);
            expect(restored.goal.equals(ledger.goal)&&restored.progress().contains("核对位置"),"reload and display");
            restored.supplement("task","owner","先返回",scene());
            var changed=new GoalLedger(dir);
            expect(!changed.goal.has("project")&&!changed.goal.has(ProjectPlan.BASE)&&changed.revision()==1,"revision invalidates plan");
        }finally{
            Files.deleteIfExists(dir.resolve("active-goal-v3.json"));Files.deleteIfExists(dir);
        }
    }
    private static void review(){
        var plain=goal();plain.addProperty("autonomous",true);plain.addProperty("lastRootRequest",0);
        TaskPlan.count(plain,"requests",24);
        expect(ProjectPlan.review(plain)!=null,"missed project can still be reviewed");
        ProjectPlan.resetWindow(plain);
        expect(ProjectPlan.review(plain)==null,"no-project cooldown");
        TaskPlan.count(plain,"requests",30);GoalScheduler.advanceRoot(plain);
        expect(ProjectPlan.review(plain)==null,"actual progress suppresses reminder");
        var g=goal();start(g);
        TaskPlan.count(g,"requests",7);TaskPlan.count(g,"goalsMet",3);TaskPlan.count(g,"effects",56);
        expect(ProjectPlan.review(g)==null,"minimum interval");
        TaskPlan.count(g,"requests",1);
        expect(ProjectPlan.review(g).get("effects").getAsInt()==56,"busy work cannot hide stall");
        for(String key:List.of("action","replan","lastError","transfer","uncertainWrite","unreadUpdate")){
            g.add(key,new JsonObject());expect(ProjectPlan.review(g)==null,"defer for "+key);g.remove(key);
        }
        ProjectPlan.resetWindow(g);
        expect(ProjectPlan.review(g)==null,"cooldown");
        TaskPlan.count(g,"requests",24);
        expect(ProjectPlan.review(g)!=null,"single-tool activity review");
        ProjectPlan.commit(g,update(g,"{achieved:'j1'}"));
        expect(ProjectPlan.review(g)==null,"new milestone");
    }
    private static void outcomes(){
        var g=goal();var spec=json("{defeat:'minecraft:zombie',atDimension:'minecraft:overworld'}");
        reject("OBJECTIVE_DIMENSION",()->TaskPlan.verifyOutcome(g,spec,"minecraft:the_end"));
        reject("OBJECTIVE_DEFEAT",()->TaskPlan.verifyOutcome(g,spec,"minecraft:overworld"));
        g.add("defeatProof",json("{type:'minecraft:zombie',task:'task',revision:0}"));
        TaskPlan.verifyOutcome(g,spec,"minecraft:overworld");
        g.getAsJsonArray("updates").add("new intent");
        reject("OBJECTIVE_DEFEAT",()->TaskPlan.verifyOutcome(g,spec,"minecraft:overworld"));
        ProjectPlan.invalidate(g);expect(!g.has("defeatProof"),"no stale proof");
    }
    private static List<Map<String,String>> messages(JsonObject g){
        var state=json("{tools:{},toolIndex:{},scene:{}}");
        var view=g.deepCopy();view.remove(ProjectPlan.BASE);view.remove("metrics");
        state.add("goal",view);
        ProjectPlan.expose(state,g);
        return List.of(Map.of("role","system","content","stable"),Map.of("role","user","content",state.toString()));
    }
    private static void cache(){
        var cfg=new Model.Config(false,"offline","off","high",true,131072);
        var s=new SessionContext();var g=goal();
        expect(!messages(g).getLast().get("content").contains("project"),"no short-task schema");
        g.addProperty("autonomous",true);
        var frame=s.prepare("task",0,messages(g),cfg);
        expect(frame.reset()&&frame.snapshot().has("projectGuide"),"snapshot carries protocol");
        int extra=0;
        for(int i=1;i<=40;i++){
            var response=new Model.Reply("{\"tool\":\"body.status\"}",Map.of("inputTokens",2000+i*90));
            s.commit(frame,response);
            if(i==1)start(g);
            if(i==8)ProjectPlan.commit(g,update(g,"{detour:'补给'}"));
            if(i==12)ProjectPlan.commit(g,update(g,"{detour:''}"));
            if(i==14)ProjectPlan.commit(g,update(g,"{achieved:'j1'}"));
            if(i==24)g.add("projectReview",json("{review:'核查'}"));
            if(i==25)g.remove("projectReview");
            var next=s.prepare("task",0,messages(g),cfg);
            expect(!next.reset()&&next.messages().size()==frame.messages().size()+2&&
                    next.messages().subList(0,frame.messages().size()).equals(frame.messages()),"unchanged cached prefix "+i);
            String tail=next.messages().getLast().get("content");
            expect(!tail.contains("projectGuide")&&!tail.contains("toolIndex")&&!tail.contains("projectBaseline"),"delta only");
            if(i==2)expect(tail.contains("核对位置")&&!tail.contains("查明出口"),"only current step");
            if(i==9)expect(tail.contains("补给")&&!tail.contains("returnTo"),"short detour focus");
            if(i==15)expect(tail.contains("查明出口")&&!tail.contains("核对位置"),"no stale milestone");
            extra+=tail.length();
            frame=next;
        }
        System.out.println("40 deltas, total tail chars="+extra);
        s.commit(frame,new Model.Reply("{}",Map.of("inputTokens",131071)));
        var reset=s.prepare("task",0,messages(g),cfg);
        expect(reset.reset()&&reset.snapshot().getAsJsonObject("goal").has("project"),"compaction keeps plan");
    }
    public static void main(String[] args)throws Exception{
        project();persistence();review();outcomes();cache();
        System.out.println("Planning checks passed: "+checked);
    }
}
