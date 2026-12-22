package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.*;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.*;

/** Aim from the actual eye, then let the vanilla item perform its own ray and mutate the world. */
final class PlayerUse implements Work {
    static boolean bucket(String id){
        return id!=null&&BuiltInRegistries.ITEM.getValue(Identifier.parse(id)) instanceof BucketItem;
    }
    static Work fromHand(RobotBody b,JsonObject a){
        if(a.has("until")||a.has("repeat")||a.has("waitTicks")){
            var single=a.deepCopy();
            single.remove("until");single.remove("repeat");single.remove("waitTicks");
            return new LocalCycle(b,a,()->fromHand(b,single),a.has("look")?Tools.position(a,"look"):null);
        }
        String item=Tools.optionalId(a,"item");
        boolean main=switch(Warehouse.get(a,"hand","main")){
            case "main"->true;
            case "off"->false;
            default->throw new IllegalArgumentException("EXPECTED_MAIN_OR_OFF");
        };
        if(bucket(item)){
            if(!a.has("look"))throw new IllegalArgumentException("BUCKET_LOOK_REQUIRED");
            return at(b,Tools.position(a,"look"),item,null,null,false,main?InteractionHand.MAIN_HAND:InteractionHand.OFF_HAND);
        }
        if(a.has("look")&&main){
            var pos=Tools.position(a,"look");
            var state=WorldAccess.state(b.player().level(),pos);
            if(state!=null&&!state.isAir()&&(BuiltInRegistries.ITEM.getValue(Identifier.parse(item)) instanceof BlockItem
                    ||Set.of("minecraft:bone_meal","minecraft:shears","minecraft:flint_and_steel","minecraft:glass_bottle").contains(item)
                    ||item.endsWith("_hoe")||item.endsWith("_shovel")||item.endsWith("_axe")))
                return at(b,pos,item,null,null,false);
        }
        return new Adventure.Use(b,a);
    }
    static Work interact(RobotBody b,JsonObject a){
        String item=Tools.optionalId(a,"item");
        if(!BuiltInRegistries.ITEM.containsKey(Identifier.parse(item)))throw new IllegalArgumentException("UNKNOWN_ITEM");
        if(a.has("entity")){
            if(a.has("pos")||a.has("face")||a.has("block"))throw new IllegalArgumentException("EXPECTED_ONE_INTERACTION_TARGET");
            var id=UUID.fromString(Tools.string(a,"entity",36));
            return new LocalCycle(b,a,()->new UseSources.MobUse(b,id,item),null);
        }
        var p=Tools.position(a,"pos");
        var side=a.has("face")?Direction.byName(Tools.string(a,"face",8)):null;
        if(side==null&&a.has("face"))throw new IllegalArgumentException("INVALID_FACE");
        String expected=Tools.optionalId(a,"block");
        return new LocalCycle(b,a,()->at(b,p,item,side,expected,true),p);
    }
    static Work at(RobotBody b,BlockPos p,String item,Direction side,String expected,boolean fillCell){
        return at(b,p,item,side,expected,fillCell,InteractionHand.MAIN_HAND);
    }
    private static Work at(RobotBody b,BlockPos p,String item,Direction side,String expected,boolean fillCell,InteractionHand hand){
        var s=WorldAccess.state(b.player().level(),p);
        if(s==null||expected!=null&&!WorldAccess.id(s).equals(expected))return Work.immediate(()->Receipt.blocked("TARGET_CHANGED"));
        if(s.getBlock() instanceof AbstractCauldronBlock)
            return new BlockWork(b,p,BlockWork.Operation.USE,side,expected,item).withHand(hand);
        boolean bottle=item.equals("minecraft:glass_bottle");
        if(bucket(item)||bottle&&!s.getFluidState().isEmpty()){
            boolean take=item.equals("minecraft:bucket")||bottle;
            boolean fill=!take&&(fillCell||s.canBeReplaced());
            return new PlayerUse(b,p,item,side,take,fill,s,hand);
        }
        return new BlockWork(b,p,BlockWork.Operation.USE,side,expected,item);
    }
    final InteractionHand usedHand;
    final RobotBody body;
    final ServerPlayer actor;
    final BlockPos target;
    final String item;
    final Direction face;
    final boolean take,fill;
    final BlockState initial;
    final Navigation move;
    final Map<String,Object> facts=new LinkedHashMap<>();
    PlayerUse(RobotBody b,BlockPos p,String id,Direction side,boolean take,boolean fill,BlockState s,InteractionHand hand){
        usedHand=hand;
        body=b;actor=b.player();target=p;item=id;face=side;this.take=take;this.fill=fill;initial=s;
        move=new Navigation(b,p,Navigation.Mode.TOUCH,WorldAccess.id(s)).traversalOnly().contactResolver(this::contact);
        if(fill)move.keepClear(p);
        facts.put("target",WorldAccess.coords(p));facts.put("before",s.toString());facts.put("item",item);
    }
    private BlockHitResult ray(Vec3 eye,Vec3 point){
        Vec3 end=eye.add(point.subtract(eye).normalize().scale(actor.blockInteractionRange()));
        if(!WorldAccess.loadedRay(actor.level(),eye,end))return null;
        var hit=actor.level().clip(new ClipContext(eye,end,ClipContext.Block.OUTLINE,
                take?ClipContext.Fluid.SOURCE_ONLY:ClipContext.Fluid.NONE,actor));
        if(hit.getType()!=HitResult.Type.BLOCK||face!=null&&hit.getDirection()!=face)return null;
        BlockPos clicked=hit.getBlockPos();
        var affected=take?clicked:clicked.relative(hit.getDirection());
        if(!take&&item.equals("minecraft:lava_bucket")
                &&BlockPos.containing(eye.add(0,-actor.getEyeHeight(),0)).distSqr(affected)<4)return null;
        return (fill?affected:clicked).equals(target)?hit:null;
    }
    private BlockHitResult contact(Vec3 eye){
        var center=Vec3.atCenterOf(target);
        if(eye.distanceToSqr(center)>Math.pow(actor.blockInteractionRange()+1,2))return null;
        if(!fill){
            var hit=ray(eye,center);
            if(hit!=null)return hit;
        }
        for(Direction d:Direction.values()){
            if(fill&&face!=null&&face!=d)continue;
            var hit=ray(eye,center.relative(d,fill?-.51:.39));
            if(hit!=null)return hit;
        }
        return null;
    }
    public Receipt tick(){
        var w=actor.level();
        if(WorldAccess.state(w,target)!=initial)return Receipt.blocked("TARGET_CHANGED",facts);
        if(take&&!initial.getFluidState().isSource())return Receipt.blocked("NOT_A_FLUID_SOURCE",facts);
        if(fill&&!initial.canBeReplaced())return Receipt.blocked("PLACE_TARGET_NOT_REPLACEABLE",facts);
        if(!w.mayInteract(actor,target)||!WorldGuard.risk(w,target).isEmpty())return Receipt.blocked("PROTECTED_TARGET",facts);
        if(actor.isUsingItem()||actor.containerMenu!=actor.inventoryMenu)return Receipt.blocked("BODY_BUSY",facts);
        var arrived=move.tick();
        if(arrived==null||!arrived.state().equals("verified"))return arrived;
        var eye=actor.getEyePosition();
        var hit=ray(eye,eye.add(actor.getViewVector(1)));
        if(hit==null)return Receipt.blocked("RAY_MISSED_TARGET",facts);
        var clicked=hit.getBlockPos();
        var changed=take?clicked:clicked.relative(hit.getDirection());
        facts.put("clicked",WorldAccess.coords(clicked));facts.put("face",hit.getDirection().getName());
        facts.put("distance",eye.distanceTo(hit.getLocation()));facts.put("affected",WorldAccess.coords(changed));
        for(var p:List.of(changed,clicked)){
            if(WorldAccess.state(w,p)==null||!w.mayInteract(actor,p)||!WorldGuard.risk(w,p).isEmpty()
                    ||!w.getWorldBorder().isWithinBounds(p))return Receipt.blocked("PROTECTED_CONTACT",facts);
        }
        if(!take&&actor.getBoundingBox().intersects(new AABB(changed)))return Receipt.blocked("BODY_IN_TARGET",facts);
        if(!take&&item.equals("minecraft:lava_bucket")&&actor.blockPosition().distSqr(changed)<4)
            return Receipt.blocked("UNSAFE_FLUID_DISTANCE",facts);
        if(!take&&w.getBlockState(clicked).getBlock() instanceof LiquidBlockContainer)
            return Receipt.blocked("AMBIGUOUS_FLUID_DESTINATION",facts);
        if(!take&&item.equals("minecraft:water_bucket")&&w.environmentAttributes().getValue(
                net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES,changed)){
            facts.put("dimension",WorldAccess.dimension(w));
            facts.put("consumed",false);
            facts.put("constraint","此处放水会蒸发，改换环境或方案，禁止反复补桶重试。");
            return Receipt.blocked("WATER_EVAPORATES",facts);
        }
        var before=Progress.inventory(actor);
        int slot=usedHand==InteractionHand.MAIN_HAND?HandInventory.find(actor,body.cargoSlot(),
                s->CraftBatch.usable(s)&&item.equals(WorldAccess.item(s))):-1;
        try(var hand=usedHand==InteractionHand.MAIN_HAND?new HandInventory.Temporary(body,slot):null){
            var stack=actor.getItemInHand(usedHand);
            if(hand!=null&&!hand.ready()||!CraftBatch.usable(stack)||!item.equals(WorldAccess.item(stack)))
                return Receipt.blocked("ITEM_NOT_HELD",facts);
            if(stack.getCount()>1&&actor.getInventory().getFreeSlot()<0)return Receipt.blocked("NEED_RESULT_SLOT",facts);
            var used=actor.gameMode.useItem(actor,w,stack,usedHand);
            var after=Progress.inventory(actor);
            var delta=new TreeMap<String,Integer>();
            before.forEach((k,v)->delta.put(k,-v));after.forEach((k,v)->delta.merge(k,v,Integer::sum));
            delta.values().removeIf(n->n==0);
            facts.put("inventoryDelta",delta);facts.put("after",w.getBlockState(changed).toString());
            facts.put("accepted",used.consumesAction());
            if(!used.consumesAction()&&delta.isEmpty())return Receipt.blocked("ITEM_USE_REFUSED",facts);
            boolean result=take?delta.values().stream().anyMatch(n->n>0):delta.getOrDefault("minecraft:bucket",0)>0;
            if(result&&delta.getOrDefault(item,0)<0&&(take||!w.getFluidState(changed).isEmpty()))return Receipt.verified(facts);
            facts.put("consumed",delta.getOrDefault(item,0)<0);
            facts.put("review","先核对受影响位置和库存，可能已发生转换，禁止直接重发。");
            return Receipt.partial("EFFECT_UNCONFIRMED",facts);
        }
    }
    public void cancel(){move.cancel();}
    public boolean yieldForDefense(){return move.yieldForDefense();}
    public Object progress(){return facts;}
    public List<List<Integer>> recoveryTargets(){return List.of(WorldAccess.coords(target));}
}
