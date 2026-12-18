package dev.aicraft.v1;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;

/** Recipes that consume one held input via a native block or mob interaction. */
final class UseSources implements Work {
    record Rule(String target,String entity,String input,String result,boolean source){}
    static final List<Rule> RULES=load();
    private static List<Rule> load(){
        try(var stream=UseSources.class.getResourceAsStream("/aicraft-use-sources.json");
            var reader=new InputStreamReader(Objects.requireNonNull(stream),StandardCharsets.UTF_8)){
            return List.of(AICraft.JSON.fromJson(reader,Rule[].class));
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    static List<Rule> forItem(String id){
        return RULES.stream().filter(r->id.equals("minecraft:"+r.result())).toList();
    }
    private record Choice(BlockPos pos,UUID entity,Rule rule,double distance){}
    private final RobotBody body;
    private final String result;
    private final List<Choice> candidates=new ArrayList<>();
    private final List<Object> failures=new ArrayList<>();
    private Work child;
    private Choice current;
    private int initial;
    UseSources(RobotBody b,String result,List<Rule> rules){
        body=b;this.result=result;
        var p=b.player();var w=p.level();var base=p.blockPosition();
        for(var r:rules){
            if(r.entity()!=null){
                for(var m:w.getEntitiesOfClass(Mob.class,p.getBoundingBox().inflate(16))){
                    if(!BuiltInRegistries.ENTITY_TYPE.getKey(m.getType()).toString().equals("minecraft:"+r.entity())||m.isBaby())continue;
                    if(!allowed(m))continue;
                    candidates.add(new Choice(m.blockPosition(),m.getUUID(),r,p.distanceToSqr(m)));
                }
            }else{
                var match=BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.parse("minecraft:"+r.target()));
                var nearest=new PriorityQueue<Choice>(Comparator.comparingDouble(Choice::distance).reversed());
                for(var q:BlockPos.betweenClosed(base.offset(-12,-6,-12),base.offset(12,6,12))){
                    var s=WorldAccess.state(w,q);
                    if(s==null||!s.is(match)||r.source()&&!s.getFluidState().isSource())continue;
                    double cost=q.distSqr(base);
                    if(nearest.size()>=12&&nearest.peek().distance()<=cost)continue;
                    if(!w.isEmptyBlock(q.above())||!WorldGuard.risk(w,q).isEmpty())continue;
                    nearest.add(new Choice(q.immutable(),null,r,cost));
                    if(nearest.size()>12)nearest.poll();
                }
                candidates.addAll(nearest);
            }
        }
        candidates.sort(Comparator.comparingDouble(Choice::distance));
    }
    boolean available(){return !candidates.isEmpty();}
    private static boolean allowed(Mob m){
        return m.isAlive()&&!m.isBaby()&&!m.hasCustomName()&&!(m instanceof TamableAnimal pet&&pet.isTame())
                &&!WorldGuard.protectedMob(m)&&WorldGuard.risk((net.minecraft.server.level.ServerLevel)m.level(),m.blockPosition()).isEmpty();
    }
    private int count(){return Progress.inventory(body.player()).getOrDefault(result,0);}
    public Receipt tick(){
        if(child==null){
            if(candidates.isEmpty()||failures.size()>=5)return Receipt.blocked("NO_USABLE_SOURCE",progress());
            current=candidates.removeFirst();
            initial=count();
            var id="minecraft:"+current.rule.input();
            child=current.entity==null?PlayerUse.at(body,current.pos,id,null,"minecraft:"+current.rule.target(),false):
                    new MobUse(body,current.entity,id);
        }
        var receipt=child.tick();
        if(receipt==null)return null;
        cancel();
        if(count()>initial)return Receipt.verified(Map.of("item",result,"increase",count()-initial,"attempts",failures.size()+1));
        failures.add(Map.of("pos",WorldAccess.coords(current.pos),"reason",receipt.code()));
        if(!Set.of("NO_INTERACTION_STANCE","NO_ROUTE","TARGET_CHANGED","TARGET_IS_AIR","ENTITY_NOT_NEARBY","ENTITY_PROTECTED","ENTITY_OCCLUDED",
                "NOT_A_FLUID_SOURCE","RAY_MISSED_TARGET","NO_NEW_PREFIX","UNSAFE_FLUID_DISTANCE","ITEM_USE_REFUSED").contains(receipt.code()))
            return receipt.state().equals("blocked")?Receipt.blocked(receipt.code(),progress()):Receipt.partial("EFFECT_UNCONFIRMED",progress());
        return null;
    }
    public Object progress(){return Map.of("wanted",result,"attempts",failures,"remainingCandidates",candidates.size());}
    public List<List<Integer>> recoveryTargets(){return current==null?List.of():List.of(WorldAccess.coords(current.pos));}
    public List<String> recoveryEntities(){return current==null||current.entity==null?List.of():List.of(current.entity.toString());}
    public void cancel(){if(child!=null)child.cancel();child=null;}
    public boolean yieldForDefense(){return child==null||child.yieldForDefense();}

    static final class MobUse implements Work{
        private final RobotBody body;
        private final UUID uuid;
        private final String item;
        private Navigation approach;
        private BlockPos anchor;
        private int ticks;
        MobUse(RobotBody b,UUID entity,String id){body=b;uuid=entity;item=id;}
        public Receipt tick(){
            var p=body.player();var w=p.level();
            if(!(w.getEntity(uuid) instanceof Mob m)||p.distanceToSqr(m)>32*32||++ticks>400)return Receipt.blocked("ENTITY_NOT_NEARBY");
            if(!allowed(m)||!w.mayInteract(p,m.blockPosition()))return Receipt.blocked("ENTITY_PROTECTED");
            var point=m.getBoundingBox().getCenter();
            if(point.distanceTo(p.getEyePosition())>p.entityInteractionRange()||!p.hasLineOfSight(m)){
                if(approach==null||m.blockPosition().distSqr(anchor)>2){
                    cancel();anchor=m.blockPosition();
                    approach=new Navigation(body,anchor,Navigation.Mode.NEAR,null,null,2,1).traversalOnly();
                }
                var moved=approach.tick();
                if(moved==null)return null;
                return Receipt.blocked("NO_INTERACTION_STANCE",moved.evidence());
            }
            cancel();
            if(p.isUsingItem()||p.containerMenu!=p.inventoryMenu)return Receipt.blocked("BODY_BUSY");
            var eye=p.getEyePosition();
            if(!WorldAccess.loadedRay(w,eye,point)||w.clip(new net.minecraft.world.level.ClipContext(eye,point,
                    net.minecraft.world.level.ClipContext.Block.COLLIDER,net.minecraft.world.level.ClipContext.Fluid.NONE,p))
                    .getType()!=net.minecraft.world.phys.HitResult.Type.MISS)return Receipt.blocked("ENTITY_OCCLUDED");
            for(var e:w.getEntities(p,new net.minecraft.world.phys.AABB(eye,point).inflate(.2),
                    e->e!=m&&e.isPickable()&&e.isAlive()))
                if(e.getBoundingBox().inflate(e.getPickRadius()).clip(eye,point).isPresent())return Receipt.blocked("ENTITY_OCCLUDED");
            int slot=HandInventory.find(p,body.cargoSlot(),s->CraftBatch.usable(s)&&item.equals(WorldAccess.item(s)));
            try(var hand=new HandInventory.Temporary(body,slot)){
                if(!hand.ready()||PortableStorage.reserved(p.getMainHandItem()))return Receipt.blocked("ITEM_NOT_HELD");
                if(p.getMainHandItem().getCount()>1&&p.getInventory().getFreeSlot()<0)return Receipt.blocked("NEED_RESULT_SLOT");
                var before=Progress.inventory(p);body.lookAt(point);
                var used=p.interactOn(m,InteractionHand.MAIN_HAND,point.subtract(m.position()));
                if(p.containerMenu!=p.inventoryMenu)p.closeContainer();
                var evidence=Map.of("entity",uuid.toString(),"consumedAction",used.consumesAction(),"inventoryChanged",!before.equals(Progress.inventory(p)));
                return !before.equals(Progress.inventory(p))?Receipt.verified(evidence):
                        used.consumesAction()?Receipt.partial("EFFECT_UNCONFIRMED",evidence):Receipt.blocked("ITEM_USE_REFUSED",evidence);
            }
        }
        public List<String> recoveryEntities(){return List.of(uuid.toString());}
        public boolean yieldForDefense(){return approach==null||approach.yieldForDefense();}
        public void cancel(){if(approach!=null)approach.cancel();approach=null;}
    }
}
