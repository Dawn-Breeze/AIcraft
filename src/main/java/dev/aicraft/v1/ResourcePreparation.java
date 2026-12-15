package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;

/** Resolve missing prerequisites at action boundaries. Never spend a model turn per ingredient. */
final class ResourcePreparation {
    record Job(String kind,String id,Work work){}
    private final RobotBody body;
    private final ProjectDesk desk;
    private final Knowledge knowledge;
    private final boolean fetch,process,craft;
    private final Set<String> tried=new HashSet<>();
    private final Set<String> building=new HashSet<>();
    private final JsonObject search=new JsonObject();
    private final BatchRecipes book;
    private final Map<String,Integer> targets;
    private Map<String,Integer> stock;
    Map<String,Integer> missing=Map.of();
    private int rounds;
    ResourcePreparation(RobotBody b,ProjectDesk d,Knowledge k,Map<String,Integer> targets,boolean fetch,boolean process,boolean craft){
        this.body=b;desk=d;knowledge=k;this.fetch=fetch;this.process=process;this.craft=craft;this.targets=targets;
        book=new BatchRecipes(b.player(),process);
    }
    private static JsonObject targets(String item,int n){
        var args=new JsonObject();args.add("targets",AICraft.JSON.toJsonTree(Map.of(item,n)));return args;
    }
    Job next(){
        if(++rounds>32)return new Job("limit","",Work.immediate(()->Work.Receipt.blocked("RESOURCE_STEP_LIMIT")));
        stock=new HashMap<>();
        for(var stack:body.player().getInventory().getNonEquipmentItems())
            if(CraftBatch.usable(stack))stock.merge(WorldAccess.item(stack),stack.getCount(),Integer::sum);
        building.clear();
        return resolve(targets,false);
    }
    private Job resolve(Map<String,Integer> goals,boolean prerequisite){
        if(building.size()>6)return null;
        var exact=craft||process?book.plan(stock,goals):List.<BatchRecipes.Step>of();
        var needs=new LinkedHashMap<String,Integer>();
        if(!craft&&!process){
            goals.forEach((k,v)->{if(v>stock.getOrDefault(k,0))needs.put(k,v-stock.getOrDefault(k,0));});
        }else if(book.missing()!=null){
            needs.putAll(book.shortages);
        }
        if(!prerequisite)missing=Map.copyOf(needs);
        for(var e:needs.entrySet()){
            String id=e.getKey();int count=e.getValue();
            if(desk.protectedKey(id))continue;
            if(fetch&&!targets.containsKey(id)&&tried.add("fetch/"+id)
                    &&desk.machines.sourcesByType("").stream().anyMatch(m->desk.machines.zones(m).stream().anyMatch(z->z.source()&&z.supports(id)))){
                var a=new JsonObject();a.addProperty("item",id);a.addProperty("amount",count);
                a.addProperty("loose",true);a.addProperty("delivery","keep");
                return new Job("fetch",id,new FetchWork(desk,body,a,knowledge));
            }
            var work=gather(id,count);
            if(work!=null)return work;
        }
        if(!needs.isEmpty())return null;
        if(!exact.isEmpty() && craft && exact.stream().anyMatch(BatchRecipes.Step::table)
                && CraftBatch.nearbyTable(body.player())==null){
            var table=equipment("minecraft:crafting_table",1);
            if(table!=null)return table;
        }
        int ticks=exact.stream().mapToInt(s->book.cookTicks(s)*s.runs()).sum();
        if(ticks>0){
            var facilities=FacilityManager.get(body);
            if(craft && (facilities==null||facilities.furnace(body.player())==null)){
                var furnace=equipment("minecraft:furnace",1);
                if(furnace!=null)return furnace;
            }
            int fuel=Math.max(0,available("minecraft:coal"))+Math.max(0,available("minecraft:charcoal"));
            int needed=Math.ceilDiv(ticks,1600);
            if(needed>fuel){
                var coal=gather("minecraft:coal",needed-fuel);
                if(coal!=null)return coal;
            }
        }
        if(prerequisite && !exact.isEmpty() && ticks==0){
            String id=goals.keySet().iterator().next();
            if(tried.add("make/"+id+"/"+stock.hashCode()))
                return new Job("prepare",id,new CraftBatch(body,targets(id,goals.get(id))));
        }
        return null;
    }
    private int available(String id){return stock.getOrDefault(id,0)-targets.getOrDefault(id,0);}
    private Job equipment(String id,int n){
        if(available(id)>=n||!building.add(id))return null;
        try{return resolve(Map.of(id,targets.getOrDefault(id,0)+n),true);}
        finally{building.remove(id);}
    }
    private Job gather(String item,int count){
        if(!ResourcePlanner.harvestable(item))return null;
        var block=BuiltInRegistries.BLOCK.getValue(Identifier.parse(ResourceGoal.source(item))).defaultBlockState();
        if(block.requiresCorrectToolForDrops()){
            boolean equipped=false;
            for(var s:body.player().getInventory().getNonEquipmentItems())
                if(!s.isEmpty()&&!PortableStorage.reserved(s)&&s.isCorrectToolForDrops(block)){equipped=true;break;}
            if(!equipped){
                if(!craft)return null;
                var tools=new ArrayList<ItemStack>();
                for(var i:BuiltInRegistries.ITEM){
                    var s=i.getDefaultInstance();
                    if(s.is(ItemTags.PICKAXES)&&s.isCorrectToolForDrops(block)&&book.recipes.containsKey(WorldAccess.item(s)))tools.add(s);
                }
                var costs=new HashMap<String,Integer>();
                var planner=new ResourcePlanner(book);
                for(var s:tools){
                    var plan=planner.requirements(stock,Map.of(WorldAccess.item(s),1));
                    int score=0;
                    for(var row:plan.required().entrySet()){
                        String name=row.getKey();
                        if(!ResourcePlanner.harvestable(name))score+=10000;
                        else if(BuiltInRegistries.BLOCK.getValue(Identifier.parse(ResourceGoal.source(name))).defaultBlockState().requiresCorrectToolForDrops())score+=100;
                        score+=row.getValue();
                    }
                    costs.put(WorldAccess.item(s),score);
                }
                tools.sort(Comparator.comparingInt((ItemStack s)->costs.get(WorldAccess.item(s))).thenComparingInt(ItemStack::getMaxDamage));
                for(var s:tools){
                    String id=WorldAccess.item(s);
                    if(building.contains(id))continue;
                    var job=equipment(id,1);
                    if(job!=null)return job;
                    break;
                }
                return null;
            }
        }
        int n=Math.min(256,stock.getOrDefault(item,0)+count);
        if(n<=stock.getOrDefault(item,0)||!tried.add("gather/"+item+"/"+n))return null;
        var a=new JsonObject();a.addProperty("item",item);a.addProperty("target",n);
        a.addProperty("maxDig",384);
        return new Job("gather",item,new Prospecting(body,ResourceGoal.expand(body.player(),a),search,null,desk.routes,()->{}));
    }
}
