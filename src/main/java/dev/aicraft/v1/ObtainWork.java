package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;

/** Resolve final inventory quantities. Recount after every child; never retry an uncertain effect. */
final class ObtainWork implements Work {
    static void register(Tools tools,ProjectDesk desk) {
        tools.register("items.obtain","按 targets 指定背包普通物品最终数量，每种 1..256。先取登记库存，再用现有材料合成。可用 fetch=false 或 craft=false 禁用阶段。仅指定 hall 才用绿宝石补购，maxPrice 为每笔上限。缺料返回 deficits。","targets","fetch craft hall maxPrice",
                (body,args)->new ObtainWork(body,desk,tools.knowledge,args));
    }
    private final RobotBody body;
    private final ProjectDesk desk;
    private final Knowledge knowledge;
    private final Map<String,Integer> targets;
    private final Queue<String> fetch=new ArrayDeque<>(),buy=new ArrayDeque<>();
    private final List<Map<String,Object>> history=new ArrayList<>();
    private final String hall;
    private final int maxPrice;
    private boolean craft,changed;
    private Work child;
    private String item="",stage="";
    private Object lastEvidence;

    ObtainWork(RobotBody b,ProjectDesk d,Knowledge k,JsonObject args) {
        body=b;desk=d;knowledge=k;
        targets=CraftBatch.requested(args);
        for(String key:targets.keySet())if(d.protectedKey(key))throw new IllegalArgumentException("母方块材料需手动处理");
        if(!args.has("fetch")||Tools.bool(args,"fetch"))fetch.addAll(targets.keySet());
        craft=!args.has("craft")||Tools.bool(args,"craft");
        hall=args.has("hall")?d.machines.resolveId(Tools.string(args,"hall",80)):"";
        maxPrice=args.has("maxPrice")?Tools.integer(args.get("maxPrice"),"maxPrice",1,64):64;
        if(!hall.isEmpty()){
            d.machines.hall(hall);
            buy.addAll(targets.keySet());
        } else if(args.has("maxPrice"))throw new IllegalArgumentException("EXPECTED_HALL");
    }
    private Map<String,Integer> deficits(){
        var missing=new LinkedHashMap<>(targets);
        var inv=body.player().getInventory();
        for(int i=0;i<36;i++){
            var stack=inv.getItem(i);
            if(!body.cargoSlot().test(i)&&CraftBatch.usable(stack))
                missing.computeIfPresent(WorldAccess.item(stack),(k,n)->n<=stack.getCount()?null:n-stack.getCount());
        }
        return missing;
    }
    @Override public Object progress(){
        var out=new LinkedHashMap<String,Object>();
        out.put("targets",targets);out.put("deficits",deficits());out.put("history",List.copyOf(history));
        if(child!=null)out.put("active",Map.of("stage",stage,"item",item,"progress",child.progress()));
        if(lastEvidence!=null)out.put("lastResult",lastEvidence);
        return out;
    }
    private Receipt stop(String reason){return changed?Receipt.partial(reason,progress()):Receipt.blocked(reason,progress());}
    @Override public void cancel(){if(child!=null)child.cancel();child=null;}
    @Override public List<List<Integer>> recoveryTargets(){return child==null?List.of():child.recoveryTargets();}
    @Override public List<String> recoveryEntities(){return child==null?List.of():child.recoveryEntities();}
    @Override public boolean allowsTransit(String dim){return child!=null&&child.allowsTransit(dim);}
    @Override public Receipt tick(){
        if(child!=null){
            var result=child.tick();
            if(result==null)return null;
            cancel();
            changed|=!result.state().equals("blocked");
            lastEvidence=result.evidence();
            var step=Map.<String,Object>of("stage",stage,"item",item,"state",result.state(),"code",result.code(),"remaining",deficits());
            history.add(step);desk.log("obtain.step",step);
            if(!result.state().equals("verified")&&!(stage.equals("fetch")&&result.code().equals("登记出口库存不足"))
                    &&!(stage.equals("craft")&&!buy.isEmpty()&&result.state().equals("blocked")
                        &&Set.of("BATCH_PLAN_INCOMPLETE","CRAFTING_TABLE_REQUIRED").contains(result.code())))
                return stop(result.code());
        }
        var missing=deficits();
        if(missing.isEmpty())return Receipt.verified(progress());
        for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return stop("ACTIVE_CONSIGNMENT");
        var args=new JsonObject();
        if(!fetch.isEmpty()){
            stage="fetch";item=fetch.remove();
            if(!missing.containsKey(item))return null;
            args.addProperty("item",item);args.addProperty("amount",missing.get(item));
            args.addProperty("loose",true);args.addProperty("delivery","keep");
            child=new FetchWork(desk,body,args,knowledge);
        }else if(craft){
            craft=false;stage="craft";item="";
            args.add("targets",AICraft.JSON.toJsonTree(targets));
            child=new CraftBatch(body,args);
        }else if(!buy.isEmpty()){
            stage="trade";item=buy.remove();
            if(!missing.containsKey(item))return null;
            args.addProperty("id",hall);args.addProperty("maxPrice",maxPrice);
            args.addProperty("item",item);args.addProperty("amount",missing.get(item));
            child=new VillagerTrade(body,desk.machines,args);
        }else return stop("OBTAIN_INCOMPLETE");
        return null;
    }
}
