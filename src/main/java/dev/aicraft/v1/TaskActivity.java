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
        if(key.equals("world.fish")||key.startsWith("world.fish/")){
            var center=args.has("pos")?Tools.position(args,"pos"):actor.blockPosition();
            long now=actor.level().getGameTime();
            int same=0,window=0,unprepared=0;
            int packState=fingerprint(actor);
            Integer terrain=null;
            for(var entry:recent){
                var row=entry.getAsJsonObject();
                if(!key.equals(row.get("key").getAsString()))continue;
                long age=now-row.get("tick").getAsLong();
                if(age<0||age>6000)continue;
                if(!WorldAccess.dimension(actor.level()).equals(row.get("dimension").getAsString()))continue;
                // Missing gear or room says nothing about the quality of this bank.
                if(Set.of("ITEM_NOT_HELD","NEED_RESULT_SLOT","EXISTING_CAST").contains(Warehouse.get(row,"code",""))){
                    if(age<=200 && row.has("state") && row.get("state").getAsInt()==packState
                            && (!"NEED_RESULT_SLOT".equals(Warehouse.get(row,"code","")) || actor.getInventory().getFreeSlot()<0)
                            && (!"EXISTING_CAST".equals(Warehouse.get(row,"code","")) || actor.fishing!=null))unprepared++;
                    continue;
                }
                var rowCenter=Tools.position(row,row.has("center")?"center":"feet");
                double distance=center.distSqr(rowCenter);
                if(distance>16*16)continue;
                if(rowCenter.equals(center)&&row.has("fishTerrain")){
                    if(terrain==null)terrain=fishTerrain(actor,center);
                    if(row.get("fishTerrain").getAsInt()!=terrain)continue;
                }
                if(row.get("effect").getAsBoolean())continue;
                if(distance<=4*4)same++;
                if(age<=600)window++;
            }
            if(unprepared>=2)return unprepared;
            if(same>=2)return same;
            return window>=5?2:same;
        }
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
    static int fishTerrain(ServerPlayer actor,net.minecraft.core.BlockPos center){
        var level=actor.level();
        Object state=level.hasChunkAt(center)?WorldAccess.state(level,center):null;
        int hash=31+String.valueOf(state).hashCode();
        int[][] directions={{1,0},{-1,0},{0,1},{0,-1}};
        for(var direction:directions){
            for(int radius=3;radius<=6;radius+=3){
                for(int dy=-1;dy<=1;dy++){
                    var pos=center.offset(direction[0]*radius,dy,direction[1]*radius);
                    Object sample=level.hasChunkAt(pos)?WorldAccess.state(level,pos):null;
                    hash=31*hash+String.valueOf(sample).hashCode();
                }
            }
        }
        return hash;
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
            throw new IllegalArgumentException("UNCHANGED_CONTEXT "+tool+repeatHint(goal,key(tool,args)));
    }
    static String repeatHint(JsonObject goal,String key){
        var log=goal.getAsJsonArray("activityLog");
        if(log!=null)for(int i=log.size()-1;i>=0;i--){
            var row=log.get(i).getAsJsonObject();
            if(!key.equals(Warehouse.get(row,"key","")))continue;
            return switch(Warehouse.get(row,"code","")){
                case "ITEM_NOT_HELD" -> " 核实物品在可使用的背包槽或手中，先检查货物保护和快捷栏。";
                case "NEED_RESULT_SLOT" -> " 先整理或寄存余料并核实空槽。";
                case "SOURCE_FACE_MISMATCH" -> " 上次指定面不可达，取液时省略 face 或采用回执中的 availableFace。";
                case "UNSAFE_FOOD" -> " 上次物品带有不良效果，请改用安全食物。";
                default -> " 条件未变化，改用其他资源点、目标或方法。";
            };
        }
        return " 条件未变化，改用其他资源点、目标或方法。";
    }
    static boolean positive(JsonObject obj,String k){
        if(k.equals("collected")&&obj.get(k) instanceof JsonObject counts)
            return counts.entrySet().stream().anyMatch(e->e.getValue() instanceof JsonPrimitive v && v.isNumber() && v.getAsDouble()>0);
        return obj.get(k) instanceof JsonPrimitive n && n.isNumber() && n.getAsDouble()>0;
    }
    static JsonObject interaction(JsonObject evidence){
        return evidence.get("last") instanceof JsonObject last ? last : evidence;
    }
    private static boolean changedItems(JsonObject evidence){
        return evidence.get("inventoryDelta") instanceof JsonObject delta &&
                delta.entrySet().stream().anyMatch(e->e.getValue() instanceof JsonPrimitive n && n.isNumber() && n.getAsInt()!=0);
    }
    static void observe(JsonObject g,JsonObject call,Work.Receipt result,ServerPlayer p,boolean explored){
        int state=fingerprint(p);
        String name=call.get("tool").getAsString();
        var source=call.getAsJsonObject("receipt").get("evidence");
        var ev=source instanceof JsonObject e?e:new JsonObject();
        if(name.equals("world.cast_obsidian")){
            var old=g.getAsJsonObject("castReview");
            g.remove("castReview");
            if(!result.state().equals("verified") && "PREPARE".equals(Warehouse.get(ev,"stage",""))){
                var review=new JsonObject();
                review.add("dimension",call.get("dimension"));
                review.add("intentRevision",call.get("intentRevision"));
                review.addProperty("code",result.code());
                review.addProperty("until",p.level().getGameTime()+2400);
                boolean repeat=old!=null&&Objects.equals(old.get("dimension"),call.get("dimension"))
                        &&Objects.equals(old.get("intentRevision"),call.get("intentRevision"))
                        &&old.get("until").getAsLong()>p.level().getGameTime();
                int attempts=repeat?old.get("attempts").getAsInt()+1:1;
                review.addProperty("attempts",attempts);
                for(String k:List.of("target","problem","shellGaps","missing","shellPlaced"))if(ev.has(k))review.add(k,ev.get(k));
                if(attempts>=2)review.addProperty("next",ev.has("missing")?"先解决缺料，重新清点可用物资。":
                        ev.has("shellGaps")?"停止换坐标试浇。先核实干燥地面、真实支撑和圆石，获准后用 prepareShell=true。":
                        "停止重复试浇。先查明 problem、确认周围两层围挡和实底，或改走采集路线。");
                g.add("castReview",review);
            }
        }
        materialResult(g,name,call.getAsJsonObject("args"),ev,result.code(),p);
        boolean moved=!call.get("feetBefore").equals(call.get("feetAfter"));
        boolean arrival=moved&&result.state().equals("verified")&&Set.of(EmergencyInput.TOOL,RespawnDescent.TOOL,"world.descend","world.goto","route.go","travel.go","route.back").contains(name);
        boolean verified="verified".equals(result.state());
        var step=interaction(ev);
        boolean inventory=changedItems(step)||changedItems(ev);
        boolean mutation=step.has("affected") && step.has("affectedBefore") && step.has("after")
                && !step.get("affectedBefore").equals(step.get("after"));
        boolean reached=verified && name.equals("world.excavate") && moved && new JsonPrimitive(true).equals(ev.get("sourceInReach"));
        if(reached && !positive(ev,"excavated"))arrival=true;
        if(inventory)call.addProperty("inventoryChanged",true);
        if(mutation)call.addProperty("targetChanged",true);
        boolean effect=arrival || inventory || mutation || explored || positive(ev,"excavated") || new JsonPrimitive(true).equals(ev.get("interactionConfirmed")) || positive(ev,"catchCount") || positive(ev,"collected") || positive(ev,"completedSteps") ||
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
            for(var operation:steps)if("verified".equals(Warehouse.get(operation.getAsJsonObject(),"state","")))effect=true;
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
            var row=arr.get(arr.size()-1).getAsJsonObject();
            row.add("center",call.has("fishCenter")?call.get("fishCenter"):args.has("center")?args.get("center"):
                    name.equals("world.fish")&&args.has("pos")?args.get("pos"):AICraft.JSON.toJsonTree(WorldAccess.coords(p.blockPosition())));
            if(name.equals("world.fish"))row.addProperty("fishTerrain",fishTerrain(p,Tools.position(row,"center")));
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
