package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;

/** Persist facts across replans. Never use a digest as evidence of delivery or completion. */
final class TaskActivity {
    private static final Set<String> NEARBY=Set.of("body.status","inventory.inspect","pack.count","world.entities",
            "world.find","world.block","knowledge.consult","knowledge.recipes","craft.plan","pack.equip","catalog.search");
    static JsonObject slots(ServerPlayer actor){
        var out=new JsonObject();
        out.addProperty("selected",actor.getInventory().getSelectedSlot());
        for(var slot:List.of(EquipmentSlot.MAINHAND,EquipmentSlot.OFFHAND,EquipmentSlot.HEAD,
                EquipmentSlot.CHEST,EquipmentSlot.LEGS,EquipmentSlot.FEET)){
            var stack=actor.getItemBySlot(slot);
            out.addProperty(slot.getName(),stack.isEmpty()?"empty":WorldAccess.item(stack)
                    +(stack.isDamageableItem()?" "+(stack.getMaxDamage()-stack.getDamageValue())+"/"+stack.getMaxDamage():""));
        }
        return out;
    }
    static int fingerprint(ServerPlayer p){
        return Objects.hash(Progress.inventory(p),slots(p),WorldAccess.dimension(p.level()),p.blockPosition());
    }
    static int idle(JsonObject g){return g.has("idleRounds")?g.get("idleRounds").getAsInt():0;}
    static int backoff(JsonObject g){
        int idle=idle(g);
        return idle<5 || g.has("unreadUpdate") ? 0 :
                Math.min(600,20 << Math.min(5,(idle-5)/3));
    }
    static String key(String tool,JsonObject args){
        var sorted=new TreeMap<String,JsonElement>();
        args.entrySet().forEach(e->sorted.put(e.getKey(),e.getValue()));
        if(tool.equals("resource.gather")){
            sorted.keySet().retainAll(Set.of("item","minY","maxY","chunkRadius","maxDig"));
        }else if(tool.equals("world.fish")){
            sorted.clear();
        }
        return tool+"/"+Integer.toHexString(sorted.hashCode());
    }
    private static int hits(JsonObject goal,String key,ServerPlayer actor,boolean area,JsonObject args){
        var recent=goal.getAsJsonArray("activityLog");
        if(recent==null)return 0;
        int n=0,state=fingerprint(actor);
        long now=actor.level().getGameTime();
        for(var entry:recent){
            var row=entry.getAsJsonObject();
            if(!key.equals(row.get("key").getAsString()))continue;
            long age=now-row.get("tick").getAsLong();
            if(age<0||age>(area?6000:360))continue;
            if(area){
                if(!WorldAccess.dimension(actor.level()).equals(row.get("dimension").getAsString()) ||
                        (args.has("center")?Tools.position(args,"center"):args.has("pos")?Tools.position(args,"pos"):actor.blockPosition())
                        .distSqr(Tools.position(row,row.has("center")?"center":"feet"))>16*16)continue;
            }else if(row.get("state").getAsInt()!=state)continue;
            if(!row.get("effect").getAsBoolean())n++;
        }
        return n;
    }
    private static boolean craft(String tool){return tool.equals("craft.execute")||tool.equals("items.obtain");}
    private static JsonObject inputs(JsonObject args,JsonObject shortfall,ServerPlayer actor){
        var ids=new TreeSet<String>(shortfall.keySet());
        if(args.has("targets"))ids.addAll(args.getAsJsonObject("targets").keySet());
        var counts=new JsonObject();
        var stock=Progress.inventory(actor);
        for(var id:ids)counts.addProperty(id,stock.getOrDefault(id,0));
        return counts;
    }
    private static void materialResult(JsonObject g,String name,JsonObject args,JsonObject ev,String code,ServerPlayer p){
        if(!craft(name)||!args.has("targets"))return;
        var blocks=g.getAsJsonObject("materialBlocks");
        if(blocks==null)g.add("materialBlocks",blocks=new JsonObject());
        String k=key(name,args);
        blocks.remove(k);
        if(!Set.of("BATCH_PLAN_INCOMPLETE","SOURCE_UNAVAILABLE").contains(code))return;
        if(!ev.has("shortages")&&!ev.has("deficits")&&ev.get("lastResult") instanceof JsonObject last)ev=last;
        var missing=ev.get("shortages") instanceof JsonObject shortages?shortages:
                ev.get("deficits") instanceof JsonObject deficits?deficits:null;
        if(missing==null||missing.isEmpty())return;
        var row=new JsonObject();
        row.add("targets",args.get("targets").deepCopy());
        row.add("shortages",missing.deepCopy());
        row.add("before",inputs(args,missing,p));
        if(name.equals("items.obtain")){
            row.addProperty("dimension",WorldAccess.dimension(p.level()));
            row.add("feet",AICraft.JSON.toJsonTree(WorldAccess.coords(p.blockPosition())));
        }
        row.addProperty("tick",p.level().getGameTime());
        blocks.add(k,row);
        if(blocks.size()>8)blocks.remove(blocks.keySet().iterator().next());
    }
    static void check(JsonObject goal,String tool,JsonObject args,ServerPlayer actor){
        if(goal.has("transfer")||goal.has("unreadUpdate")||goal.has("uncertainWrite")||
                (goal.has(DeliveryProof.FIELD)&&tool.equals("inventory.inspect")))return;
        if(goal.get("lastUncertainWrite") instanceof JsonObject checked&&checked.has("checkedAt")
                &&checked.has("localInspection")&&!checked.has("inventoryReview")&&tool.equals(Warehouse.get(checked,"tool",""))
                &&WorldAccess.dimension(actor.level()).equals(Warehouse.get(checked,"dimension",""))
                &&checked.get("args") instanceof JsonObject prior){
            long age=actor.level().getGameTime()-checked.get("checkedAt").getAsLong();
            if(age>=0&&age<200&&Objects.equals(args.get("item"),prior.get("item"))
                    &&Objects.equals(args.get("pos"),prior.get("pos"))&&Objects.equals(args.get("op"),prior.get("op"))
                    &&Objects.equals(args.get("look"),prior.get("look")))
                throw new IllegalArgumentException("UNVERIFIED_INTERACTION 不要立即重放此前未证实的交互，先核对状态或更换方案");
        }
        if(craft(tool)&&goal.get("materialBlocks") instanceof JsonObject blocks
                &&blocks.get(key(tool,args)) instanceof JsonObject entry){
            var shortage=entry.getAsJsonObject("shortages");
            long age=actor.level().getGameTime()-entry.get("tick").getAsLong();
            // Recheck alternatives after a bounded interval, earlier if a required count changed.
            boolean sameArea=!entry.has("feet")||WorldAccess.dimension(actor.level()).equals(Warehouse.get(entry,"dimension",""))
                    &&actor.blockPosition().distSqr(Tools.position(entry,"feet"))<144;
            if(sameArea&&age>=0&&age<2400&&entry.get("before").equals(inputs(args,shortage,actor)))
                throw new IllegalArgumentException("MATERIALS_UNCHANGED "+shortage+" 先解决缺口、使用其他来源或切换阶段");
            blocks.remove(key(tool,args));
        }
        boolean area=Set.of("resource.gather","world.fish").contains(tool);
        if((NEARBY.contains(tool)||area||craft(tool)||tool.equals("world.interact")||tool.equals("world.use_item")||tool.equals("world.fish")) &&
                hits(goal,key(tool,args),actor,area,args)>=2)
            throw new IllegalArgumentException("UNCHANGED_CONTEXT "+tool+" 条件未变化，改用其他资源点、目标或方法。");
    }
    static boolean positive(JsonObject obj,String k){
        if(k.equals("collected")&&obj.get(k) instanceof JsonObject counts)
            return counts.entrySet().stream().anyMatch(e->e.getValue() instanceof JsonPrimitive v && v.isNumber() && v.getAsDouble()>0);
        return obj.get(k) instanceof JsonPrimitive n && n.isNumber() && n.getAsDouble()>0;
    }
    static void observe(JsonObject g,JsonObject call,Work.Receipt result,ServerPlayer p,boolean explored){
        int state=fingerprint(p);
        String name=call.get("tool").getAsString();
        var source=call.getAsJsonObject("receipt").get("evidence");
        var ev=source instanceof JsonObject e?e:new JsonObject();
        materialResult(g,name,call.getAsJsonObject("args"),ev,result.code(),p);
        boolean moved=!call.get("feetBefore").equals(call.get("feetAfter"));
        boolean arrival=moved&&result.state().equals("verified")&&Set.of(RespawnDescent.TOOL,"world.descend","world.goto","route.go","travel.go","route.back").contains(name);
        boolean effect=arrival || explored || positive(ev,"excavated") || new JsonPrimitive(true).equals(ev.get("interactionConfirmed")) || positive(ev,"catchCount") || positive(ev,"collected") || positive(ev,"completedSteps") ||
                positive(ev,"moved") || positive(ev,"delivered") ||
                new JsonPrimitive(true).equals(ev.get("changed")) ||
                (call.has("stateBefore") && call.get("stateBefore").getAsInt()!=state &&
                    call.get("worldAction").getAsBoolean() && !name.equals("body.wait") &&
                    call.get("feetBefore").equals(call.get("feetAfter")));
        if(result.state().equals("verified") && Set.of("world.act","build.place_on","world.traverse","body.set_spawn").contains(name)
                && !new JsonPrimitive(false).equals(ev.get("changed")))effect=true;
        if(name.equals("facility.recover")&&ev.get("recovery") instanceof JsonArray recovery){
            for(var row:recovery)if("RECOVERED".equals(Warehouse.get(row.getAsJsonObject(),"outcome","")))effect=true;
        }
        if(name.equals("items.obtain") && ev.get("history") instanceof JsonArray steps){
            TaskPlan.count(g,"localSteps",steps.size());
            for(var step:steps)if("verified".equals(Warehouse.get(step.getAsJsonObject(),"state","")))effect=true;
        }
        // A resumed job reports cumulative totals even if this attempt did no work.
        if(ev.has("deliveredDelta"))effect=positive(ev,"deliveredDelta")||positive(ev,"writesDelta");
        boolean observation=!call.get("worldAction").getAsBoolean()&&result.state().equals("verified");
        String kind=arrival?"arrivals":name.equals("body.wait")?"waits":effect?"changes":observation?"observations":"noChange";
        TaskPlan.count(g,kind,1);
        call.addProperty("activity",kind);
        call.addProperty("effect",effect);
        var arr=g.getAsJsonArray("activityLog");
        if(arr==null)g.add("activityLog",arr=new JsonArray());
        arr.add(AICraft.JSON.toJsonTree(Map.of("key",key(name,call.getAsJsonObject("args")),"tool",name,
                "tick",p.level().getGameTime(),"state",state,"effect",effect,"code",result.code(),
                "dimension",WorldAccess.dimension(p.level()),"feet",WorldAccess.coords(p.blockPosition()))));
        if(Set.of("resource.gather","world.fish").contains(name)){
            var args=call.getAsJsonObject("args");
            arr.get(arr.size()-1).getAsJsonObject().add("center",args.has("center")?args.get("center"):
                    name.equals("world.fish")&&args.has("pos")?args.get("pos"):AICraft.JSON.toJsonTree(WorldAccess.coords(p.blockPosition())));
        }
        while(arr.size()>64)arr.remove(0);
        TaskPlan.count(g,effect?"effects":"withoutEffect",1);
        if(effect){g.remove("idleRounds");g.remove("stalled");}
        else inactive(g);
    }
    static void inactive(JsonObject g){
        int n=idle(g)+1;
        g.addProperty("idleRounds",n);
        if(n>=4)g.addProperty("stalled","最近"+n+"步无可验证变化。直接处理缺口或更换地点，不要重复核对背包和穿戴。");
    }
}
