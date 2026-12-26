package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.*;
import net.minecraft.server.level.ServerPlayer;

import net.minecraft.world.item.Items;

/** A bounded list of ordinary operations. No direct inventory edits or chunk loads. */
final class FieldRecovery {
    record Step(String tool,JsonObject args){}
    private static final String SPACE="spaceRecovery";
    private static final Set<String> MOTION=Set.of("world.goto","route.go","travel.go");
    private static final Set<String> SPACE_CODES=Set.of("MINERAL_STORAGE_FULL","NO_SAFE_STORAGE","SPACE_STILL_NEEDED");
    private static JsonObject json(Object o){return AICraft.JSON.toJsonTree(o).getAsJsonObject();}
    private static String dim(ServerPlayer p){return WorldAccess.dimension(p.level());}
    private static boolean current(JsonObject row,ServerPlayer p,int ticks){
        if(row==null||!dim(p).equals(Warehouse.get(row,"dimension","")))return false;
        long age=p.level().getGameTime()-row.get("tick").getAsLong();
        return age>=0&&age<ticks;
    }
    static void observe(JsonObject g,JsonObject call,Work.Receipt r,RobotBody body){
        var p=body.player();var a=call.getAsJsonObject("args");String t=Warehouse.get(call,"tool","");
        if(!dim(p).equals(Warehouse.get(call,"dimension",""))||g.has("cancelRequested")
                ||g.has("updates")&&TaskPlan.value(call,"intentRevision")!=g.getAsJsonArray("updates").size())return;
        SiteMemory.observe(g,call,r,p);
        var ev=call.getAsJsonObject("receipt").get("evidence");
        int moved=ev instanceof JsonObject obj&&obj.get("moved") instanceof JsonPrimitive n&&n.isNumber()?n.getAsInt():0;
        boolean stash=t.equals("inventory.put")&&"stash".equals(Warehouse.get(a,"purpose",""));
        if(stash&&moved>0)remember(g,p,Tools.position(a,"pos"));
        var space=g.getAsJsonObject(SPACE);
        if(space!=null){
            boolean placement=space.has("placing")&&t.equals("world.act")&&space.get("placing").equals(a.get("pos"));
            if(placement||stash){
                if(placement&&r.state().equals("verified"))space.add("chest",a.get("pos"));
                if(stash)space.addProperty("stored",TaskPlan.value(space,"stored")+moved);
                report(g,p,space,r.state().equals("verified")?"CHECK_CAPACITY":r.code());
            }else report(g,p,space,"INTERRUPTED");
            if(!r.state().equals("verified"))g.remove(SPACE);
            else if(placement){
                space.remove("placing");
                remember(g,p,Tools.position(a,"pos"));
            }else if(!stash)g.remove(SPACE);
        }
        if(space==null&&SPACE_CODES.contains(r.code())&&!g.has("transfer")&&!g.has(DeliveryProof.FIELD)){
            boolean organize=t.equals("pack.organize");
            boolean place=organize&&new JsonPrimitive(true).equals(a.get("allowPlaceChest"));
            g.add(SPACE,json(Map.of("job",Warehouse.get(call,"job",""),"before",free(p),"dimension",dim(p),"tick",p.level().getGameTime(),"left",8,
                    "wanted",organize&&a.has("freeSlots")?a.get("freeSlots").getAsInt():6,"place",place)));
        }
        if(t.equals("pack.organize")&&r.state().equals("verified"))g.remove("storageOutcome");
        if(moved>0||r.state().equals("verified")&&!MOTION.contains(t)
                &&Set.of("world.act","build.place_on","craft.execute","items.obtain","world.excavate","resource.gather").contains(t))
            g.remove("recentRoutes");
        if(MOTION.contains(t)&&a.has("pos")){
            var history=g.getAsJsonArray("recentRoutes");
            if(history==null)g.add("recentRoutes",history=new JsonArray());
            history.add(json(Map.of("pos",a.get("pos"),"dimension",dim(p),"tick",p.level().getGameTime(),
                    "inventory",Progress.inventory(p).hashCode(),"code",r.code(),"tool",t)));
            if(history.size()>5)history.remove(0);
        }
        String hint=switch(r.code()){
            case "INVALID_STASH_DESTINATION","NO_MATCH_OR_CAPACITY","NO_SAFE_STORAGE","MINERAL_STORAGE_FULL","SPACE_STILL_NEEDED" ->
                    "先用 pack.organize 配合 allowPlaceChest=true 清出空槽，核实容量再采集，不要向加工设备寄存。";
            case "NO_SUITABLE_TOOL","SILK_TOUCH_TOOL_UNAVAILABLE" -> "先补齐能产生目标掉落的工具，再续采。";
            case "PROSPECT_REGION_EXHAUSTED" -> "核对矿种、实际扫描高度和游标，换到未扫描的合适高度或邻区。";
            case "EXCAVATION_SEARCH_BUDGET","NO_SAFE_EXCAVATION_ROUTE" -> "保留已有通道，换入口或高度分段接近；不要只换同一矿脉或熔岩池的相邻目标。";
            case "NO_REACHABLE_ROUTE","SEARCH_BUDGET" -> "核对实际脚位，优先走已验证干岸或通道，避免短距离逐格试路。";
            case "INVALID_PLACE_CONTACT","NO_INTERACTION_STANCE" -> "先核对 build.faces；为腾槽放箱时使用 pack.organize allowPlaceChest=true。";
            default -> "";
        };
        if(!hint.isEmpty()){
            var row=json(Map.of("tool",t,"code",r.code(),"hint",hint,"dimension",dim(p),"tick",p.level().getGameTime()));
            if(a.has("pos"))row.add("pos",a.get("pos"));
            if(a.has("item"))row.add("item",a.get("item"));
            row.addProperty("scene",TaskActivity.fingerprint(p));
            g.add("fieldBlock",row);
        }else if(moved>0||r.state().equals("verified")&&Set.of("resource.gather","mine.prospect","items.obtain","world.excavate").contains(t))
            g.remove("fieldBlock");
    }

