package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;

/** A receipt for a read is actionable only when it confirms this task's actual deposits. */
final class DeliveryProof {
    static final String FIELD="delivery";
    private static final int MAX_ITEMS=32;

    private static boolean same(JsonObject batch,JsonObject args,String dimension) {
        return batch!=null && batch.get("dimension").getAsString().equals(dimension)
                && batch.get("pos").equals(args.get("pos"));
    }

    static int held(net.minecraft.server.level.ServerPlayer actor,String item){
        int count=0;
        for(var bag:PortableStorage.bags(actor))for(int i=0;i<ProjectStock.limit(bag);i++){
            var s=bag.getItem(i);
            if(item.equals(WorldAccess.item(s))&&!PortableStorage.reserved(s))count+=s.getCount();
        }
        return count;
    }
    // A status read cannot resolve a lost write. Require the same bound object
    // and matching deltas on both sides, then let the normal inspection verify totals.
    static boolean reconcilePut(JsonObject goal,JsonObject previous,JsonObject read,net.minecraft.server.level.ServerPlayer actor){
        var batch=goal.getAsJsonObject(FIELD);
        var intent=previous.getAsJsonObject("writeIntent");
        if(intent==null||!"inventory.put".equals(Warehouse.get(intent,"type",""))
                ||!"inventory.inspect".equals(Warehouse.get(read,"tool",""))||!current(batch,actor.level())
                ||!same(batch,read.getAsJsonObject("args"),Warehouse.get(read,"dimension","")))return false;
        var before=intent.getAsJsonObject("before");
        if(!batch.get("pos").equals(before.get("position"))||!batch.get("dimension").equals(before.get("dimension")))return false;
        var ev=read.getAsJsonObject("receipt").getAsJsonObject("evidence");
        if(!ev.has("totals"))return false;
        String id=before.get("item").getAsString();
        int moved=TaskPlan.value(ev.getAsJsonObject("totals"),id)-before.get("container").getAsInt();
        if(moved<0||moved>before.get("amount").getAsInt()||before.get("held").getAsInt()-held(actor,id)!=moved)return false;
        var writes=batch.getAsJsonArray("writes");
        if(moved>0&&!writes.contains(previous.get("job"))){
            var baseline=batch.getAsJsonObject("baseline");
            if(!baseline.has(id))baseline.add(id,before.get("container"));
            var amounts=batch.getAsJsonObject("deposited");
            amounts.addProperty(id,TaskPlan.value(amounts,id)+moved);
            writes.add(previous.get("job"));
            batch.add("kind",ev.get("kind"));
        }
        for(String k:List.of("pendingPut","outOfRangeJob","approachJob"))batch.remove(k);
        goal.remove("deliveryBlocked");
        return true;
    }
    static JsonObject cargo(JsonObject goal){
        var spec=goal.getAsJsonObject(TaskPlan.FIELD);
        if(spec!=null&&(spec.has("pos")||spec.has("machine")))return spec.getAsJsonObject("items");
        var batch=goal.getAsJsonObject(FIELD);
        return batch==null?null:batch.getAsJsonObject("required");
    }
    static void authorize(JsonObject goal,String tool,JsonObject args,String dim,MachineRuntime machines){
        if(tool.equals("machine.deposit")&&args.has("items")){
            for(var entry:MachineDeposit.order(args).entrySet()){
                var one=args.deepCopy();one.remove("items");
                one.addProperty("item",entry.getKey());one.addProperty("amount",entry.getValue());
                authorize(goal,tool,one,dim,machines);
            }
            return;
        }
        var items=cargo(goal);
        if(items==null)return;
        var spec=goal.getAsJsonObject(TaskPlan.FIELD);
        var batch=goal.getAsJsonObject(FIELD);
        var dest=spec!=null&&(spec.has("pos")||spec.has("machine"))?spec:batch;
        if(tool.equals("inventory.move")&&(TaskPlan.destination(dest,args,dim)||!Tools.bool(args,"toPack")
                &&(!args.has("item")||items.has(Tools.optionalId(args,"item")))))
            throw new IllegalArgumentException("DELIVERY_REQUIRES_TRACKED_PUT");
        if(tool.equals("inventory.take")&&TaskPlan.destination(dest,args,dim)&&batch!=null&&!batch.getAsJsonArray("writes").isEmpty())
            throw new IllegalArgumentException("DELIVERY_CARGO_ALREADY_DEPOSITED");
        if(tool.equals("craft.execute")&&"drop".equals(Warehouse.get(args,"delivery","inventory"))&&args.has("output")
                &&items.has(Tools.optionalId(args,"output")))throw new IllegalArgumentException("DELIVERY_CARGO_RESERVED");
        if(!Set.of("inventory.put","machine.deposit","machine.feed",TransferWork.TOOL,FetchWork.TOOL,"pack.give","pack.drop",
                "world.act","build.place_on","world.use_item","world.interact").contains(tool))return;
        if(tool.equals(FetchWork.TOOL)&&"keep".equals(Warehouse.get(args,"delivery","")))return;
        String id=Tools.optionalId(args,"item");
        if(id==null&&Set.of("world.act","world.interact","world.use_item").contains(tool))return;
        if(id==null)throw new IllegalArgumentException("DELIVERY_ITEM_REQUIRED");
        if(!items.has(id)){
            if(tool.equals("inventory.put")&&"delivery".equals(Warehouse.get(args,"purpose","")))
                throw new IllegalArgumentException("EXPECTED_DECLARED_DELIVERY_ITEM");
            return;
        }
        int done;
        if(dest.has("machine")){
            if(!Set.of("machine.deposit","machine.feed").contains(tool)
                    ||!dest.get("machine").getAsString().equals(machines.resolveId(Tools.string(args,"id",80)))
                    ||!dest.get("zone").equals(args.get("zone")))throw new IllegalArgumentException("DELIVERY_DESTINATION_CHANGED");
            if(goal.get("machineRevision").getAsInt()!=machines.revision(dest.get("machine").getAsString()))
                throw new IllegalArgumentException("MACHINE_REVISION_CHANGED");
            done=TaskPlan.value(goal.getAsJsonObject("machineReceived"),id);
        }else{
            if(!tool.equals("inventory.put")||!TaskPlan.destination(dest,args,dim))
                throw new IllegalArgumentException("DELIVERY_DESTINATION_CHANGED");
            if(!"delivery".equals(Warehouse.get(args,"purpose","delivery")))throw new IllegalArgumentException("DELIVERY_CARGO_RESERVED");
            done=batch==null?0:TaskPlan.value(batch.getAsJsonObject("deposited"),id);
        }
        int amount=Tools.integer(args.get("amount"),"amount",1,100000);
        if(done+amount>items.get(id).getAsInt())throw new IllegalArgumentException("DELIVERY_AMOUNT_EXCEEDED");
        if(dest.has("produce")&&done+amount>TaskPlan.value(goal.getAsJsonObject("produced"),id))
            throw new IllegalArgumentException("PRODUCTION_EVIDENCE_REQUIRED");
    }
    static com.google.gson.JsonArray identity(ServerLevel world,BlockPos pos,boolean bind){
        var ids=new com.google.gson.JsonArray();
        for(var p:SupplyScope.parts(world,pos).stream().sorted().toList()){
            if(!world.isLoaded(p)||!(world.getBlockEntity(p) instanceof BoundStorage part))return null;
            String key=bind?part.aicraft$bindStorage():part.aicraft$getStorageId();
            if(key==null)return null;
            ids.add(p.asLong()+"/"+key);
        }
        return ids;
    }
    static boolean current(JsonObject batch,ServerLevel world){
        if(batch==null||!batch.has("identity")||world==null||!WorldAccess.dimension(world).equals(Warehouse.get(batch,"dimension","")))return false;
        var p=Tools.position(batch,"pos");
        return world.isLoaded(p)&&MachineAccess.permitted(world,p,"read")&&batch.get("identity").equals(identity(world,p,false));
    }

