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
    static final String SOURCE_FACE_MISMATCH="SOURCE_FACE_MISMATCH";
    private static final Set<String> NAVIGATION_MISS_CODES=Set.of("NO_ROUTE","NO_INTERACTION_STANCE","SEARCH_BUDGET","NO_REACHABLE_ROUTE");
    static boolean sourceFaceMismatchScope(String item,boolean take,boolean hasRequestedFace,String navigationCode){
        return take&&hasRequestedFace&&"minecraft:bucket".equals(item)&&NAVIGATION_MISS_CODES.contains(navigationCode);
    }
    static Map<String,Object> sourceFaceMismatch(boolean unrestrictedHit,boolean restrictedHit,
            String requestedFace,String availableFace,Object stance,Object navigation){
        if(!unrestrictedHit||restrictedHit)return null;
        var facts=new LinkedHashMap<String,Object>();
        facts.put("requestedFace",requestedFace);
        facts.put("availableFace",availableFace);
        facts.put("stance",stance);
        facts.put("advice","当前眼位不加面限制时可命中，但指定面无法命中；请调整站位，或省略face参数后重试。");
        facts.put("navigation",navigation);
        return facts;
    }
    static boolean bucket(String id){
        return id!=null&&BuiltInRegistries.ITEM.getValue(Identifier.parse(id)) instanceof BucketItem;
    }
    private BlockPos expectedAffected;
    private String expectedBefore;
    private static Work constrained(Work work,JsonObject args){
        if(!args.has("expectedAffected")&&!args.has("expectedBefore"))return work;
        if(!(work instanceof PlayerUse use)){
            if(work instanceof BlockWork)return Work.immediate(()->Receipt.blocked("BUCKET_PREVIEW_UNAVAILABLE"));
            return work; // preserve an earlier refusal (e.g. missing bucket)
        }
        if(args.has("expectedAffected"))use.expectedAffected=Tools.position(args,"expectedAffected");
        if(args.has("expectedBefore"))use.expectedBefore=Tools.optionalId(args,"expectedBefore");
        return use;
    }
    static Work fromHand(RobotBody b,JsonObject a){
        return fromHand(b,a,a.get("until") instanceof JsonObject condition && condition.has("food"));
    }
    private static Work fromHand(RobotBody b,JsonObject a,boolean feeding){
        if(a.has("until")||a.has("repeat")||a.has("waitTicks")){
            var single=a.deepCopy();
            single.remove("until");single.remove("repeat");single.remove("waitTicks");
            return new LocalCycle(b,a,()->fromHand(b,single,feeding),a.has("look")?Tools.position(a,"look"):null);
        }
        String item=Tools.optionalId(a,"item");
        boolean main=switch(Warehouse.get(a,"hand","main")){
            case "main"->true;
            case "off"->false;
            default->throw new IllegalArgumentException("EXPECTED_MAIN_OR_OFF");
        };
        if(bucket(item)){
            if(!a.has("look"))throw new IllegalArgumentException("BUCKET_LOOK_REQUIRED");
            return constrained(at(b,Tools.position(a,"look"),item,null,null,false,main?InteractionHand.MAIN_HAND:InteractionHand.OFF_HAND),a);
        }
        if(a.has("expectedAffected")||a.has("expectedBefore"))throw new IllegalArgumentException("EXPECTED_BUCKET_ITEM");
        if(a.has("look")&&main){
            var pos=Tools.position(a,"look");
            var state=WorldAccess.state(b.player().level(),pos);
            if(state!=null&&!state.isAir()&&(BuiltInRegistries.ITEM.getValue(Identifier.parse(item)) instanceof BlockItem
                    ||Set.of("minecraft:bone_meal","minecraft:shears","minecraft:flint_and_steel","minecraft:glass_bottle").contains(item)
                    ||item.endsWith("_hoe")||item.endsWith("_shovel")||item.endsWith("_axe")))
                return at(b,pos,item,null,null,false);
        }
        return new Adventure.Use(b,a,feeding);
    }
    static Work interact(RobotBody b,JsonObject a){
        String item=Tools.optionalId(a,"item");
        if(!BuiltInRegistries.ITEM.containsKey(Identifier.parse(item)))throw new IllegalArgumentException("UNKNOWN_ITEM");
        if((a.has("expectedAffected")||a.has("expectedBefore"))&&(!bucket(item)||a.has("entity")))
            throw new IllegalArgumentException("EXPECTED_BUCKET_ITEM");
        if(a.has("entity")){
            if(a.has("pos")||a.has("face")||a.has("block"))throw new IllegalArgumentException("EXPECTED_ONE_INTERACTION_TARGET");
            var id=UUID.fromString(Tools.string(a,"entity",36));
            return new LocalCycle(b,a,()->new UseSources.MobUse(b,id,item),null);
        }
        var p=Tools.position(a,"pos");
        var side=a.has("face")?Direction.byName(Tools.string(a,"face",8)):null;
        if(side==null&&a.has("face"))throw new IllegalArgumentException("INVALID_FACE");
        String expected=Tools.optionalId(a,"block");
        return new LocalCycle(b,a,()->constrained(at(b,p,item,side,expected,true),a),p);
    }
    static Work at(RobotBody b,BlockPos p,String item,Direction side,String expected,boolean fillCell){
        if(bucket(item)&&HandInventory.find(b.player(),b.cargoSlot(),stack->CraftBatch.usable(stack)&&item.equals(WorldAccess.item(stack)))<0){
            var facts=Map.of("target",WorldAccess.coords(p),"item",item,"supplies",MiningFeedback.supplies(b));
            return Work.immediate(()->Receipt.blocked("BUCKET_UNAVAILABLE",facts));
        }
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
    // Dry stance candidates use the same virtual eye and ray checks as actual bucket use.
    // A candidate is not proof that a path to it exists.
    static List<BlockPos> dryStances(RobotBody b,BlockPos cell,String bucket){
        var state=WorldAccess.state(b.player().level(),cell);
        if(state==null)return List.of();
        var use=new PlayerUse(b,cell,bucket,null,false,true,state,InteractionHand.MAIN_HAND);
        return use.move.stances().stream().filter(pos->SafeExcavation.safeStanding(b.player().level(),b.player(),pos)).toList();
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
    static BlockHitResult sourceContact(ServerPlayer actor,BlockPos target,Vec3 eye){
        return sourceContact(actor,target,eye,null);
    }
    private static BlockHitResult sourceContact(ServerPlayer actor,BlockPos target,Vec3 eye,Direction face){
        var state=WorldAccess.state(actor.level(),target);
        if(state==null||!state.getFluidState().isSource())return null;
        var center=Vec3.atCenterOf(target);
        if(eye.distanceToSqr(center)>Math.pow(actor.blockInteractionRange()+1,2))return null;
        var hit=sourceRay(actor,target,eye,center,face);
        if(hit!=null)return hit;
        for(Direction d:Direction.values()){
            hit=sourceRay(actor,target,eye,center.relative(d,.39),face);
            if(hit!=null)return hit;
        }
        return null;
    }
    private static BlockHitResult sourceRay(ServerPlayer actor,BlockPos target,Vec3 eye,Vec3 point,Direction face){
        Vec3 end=eye.add(point.subtract(eye).normalize().scale(actor.blockInteractionRange()));
        if(!WorldAccess.loadedRay(actor.level(),eye,end))return null;
        var hit=actor.level().clip(new ClipContext(eye,end,ClipContext.Block.OUTLINE,
                ClipContext.Fluid.SOURCE_ONLY,actor));
        if(hit.getType()!=HitResult.Type.BLOCK||face!=null&&hit.getDirection()!=face)return null;
        return hit.getBlockPos().equals(target)?hit:null;
    }
    private BlockHitResult contact(Vec3 eye){
        if(take)return face==null?sourceContact(actor,target,eye):sourceContact(actor,target,eye,face);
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
        if(arrived==null)return null;
        if(!arrived.state().equals("verified")){
            if(sourceFaceMismatchScope(item,take,face!=null,arrived.code())){
                var eye=actor.getEyePosition();
                var unrestricted=sourceContact(actor,target,eye);
                var restricted=unrestricted==null?null:sourceContact(actor,target,eye,face);
                var mismatch=sourceFaceMismatch(unrestricted!=null,restricted!=null,
                        face.getName(),unrestricted==null?null:unrestricted.getDirection().getName(),
                        WorldAccess.coords(actor.blockPosition()),arrived.evidence());
                if(mismatch!=null){
                    facts.putAll(mismatch);
                    return Receipt.blocked(SOURCE_FACE_MISMATCH,facts);
                }
            }
            if(take && initial.is(Blocks.LAVA) && item.equals("minecraft:bucket")
                    && NAVIGATION_MISS_CODES.contains(arrived.code())){
                LavaAccess.failed(actor,target);
                facts.put("navigation",arrived.evidence());
                facts.put("alternatives",LavaAccess.alternatives(actor,target).stream().map(WorldAccess::coords).toList());
                return Receipt.blocked(arrived.code(),facts);
            }
            return arrived;
        }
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
        var original=WorldAccess.state(w,changed);
        facts.put("affectedBefore",original.toString());
        if(expectedAffected!=null&&!expectedAffected.equals(changed)){
            facts.put("expectedAffected",WorldAccess.coords(expectedAffected));
            facts.put("consumed",false);
            return Receipt.blocked("FLUID_DESTINATION_MISMATCH",facts);
        }
        if(expectedBefore!=null&&!expectedBefore.equals(WorldAccess.id(original))){
            facts.put("expectedBefore",expectedBefore);
            facts.put("consumed",false);
            return Receipt.blocked("FLUID_STATE_MISMATCH",facts);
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
    public List<List<Integer>> recoveryTargets(){
        return expectedAffected!=null&&!expectedAffected.equals(target)?
                List.of(WorldAccess.coords(target),WorldAccess.coords(expectedAffected)):List.of(WorldAccess.coords(target));
    }
}
