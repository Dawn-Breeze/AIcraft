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
    private final boolean shoreToShore;
    private final BlockPos landing;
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
        shoreToShore=a.has("shoreToShore")&&Tools.bool(a,"shoreToShore");
        if(shoreToShore && dir==Direction.UP)throw new IllegalArgumentException("BRIDGE_REQUIRES_HORIZONTAL");
        landing=from.relative(dir,steps+1);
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
    // Only plan elevated straight spans. No fluid displacement, no bridge ending in open air.
    static String crossingIssue(RobotBody body,BlockPos start,Direction dir,int steps){
        var p=body.player();
        if(!LavaSurvey.dryLanding(p,start)||!anchor(p,start.below(),dir))return "UNSAFE_BRIDGE_START";
        if(!LavaSurvey.dryLanding(p,start.relative(dir,steps+1)))return "NO_DRY_LANDING";
        for(int i=1;i<=steps;i++){
            var feet=start.relative(dir,i);
            var below=feet.below();
            if(!allowed(p,below)||!clear(p,below))return "UNSAFE_BRIDGE_GAP";
            for(var at:List.of(feet,feet.above())){
                var state=WorldAccess.state(p.level(),at);
                if(state==null||!state.isAir()||!clear(p,at))return "BRIDGE_CORRIDOR_BLOCKED";
                for(var side:Direction.Plane.HORIZONTAL)
                    if(!SafeExcavation.dry(WorldAccess.state(p.level(),at.relative(side))))return "BRIDGE_SIDE_HAZARD";
            }
        }
        return null;
    }
    private boolean enough(int needed){
        int count=0;
        var partner=AICraft.partner(p);
        if(partner==null)return false;
        for(int i=0;i<36;i++){
            var s=p.getInventory().getItem(i);
            if(!body.cargoSlot().test(i)&&CraftBatch.usable(s)&&s.getItem() instanceof BlockItem bi
                    &&FILL.contains(bi.getBlock())&&partner.safeMaterial(s))count+=s.getCount();
        }
        return count>=needed;
    }
    private Receipt stop(String code){body.stop();return placed.isEmpty()?Receipt.blocked(code,progress()):Receipt.partial(code,progress());}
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
        if(shoreToShore){
            if(!LavaSurvey.dryLanding(p,landing))return stop("NO_DRY_LANDING");
            if(!crossing&&elapsed==1){
                if(!p.onGround()||!p.blockPosition().equals(from))return stop("FOOTING_CHANGED");
                var issue=crossingIssue(body,from,dir,steps-placed.size());
                if(issue!=null)return stop(issue);
                if(!enough(steps-placed.size()))return stop("NEED_BRIDGE_MATERIALS");
            }
            for(var side:Direction.Plane.HORIZONTAL){
                if(!SafeExcavation.dry(WorldAccess.state(w,to.relative(side)))
                        || !SafeExcavation.dry(WorldAccess.state(w,to.above().relative(side))))return stop("BRIDGE_SIDE_HAZARD");
            }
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
    public Object progress(){
        if(shoreToShore)return Map.of("placed",List.copyOf(placed),"requested",steps,"feet",WorldAccess.coords(p.blockPosition()),
                "landing",WorldAccess.coords(landing),"onFarBank",landing.equals(p.blockPosition()));
        return Map.of("placed",List.copyOf(placed),"requested",steps,"feet",WorldAccess.coords(p.blockPosition()));}
    public List<List<Integer>> recoveryTargets(){
        var targets=new ArrayList<List<Integer>>();
        for(int i=1;i<=steps;i++)targets.add(WorldAccess.coords(from.relative(dir,i).below()));
        return targets;
    }
    public void cancel(){body.stop();}
}
