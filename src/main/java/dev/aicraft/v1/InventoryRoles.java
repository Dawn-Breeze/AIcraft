package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** A stash is a retrieval hint, never delivery proof or a grant to reopen a container. */
final class InventoryRoles {
    static boolean storage(net.minecraft.world.level.block.state.BlockState state){
        var block=state.getBlock();
        return block==net.minecraft.world.level.block.Blocks.CHEST||block==net.minecraft.world.level.block.Blocks.BARREL
                ||block instanceof net.minecraft.world.level.block.ShulkerBoxBlock;
    }
    static Work.Receipt invalidStash(net.minecraft.world.level.block.state.BlockState state){
        return Work.Receipt.blocked("INVALID_STASH_DESTINATION",Map.of("kind",WorldAccess.id(state),
                "purpose","stash","moved",0,"retryable",false,"hint","不能换槽重试。选普通箱、木桶或潜影盒，或用 pack.organize 整理。"));
    }
    static void beforePut(RobotBody b,JsonObject args,JsonObject g,ProjectDesk desk,java.util.function.Predicate<String> reserved){
        if(!args.has("purpose"))return;
        String use=Tools.string(args,"purpose",16);
        if(!Set.of("input","stash","delivery").contains(use))throw new IllegalArgumentException("EXPECTED_INPUT_STASH_DELIVERY");
        if(!"stash".equals(use))return;
        String id=Tools.optionalId(args,"item");
        if(id==null||!args.has("pos"))throw new IllegalArgumentException("STASH_EXPECTS_ITEM_AND_POS");
        var pack=b.player().getInventory();
        for(int i=0;i<36;i++){
            var stack=pack.getItem(i);
            if(!stack.isEmpty()&&id.equals(WorldAccess.item(stack))&&(b.cargoSlot().test(i)
                    ||desk.logistics.protectedMaterial(stack)&&!desk.logistics.stowableTool(b,i,reserved)))
                throw new IllegalArgumentException("STASH_PROTECTED_EQUIPMENT_OR_CARGO");
        }
        for(String k:List.of(TaskPlan.FIELD,TaskPlan.QUEUE,GoalScheduler.PENDING,"stageObjective"))
            if(g.has(k)&&g.get(k).toString().contains("\""+id+"\""))
                throw new IllegalArgumentException("STASH_RESERVED_FOR_PLAN");
    }
    static void record(JsonObject g,JsonObject call,Work.Receipt result){
        String tool=call.get("tool").getAsString();
        if(!Set.of("inventory.put","inventory.take","inventory.move").contains(tool))return;
        var args=call.getAsJsonObject("args");
        if(!args.has("pos"))return;
        String id=Warehouse.get(args,"item","");
        var records=g.getAsJsonArray("stashes");
        if(records==null)g.add("stashes",records=new JsonArray());
        if(!result.state().equals("verified")&&!result.state().equals("partial"))return;
        int moved=0;
        if(result.evidence() instanceof Map<?,?> m&&m.get("moved") instanceof Number n)moved=n.intValue();
        boolean put=tool.equals("inventory.put")&&"stash".equals(Warehouse.get(args,"purpose",""));
        if(!put&&!tool.equals("inventory.take")&&!tool.equals("inventory.move"))return;
        for(int i=records.size()-1;i>=0;i--){
            var row=records.get(i).getAsJsonObject();
            if(!row.get("dimension").equals(call.get("dimension"))||!row.get("pos").equals(args.get("pos")))continue;
            if(!id.isEmpty()&&!id.equals(row.get("item").getAsString()))continue;
            if(id.isEmpty()||tool.equals("inventory.move")){records.remove(i);continue;}
            int left=put?row.get("amount").getAsInt()+moved:row.get("amount").getAsInt()-moved;
            if(left<=0)records.remove(i);else row.addProperty("amount",left);
            return;
        }
        if(put&&moved>0){
            records.add(AICraft.JSON.toJsonTree(Map.of("dimension",call.get("dimension"),"pos",args.get("pos"),"item",id,"amount",moved)));
            if(records.size()>24)records.remove(0);
        }
    }
}