    private static void remember(JsonObject g,ServerPlayer p,BlockPos pos){
        var store=ContainerWork.storage(p,pos);
        if(store.error()!=null||!InventoryRoles.storage(p.level().getBlockState(pos)))return;
        var ids=store.identity(true);
        if(ids.stream().anyMatch(Objects::isNull))return;
        var rows=g.getAsJsonArray("knownStorage");
        if(rows==null)g.add("knownStorage",rows=new JsonArray());
        var row=json(Map.of("dimension",dim(p),"pos",WorldAccess.coords(pos),"ids",ids));
        rows.remove(row);rows.add(row);
        if(rows.size()>12)rows.remove(0);
    }
    private static int free(ServerPlayer p){
        int count=0;
        for(int i=0;i<36;i++)if(p.getInventory().getItem(i).isEmpty())count++;
        return count;
    }
    static void report(JsonObject g,ServerPlayer p,JsonObject s,String code){
        if(s==null)return;
        var out=new JsonObject();
        for(String key:List.of("job","before","wanted","chest","stored","dimension","tick"))
            if(s.has(key))out.add(key,s.get(key).deepCopy());
        int now=free(p);
        out.addProperty("freeSlots",now);
        out.addProperty("status",now>=TaskPlan.value(s,"wanted")?"CAPACITY_READY":code);
        g.add("storageOutcome",out);
        if(now>=TaskPlan.value(s,"wanted")&&g.get("fieldBlock") instanceof JsonObject block
                &&SPACE_CODES.contains(Warehouse.get(block,"code","")))g.remove("fieldBlock");
    }
    static Step next(JsonObject g,RobotBody body,RobotSupplies supplies,Predicate<String> reserved){
        var s=g.getAsJsonObject(SPACE);if(s==null)return null;
        var p=body.player();var w=p.level();var inv=p.getInventory();
        g.remove(SPACE);
        if(!current(s,p,400)||s.has("placing")||!p.onGround()||p.isInWater()||p.isInLava()
                ||TaskPlan.value(s,"left")<=0||free(p)>=TaskPlan.value(s,"wanted")){
            report(g,p,s,"RECHECK_REQUIRED");return null;
        }
        s.addProperty("left",TaskPlan.value(s,"left")-1);
        boolean rubble=false,chest=false;
        var rows=g.getAsJsonArray("knownStorage");
        for(int i=0;i<36;i++){
            var stack=inv.getItem(i);
            if(stack.is(Items.CHEST)&&CraftBatch.usable(stack)&&!body.cargoSlot().test(i))chest=true;
            if(stack.isEmpty()||!supplies.canStashRubble(body,i,reserved))continue;
            rubble=true;
            if(rows==null)continue;
            for(int k=rows.size()-1;k>=0;k--){
                var row=rows.get(k).getAsJsonObject();
                if(!dim(p).equals(Warehouse.get(row,"dimension","")))continue;
                var pos=Tools.position(row,"pos");
                if(!w.isLoaded(pos)||!pos.closerThan(p.blockPosition(),6)||!InventoryRoles.storage(w.getBlockState(pos))
                        ||!MachineAccess.permitted(w,pos,"put")||!MachineAccess.close(p,pos)||MachineAccess.near(w,pos,20))continue;
                var store=ContainerWork.storage(p,pos);
                if(store.error()!=null||!row.get("ids").equals(AICraft.JSON.toJsonTree(store.identity(false))))continue;
                var dst=store.container();
                if(!MachineAccess.accepts(w,pos,stack,true)||PortableStorage.destination(dst,"world",stack,stack.getCount(),dst.getContainerSize())==null)continue;
                g.add(SPACE,s);
                return new Step("inventory.put",json(Map.of("pos",row.get("pos"),"item",WorldAccess.item(stack),
                        "amount",stack.getCount(),"purpose","stash")));
            }
        }
        if(TaskPlan.value(s,"left")==0||!rubble||!chest||!s.get("place").getAsBoolean()||reserved.test("minecraft:chest")){
            report(g,p,s,!rubble?"NO_ELIGIBLE_RUBBLE":s.has("chest")?"CHEST_NOT_USABLE":
                    !chest?"NO_CHEST":"NO_ELIGIBLE_STORAGE");return null;
        }
        for(var at:BlockPos.withinManhattan(p.blockPosition(),4)){
            var pos=at.immutable();
            if(Math.abs(pos.getY()-p.getBlockY())>1||pos.equals(p.blockPosition())||!SafePlacement.allowed(p,pos)||!SafePlacement.clear(p,pos)
                    ||!w.getBlockState(pos.above()).isAir()||!SafePlacement.anchor(p,pos.below(),Direction.UP)
                    ||WorldAccess.contact(p,p.getEyePosition(),pos.below(),Direction.UP)==null)continue;
            var a=json(Map.of("op","place","pos",WorldAccess.coords(pos),"item","minecraft:chest","face","up","block","minecraft:air"));
            s.add("placing",a.get("pos"));s.addProperty("place",false);g.add(SPACE,s);
            return new Step("world.act",a);
        }
        report(g,p,s,"NO_SAFE_CHEST_POSITION");
        return null;
    }
    static String recoveryHint(JsonObject goal,ServerPlayer p){
        var row=goal.getAsJsonObject("fieldBlock");
        if(!current(row,p,2400))return "";
        return Warehouse.get(row,"code","")+" "+Warehouse.get(row,"hint","");
    }
    static void check(JsonObject g,RobotBody body,String t,JsonObject a){
        var p=body.player();
        if(g.has("action")||g.has("uncertainWrite")||g.has("transfer")||g.has(DeliveryProof.FIELD))return;
        SiteMemory.check(g,p,t,a);
        var last=g.getAsJsonObject("fieldBlock");
        if(t.equals("inventory.put")&&a.has("pos")&&"stash".equals(Warehouse.get(a,"purpose",""))
                &&current(last,p,600)&&a.get("pos").equals(last.get("pos"))){
            var at=Tools.position(a,"pos");var state=WorldAccess.state(p.level(),at);
            if(state!=null&&!InventoryRoles.storage(state))throw new IllegalArgumentException("INVALID_STASH_DESTINATION 换容器，不能换槽或换物品重试");
        }
        if(!g.has(ProjectPlan.FIELD)||g.has(TaskPlan.QUEUE)||GoalScheduler.open(g)||!MOTION.contains(t)||!a.has("pos")||p.isInWater()||!p.onGround()||p.isOnFire())return;
        var history=g.getAsJsonArray("recentRoutes");if(history==null)return;
        if(p.getHealth()<p.getMaxHealth()||!LocalDefense.threats(body,null).isEmpty())return;
        int repeats=0;
        for(var e:history){
            var row=e.getAsJsonObject();
            if(!current(row,p,1800)||!a.get("pos").equals(row.get("pos"))
                    ||Progress.inventory(p).hashCode()!=TaskPlan.value(row,"inventory"))continue;
            if("OK".equals(Warehouse.get(row,"code",""))||t.equals(Warehouse.get(row,"tool","")))repeats++;
        }
        if(repeats>=2)throw new IllegalArgumentException("UNCHANGED_CONTEXT 库存未变且已重复前往该坐标，先核对来源、容量或换入口");
    }
}
