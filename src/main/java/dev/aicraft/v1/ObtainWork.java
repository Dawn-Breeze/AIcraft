package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;

/** Resolve final inventory quantities. Recount after every child; never retry an uncertain effect. */
final class ObtainWork implements Work {
    static void register(Tools tools,ProjectDesk desk) {
        tools.register("items.obtain","按 targets 指定背包普通物品最终数量，每种 1..256。先取登记库存。gather=true 允许本地递归补原料、制作工具和采集自然资源。process=true 允许使用随身熔炉和煤或木炭在安全空位烧制缺口，完成后尝试回收临时设施。再用现有材料合成。可用 fetch=false 或 craft=false 禁用阶段。仅指定 hall 才用绿宝石补购，maxPrice 为每笔上限。缺料返回 deficits。","targets","fetch craft process gather hall maxPrice",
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
    private boolean craft,changed,process;
    private Work child;
    private ResourcePreparation preparation;
    private Map<String,Integer> shortages=Map.of();
    private Map<String,String> unavailable=Map.of();
    private final Queue<BatchRecipes.Step> steps=new ArrayDeque<>();
    private BatchRecipes recipes;
    private CookingWork.Station station;
    private void prepareProcessing(){
        var stock=new HashMap<String,Integer>();
        for(var stack:body.player().getInventory().getNonEquipmentItems())
            if(CraftBatch.usable(stack))stock.merge(WorldAccess.item(stack),stack.getCount(),Integer::sum);
        recipes=new BatchRecipes(body.player(),true);
        var plan=recipes.plan(stock,targets);
        shortages=recipes.shortages;
        var manager=FacilityManager.get(body);
        if(manager!=null)station=manager.furnace(body.player());
        if(plan.stream().noneMatch(s->recipes.cookTicks(s)>0))return;
        if(!craft && plan.stream().anyMatch(s->recipes.cookTicks(s)==0))return;
        if(plan.size()>64)return;
        steps.addAll(plan);
    }
    private String item="",stage="";
    private Object lastEvidence;

    ObtainWork(RobotBody b,ProjectDesk d,Knowledge k,JsonObject args) {
        body=b;desk=d;knowledge=k;
        targets=CraftBatch.requested(args);
        for(String key:targets.keySet())if(d.protectedKey(key))throw new IllegalArgumentException("母方块材料需手动处理");
        if(!args.has("fetch")||Tools.bool(args,"fetch"))fetch.addAll(targets.keySet());
        process=args.has("process")&&Tools.bool(args,"process");
        craft=!args.has("craft")||Tools.bool(args,"craft");
        if(args.has("gather")&&Tools.bool(args,"gather"))
            preparation=new ResourcePreparation(b,d,k,targets,!fetch.isEmpty(),process,craft);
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
        if(!shortages.isEmpty()&&!deficits().isEmpty())out.put("shortages",shortages);
        if(!unavailable.isEmpty()&&!deficits().isEmpty())out.put("sourceLimits",unavailable);
        if(child!=null)out.put("active",Map.of("stage",stage,"item",item,"progress",child.progress()));
        if(station!=null)out.put("station",WorldAccess.coords(station.pos()));
        if(lastEvidence!=null)out.put("lastResult",lastEvidence);
        return out;
    }
    private Receipt stop(String reason){return changed?Receipt.partial(reason,progress()):Receipt.blocked(reason,progress());}
    @Override public void cancel(){if(child!=null)child.cancel();child=null;}
    @Override public List<List<Integer>> recoveryTargets(){return child==null?List.of():child.recoveryTargets();}
    @Override public List<String> recoveryEntities(){return child==null?List.of():child.recoveryEntities();}
    @Override public boolean yieldForDefense(){return child==null||child.yieldForDefense();}
    @Override public boolean needsShore(){return child!=null&&child.needsShore();}
    @Override public boolean allowsTransit(String dim){return child!=null&&child.allowsTransit(dim);}
    @Override public Receipt tick(){
        if(child!=null){
            var result=child.tick();
            if(result==null)return null;
            if(child instanceof CookingWork cooked&&result.state().equals("verified"))station=cooked.station();
            cancel();
            changed|=!result.state().equals("blocked");
            lastEvidence=result.evidence();
            var step=Map.<String,Object>of("stage",stage,"item",item,"state",result.state(),"code",result.code(),"remaining",deficits());
            history.add(step);desk.log("obtain.step",step);
            if(stage.equals("pickup") && Set.of("NO_MATCHING_GROUND_ITEM","GROUND_COLLECTION_TIMEOUT").contains(result.code()))return null;
            if(stage.equals("gather")&&result.state().equals("blocked")
                    &&Set.of("PROSPECT_REGION_EXHAUSTED","NO_SUITABLE_TOOL").contains(result.code()))return null;
            if(!result.state().equals("verified")&&!(stage.equals("fetch")&&result.code().equals("登记出口库存不足"))
                    &&!(stage.equals("craft")&&!buy.isEmpty()&&result.state().equals("blocked")
                        &&Set.of("BATCH_PLAN_INCOMPLETE","CRAFTING_TABLE_REQUIRED").contains(result.code())))
                return stop(result.code());
        }
        var missing=deficits();
        if(missing.isEmpty()){shortages=Map.of();return Receipt.verified(progress());}
        for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return stop("ACTIVE_CONSIGNMENT");
        if(steps.isEmpty()){
            for(var e:missing.entrySet()){
                var pocket=ResourcePreparation.withdraw(body,e.getKey(),e.getValue());
                if(pocket!=null){stage="portable";item=e.getKey();child=pocket;return null;}
            }
        }
        var args=new JsonObject();
        if(!fetch.isEmpty()){
            stage="fetch";item=fetch.remove();
            if(!missing.containsKey(item))return null;
            args.addProperty("item",item);args.addProperty("amount",missing.get(item));
            args.addProperty("loose",true);args.addProperty("delivery","keep");
            child=new FetchWork(desk,body,args,knowledge);
        }else if(preparation!=null){
            var job=preparation.next();
            shortages=preparation.missing;
            if(job==null){unavailable=Map.copyOf(preparation.sources);preparation=null;return null;}
            stage=job.kind();item=job.id();child=job.work();
        }else if(process){
            process=false;stage="smelt";item="";
            prepareProcessing();
        }else if(!steps.isEmpty()){
            var step=steps.remove();
            item=step.output();
            int ticks=recipes.cookTicks(step);
            stage=ticks>0?"smelt":"craft";
            child=ticks>0?CookingWork.plan(body,step,ticks,targets,station):
                    new CraftBatch(body,step,targets.getOrDefault("minecraft:crafting_table",0));
        }else if(craft){
            craft=false;
            if(!unavailable.isEmpty()&&!shortages.isEmpty()){
                if(!buy.isEmpty())return null;
                return stop("SOURCE_UNAVAILABLE");
            }
            stage="craft";item="";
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
