package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

/** Task-local route observations. Never replay a write or treat an old source as stock. */
final class SiteMemory {
    private static final String FIELD="siteHistory";
    private static final long WINDOW=20L*60*60*6;
    private static final Set<String> ROUTE=Set.of("NO_SAFE_EXCAVATION_ROUTE","EXCAVATION_SEARCH_BUDGET",
            "EXCAVATION_REROUTE_LIMIT","EXCAVATION_BLOCK_BUDGET","EXCAVATION_PROGRESS_LIMIT");
    private static void pos(JsonObject row,String name,BlockPos point){
        row.add(name,AICraft.JSON.toJsonTree(WorldAccess.coords(point)));
    }
    private static boolean same(JsonObject row,ServerPlayer p,JsonObject goal){
        return WorldAccess.dimension(p.level()).equals(Warehouse.get(row,"dimension",""))
                && TaskPlan.value(row,"revision")==revision(goal);
    }
    private static int revision(JsonObject g){return g.has("updates")?g.getAsJsonArray("updates").size():0;}
    private static boolean fresh(JsonObject row,ServerPlayer p){
        long age=p.level().getGameTime()-row.get("tick").getAsLong();
        return age>=0 && age<WINDOW;
    }
    private static boolean near(BlockPos a,BlockPos b,int radius,int dy){
        return Math.abs(a.getY()-b.getY())<=dy && Math.abs(a.getX()-b.getX())<=radius
                && Math.abs(a.getZ()-b.getZ())<=radius;
    }
    private static int terrain(ServerPlayer p,BlockPos center){
        int hash=1;
        for(var at:BlockPos.betweenClosed(center.offset(-1,-1,-1),center.offset(1,1,1)))
            hash=31*hash+String.valueOf(WorldAccess.state(p.level(),at)).hashCode();
        return hash;
    }
    static void observe(JsonObject goal,JsonObject call,Work.Receipt result,ServerPlayer p){
        if(!(call.getAsJsonObject("receipt").get("evidence") instanceof JsonObject ev))return;
        var a=call.getAsJsonObject("args");
        String tool=Warehouse.get(call,"tool",""), kind;
        boolean ok=result.state().equals("verified");
        var row=new JsonObject();
        BlockPos at;
        if(ev.get("mineEntrance") instanceof JsonObject mine&&mine.has("feet")
                &&WorldAccess.dimension(p.level()).equals(Warehouse.get(mine,"dimension",""))){
            kind="mine";
            at=Tools.position(mine,"feet");
        }else if(tool.equals("world.excavate")&&a.has("bucketSource")&&ev.has("entry")){
            if(!ok&&!ROUTE.contains(result.code()))return;
            at=ok&&ev.has("bucketSource")?Tools.position(ev,"bucketSource"):Tools.position(a,"bucketSource");
            kind=ok?"contact":"approach";
            for(String key:List.of("entry","checkpoint","resumePoint","failedSources","sourceHeightGap",
                    "sourceHorizontalGap","searchNodes","excavated","stance","approachBlocked","rayMisses"))
                if(ev.has(key))row.add(key,ev.get(key).deepCopy());
            var route=new JsonObject();
            for(String key:List.of("pos","radius","maxDig","alternateSources","bucketSource"))
                if(a.has(key))route.add(key,a.get(key).deepCopy());
            row.add("route",route);
        }else if(tool.equals("world.interact")&&ok&&ev.get("last") instanceof JsonObject last
                &&last.get("inventoryDelta") instanceof JsonObject delta&&TaskPlan.value(delta,"minecraft:lava_bucket")>0){
            kind="filled";
            at=Tools.position(last,"target");
            pos(row,"stance",p.blockPosition());
            row.addProperty("next","原源已消耗。先返回入口，再到站位附近复查剩余源及射线。");
        }else if(tool.equals("world.cast_obsidian")){
            at=Tools.position(a,"pos");
            if(ok&&ev.has("generated")){
                kind="mold";
                pos(row,"waterCell",at.above());
                pos(row,"stance",p.blockPosition());
                row.add("shell",AICraft.JSON.toJsonTree(ObsidianCast.shell(at).keySet().stream().map(WorldAccess::coords).toList()));
                row.addProperty("needs","目标为空时需熔岩桶和水桶，先核实采收与模具。");
            }else if(new JsonPrimitive(true).equals(ev.get("shellReady"))){
                kind="access";
                for(String key:List.of("stage","cause","access","observed","existingLavaSource","shellReady","stepCandidates"))
                    if(ev.has(key))row.add(key,ev.get(key).deepCopy());
                row.addProperty("next","围挡曾通过。复查目标及水格、可达站位与退路，勿向外墙盲倒。");
            }else if(result.code().startsWith("CAST_SHELL_")||result.code().equals("CAST_NO_ANCHOR")){
                kind="shell";
                row.addProperty("prepare",new JsonPrimitive(true).equals(a.get("prepareShell")));
                if(ev.has("problem"))row.add("problem",ev.get("problem").deepCopy());
                if(ev.has("candidate"))row.add("candidate",ev.get("candidate").deepCopy());
            }else return;
        }else return;
        row.addProperty("kind",kind);
        pos(row,"pos",at);
        pos(row,"end",p.blockPosition());
        row.addProperty("dimension",WorldAccess.dimension(p.level()));
        row.addProperty("revision",revision(goal));
        row.addProperty("tick",p.level().getGameTime());
        row.addProperty("code",result.code());
        row.addProperty("job",Warehouse.get(call,"job",""));
        row.addProperty("signature",terrain(p,at));
        row.addProperty("exitSignature",terrain(p,p.blockPosition()));
        var rows=goal.getAsJsonArray(FIELD);
        if(rows==null)goal.add(FIELD,rows=new JsonArray());
        int count=0;
        for(int i=rows.size()-1;i>=0;i--){
            var old=rows.get(i).getAsJsonObject();
            String type=old.get("kind").getAsString();
            if(same(old,p,goal)){
                var center=Tools.position(old,"pos");
                if(kind.equals("contact")&&type.equals("mine")&&near(at,Tools.position(old,"end"),12,6)
                        &&!row.has("mineEntrance"))row.add("mineEntrance",old.get("pos").deepCopy());
                if(kind.equals("filled")&&type.equals("contact")&&at.equals(center)&&!row.has("entry")){
                    if(old.has("mineEntrance"))row.add("mineEntrance",old.get("mineEntrance").deepCopy());
                    row.add("entry",old.get("entry").deepCopy());
                    row.add("route",old.get("route").deepCopy());
                }
                if(kind.equals("mold")&&type.equals("shell")&&at.equals(center)
                        ||kind.equals("contact")&&type.equals("approach")&&near(at,center,6,1)
                        &&near(Tools.position(old,"entry"),Tools.position(row,"entry"),12,4)){
                    rows.remove(i);continue;
                }
            }
            if(type.equals(kind)&&++count>=(kind.equals("approach")?16:4))rows.remove(i);
        }
        rows.add(row);
    }