    static boolean stillDelivered(JsonObject batch,ServerLevel world){
        if(!current(batch,world))return false;
        var totals=new HashMap<String,Integer>();
        for(var p:SupplyScope.parts(world,Tools.position(batch,"pos"))){
            if(!(world.getBlockEntity(p) instanceof net.minecraft.world.Container c)||!Warehouse.safe(c))return false;
            for(int i=0;i<c.getContainerSize();i++){
                var s=c.getItem(i);
                if(!s.isEmpty())totals.merge(WorldAccess.item(s),s.getCount(),Integer::sum);
            }
        }
        for(var row:batch.getAsJsonObject("deposited").entrySet()){
            int after=totals.getOrDefault(row.getKey(),0);
            if(after-TaskPlan.value(batch.getAsJsonObject("baseline"),row.getKey())<row.getValue().getAsInt())return false;
        }
        return true;
    }
    static JsonObject prepare(JsonObject goal,JsonObject reply,JsonObject args,String dimension) {
        var batch=goal.getAsJsonObject(FIELD);
        if (!args.has("pos")) {
            if (reply.has("deliveryItems")) throw new IllegalArgumentException("DELIVERY_POSITION_REQUIRED");
            return null;
        }
        if (!same(batch,args,dimension)) {
            if (batch!=null && batch.has("required") && !batch.has("verifiedBy"))
                throw new IllegalArgumentException("DELIVERY_DESTINATION_CHANGED");
            batch=new JsonObject();
            batch.addProperty("dimension",dimension);
            batch.add("pos",args.get("pos").deepCopy());
            batch.add("deposited",new JsonObject());
            batch.add("baseline",new JsonObject());
            batch.add("writes",new JsonArray());
        } else batch=batch.deepCopy();
        if (reply.has("deliveryItems")) {
            var items=SkillBook.object(reply,"deliveryItems");
            if (items.isEmpty() || items.size()>MAX_ITEMS) throw new IllegalArgumentException("EXPECTED_DELIVERY_ITEMS");
            var required=new JsonObject();
            for (var entry:items.entrySet()) {
                var id=net.minecraft.resources.Identifier.tryParse(entry.getKey());
                if (id==null || required.has(id.toString())) throw new IllegalArgumentException("INVALID_DELIVERY_ITEM");
                required.addProperty(id.toString(),Tools.integer(entry.getValue(),"deliveryItems",1,100000));
            }
            if (batch.has("required") && !batch.get("required").equals(required))
                throw new IllegalArgumentException("DELIVERY_REQUIREMENTS_CHANGED");
            batch.add("required",required);
        }
        if (batch.has("required")) {
            String item=Tools.optionalId(args,"item");
            var required=batch.getAsJsonObject("required");
            var deposited=batch.getAsJsonObject("deposited");
            if (item==null || !required.has(item)) throw new IllegalArgumentException("EXPECTED_DECLARED_DELIVERY_ITEM");
            int done=deposited.has(item)?deposited.get(item).getAsInt():0;
            if (done+Tools.integer(args.get("amount"),"amount",1,100000)>required.get(item).getAsInt())
                throw new IllegalArgumentException("DELIVERY_AMOUNT_EXCEEDED");
        }
        return batch;
    }

