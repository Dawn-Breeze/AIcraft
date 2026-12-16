package dev.aicraft.v1;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.*;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.phys.Vec3;
import static dev.aicraft.v1.ProjectStock.*;

/** Only temporary stations deployed by the local planner are eligible for removal.
 * Old records survive reload for inspection, but are not proof of ownership after a reload. */
final class FacilityManager {
    private final Path file;
    private final JsonObject records;
    private final Map<String,Site> active=new LinkedHashMap<>();
    private record Deposit(net.minecraft.world.item.ItemStack stack,int count){}
    private final Map<String,Deposit> suppliedFuel=new HashMap<>();
    private final Map<String,Deposit> outputs=new HashMap<>();
    private final Map<String,Map<String,Integer>> batches=new HashMap<>();
    private final Set<String> finished=new LinkedHashSet<>();
    private final Map<String,Long> retryAfter=new HashMap<>();
    private record Site(ServerLevel level,BlockPos pos,String id,FurnaceBlockEntity oven){}
    private static String key(ServerLevel w,BlockPos p){return WorldAccess.dimension(w)+"/"+p.asLong();}
    FacilityManager(Path dir){
        file=dir.resolve("temporary-stations.json");
        records=MachineFiles.read(file);
    }
    private void save(){MachineFiles.write(file,records);}
    static FacilityManager get(RobotBody body){
        var partner=AICraft.partner(body.player().level().getServer());
        return partner!=null && partner.owns(body.player())?partner.facilities:null;
    }
    static void deployed(RobotBody b,BlockPos p){
        var mgr=get(b);if(mgr==null)return;
        var w=b.player().level();var state=w.getBlockState(p);
        if(!state.is(Blocks.FURNACE)&&!state.is(Blocks.CRAFTING_TABLE))return;
        var site=new Site(w,p.immutable(),WorldAccess.id(state),w.getBlockEntity(p) instanceof FurnaceBlockEntity f?f:null);
        String id=key(w,p);
        mgr.suppliedFuel.remove(id);mgr.outputs.remove(id);mgr.batches.remove(id);mgr.finished.remove(id);
        mgr.retryAfter.remove(id);mgr.active.put(id,site);
        mgr.records.add(id,AICraft.JSON.toJsonTree(Map.of("dimension",WorldAccess.dimension(w),
                "pos",WorldAccess.coords(p),"block",site.id,"tick",w.getGameTime())));
        mgr.save();
    }
    void forget(ServerLevel w,BlockPos p){
        String k=key(w,p);retryAfter.remove(k);active.remove(k);suppliedFuel.remove(k);outputs.remove(k);batches.remove(k);finished.remove(k);
        if(records.remove(k)!=null)save();
    }
    void observeFuel(ServerPlayer actor,JsonObject call,Work.Receipt result){
        var args=call.getAsJsonObject("args");
        if(!args.has("pos")||!result.state().equals("verified"))return;
        var k=key(actor.level(),Tools.position(args,"pos"));
        var s=active.get(k);
        if(s==null||s.oven==null)return;
        var fuel=s.oven.getItem(1);
        String tool=call.get("tool").getAsString();
        var input=s.oven.getItem(0);var output=s.oven.getItem(2);
        if(tool.equals("inventory.move")){batches.remove(k);outputs.remove(k);finished.remove(k);suppliedFuel.remove(k);return;}
        if(tool.equals("inventory.take")){
            if(input.isEmpty()&&batches.containsKey(k)){
                if(output.isEmpty())finished.add(k);
                else if(CraftBatch.usable(output)&&batches.get(k).getOrDefault(WorldAccess.item(output),0)==output.getCount()){
                    outputs.put(k,new Deposit(output,output.getCount()));
                    finished.add(k);
                }
            }
            return;
        }
        if(tool.equals("inventory.put")){
            finished.remove(k);outputs.remove(k);
            if(!input.isEmpty()&&WorldAccess.item(input).equals(Warehouse.get(args,"item",""))){
                batches.remove(k);
                if(output.isEmpty() && result.evidence() instanceof Map<?,?> data && data.get("moved") instanceof Number n
                        &&n.intValue()==input.getCount()){
                    var book=new BatchRecipes(actor,true);
                    var matches=new HashMap<String,Integer>();
                    book.recipes.forEach((id,recipes)->{
                        for(var r:recipes)if(book.cooks(r.id())&&r.slots().size()==1&&r.slots().getFirst().contains(WorldAccess.item(input)))
                            matches.put(id,r.yield()*n.intValue());
                    });
                    if(!matches.isEmpty())batches.put(k,matches);
                }
            }
        }
        if(tool.equals("inventory.put")&&(fuel.is(Items.COAL)||fuel.is(Items.CHARCOAL))
                &&CraftBatch.usable(fuel)&&WorldAccess.item(fuel).equals(Warehouse.get(args,"item",""))
                &&result.evidence() instanceof Map<?,?> ev && ev.get("moved") instanceof Number moved
                &&fuel.getCount()<=moved.intValue())suppliedFuel.put(k,new Deposit(fuel,fuel.getCount()));
    }
    boolean readyForCleanup(ServerPlayer actor){
        for(var k:List.copyOf(finished)){
            var site=active.get(k);
            if(site!=null&&site.level==actor.level()&&actor.blockPosition().distSqr(site.pos)<=100
                    &&site.level.getGameTime()>=retryAfter.getOrDefault(k,0L)&&intact(site,actor)
                    &&spaceSlot(actor.getInventory(),AssemblyStation.stack(site.id))>=0)return true;
        }
        return false;
    }
    private void retrieveOutput(Site site,ServerPlayer actor){
        if(site.oven==null||!site.oven.getItem(0).isEmpty()||WorldAccess.contact(actor,actor.getEyePosition(),site.pos,null)==null)return;
        var k=key(site.level,site.pos);var tracked=outputs.get(k);
        var stack=site.oven.getItem(2);
        if(tracked==null||tracked.stack!=stack||tracked.count!=stack.getCount())return;
        int slot=spaceSlot(actor.getInventory(),stack);
        if(slot>=0&&move(site.oven,2,actor.getInventory(),slot,tracked.count)>0)outputs.remove(k);
    }
    private boolean intact(Site site,ServerPlayer actor){
        var w=site.level;var p=site.pos;
        if(w!=actor.level()||!w.hasChunkAt(p)||active.get(key(w,p))!=site
                ||!WorldAccess.id(w.getBlockState(p)).equals(site.id)||!WorldGuard.risk(w,p).isEmpty()
                ||actor.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(p.above()))
                ||!w.mayInteract(actor,p)||!w.getBlockState(p.above()).isAir())return false;
        if(site.oven!=null && site.oven!=w.getBlockEntity(p))return false;
        for(var d:Direction.Plane.HORIZONTAL){
            var side=WorldAccess.state(w,p.relative(d));
            if(side==null||side.hasBlockEntity()||!side.getFluidState().isEmpty())return false;
        }
        return true;
    }
    private boolean usable(Site site,ServerPlayer actor){
        return intact(site,actor)&&(site.oven==null||site.oven.isEmpty());
    }
    private void retrieveFuel(Site site,ServerPlayer actor){
        var oven=site.oven;
        if(oven==null||!intact(site,actor)||!oven.getItem(0).isEmpty()||!oven.getItem(2).isEmpty()
                ||WorldAccess.contact(actor,actor.getEyePosition(),site.pos,null)==null)return;
        var k=key(site.level,site.pos);
        var fuel=oven.getItem(1);
        var deposit=suppliedFuel.get(k);
        if(!CraftBatch.usable(fuel)||!(fuel.is(Items.COAL)||fuel.is(Items.CHARCOAL))
                ||deposit==null||deposit.stack!=fuel||fuel.getCount()>deposit.count)return;
        var pack=actor.getInventory();
        int slot=spaceSlot(pack,fuel);
        if(slot>=0&&move(oven,1,pack,slot,fuel.getCount())>0)suppliedFuel.remove(k);
    }
    CookingWork.Station furnace(ServerPlayer actor){
        for(var s:active.values())if(s.oven!=null && usable(s,actor) && actor.blockPosition().distSqr(s.pos)<=16
                && WorldAccess.contact(actor,actor.getEyePosition(),s.pos,null)!=null)
            return new CookingWork.Station(s.pos,s.oven);
        return null;
    }
    private List<Site> nearby(RobotBody body){
        var a=body.player();
        return active.values().stream().filter(s->s.level==a.level()&&a.blockPosition().distSqr(s.pos)<=100)
                .sorted(Comparator.comparingInt(s->s.oven==null?1:0)).toList();
    }
    JsonObject summary(){
        var out=new JsonObject();out.addProperty("recorded",records.size());
        out.addProperty("currentSession",active.size());
        var list=new JsonArray();
        records.entrySet().stream().skip(Math.max(0,records.size()-6)).forEach(e->list.add(e.getValue().deepCopy()));
        out.add("sites",list);return out;
    }
    Work recovery(RobotBody body,boolean pendingOnly){return new Recover(body,pendingOnly);}
    Work wrap(RobotBody body,Work task){
        return new Work(){
            Receipt result;
            Work cleanup;
            final Set<Site> existing=new HashSet<>(active.values());
            public Receipt tick(){
                if(result==null){
                    result=task.tick();
                    if(result==null)return null;
                    if(!result.state().equals("verified") || nearby(body).isEmpty())return result;
                    cleanup=new Recover(body,false);
                }
                var done=cleanup.tick();if(done==null)return null;
                var ev=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject();
                ev.add("stations",AICraft.JSON.toJsonTree(done.evidence()));
                return new Receipt(result.state(),result.code(),ev);
            }
            private Work current(){return cleanup==null?task:cleanup;}
            public Object progress(){return current().progress();}
            public boolean yieldForDefense(){return current().yieldForDefense();}
            public boolean needsShore(){return current().needsShore();}
            public boolean allowsTransit(String d){return current().allowsTransit(d);}
            public List<List<Integer>> recoveryTargets(){return current().recoveryTargets();}
            public List<String> recoveryEntities(){return current().recoveryEntities();}
            public void cancel(){
                current().cancel();
                if(cleanup==null||result==null)for(var entry:active.entrySet()){
                    var site=entry.getValue();
                    if(!existing.contains(site)&&(site.oven==null||site.oven.isEmpty()))finished.add(entry.getKey());
                }
            }
        };
    }
    private final class Recover implements Work{
        final RobotBody body;
        final Deque<Site> todo;
        final List<Object> results=new ArrayList<>();
        Site site;
        Work action;
        int before,elapsed;
        Recover(RobotBody b,boolean pendingOnly){
            body=b;todo=new ArrayDeque<>(nearby(b));
            if(pendingOnly)todo.removeIf(s->!finished.contains(key(s.level,s.pos))
                    ||s.level.getGameTime()<retryAfter.getOrDefault(key(s.level,s.pos),0L));
            for(var s:todo)if(s.oven==null||s.oven.isEmpty())finished.add(key(s.level,s.pos));
        }
        public void cancel(){if(action!=null)action.cancel();}
        public Object progress(){return Map.of("recovery",results,"remaining",todo.size());}
        public List<List<Integer>> recoveryTargets(){return site==null?List.of():List.of(WorldAccess.coords(site.pos));}
        public boolean yieldForDefense(){return true;}
        private void finish(String code){
            cancel();action=null;
            var row=Map.of("pos",WorldAccess.coords(site.pos),"block",site.id,"outcome",code);
            results.add(row);AICraft.partner(site.level.getServer()).audit("facility/recovery",row);
            String k=key(site.level,site.pos);
            if(finished.contains(k))retryAfter.put(k,site.level.getGameTime()+1200);
            todo.remove();site=null;elapsed=0;
        }
        public Receipt tick(){
            if(todo.isEmpty())return Receipt.verified(progress());
            var a=body.player();var pack=a.getInventory();
            site=todo.getFirst();
            if(site.level!=a.level()||++elapsed>240){finish("DEFERRED");return null;}
            var stack=AssemblyStation.stack(site.id);
            if(action==null){
                if(!intact(site,a)){finish("SITE_CHANGED");return null;}
                if(site.oven!=null&&!site.oven.isEmpty()&&(suppliedFuel.containsKey(key(site.level,site.pos))||outputs.containsKey(key(site.level,site.pos)))
                        &&WorldAccess.contact(a,a.getEyePosition(),site.pos,null)==null){
                    action=new Navigation(body,site.pos,Navigation.Mode.TOUCH,null).traversalOnly();
                    return null;
                }
                retrieveOutput(site,a);
                retrieveFuel(site,a);
                if(!usable(site,a)||spaceSlot(pack,stack)<0||site.oven!=null&&HandInventory.find(a,body.cargoSlot(),
                        x->x.isCorrectToolForDrops(site.level.getBlockState(site.pos)))<0){
                    finish("RETAINED");return null;
                }
                if(WorldAccess.contact(a,a.getEyePosition(),site.pos,null)==null){
                    action=new Navigation(body,site.pos,Navigation.Mode.TOUCH,null).traversalOnly();
                }else{
                    before=loose(pack,stack);
                    action=new BreakWork(body,List.of(site.pos),null,site.id,HandInventory.Mining.AUTO)
                            .stationaryWithGuard(p->usable(site,a)).trackDrops();
                }
            }
            if(action instanceof BreakWork && !usable(site,a)){finish("SITE_CHANGED");return null;}
            var done=action.tick();if(done==null)return null;
            if(!done.state().equals("verified")){finish(done.code());return null;}
            if(action instanceof Navigation){action.cancel();action=null;return null;}
            if(action instanceof BreakWork work){
                if(!site.level.getBlockState(site.pos).isAir()){finish("NOT_REMOVED");return null;}
                forget(site.level,site.pos);
                var ids=work.matchingDrops(site.id);
                if(loose(pack,stack)<=before&&!ids.isEmpty()){
                    var args=new JsonObject();args.addProperty("radius",5);args.addProperty("item",site.id);
                    work.cancel();
                    action=new GroundCollection(body,args,Vec3.atCenterOf(site.pos)).limitOpening(0).onlyDrops(ids);
                    return null;
                }
            }
            finish(loose(pack,stack)>before?"RECOVERED":"PICKUP_UNCONFIRMED");
            return null;
        }
    }
}
