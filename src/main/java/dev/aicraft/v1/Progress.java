package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;

/** Task-local, bounded planning memory. Observations are never completion receipts. */
final class Progress {
    static boolean delegated(String text){
        return text.matches("(?s).*(完全自主|无需询问|不用问我|不用询问|不要问我|不要询问|不必询问|全权处理|无需玩家参与|玩家不会提供|自主决策|自由支配|自行决定).*")
                && !text.matches("(?s).*(禁止|不要|不许|不可|不允许)(你)?(自主决策|自由支配|自行决定).*");
    }
    static Map<String,Integer> inventory(ServerPlayer p){
        Map<String,Integer> counts=new TreeMap<>();
        for(int i=0;i<36;i++)add(counts,p.getInventory().getItem(i));
        for(var slot:EquipmentSlot.values())if(slot!=EquipmentSlot.MAINHAND)add(counts,p.getItemBySlot(slot));
        return counts;
    }
    private static void add(Map<String,Integer> counts,ItemStack s){
        if(!s.isEmpty())counts.merge(WorldAccess.item(s),s.getCount(),Integer::sum);
    }
    static void bodyLost(JsonObject t,JsonObject death){
        TaskPlan.count(t,"deaths",1);
        t.add("lastDeath",death.deepCopy());
        if(death.has("feet")&&death.has("tick")&&death.has("dimension")){
            var hazards=t.getAsJsonArray("recentHazards");
            if(hazards==null)t.add("recentHazards",hazards=new JsonArray());
            var entry=new JsonObject();
            for(String k:List.of("dimension","feet","tick","lastDamage","tool"))if(death.has(k))entry.add(k,death.get(k));
            hazards.add(entry);
            while(hazards.size()>5)hazards.remove(0);
        }
        replan(t,"BODY_CHANGED");
        t.remove("verifiedJob");t.remove("recoveryScene");
        // Geometry- and time-checked failures remain relevant after respawn.
        var delivery=t.getAsJsonObject(DeliveryProof.FIELD);
        if(delivery!=null){delivery.remove("approachJob");delivery.remove("outOfRangeJob");}
    }
    static void replan(JsonObject t,String cause){
        t.addProperty("replan",cause);
        t.remove("completionReview");
        var old=new JsonObject();
        var saved=t.getAsJsonObject(Prospecting.DEFERRED);
        if(saved!=null){
            for(String k:List.of("job","dimension","feet","tool","args"))if(saved.has(k))old.add(k,saved.get(k));
            var checkpoint=saved.getAsJsonObject("checkpoint");
            if(checkpoint!=null)for(String k:List.of("initial","best","elapsed","lastGain","excavated"))
                if(checkpoint.has(k))old.add(k,checkpoint.get(k));
            var action=t.getAsJsonObject("action");
            if(action!=null && saved.get("job").equals(action.get("job")))t.remove("recoveryScene");
            t.remove(Prospecting.DEFERRED);
        }
        for(String k:List.of(GoalScheduler.ACTIVE,GoalScheduler.PENDING,TaskPlan.QUEUE,ProspectBatch.FIELD,ProspectBatch.REMAINING,"deferredWait"))
            if(t.has(k))old.add(k,t.remove(k));
        if(!old.isEmpty())t.add("interruptedPlan",old);
    }
    static void afterRespawn(JsonObject death,ServerPlayer p){
        var after=inventory(p);
        var lost=new JsonObject();
        for(var e:death.getAsJsonObject("before").entrySet()){
            int n=e.getValue().getAsInt()-after.getOrDefault(e.getKey(),0);
            if(n>0)lost.addProperty(e.getKey(),n);
        }
        death.add("after",AICraft.JSON.toJsonTree(after));death.add("missing",lost);
        death.add("respawn",Perception.snapshot(p));
    }
    static void stage(JsonObject g,String name){
        if(name==null||name.equals(Warehouse.get(g,"stage","")))return;
        var previous=g.remove("stage");
        if(previous!=null){
            var history=g.getAsJsonArray("stageHistory");
            if(history==null)g.add("stageHistory",history=new JsonArray());
            history.add(previous);if(history.size()>6)history.remove(0);
        }
        g.addProperty("stage",name);
    }
    static void record(JsonObject g,JsonObject call,Work.Receipt result,ServerPlayer p){
        String tool=call.get("tool").getAsString();
        var args=call.getAsJsonObject("args");
        boolean ok=result.state().equals("verified");
        boolean moved=!call.get("feetBefore").equals(call.get("feetAfter")) || !WorldAccess.dimension(p.level()).equals(call.get("dimension").getAsString());
        var history=g.getAsJsonObject("exploration");
        if(history==null)g.add("exploration",history=new JsonObject());
        var feet=p.blockPosition();
        String key=WorldAccess.dimension(p.level())+"/"+(feet.getX()>>4)+","+(feet.getY()>>4)+","+(feet.getZ()>>4);
        boolean fresh=!history.has(key);
        var row=fresh?new JsonObject():history.remove(key).getAsJsonObject();
        row.addProperty("tick",p.level().getGameTime());row.add("feet",AICraft.JSON.toJsonTree(WorldAccess.coords(feet)));
        if(ok && (tool.equals("world.find")||tool.equals("world.entities"))){
            var ev=call.getAsJsonObject("receipt").getAsJsonObject("evidence");
            var scan=new JsonObject();
            for(String k:List.of("min","max","scanComplete","truncated","matched"))if(ev.has(k))scan.add(k,ev.get(k));
            for(String k:List.of("block","type","containers"))if(args.has(k))scan.add(k,args.get(k));
            row.add("lastScan",scan);
        }
        if(!ok && args.has("pos"))row.add("failed",AICraft.JSON.toJsonTree(Map.of("target",args.get("pos"),"code",result.code())));
        if(ok && tool.equals("route.mark"))row.add("mark",args.deepCopy());
        history.add(key,row);if(history.size()>64)history.remove(history.keySet().iterator().next());
        TaskActivity.observe(g,call,result,p,fresh && moved);
    }
}