    private static int limit(JsonObject args,String key,int fallback){
        return args.has(key)?Tools.integer(args.get(key),key,0,1024):fallback;
    }
    static void check(JsonObject goal,ServerPlayer p,String t,JsonObject args){
        var rows=goal.getAsJsonArray(FIELD);
        boolean dig=t.equals("world.excavate")&&args.has("bucketSource");
        if(rows==null||!dig&&!t.equals("world.cast_obsidian"))return;
        var target=Tools.position(args,dig?"bucketSource":"pos");
        if(!p.level().isLoaded(target))return;
        if(dig&&PlayerUse.sourceContact(p,target,p.getEyePosition())!=null)return;
        for(int i=rows.size()-1;i>=0;i--){
            var row=rows.get(i).getAsJsonObject();
            if(!same(row,p,goal)||!fresh(row,p))continue;
            var center=Tools.position(row,"pos");
            String kind=Warehouse.get(row,"kind","");
            if(!dig&&kind.equals("shell")&&center.equals(target)
                    &&row.get("prepare").getAsBoolean()==new JsonPrimitive(true).equals(args.get("prepareShell"))
                    &&terrain(p,center)==TaskPlan.value(row,"signature")
                    &&p.blockPosition().equals(Tools.position(row,"end"))
                    &&!Warehouse.get(row,"code","").equals("CAST_SHELL_UNSAFE_GAP")
                    &&!Warehouse.get(row,"code","").equals("CAST_SHELL_CHANGED")
                    &&!(row.get("problem") instanceof JsonObject issue && Warehouse.get(issue,"state","").contains("minecraft:air")))
                throw new IllegalArgumentException("CAST_SITE_UNCHANGED 先修复底板或围挡、移开占位或改选候选模具 "+row.get("problem"));
            if(!dig||!kind.equals("approach")||!near(center,target,7,1))continue;
            var entry=Tools.position(row,"entry");
            var end=Tools.position(row,"end");
            var route=row.getAsJsonObject("route");
            boolean far=new JsonPrimitive(true).equals(row.get("approachBlocked"));
            if(!near(entry,p.blockPosition(),far?12:2,far?4:1)
                    ||!far&&!target.equals(center)
                    ||!near(Tools.position(route,"pos"),Tools.position(args,"pos"),far?10:1,1)
                    ||!p.level().isLoaded(end)||terrain(p,end)!=TaskPlan.value(row,"exitSignature")
                    ||terrain(p,center)!=TaskPlan.value(row,"signature"))continue;
            if(limit(args,"radius",16)>limit(route,"radius",16)
                    ||!far&&new JsonPrimitive(true).equals(args.get("alternateSources"))&&!args.get("alternateSources").equals(route.get("alternateSources"))
                    ||"EXCAVATION_BLOCK_BUDGET".equals(Warehouse.get(row,"code",""))
                    &&limit(args,"maxDig",384)>limit(route,"maxDig",384))continue;
            throw new IllegalArgumentException("APPROACH_UNCHANGED 上次从 "+entry.toShortString()+" 到 "+end.toShortString()
                    +" 受阻。换入口或先到不同高度的安全站位，再复核源。");
        }
    }

