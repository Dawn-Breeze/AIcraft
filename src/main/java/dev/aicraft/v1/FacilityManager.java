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
        mgr.suppliedFuel.remove(id);
        mgr.active.put(id,site);
        mgr.records.add(id,AICraft.JSON.toJsonTree(Map.of("dimension",WorldAccess.dimension(w),
                "pos",WorldAccess.coords(p),"block",site.id,"tick",w.getGameTime())));
        mgr.save();
    }
    void forget(ServerLevel w,BlockPos p){
        String k=key(w,p);active.remove(k);suppliedFuel.remove(k);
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
        if(tool.equals("inventory.take")||tool.equals("inventory.move")){suppliedFuel.remove(k);return;}
        if(tool.equals("inventory.put")&&(fuel.is(Items.COAL)||fuel.is(Items.CHARCOAL))
                &&CraftBatch.usable(fuel)&&WorldAccess.item(fuel).equals(Warehouse.get(args,"item",""))
                &&result.evidence() instanceof Map<?,?> ev && ev.get("moved") instanceof Number moved
                &&fuel.getCount()<=moved.intValue())suppliedFuel.put(k,new Deposit(fuel,fuel.getCount()));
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
    Work recovery(RobotBody body){return new Recover(body);}
    Work wrap(RobotBody body,Work task){
        return new Work(){
            Receipt result;
            Work cleanup;
            public Receipt tick(){
                if(result==null){
                    result=task.tick();
                    if(result==null)return null;
                    if(!result.state().equals("verified") || nearby(body).isEmpty())return result;
                    cleanup=new Recover(body);
                }
                var done=cleanup.tick();if(done==null)return null;
                var ev=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject();
                ev.add("stations",AICraft.JSON.toJsonTree(done.evidence()));
                return new Receipt(result.state(),result.code(),ev);
            }
            private Work current(){return cleanup==null?task:cleanup;}
            public Object progress(){return current().progress();}
            public boolean yieldForDefense(){return current().yieldForDefense();}
            public boolean allowsTransit(String d){return current().allowsTransit(d);}
            public List<List<Integer>> recoveryTargets(){return current().recoveryTargets();}
            public List<String> recoveryEntities(){return current().recoveryEntities();}
            public void cancel(){current().cancel();}
        };
    }
    private final class Recover implements Work{
        final RobotBody body;
        final Deque<Site> todo;
        final List<Object> results=new ArrayList<>();
        Site site;
        Work action;
        int before,elapsed;
        Recover(RobotBody b){body=b;todo=new ArrayDeque<>(nearby(b));}
        public void cancel(){if(action!=null)action.cancel();}
        public Object progress(){return Map.of("recovery",results,"remaining",todo.size());}
        public List<List<Integer>> recoveryTargets(){return site==null?List.of():List.of(WorldAccess.coords(site.pos));}
        public boolean yieldForDefense(){return true;}
        private void finish(String code){
            cancel();action=null;
            var row=Map.of("pos",WorldAccess.coords(site.pos),"block",site.id,"outcome",code);
            results.add(row);AICraft.partner(site.level.getServer()).audit("facility/recovery",row);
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
                if(site.oven!=null&&!site.oven.isEmpty()&&suppliedFuel.containsKey(key(site.level,site.pos))
                        &&WorldAccess.contact(a,a.getEyePosition(),site.pos,null)==null){
                    action=new Navigation(body,site.pos,Navigation.Mode.TOUCH,null).traversalOnly();
                    return null;
                }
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
