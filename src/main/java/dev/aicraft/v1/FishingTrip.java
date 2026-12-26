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
    private final Map<String,Integer> openingInventory;
    private Work child;
    private boolean scanned,casting;
    private Iterator<BlockPos> search;
    private int caught,misses;
    FishingTrip(RobotBody b,JsonObject args){
        body=b;player=b.player();
        center=args.has("pos")?Tools.position(args,"pos"):player.blockPosition();
        count=args.has("count")?Tools.integer(args.get("count"),"count",1,16):1;
        if(center.distSqr(player.blockPosition())>32*32)throw new IllegalArgumentException("FISHING_AREA_TOO_FAR");
        openingInventory=availablePack();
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
    private final Set<BlockPos> seenBanks=new HashSet<>();
    private int waterCount,bankCount,clearCount,stale,failedMoves,failedCasts;
    private int bankCannotStand,bankWet,bankRisk,targetWater,targetRisk,targetOccluded,targetUnloaded;
    private String reason="",advice="";
    private void inspect(net.minecraft.server.level.ServerLevel w,BlockPos p){
        if(!water(p))return;
        waterCount++;
        for(var d:net.minecraft.core.Direction.Plane.HORIZONTAL){
            var bank=p.relative(d).above();
            if(!seenBanks.add(bank.immutable()))continue;
            if(!WorldAccess.standable(w,player,bank)){bankCannotStand++;continue;}
            if(!SafeExcavation.dry(WorldAccess.state(w,bank))){bankWet++;continue;}
            if(!WorldGuard.risk(w,bank).isEmpty()){bankRisk++;continue;}
            bankCount++;
            List<Spot> candidates=new ArrayList<>();
            Set<BlockPos> aims=new HashSet<>();
            var eye=Vec3.atBottomCenterOf(bank).add(0,player.getEyeHeight(),0);
            double bankCost=player.blockPosition().distSqr(bank);
            for(var face:net.minecraft.core.Direction.Plane.HORIZONTAL){
                if(!water(bank.relative(face).below()))continue;
                var side=face.getClockWise();
                for(int range=5;range>=3;range--){
                    for(int lateral=-2;lateral<=2;lateral++){
                        var aim=bank.relative(face,range).relative(side,lateral).below().immutable();
                        if(!aims.add(aim))continue;
                        if(!w.hasChunkAt(aim)){targetUnloaded++;continue;}
                        if(!water(aim)){targetWater++;continue;}
                        if(!WorldGuard.risk(w,aim).isEmpty()){targetRisk++;continue;}
                        int open=0;
                        for(var cell:BlockPos.betweenClosed(aim.offset(-1,0,-1),aim.offset(1,0,1)))if(water(cell))open++;
                        if(open<3){targetWater++;continue;}
                        var end=Vec3.atCenterOf(aim);
                        if(!WorldAccess.loadedRay(w,eye,end)){targetUnloaded++;continue;}
                        if(w.clip(new net.minecraft.world.level.ClipContext(eye,end,
                                net.minecraft.world.level.ClipContext.Block.COLLIDER,net.minecraft.world.level.ClipContext.Fluid.NONE,player))
                                .getType()!=net.minecraft.world.phys.HitResult.Type.MISS){targetOccluded++;continue;}
                        clearCount++;
                        double cost=bankCost+aim.distSqr(center)*.3-open*3+(open<5?4_096.0:0);
                        candidates.add(new Spot(bank.immutable(),aim,cost));
                    }
                }
            }
            candidates.sort(Comparator.comparingDouble(Spot::cost));
            for(int kept=0;kept<candidates.size()&&kept<2;kept++){
                var s=candidates.get(kept);
                spots.add(new Spot(s.bank(),s.aim(),s.cost()+(kept==0?0:8_192.0)));
            }
        }
    }
    private boolean validBank(net.minecraft.server.level.ServerLevel w,BlockPos bank){
        return WorldAccess.standable(w,player,bank)&&SafeExcavation.dry(WorldAccess.state(w,bank))
                &&WorldGuard.risk(w,bank).isEmpty();
    }
    private String screeningReason(){
        if(waterCount==0)return "NO_FISHING_WATER";
        if(bankCount==0)return "NO_FISHING_BANK";
        if(clearCount==0){
            int rejected=targetRisk+targetOccluded+targetUnloaded;
            if(targetOccluded>0&&targetOccluded==rejected)return "FISHING_TARGET_OCCLUDED";
            if(targetUnloaded>0&&targetUnloaded==rejected)return "FISHING_TARGET_UNLOADED";
            if(targetRisk>0&&targetRisk==rejected)return "FISHING_TARGET_RISKY";
            if(targetWater>0&&rejected==0)return "FISHING_TARGET_WATER_INSUFFICIENT";
            return "NO_CLEAR_CAST";
        }
        if(failedCasts>0)return "FISHING_CAST_FAILED";
        if(failedMoves>0)return "FISHING_SPOTS_UNREACHABLE";
        return "FISHING_SPOTS_CHANGED";
    }
    private String adviceFor(String code){
        return switch(code){
            case "NO_FISHING_WATER" -> "附近没有可抛竿水面，请移动到开阔水域旁再试。";
            case "NO_FISHING_BANK" -> bankCannotStand>0&&bankWet==0&&bankRisk==0
                    ? "附近岸边无法站立，请清理障碍或换到平整干岸。"
                    : bankWet>0&&bankCannotStand==0&&bankRisk==0
                    ? "附近岸边潮湿，请换到干燥且可站立的岸边。"
                    : bankRisk>0&&bankCannotStand==0&&bankWet==0
                    ? "附近岸边存在风险，请换到安全干岸。"
                    : "附近岸边不符合干燥、可站立且安全要求，请换到开阔干岸。";
            case "FISHING_TARGET_WATER_INSUFFICIENT" -> "抛点附近可用水面不足，请面向更开阔的水面。";
            case "FISHING_TARGET_RISKY" -> "抛点存在风险，请改钓安全水域。";
            case "FISHING_TARGET_OCCLUDED" -> "抛竿路线被遮挡，请换到视野无遮挡的岸边。";
            case "FISHING_TARGET_UNLOADED" -> "抛点区域尚未加载，请靠近已加载水面重试。";
            case "NO_CLEAR_CAST" -> "当前没有清晰可抛的水面，请换到开阔无遮挡的岸边。";
            case "FISHING_CAST_FAILED" -> "实际抛竿失败，请确认鱼竿可用且面向无遮挡水面后重试。";
            case "FISHING_SPOTS_UNREACHABLE" -> "钓位无法到达，请清理通往干岸的路线后重试。";
            case "FISHING_SPOTS_CHANGED" -> "复核时钓位已失效，请保持岸边和水面稳定后重试。";
            case "EXISTING_CAST" -> "已有鱼漂在水中，请先收竿或等待当前抛竿结束。";
            case "NEED_RESULT_SLOT" -> "背包没有空位，请腾出至少一个槽位后重试。";
            case "ITEM_NOT_HELD" -> "没有可用鱼竿或快捷栏被占用。先取回非货物鱼竿或改用其他食物来源，不要重复换岸。";
            case "CATCH_NOT_IN_PACK" -> "抛竿已结束但背包未收到渔获，请检查空位和鱼竿状态后重试。";
            case "CAST_OFF_WATER","FISHING_TIMEOUT","CAST_LOST","NEED_DRY_STANCE_AND_CAST_TARGET" ->
                    "本次抛竿未成功，请站在干燥岸边并对准开阔水面后重试。";
            case "NO_PRODUCTIVE_FISHING_SPOT" -> "附近没有可用钓位，请换到干燥、安全且面向开阔水面的岸边。";
            default -> "当前无法完成钓鱼，请更换干燥、安全且面向开阔水面的岸边后重试。";
        };
    }
    private Receipt stop(String code){
        if(advice.isEmpty())advice=adviceFor(code);
        return caught>0?Receipt.partial(code,settledProgress()):Receipt.blocked(code,settledProgress());
    }
    public Receipt tick(){
        boolean offhand=false;
        if(child==null){
            if(player.fishing!=null)return stop("EXISTING_CAST");
            if(player.getInventory().getFreeSlot()<0)return stop("NEED_RESULT_SLOT");
            var rod=net.minecraft.world.item.Items.FISHING_ROD;
            if(HandInventory.find(player,body.cargoSlot(),s->s.is(rod))<0){
                var stack=player.getOffhandItem();
                if(!stack.is(rod)||PortableStorage.reserved(stack)||body.cargoSlot().test(net.minecraft.world.entity.player.Inventory.SLOT_OFFHAND))
                    return stop("ITEM_NOT_HELD");
                offhand=true;
            }
        }
        if(!scanned){scan();if(!scanned)return null;}
        if(spots.isEmpty()||misses>=5||stale>=16){
            reason=screeningReason();
            advice=adviceFor(reason);
            return stop("NO_PRODUCTIVE_FISHING_SPOT");
        }
        var spot=spots.getFirst();
        if(child==null){
            if(!water(spot.aim)||!validBank(player.level(),spot.bank)
                    ||!WorldGuard.risk(player.level(),spot.aim).isEmpty()){
                spots.removeFirst();stale++;return null;
            }
            casting=player.blockPosition().equals(spot.bank)&&player.onGround()&&!player.isInWater();
            if(casting){
                var a=new JsonObject();a.addProperty("item","minecraft:fishing_rod");a.addProperty("waitForCatch",true);
                if(offhand)a.addProperty("hand","off");
                a.add("look",AICraft.JSON.toJsonTree(WorldAccess.coords(spot.aim)));
                child=new Adventure.Use(body,a);
            }else child=new Navigation(body,spot.bank,Navigation.Mode.FEET,null).dryPassage();
        }
        var result=child.tick();
        if(result==null)return null;
        var evidence=AICraft.JSON.toJsonTree(result.evidence()).getAsJsonObject();
        cancel();
        attempts.add(Map.of("phase",casting?"cast":"walk","bank",WorldAccess.coords(spot.bank),"aim",WorldAccess.coords(spot.aim),"code",result.code(),"wetTicks",Warehouse.get(evidence,"wetTicks","0")));
        if(result.state().equals("verified")){
            if(casting){
                var delta=evidence.getAsJsonObject("inventoryIncrease");
                if(delta==null||delta.isEmpty())return stop("CATCH_NOT_IN_PACK");
                delta.entrySet().forEach(e->gains.merge(e.getKey(),e.getValue().getAsInt(),Integer::sum));
                if(++caught>=count)return Receipt.verified(settledProgress());
            }else if(!player.blockPosition().equals(spot.bank)||player.isInWater()){spots.removeFirst();misses++;failedMoves++;}
        }else{
            if(casting)failedCasts++;else failedMoves++;
            if(casting&&!Set.of("CAST_OFF_WATER","FISHING_TIMEOUT","CAST_LOST","NEED_DRY_STANCE_AND_CAST_TARGET").contains(result.code())){
                advice=adviceFor(result.code());
                return Receipt.partial(result.code(),settledProgress());
            }
            misses++;spots.removeFirst();
        }
        return null;
    }
    private Map<String,Object> scan(boolean detailed){
        if(!detailed)return Map.of("water",waterCount,"banks",bankCount,"clear",clearCount,
                "invalidated",stale,"failedMoves",failedMoves,"failedCasts",failedCasts);
        var rejected=Map.of("bankCannotStand",bankCannotStand,"bankWet",bankWet,"bankRisk",bankRisk,
                "targetWater",targetWater,"targetRisk",targetRisk,"targetOccluded",targetOccluded,
                "targetUnloaded",targetUnloaded);
        return Map.of("water",waterCount,"banks",bankCount,"clear",clearCount,
                "invalidated",stale,"failedMoves",failedMoves,"failedCasts",failedCasts,
                "rejected",rejected);
    }
    record InventorySettlement(Map<String,Integer> netChange,Map<String,Integer> available){}
    static InventorySettlement compareInventory(Map<String,Integer> initial,Map<String,Integer> current,Set<String> caughtKeys){
        var netChange=new TreeMap<String,Integer>();
        var available=new TreeMap<String,Integer>();
        for(var key:caughtKeys){
            int now=current.getOrDefault(key,0);
            netChange.put(key,now-initial.getOrDefault(key,0));
            available.put(key,now);
        }
        return new InventorySettlement(netChange,available);
    }
    private Map<String,Integer> availablePack(){
        var counts=new TreeMap<String,Integer>();
        var cargo=body.cargoSlot();
        for(int i=0;i<36;i++){
            var stack=player.getInventory().getItem(i);
            if(!stack.isEmpty()&&!cargo.test(i)&&!PortableStorage.reserved(stack))
                counts.merge(WorldAccess.item(stack),stack.getCount(),Integer::sum);
        }
        return counts;
    }
    private Map<String,Object> settledProgress(){
        var comparison=compareInventory(openingInventory,availablePack(),gains.keySet());
        var settled=new LinkedHashMap<String,Object>(progress());
        settled.put("netChange",comparison.netChange());
        settled.put("available",comparison.available());
        return settled;
    }
    public Map<String,Object> progress(){
        boolean failed=!advice.isEmpty();
        Object active=child==null?Map.of():child.progress();
        if(!failed)return Map.of("catchCount",caught,"inventoryIncrease",gains,"attempts",attempts,
                "reason",reason,"scan",scan(false),"active",active);
        return Map.of("catchCount",caught,"inventoryIncrease",gains,"attempts",attempts,
                "reason",reason,"scan",scan(true),"active",active,"advice",advice);
    }
    public void cancel(){if(child!=null)child.cancel();child=null;}
    public boolean yieldForDefense(){return child==null||child.yieldForDefense();}
}
