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
    final Map<String,String> sources=new LinkedHashMap<>();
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
        sources.clear();
        for(var target:targets.entrySet()){
            int need=target.getValue()-stock.getOrDefault(target.getKey(),0);
            if(need>0){
                var pickup=nearbyDrop(target.getKey(),need);
                if(pickup!=null)return pickup;
            }
        }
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
            var pocket=withdraw(body,id,count);
            if(pocket!=null)return new Job("portable",id,pocket);
            if(fetch&&!targets.containsKey(id)&&tried.add("fetch/"+id)
                    &&desk.machines.sourcesByType("").stream().anyMatch(m->desk.machines.zones(m).stream().anyMatch(z->z.source()&&z.supports(id)))){
                var a=new JsonObject();a.addProperty("item",id);a.addProperty("amount",count);
                a.addProperty("loose",true);a.addProperty("delivery","keep");
                return new Job("fetch",id,new FetchWork(desk,body,a,knowledge));
            }
            var pickup=nearbyDrop(id,count);
            if(pickup!=null)return pickup;
            var recipes=UseSources.forItem(id);
            if(!recipes.isEmpty()&&tried.add("use/"+id+"/"+count)){
                var active=new UseSources(body,id,recipes);
                if(active.available()){
                    String input="minecraft:"+recipes.getFirst().input();
                    if(available(input)>=1)return new Job("interact",id,active);
                    var supply=equipment(input,1);
                    if(supply!=null){tried.remove("use/"+id+"/"+count);return supply;}
                    sources.put(id,"NEEDS_INPUT "+input);
                }else sources.put(id,"NO_LOCAL_INTERACTION_TARGET");
                continue;
            }
            var work=gather(id,count);
            if(work!=null)return work;
            sources.put(id,ResourcePlanner.harvestable(id)?"LOCAL_SEARCH_OR_TOOL_UNAVAILABLE":"NO_DIRECT_SOURCE_IN_RANGE");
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
        // A prerequisite may itself need both grid and furnace recipes. Perform only
        // the next proven transformation, then rebuild the plan from the live inventory.
        if(prerequisite && !exact.isEmpty() && ticks>0 && process){
            var next=exact.getFirst();
            int time=book.cookTicks(next);
            if(time==0&&!craft)return null;
            String key="prepare/"+next.output()+"/"+next.runs()+"/"+stock.hashCode();
            if(!tried.add(key))return null;
            if(time==0)return new Job("prepare",next.output(),
                    new CraftBatch(body,next,targets.getOrDefault("minecraft:crafting_table",0)));
            var facilities=FacilityManager.get(body);
            var station=facilities==null?null:facilities.furnace(body.player());
            return new Job("smelt_input",next.output(),CookingWork.plan(body,next,time,targets,station));
        }
        if(prerequisite && !exact.isEmpty() && ticks==0 && craft){
            String id=goals.keySet().iterator().next();
            if(tried.add("make/"+id+"/"+stock.hashCode()))
                return new Job("prepare",id,new CraftBatch(body,targets(id,goals.get(id))));
        }
        return null;
    }
    // Crafting operates on ordinary inventory slots. A counted portable stack is not yet an input.
    static Work withdraw(RobotBody body,String id,int count){
        var actor=body.player();var inv=actor.getInventory();var ext=PortableStorage.of(inv);
        if(ext==null||!ext.enabled()||count<1)return null;
        java.util.function.Predicate<ItemStack> match=s->CraftBatch.usable(s)&&id.equals(WorldAccess.item(s));
        for(var pocket:PortableStorage.Pocket.values()){
            if(ext.findIn(actor,pocket,match)==null)continue;
            return new Work(){
                int moved;
                public Object progress(){return Map.of("item",id,"moved",moved,"source",pocket.name());}
                public Receipt tick(){
                    if(body.player()!=actor||actor.containerMenu!=actor.inventoryMenu||actor.isUsingItem()
                            ||!actor.inventoryMenu.getCarried().isEmpty())return stop("BODY_BUSY");
                    for(int i=0;i<36;i++)if(body.cargoSlot().test(i))return stop("ACTIVE_CONSIGNMENT");
                    var source=ext.findIn(actor,pocket,match);
                    if(source==null||moved>=count)return moved>0?Receipt.verified(progress()):stop("SOURCE_CHANGED");
                    var dest=PortableStorage.destination(inv,"pack",source.stack(),1,36);
                    if(dest==null)return stop("MINERAL_STORAGE_FULL");
                    int n=Math.min(count-moved,Math.min(source.stack().getCount(),PortableStorage.capacity(inv,dest.stack(),source.stack())));
                    var receipt=ext.move(actor,pocket,false,dest.index(),source.index(),n);
                    if(!receipt.state().equals("verified"))return moved==0?receipt:Receipt.partial(receipt.code(),progress());
                    moved+=n;
                    return moved>=count?Receipt.verified(progress()):null;
                }
                private Receipt stop(String reason){
                    return moved>0?Receipt.partial(reason,progress()):Receipt.blocked(reason,progress());
                }
            };
        }
        return null;
    }
    private Job nearbyDrop(String id,int count){
        var actor=body.player();var level=actor.level();
        if(tried.contains("pickup/"+id)||desk.protectedKey(id))return null;
        var found=new LinkedHashSet<UUID>();
        int available=0;
        for(var drop:level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,actor.getBoundingBox().inflate(8))){
            if(!drop.isAlive()||Discard.marked(drop)||Discard.recent(drop)||drop.hasPickUpDelay()
                    ||drop.distanceToSqr(actor)>64||!WorldAccess.item(drop.getItem()).equals(id)
                    ||!CraftBatch.usable(drop.getItem())||!actor.hasLineOfSight(drop)
                    ||drop.getOwner()!=null&&drop.getOwner()!=actor
                    ||!WorldGuard.risk(level,drop.blockPosition()).isEmpty())continue;
            found.add(drop.getUUID());available+=drop.getItem().getCount();
        }
        if(found.isEmpty())return null;
        tried.add("pickup/"+id);
        var a=new JsonObject();a.addProperty("item",id);a.addProperty("radius",8);
        a.addProperty("count",Math.min(64,Math.min(count,available)));
        return new Job("pickup",id,new GroundCollection(body,a).onlyDrops(found).limitOpening(0));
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
