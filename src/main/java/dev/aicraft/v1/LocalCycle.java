package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/** A verified child may advance a bounded loop. An uncertain write never authorizes replay. */
final class LocalCycle implements Work {
    static final class Condition {
        private final Map<String,Integer> items;
        private final Map<String,String> properties=new TreeMap<>();
        private final String block,dimension;
        private final BlockPos pos;
        private final int food,free;
        Condition(JsonObject c,BlockPos fallback){
            if(c.isEmpty()||!Set.of("items","food","freeSlots","pos","block","properties","dimension").containsAll(c.keySet()))
                throw new IllegalArgumentException("EXPECTED_CONDITION");
            food=c.has("food")?Tools.integer(c.get("food"),"food",1,20):0;
            free=c.has("freeSlots")?Tools.integer(c.get("freeSlots"),"freeSlots",1,36):0;
            block=Tools.optionalId(c,"block");dimension=Tools.optionalId(c,"dimension");
            pos=c.has("pos")?Tools.position(c,"pos"):fallback;
            if(c.has("properties"))for(var e:SkillBook.object(c,"properties").entrySet())
                properties.put(e.getKey(),e.getValue().getAsString());
            if((block!=null||!properties.isEmpty())&&pos==null)throw new IllegalArgumentException("CONDITION_NEEDS_POS");
            var a=new JsonObject();a.add("targets",c.get("items"));
            items=c.has("items")?CraftBatch.requested(a):Map.of();
            if(food+free==0&&items.isEmpty()&&block==null&&properties.isEmpty())throw new IllegalArgumentException("EMPTY_CONDITION");
        }
        boolean met(ServerPlayer p){
            if(dimension!=null&&!dimension.equals(WorldAccess.dimension(p.level())))return false;
            if(p.getFoodData().getFoodLevel()<food)return false;
            if(free>0||!items.isEmpty()){
                var missing=new HashMap<>(items);int slots=0;
                for(int i=0;i<36;i++){
                    var s=p.getInventory().getItem(i);
                    if(s.isEmpty())slots++;
                    else if(CraftBatch.usable(s))missing.computeIfPresent(WorldAccess.item(s),(key,n)->n<=s.getCount()?null:n-s.getCount());
                }
                var ext=PortableStorage.of(p.getInventory());
                if(ext!=null)missing.entrySet().removeIf(e->ext.countIn(p,PortableStorage.Pocket.SHULKER,
                        s->CraftBatch.usable(s)&&WorldAccess.item(s).equals(e.getKey()))>=e.getValue());
                if(slots<free||!missing.isEmpty())return false;
            }
            if(block==null&&properties.isEmpty())return true;
            if(!MachineAccess.permitted(p.level(),pos,"read"))return false;
            var state=WorldAccess.state(p.level(),pos);
            return state!=null&&(block==null||block.equals(WorldAccess.id(state)))
                    &&WorldAccess.properties(state).entrySet().containsAll(properties.entrySet());
        }
    }
    private final RobotBody body;
    private final Supplier<Work> action;
    private final Condition until;
    private final int limit,wait;
    private final BlockPos pos;
    private Work child;
    private int completed,elapsed;
    private boolean awaitingEvidence;
    private Object last=Map.of();
    LocalCycle(RobotBody b,JsonObject args,Supplier<Work> action,BlockPos p){
        body=b;this.action=action;pos=p;
        until=args.has("until")?new Condition(SkillBook.object(args,"until"),p):null;
        limit=args.has("repeat")?Tools.integer(args.get("repeat"),"repeat",1,64):1;
        wait=args.has("waitTicks")?Tools.integer(args.get("waitTicks"),"waitTicks",1,12000):5;
        if(limit>1&&until==null)throw new IllegalArgumentException("REPEAT_REQUIRES_UNTIL");
    }
    public Receipt tick(){
        if(child==null){
            if(until!=null&&until.met(body.player()))return Receipt.verified(progress());
            if(awaitingEvidence)return ++elapsed>=wait?Receipt.partial("EFFECT_UNCONFIRMED",progress()):null;
            if(action==null)return ++elapsed>=wait?Receipt.blocked("CONDITION_TIMEOUT",progress()):null;
            if(completed>0&&++elapsed<wait)return null;
            if(completed>=limit)return Receipt.partial("CONDITION_UNMET",progress());
            try{child=action.get();}
            catch(IllegalArgumentException invalid){
                var reason=String.valueOf(invalid.getMessage());
                return completed==0?Receipt.blocked(reason,progress()):Receipt.partial(reason,progress());
            }
        }
        var result=child.tick();
        if(result==null)return null;
        last=result.evidence();cancel();
        if(until!=null&&result.code().equals("EFFECT_UNCONFIRMED")){
            // Delayed world updates can satisfy the declared postcondition. Only observe.
            awaitingEvidence=true;elapsed=0;
            return null;
        }
        if(!result.state().equals("verified"))return completed==0?result:Receipt.partial(result.code(),progress());
        completed++;elapsed=0;
        return until==null||until.met(body.player())?Receipt.verified(progress()):null;
    }
    public Object progress(){return Map.of("observingUnconfirmed",awaitingEvidence,"completedSteps",completed,"waited",elapsed,"last",last,
            "active",child==null?Map.of():child.progress());}
    public List<List<Integer>> recoveryTargets(){return pos==null?List.of():List.of(WorldAccess.coords(pos));}
    public List<String> recoveryEntities(){return child==null?List.of():child.recoveryEntities();}
    public boolean yieldForDefense(){return child==null||child.yieldForDefense();}
    public boolean needsShore(){return child!=null&&child.needsShore();}
    public void cancel(){if(child!=null)child.cancel();child=null;}
}