    static void present(JsonObject context,RobotBody body){
        var p=body.player();
        if(!(context.remove(FIELD) instanceof JsonArray rows))return;
        var out=new JsonArray();
        var counts=new HashMap<String,Integer>();
        for(int i=rows.size()-1;i>=0;i--){
            var row=rows.get(i).getAsJsonObject();
            if(!same(row,p,context))continue;
            String k=Warehouse.get(row,"kind","");
            if(k.equals("mine")||Set.of("shell","approach","access").contains(k)&&!fresh(row,p))continue;
            if(counts.merge(k,1,Integer::sum)>(k.equals("approach")?3:1))continue;
            var at=Tools.position(row,"pos");
            row.remove("signature");row.remove("exitSignature");
            if((k.equals("mold")||k.equals("access"))&&at.closerThan(p.blockPosition(),16)&&p.level().isLoaded(at))
                row.add("inspection",AICraft.JSON.toJsonTree(ObsidianCast.inspect(body,at)));
            if(k.equals("filled")||k.equals("contact")){
                var state=WorldAccess.state(p.level(),at);
                row.addProperty("sourceNow",state==null?"unknown":
                        state.is(Blocks.LAVA)&&state.getFluidState().isSource()?"lava":"recheck");
                if(state!=null&&state.is(Blocks.LAVA)&&at.closerThan(p.blockPosition(),16)){
                    var alternatives=LavaAccess.alternatives(p,at);
                    row.add("nearbySources",AICraft.JSON.toJsonTree(alternatives.stream().map(WorldAccess::coords).toList()));
                }
            }
            out.add(row);
        }
        if(!out.isEmpty()){
            context.add("sites",out);
            if(context.get(PlanningWatch.FIELD) instanceof JsonObject watch&&watch.has("resumes"))
                context.addProperty("siteReview","恢复前核对 sites 的受阻入口与实际停点，优先复查成功站位。地形未变时禁止换邻格重试同一远端路线。");
        }
    }
}
