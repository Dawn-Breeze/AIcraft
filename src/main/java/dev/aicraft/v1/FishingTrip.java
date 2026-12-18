package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;

/** A trip owns only its own casts. Move on repeated misses, and never reel an attached entity. */
final class FishingTrip implements Work {
    private record Spot(BlockPos bank,BlockPos aim,double cost){}
    private final RobotBody body;
    private final ServerPlayer player;
    private final BlockPos center;
    private final int count;
    private final List<Spot> spots=new ArrayList<>();
    private final List<Object> attempts=new ArrayList<>();
    private final Map<String,Integer> gains=new TreeMap<>();
    private Work child;
    private boolean scanned,casting;
    private Iterator<BlockPos> search;
    private int caught,misses;
    FishingTrip(RobotBody b,JsonObject args){
        body=b;player=b.player();
        center=args.has("pos")?Tools.position(args,"pos"):player.blockPosition();
        count=args.has("count")?Tools.integer(args.get("count"),"count",1,16):1;
        if(center.distSqr(player.blockPosition())>32*32)throw new IllegalArgumentException("FISHING_AREA_TOO_FAR");
    }
    private boolean water(BlockPos p){
        var w=player.level();var s=WorldAccess.state(w,p);
        return s!=null&&s.getFluidState().is(FluidTags.WATER)&&s.getCollisionShape(w,p).isEmpty()&&w.isEmptyBlock(p.above());
    }
    private void scan(){
        var w=player.level();
        if(search==null)search=BlockPos.betweenClosed(center.offset(-12,-5,-12),center.offset(12,5,12)).iterator();
        long deadline=System.nanoTime()+1_500_000L;
        while(search.hasNext()){
            inspect(w,search.next());
            if(System.nanoTime()>=deadline)return;
        }
        scanned=true;
        spots.sort(Comparator.comparingDouble(Spot::cost));
    }
    private void inspect(net.minecraft.server.level.ServerLevel w,BlockPos p){
        if(!water(p))return;
        for(var d:net.minecraft.core.Direction.Plane.HORIZONTAL){
            var bank=p.relative(d).above();
            if(!WorldAccess.standable(w,player,bank)||!SafeExcavation.dry(WorldAccess.state(w,bank))
                    ||!WorldGuard.risk(w,bank).isEmpty())continue;
            for(int range=5;range>=3;range--){
                var aim=bank.relative(d.getOpposite(),range).below();
                if(!water(aim)||!WorldGuard.risk(w,aim).isEmpty())continue;
                int open=0;
                for(var q:BlockPos.betweenClosed(aim.offset(-1,0,-1),aim.offset(1,0,1)))if(water(q))open++;
                if(open<5)continue;
                var eye=Vec3.atBottomCenterOf(bank).add(0,player.getEyeHeight(),0);
                var end=Vec3.atCenterOf(aim);
                if(!WorldAccess.loadedRay(w,eye,end)||w.clip(new net.minecraft.world.level.ClipContext(eye,end,
                        net.minecraft.world.level.ClipContext.Block.COLLIDER,net.minecraft.world.level.ClipContext.Fluid.NONE,player))
                        .getType()!=net.minecraft.world.phys.HitResult.Type.MISS)continue;
                spots.add(new Spot(bank.immutable(),aim.immutable(),player.blockPosition().distSqr(bank)+aim.distSqr(center)*.3-open*3));
                break;
            }
        }
    }
    private Receipt stop(String reason){return caught>0?Receipt.partial(reason,progress()):Receipt.blocked(reason,progress());}
    public Receipt tick(){
        if(!scanned){scan();if(!scanned)return null;}
        if(spots.isEmpty()||misses>=5)return stop("NO_PRODUCTIVE_FISHING_SPOT");
        var spot=spots.getFirst();
        if(child==null){
            if(player.fishing!=null)return stop("EXISTING_CAST");
            if(player.getInventory().getFreeSlot()<0)return stop("NEED_RESULT_SLOT");
            if(!water(spot.aim)||!WorldGuard.risk(player.level(),spot.aim).isEmpty()||!WorldGuard.risk(player.level(),spot.bank).isEmpty()){spots.removeFirst();misses++;return null;}
            casting=player.blockPosition().equals(spot.bank)&&player.onGround()&&!player.isInWater();
            if(casting){
                var a=new JsonObject();a.addProperty("item","minecraft:fishing_rod");a.addProperty("waitForCatch",true);
                a.add("look",AICraft.JSON.toJsonTree(WorldAccess.coords(spot.aim)));
                child=new Adventure.Use(body,a);
            }else child=new Navigation(body,spot.bank,Navigation.Mode.FEET,null).dryPassage();
        }
        var result=child.tick();
        if(result==null)return null;
        var evidence=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject();
        cancel();
        attempts.add(Map.of("aim",WorldAccess.coords(spot.aim),"code",result.code(),"wetTicks",Warehouse.get(evidence,"wetTicks","0")));
        if(result.state().equals("verified")){
            if(casting){
                var delta=evidence.getAsJsonObject("inventoryIncrease");
                if(delta==null||delta.isEmpty())return stop("CATCH_NOT_IN_PACK");
                delta.entrySet().forEach(e->gains.merge(e.getKey(),e.getValue().getAsInt(),Integer::sum));
                if(++caught>=count)return Receipt.verified(progress());
            }else if(!player.blockPosition().equals(spot.bank)||player.isInWater()){spots.removeFirst();misses++;}
        }else{
            if(casting&&!Set.of("CAST_OFF_WATER","FISHING_TIMEOUT","CAST_LOST","NEED_DRY_STANCE_AND_CAST_TARGET").contains(result.code()))
                return Receipt.partial(result.code(),progress());
            misses++;spots.removeFirst();
        }
        return null;
    }
    public Object progress(){return Map.of("catchCount",caught,"inventoryIncrease",gains,"attempts",attempts,
            "active",child==null?Map.of():child.progress());}
    public void cancel(){if(child!=null)child.cancel();child=null;}
    public boolean yieldForDefense(){return child==null||child.yieldForDefense();}
}
