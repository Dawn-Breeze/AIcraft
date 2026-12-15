package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.*;
import net.minecraft.world.phys.*;

/** One straight traversal, one observed placement and landing at a time. */
final class SafePlacement implements Work {
    private final RobotBody body;
    private final ServerPlayer p;
    private final Direction dir;
    private final int steps;
    private final List<List<Integer>> placed=new ArrayList<>();
    private BlockPos from;
    private int elapsed;
    private boolean crossing;
    private static final List<Block> FILL=List.of(Blocks.COBBLESTONE,Blocks.COBBLED_DEEPSLATE,Blocks.STONE,
            Blocks.DIRT,Blocks.NETHERRACK,Blocks.TUFF,Blocks.ANDESITE,Blocks.DIORITE,Blocks.GRANITE,Blocks.END_STONE);
    SafePlacement(RobotBody b,JsonObject a){
        body=b;p=b.player();from=p.blockPosition().immutable();
        dir=Direction.valueOf(Tools.string(a,"direction",8).toUpperCase(Locale.ROOT));
        if(dir==Direction.DOWN)throw new IllegalArgumentException("EXPECTED_HORIZONTAL_OR_UP");
        steps=Tools.integer(a.get("steps"),"steps",1,8);
    }
    static int slot(RobotBody b,BlockPos pos){
        var p=b.player();var partner=AICraft.partner(p);
        int best=-1,rank=Integer.MAX_VALUE;
        for(int i=0;i<36;i++){
            var s=p.getInventory().getItem(i);
            if(b.cargoSlot().test(i)||!CraftBatch.usable(s)||!(s.getItem() instanceof BlockItem bi))continue;
            int index=FILL.indexOf(bi.getBlock());
            if(index<0||index>=rank||partner==null||!partner.safeMaterial(s))continue;
            var state=bi.getBlock().defaultBlockState();
            if(!state.hasBlockEntity()&&Block.isShapeFullBlock(state.getCollisionShape(p.level(),pos))){best=i;rank=index;}
        }
        return best;
    }
    static boolean allowed(ServerPlayer p,BlockPos pos){
        var w=p.level();var state=WorldAccess.state(w,pos);
        if(state==null||!state.isAir()||!w.getWorldBorder().isWithinBounds(pos)||!w.mayInteract(p,pos)
                ||p.blockActionRestricted(w,pos,p.gameMode.getGameModeForPlayer())||!WorldGuard.risk(w,pos).isEmpty()
                ||!MachineAccess.permitted(w,pos,"place"))return false;
        for(var d:Direction.values()){
            var side=WorldAccess.state(w,pos.relative(d));
            if(!SafeExcavation.dry(side)||side.hasBlockEntity())return false;
        }
        return true;
    }
    static boolean anchor(ServerPlayer p,BlockPos pos,Direction side){
        var w=p.level();var state=WorldAccess.state(w,pos);
        return SafeExcavation.dry(state)&&!state.hasBlockEntity()&&!(state.getBlock() instanceof FallingBlock)
                &&state.isFaceSturdy(w,pos,side)&&w.mayInteract(p,pos)&&WorldGuard.risk(w,pos).isEmpty();
    }
    static boolean clear(ServerPlayer p,BlockPos pos){
        var box=new AABB(pos).deflate(.001);
        return !box.intersects(p.getBoundingBox()) && p.level().getEntities(p,box,net.minecraft.world.entity.Entity::isAlive).isEmpty();
    }
    private Receipt stop(String code){return placed.isEmpty()?Receipt.blocked(code,progress()):Receipt.partial(code,progress());}
    public Receipt tick(){
        if(++elapsed>100)return stop("TRAVERSE_STEP_TIMEOUT");
        var w=p.level();var to=from.relative(dir);var pos=to.below();var base=from.below();
        boolean up=dir==Direction.UP;
        if(p.isInWater()||p.isInLava()||p.isFallFlying()||p.getY()<from.getY()-.2 || p.position().distanceToSqr(Vec3.atBottomCenterOf(from))>4)
            return stop("FOOTING_CHANGED");
        for(int i=1;i<=2;i++){
            var space=WorldAccess.state(w,pos.above(i));
            if(space==null||!space.isAir())return stop("HEADROOM_BLOCKED");
        }
        if(crossing){
            if(!anchor(p,pos,Direction.UP))return stop("SUPPORT_CHANGED");
            if(p.onGround() && p.blockPosition().equals(to) && (up||p.position().distanceToSqr(Vec3.atBottomCenterOf(to))<.06)){
                from=to;body.stop();crossing=false;elapsed=0;
                return placed.size()==steps?Receipt.verified(progress()):null;
            }
            if(!up)advance(to);return null;
        }
        if(!anchor(p,base,dir)||!allowed(p,pos))return stop("UNSAFE_PLACEMENT");
        int slot=slot(body,pos);if(slot<0)return stop("NEED_BLOCKS");
        if(up && p.getY()<=to.getY()+.025){
            if(!p.blockPosition().atY(from.getY()).equals(from))return stop("PILLAR_DRIFT");
            body.input(0,0,false,false,true,false,false);return null;
        }
        var hit=WorldAccess.contact(p,p.getEyePosition(),base,dir);
        if(hit==null){
            if(up||!p.onGround())return stop("NO_PLACEMENT_FACE");
            advance(to);return null;
        }
        body.stop();if(!clear(p,pos))return stop("PLACEMENT_COLLISION");
        var stack=p.getInventory().getItem(slot);var block=((BlockItem)stack.getItem()).getBlock();
        try(var swap=new HandInventory.Temporary(body,slot)){
            if(!swap.ready())return stop("NEED_BLOCKS");
            body.lookAt(hit.getLocation());
            var selected=p.getMainHandItem();int n=selected.getCount();
            var ctx=new BlockPlaceContext(p,InteractionHand.MAIN_HAND,selected,hit);
            if(!ctx.canPlace()||!ctx.getClickedPos().equals(pos)||!CraftBatch.usable(selected))return stop("INVALID_PLACE_CONTACT");
            boolean sneaking=p.isShiftKeyDown();p.setShiftKeyDown(true);
            try{RobotBody.use(p,hit,InteractionHand.MAIN_HAND);}finally{p.setShiftKeyDown(sneaking);}
            if(!w.getBlockState(pos).is(block)||selected.getCount()!=n-1)return Receipt.partial("EFFECT_UNCONFIRMED",progress());
        }
        placed.add(WorldAccess.coords(pos));crossing=true;return null;
    }
    private void advance(BlockPos to){
        body.lookAt(Vec3.atCenterOf(to).add(0,p.getEyeHeight()-.5,0));
        body.input(1,0,false,true,false,false,false);
    }
    public Object progress(){return Map.of("placed",List.copyOf(placed),"requested",steps,"feet",WorldAccess.coords(p.blockPosition()));}
    public List<List<Integer>> recoveryTargets(){
        var targets=new ArrayList<List<Integer>>();
        for(int i=1;i<=steps;i++)targets.add(WorldAccess.coords(from.relative(dir,i).below()));
        return targets;
    }
    public void cancel(){body.stop();}
}