    static void record(JsonObject goal,JsonObject call,int revision) {
        var batch=goal.getAsJsonObject(FIELD);
        if (batch==null || call.get("intentRevision").getAsInt()!=revision) return;
        String tool=call.get("tool").getAsString();
        var args=call.getAsJsonObject("args");
        if (!same(batch,args,call.get("dimension").getAsString())) return;
        if (tool.equals("inventory.put") || tool.equals("inventory.inspect")) batch.remove("verifiedBy");
        if (Set.of("inventory.take","inventory.move").contains(tool)) {
            goal.remove(FIELD);
            return;
        }
        var receipt=call.getAsJsonObject("receipt");
        if (tool.equals("inventory.put") && receipt.get("code").getAsString().equals("TARGET_OUT_OF_RANGE")) {
            // No container interaction took place. Only this failure is safe to replay after travel.
            batch.add("pendingPut",args.deepCopy());
            batch.add("outOfRangeJob",call.get("job"));
        }
        if (!receipt.get("state").getAsString().equals("verified")
                && !(tool.equals("inventory.put") && "PARTIAL_TRANSFER".equals(Warehouse.get(receipt,"code",""))
                    && receipt.getAsJsonObject("evidence").get("moved").getAsInt()>0)) return;
        if (!tool.equals("inventory.put") && !tool.equals("inventory.inspect")) return;
        var ev=receipt.getAsJsonObject("evidence");
        if (!batch.get("pos").equals(ev.get("position")) || !batch.get("dimension").equals(ev.get("dimension"))) return;
        var totals=batch.getAsJsonObject("deposited");
        var jobs=batch.getAsJsonArray("writes");
        var baseline=batch.getAsJsonObject("baseline");
        if (tool.equals("inventory.put")) {
            if(jobs.contains(call.get("job")))return;
            var after=ev.getAsJsonObject("to").getAsJsonObject("after");
            String item=after.get("item").getAsString();
            int moved=ev.get("moved").getAsInt();
            if (moved<=0 || moved!=ev.get("removed").getAsInt() || !ev.has("itemCountBefore")) return;
            if (!baseline.has(item)) baseline.add(item,ev.get("itemCountBefore"));
            totals.addProperty(item,moved+(totals.has(item)?totals.get(item).getAsInt():0));
            jobs.add(call.get("job"));
            var pending=batch.getAsJsonObject("pendingPut");
            if (pending!=null && (!pending.has("item") || item.equals(Tools.optionalId(pending,"item")))) {
                batch.remove("pendingPut");
                batch.remove("outOfRangeJob");
                batch.remove("approachJob");
            }
            batch.add("kind",ev.get("kind"));
            if (batch.has("required") && totals.equals(batch.get("required"))) batch.addProperty("inspect",true);
            return;
        }
        if (jobs.isEmpty() || !ev.get("kind").equals(batch.get("kind")) || !ev.has("totals")
                || batch.has("required") && !totals.equals(batch.get("required"))) return;
        var actual=ev.getAsJsonObject("totals");
        for (var e:totals.entrySet()) {
            int before=baseline.get(e.getKey()).getAsInt();
            if (!actual.has(e.getKey()) || actual.get(e.getKey()).getAsInt()-before<e.getValue().getAsInt()) return;
        }
        batch.add("verifiedBy",call.get("job"));
        call.add("deliveryProof",batch.deepCopy());
    }
}
