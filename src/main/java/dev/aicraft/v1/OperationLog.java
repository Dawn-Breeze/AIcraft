package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/** Per-call evidence. Never use this as a substitute for current slot contents. */
final class OperationLog {
    private final JsonObject call;
    private final JsonArray changes=new JsonArray();
    private final Map<String,Integer> produced=new LinkedHashMap<>();
    private final GoalLedger ledger;
    private JsonObject stationRun;
    // A continuous station run may emit 65,536 items. Keep one row per run,
    // summing the actual slot debits and successful drops instead of retaining each entity.
    void stationDrop(String recipe,String item,int count,Map<Integer,Integer> inputs,Object ingredients,String entity){
        if(stationRun==null||!recipe.equals(stationRun.get("recipe").getAsString())){
            record("craft.station",Map.of("recipe",recipe,"item",item,"ingredientsPerCraft",ingredients,
                    "sourceSlots",Map.of(),"dropped",0,"crafts",0));
            stationRun=changes.get(changes.size()-1).getAsJsonObject().getAsJsonObject("change");
        }
        var slots=stationRun.getAsJsonObject("sourceSlots");
        inputs.forEach((index,n)->slots.addProperty(index.toString(),TaskPlan.value(slots,index.toString())+n));
        stationRun.addProperty("crafts",stationRun.get("crafts").getAsInt()+1);
        stationRun.addProperty("dropped",stationRun.get("dropped").getAsInt()+count);
        stationRun.addProperty("lastEntity",entity);
        produced.merge(item,count,Integer::sum);
        confirmed();
    }
    OperationLog(JsonObject call,GoalLedger ledger){this.call=call;this.ledger=ledger;}
    boolean cargo(String id){
        var items=DeliveryProof.cargo(ledger.goal);
        return items!=null&&id!=null&&items.has(id);
    }
    String container(net.minecraft.server.level.ServerLevel world,net.minecraft.core.BlockPos pos,String mode,String item){
        var batch=ledger.goal.getAsJsonObject(DeliveryProof.FIELD);
        boolean bound=batch!=null&&pos!=null&&WorldAccess.dimension(world).equals(Warehouse.get(batch,"dimension",""))
                &&pos.equals(Tools.position(batch,"pos"));
        if(mode.equals("put")&&DeliveryProof.cargo(ledger.goal)!=null&&(item==null||cargo(item))
                &&(!bound||!"inventory.put".equals(Warehouse.get(call,"tool",""))))return "DELIVERY_DESTINATION_CHANGED";
        if(!bound)return null;
        if(mode.equals("take")&&!batch.getAsJsonArray("writes").isEmpty())return "DELIVERY_CARGO_ALREADY_DEPOSITED";
        if(batch.has("identity"))return DeliveryProof.current(batch,world)?null:"DELIVERY_STORAGE_CHANGED";
        if(!batch.getAsJsonArray("writes").isEmpty())return "DELIVERY_IDENTITY_UNKNOWN";
        if(!mode.equals("put"))return null;
        var ids=DeliveryProof.identity(world,pos,true);
        if(ids==null)return "DELIVERY_IDENTITY_UNKNOWN";
        batch.add("identity",ids);
        ledger.save();
        return null;
    }
    // Bind boxes to the verified destination of inventory.take. Same registry id
    // does not distinguish a full cargo box from the robot's empty spare.
    private static String identity(net.minecraft.server.level.ServerPlayer actor,ItemStack stack){
        var ops=net.minecraft.resources.RegistryOps.create(com.mojang.serialization.JsonOps.INSTANCE,actor.registryAccess());
        var data=ItemStack.CODEC.encodeStart(ops,stack.copyWithCount(1)).getOrThrow();
        try{
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(data.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    void received(net.minecraft.server.level.ServerPlayer actor,Container to,int slot,int n){
        if(!"inventory.take".equals(Warehouse.get(call,"tool",""))||!call.has("intentRevision")
                ||ledger.revision()!=call.get("intentRevision").getAsInt())return;
        var s=to.getItem(slot);if(!BoxedItems.shulker(s))return;
        var sources=ledger.goal.getAsJsonObject("takenBoxes");
        if(sources==null)ledger.goal.add("takenBoxes",sources=new JsonObject());
        String id=WorldAccess.item(s);
        var slots=sources.getAsJsonObject(id);
        if(slots==null)sources.add(id,slots=new JsonObject());
        if(to!=actor.getInventory())return;
        String key=Integer.toString(slot);
        var old=slots.getAsJsonObject(key);var row=new JsonObject();
        String fingerprint=identity(actor,s);
        row.addProperty("contents",fingerprint);
        int prior=old!=null&&fingerprint.equals(Warehouse.get(old,"contents",""))?TaskPlan.value(old,"amount"):0;
        row.addProperty("amount",Math.min(s.getCount(),prior+n));slots.add(key,row);
    }
    int transferable(net.minecraft.server.level.ServerPlayer actor,int slot,ItemStack s){
        var sources=ledger.goal.getAsJsonObject("takenBoxes");
        String id=WorldAccess.item(s);
        if(sources==null||!sources.has(id))return s.getCount();
        var row=sources.getAsJsonObject(id).getAsJsonObject(Integer.toString(slot));
        return row!=null&&identity(actor,s).equals(Warehouse.get(row,"contents",""))?
                Math.min(s.getCount(),TaskPlan.value(row,"amount")):0;
    }
    void sentBox(String item,int slot,int n){
        var sources=ledger.goal.getAsJsonObject("takenBoxes");
        if(sources==null||!sources.has(item))return;
        var slots=sources.getAsJsonObject(item);
        var row=slots.getAsJsonObject(Integer.toString(slot));
        if(row!=null)row.addProperty("amount",Math.max(0,TaskPlan.value(row,"amount")-n));
    }
    boolean machineAllowed(String machine,String zone,String item,boolean boxes,String tool){
        if(!cargo(item))return true;
        var spec=ledger.goal.getAsJsonObject(TaskPlan.FIELD);
        return spec!=null&&machine.equals(Warehouse.get(spec,"machine",""))&&zone.equals(Warehouse.get(spec,"zone",""))
                &&tool.equals(Warehouse.get(call,"tool",""))&&boxes=="full_box".equals(Warehouse.get(spec,"unit","item"));
    }
    // Persist the intent before crossing a vanilla write boundary. A crash between
    // this and the terminal receipt leaves a reviewable action, never a replay permit.
    void intent(String type,Object detail){
        if(!call.get("worldAction").getAsBoolean())return;
        var pending=ledger.goal.getAsJsonObject("action");
        if(pending==null||!call.get("job").equals(pending.get("job"))||ledger.revision()!=call.get("intentRevision").getAsInt())
            throw new IllegalStateException("ACTION_CHANGED");
        var intent=AICraft.JSON.toJsonTree(Map.of("operation",call.get("job").getAsString()+"/"+changes.size(),
                "type",type,"before",detail));
        pending.add("writeIntent",intent);
        call.add("writeIntent",intent);
        if(!produced.isEmpty())pending.add("produced",AICraft.JSON.toJsonTree(produced));
        ledger.save();
    }
    boolean pending(){return call.has("writeIntent");}
    void confirmed(){
        call.remove("writeIntent");
    }
    void record(String type,Object evidence){
        var row=new JsonObject();
        row.addProperty("operation",call.get("job").getAsString()+"/"+changes.size());
        row.add("intentRevision",call.get("intentRevision"));
        row.addProperty("type",type);
        row.add("change",AICraft.JSON.toJsonTree(evidence));
        changes.add(row);
    }
    void crafted(String item,int n,Object detail){
        produced.merge(item,n,Integer::sum);
        record("craft",detail);
        confirmed();
    }
    void attach(){
        if(changes.isEmpty())return;
        call.add("changes",changes);
        if(!produced.isEmpty())call.add("produced",AICraft.JSON.toJsonTree(produced));
    }
    static int move(RobotBody body,String type,String target,Container from,int i,Container to,int j,int limit){
        ItemStack before=from.getItem(i).copy();
        int prior=to.getItem(j).getCount();
        if(body.operations!=null)body.operations.intent(type,Map.of("target",target,"from",i,"to",j,
                "source",ItemFacts.stack(body.player().level(),before),"destinationCount",prior,"limit",limit));
        int n=ProjectStock.move(from,i,to,j,limit);
        if(body.operations!=null)body.operations.confirmed();
        if(n>0&&body.operations!=null)body.operations.record(type,Map.of(
                "target",target,"stack",ItemFacts.stack(body.player().level(),before.copyWithCount(n)),
                "from",List.of(PortableStorage.scope(from),i,before.getCount(),from.getItem(i).getCount()),
                "to",List.of(PortableStorage.scope(to),j,prior,to.getItem(j).getCount()),"moved",n));
        return n;
    }
}
