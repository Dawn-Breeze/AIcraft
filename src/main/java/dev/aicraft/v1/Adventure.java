package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.Vec3;

/** Single vanilla interactions with a bounded observation interval. */
final class Adventure {
    static void register(Tools tools){
        tools.register("world.use_item","使用背包物品，以 until.food 补给会拒绝有害食物，特殊用途可直接使用。默认一次，可用 until 配合 repeat、waitTicks 做有限重复。hand=main|off，look 可选朝向坐标。返回手持变化和附近新实体的可观察位置、速度。桶需显式 look。精确施工传 expectedAffected=预期落点坐标、expectedBefore=落点原方块ID，不符不倒。holdTicks 可指定持续使用物品多久后松手，1..1200 刻。鱼竿对水面使用 waitForCatch=true 可在原地等待上钩、收线、核实入包。","item","hand look expectedAffected expectedBefore waitForCatch holdTicks until repeat waitTicks",PlayerUse::fromHand);
        tools.register("world.interact","向 pos 方块或 entity 生物 UUID 二选一使用 item，生物需成年且未命名、未驯服并在保护区外，自动寻找操作面和站位。装桶点流体源，通常省略 face 自动瞄准，显式 face 限制命中面，桶可传 expectedAffected=预期受影响格、expectedBefore=原方块ID，倒桶指向要填入的目标格，容器直接指方块。until 可以指定 items、block、properties、food、freeSlots，最多 repeat 次成功交互，waitTicks 为每次等待上限。","item","pos entity face block expectedAffected expectedBefore until repeat waitTicks",PlayerUse::interact);
        tools.register("world.fish","自动找岸、抛竿、等待咬钩并核实入包。count 为期望成功收获次数 1..16，可用 pos 指定水面中心。","","pos count",FishingTrip::new);
        tools.register("world.await","等待 until 条件全部满足，支持 items 数量表、food、freeSlots、pos+block/properties。waitTicks 1..12000。","until waitTicks","",(b,a)->new LocalCycle(b,a,null,null));
        tools.register("world.traverse","用背包普通实心材料安全搭桥或垫柱，direction=north|south|east|west|up，steps=1..8。跨熔岩用 shoreToShore=true，要求架空、全程无液体接触、同高干岸及足量材料。终点为末桥格，到岸另用 dryOnly。","direction steps","shoreToShore",SafePlacement::new);
        tools.register("body.set_spawn","走近并使用主世界床或有能量的下界重生锚，核对实际重生绑定。","pos","",(b,a)->new Open(b,a,true));
        tools.register("world.open_loot","在保护区外真实开启带未生成战利品表的天然容器方块，成功后用 inventory.inspect 核对。","pos","",(b,a)->new Open(b,a,false));
        tools.register("combat.attack","对 world.entities 中明确指定的可交互生物或水晶执行一次近距离游戏交互，反馈实际变化。","entity","",(b,a)->new EntityAction(b,a,false));
        tools.register("combat.shoot","指定 world.entities 实体 UUID，执行一次原版远程游戏动作并观察目标状态；item 可选弓或弩。","entity","item",(b,a)->new EntityAction(b,a,true));
    }
    private static boolean anchor(BlockState state){return state.is(Blocks.RESPAWN_ANCHOR);}
    static boolean safeUse(ServerPlayer actor,BlockPos pos,BlockState state,BlockPos adjacent,ItemStack held){
        var w=actor.level();
        if(state.getBlock() instanceof AbstractBedBlock && w.dimension()!=Level.OVERWORLD)return false;
        if(state.getBlock() instanceof AbstractBedBlock || anchor(state) || held.is(Items.FLINT_AND_STEEL)
                || held.is(Items.FIRE_CHARGE) || held.getItem() instanceof BucketItem || held.getItem() instanceof BlockItem){
            if(!WorldGuard.risk(w,pos).isEmpty())return false;
        }
        if(anchor(state)&&!RespawnAnchorBlock.canSetSpawn(w,pos))return false;
        if(held.is(Items.FLINT_AND_STEEL)||held.is(Items.FIRE_CHARGE)||held.getItem() instanceof BucketItem||held.getItem() instanceof BlockItem){
            if(WorldAccess.state(w,adjacent)==null || !w.mayInteract(actor,adjacent) || !WorldGuard.risk(w,adjacent).isEmpty())return false;
        }
        return true;
    }
    static boolean bound(ServerPlayer actor,BlockPos pos,BlockState state){
        if(!anchor(state)&&!(state.getBlock() instanceof AbstractBedBlock))return false;
        if(state.getBlock() instanceof AbstractBedBlock && state.getValue(AbstractBedBlock.PART)==BedPart.FOOT)
            pos=pos.relative(state.getValue(AbstractBedBlock.FACING));
        var c=actor.getRespawnConfig();
        return c!=null && actor.level().dimension()==c.respawnData().dimension() && c.respawnData().pos().equals(pos);
    }
    private static final class Open implements Work {
        final ServerPlayer actor;final BlockPos pos;final boolean spawn;final Navigation move;
        Open(RobotBody b,JsonObject args,boolean spawn){
            actor=b.player();pos=Tools.position(args,"pos");this.spawn=spawn;
            move=new Navigation(b,pos,Navigation.Mode.TOUCH,null).traversalOnly();
        }
        public Receipt tick(){
            var w=actor.level();var state=WorldAccess.state(w,pos);
            if(state==null||!MachineAccess.permitted(w,pos,"read"))return Receipt.blocked("TARGET_UNAVAILABLE_OR_PROTECTED");
            for(var part:SupplyScope.parts(w,pos))if(WorldAccess.state(w,part)==null||!w.mayInteract(actor,part)||!WorldGuard.risk(w,part).isEmpty())
                return Receipt.blocked("TARGET_UNAVAILABLE_OR_PROTECTED");
            if(actor.containerMenu!=actor.inventoryMenu||actor.isUsingItem())return Receipt.blocked("BODY_BUSY");
            if(spawn){
                boolean bed=state.getBlock() instanceof BedBlock && w.dimension()==Level.OVERWORLD;
                boolean charged=anchor(state)&&RespawnAnchorBlock.canSetSpawn(w,pos)&&state.getValue(RespawnAnchorBlock.CHARGE)>0;
                if(!bed&&!charged)return Receipt.blocked("UNSAFE_OR_UNCHARGED_SPAWN");
                if(bound(actor,pos,state))return Receipt.verified(Perception.spawn(actor));
                if(charged && (actor.getMainHandItem().is(Items.GLOWSTONE)||actor.getOffhandItem().is(Items.GLOWSTONE)))return Receipt.blocked("HANDS_HOLD_CHARGE");
            }else if(!(w.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity box)||box.getLootTable()==null)
                return Receipt.blocked("NOT_UNOPENED_LOOT");
            var r=move.tick();if(r==null||!r.state().equals("verified"))return r;
            boolean sneak=actor.isShiftKeyDown();
            try{
                actor.setShiftKeyDown(false);
                var hand=actor.getMainHandItem().isEmpty()||!actor.getOffhandItem().isEmpty()?InteractionHand.MAIN_HAND:InteractionHand.OFF_HAND;
                var stack=actor.getItemInHand(hand);
                if(!stack.isEmpty() && (PortableStorage.reserved(stack) || stack.getItem() instanceof BlockItem || stack.getItem() instanceof BucketItem
                        || stack.is(Items.FLINT_AND_STEEL)||stack.is(Items.FIRE_CHARGE)))return Receipt.blocked("NEED_NEUTRAL_HAND");
                RobotBody.use(actor,move.contact(),hand);
                if(spawn)return bound(actor,pos,state)?Receipt.verified(Perception.spawn(actor)):Receipt.blocked("SPAWN_NOT_SET",Perception.spawn(actor));
                return actor.containerMenu!=actor.inventoryMenu && w.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity box && box.getLootTable()==null
                        ?Receipt.verified(Map.of("opened",WorldAccess.coords(pos))):Receipt.blocked("LOOT_NOT_OPENED");
            }finally{
                if(actor.isSleeping())actor.stopSleepInBed(true,true);
                if(actor.containerMenu!=actor.inventoryMenu)actor.closeContainer();
                actor.setShiftKeyDown(sneak);
            }
        }
        public void cancel(){move.cancel();}
        public boolean yieldForDefense(){return move.yieldForDefense();}
    }
    static final class Use implements Work {
        final RobotBody body;final ServerPlayer actor;final String id;final InteractionHand hand;final BlockPos look;
        final Set<UUID> existing=new HashSet<>();final Map<String,Object> evidence=new LinkedHashMap<>();
        HandInventory.Temporary swap;ItemStack before;int ticks;boolean continuous;
        UseEvidence trace;
        final boolean fish;
        final int hold;
        net.minecraft.world.entity.projectile.FishingHook previous,cast;
        Map<String,Integer> inventory;
        final Set<String> catchItems=new HashSet<>();
        int reeled=-1,dryTicks,wetTicks;
        boolean caught;
        private boolean owns(net.minecraft.world.entity.projectile.FishingHook hook){
            return hook!=null&&hook.isAlive()&&hook.getPlayerOwner()==actor;
        }
        private Receipt fishTick(){
            if(reeled>=0){
                var delta=new LinkedHashMap<String,Integer>();
                Progress.inventory(actor).forEach((k,v)->{
                    int n=v-inventory.getOrDefault(k,0);
                    if(n>0)delta.put(k,n);
                });
                delta.keySet().retainAll(catchItems);
                if(ticks-reeled<24||caught&&delta.isEmpty()&&ticks-reeled<80)return null;
                evidence.put("inventoryIncrease",delta);
                return caught&&!delta.isEmpty()?Receipt.verified(evidence):Receipt.partial(caught?"CATCH_NOT_IN_PACK":dryTicks>=40?"CAST_OFF_WATER":"FISHING_TIMEOUT",evidence);
            }
            if(!owns(cast)||actor.fishing!=cast||!actor.getItemInHand(hand).is(Items.FISHING_ROD))
                return Receipt.partial("CAST_LOST",evidence);
            if(cast.getHookedIn()!=null)return Receipt.partial("HOOK_ATTACHED_TO_ENTITY",evidence);
            caught=((dev.aicraft.v1.mixin.HookState)cast).aicraft$nibble()>0;
            var cell=cast.blockPosition();
            boolean wet=cast.isInWater()||actor.level().getFluidState(cell).is(net.minecraft.tags.FluidTags.WATER)
                    ||actor.level().getFluidState(BlockPos.containing(cast.position().add(0,-.25,0))).is(net.minecraft.tags.FluidTags.WATER);
            if(wet){wetTicks++;dryTicks=0;}else dryTicks++;
            evidence.put("float",WorldAccess.coords(cell));evidence.put("wetTicks",wetTicks);
            evidence.put("dryTicks",dryTicks);evidence.put("elapsed",ticks);
            if(!caught && ticks<900 && (ticks<65 || dryTicks<40))return null;
            inventory=Progress.inventory(actor);
            var area=cast.getBoundingBox().inflate(2);
            var oldDrops=new HashSet<UUID>();
            for(var drop:actor.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,area))oldDrops.add(drop.getUUID());
            var used=actor.gameMode.useItem(actor,actor.level(),actor.getItemInHand(hand),hand);
            if(!used.consumesAction()||actor.fishing==cast)return Receipt.partial("REEL_FAILED",evidence);
            // Only drops created by this synchronous reel are candidates for pickup.
            for(var drop:actor.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,area))
                if(!oldDrops.contains(drop.getUUID()))catchItems.add(WorldAccess.item(drop.getItem()));
            evidence.put("catchItems",catchItems);
            reeled=ticks;
            evidence.put("bite",caught);evidence.put("reeled",true);
            return null;
        }
        final boolean feeding;
        Use(RobotBody b,JsonObject a){this(b,a,false);}
        Use(RobotBody b,JsonObject a,boolean feeding){
            this.feeding=feeding;
            body=b;actor=b.player();id=Tools.optionalId(a,"item");
            hold=a.has("holdTicks")?Tools.integer(a.get("holdTicks"),"holdTicks",1,1200):0;
            fish=a.has("waitForCatch")&&Tools.bool(a,"waitForCatch");
            if(fish&&!"minecraft:fishing_rod".equals(id))throw new IllegalArgumentException("WAIT_REQUIRES_ROD");
            look=a.has("look")?Tools.position(a,"look"):null;
            hand=switch(Warehouse.get(a,"hand","main")){
                case "main"->InteractionHand.MAIN_HAND;case "off"->InteractionHand.OFF_HAND;
                default->throw new IllegalArgumentException("EXPECTED_MAIN_OR_OFF");};
        }
        List<Entity> nearby(){return actor.level().getEntities(actor,actor.getBoundingBox().inflate(8),Entity::isAlive);}
        public Receipt tick(){
            if(before==null){
                if(actor.isUsingItem()||actor.containerMenu!=actor.inventoryMenu)return Receipt.blocked("BODY_BUSY");
                if(hand==InteractionHand.MAIN_HAND)swap=new HandInventory.Temporary(body,id);
                var held=actor.getItemInHand(hand);
                if(swap!=null&&!swap.ready()||held.isEmpty()||PortableStorage.reserved(held)||!id.equals(WorldAccess.item(held)))return Receipt.blocked("ITEM_NOT_HELD");
                if(feeding){
                    var risk=FoodRisk.inspect(held);
                    if(!risk.isEmpty())return Receipt.blocked("UNSAFE_FOOD",risk);
                }
                if(held.getItem() instanceof ProjectileWeaponItem)return Receipt.blocked("USE_EXPLICIT_ENTITY_ACTION");
                if(look!=null)body.lookAt(Vec3.atCenterOf(look));
                previous=actor.fishing;
                if(held.is(Items.FISHING_ROD) && previous!=null && previous.getHookedIn()!=null)
                    return Receipt.blocked("HOOK_ATTACHED_TO_ENTITY");
                if(fish&&(previous!=null||look==null||!actor.onGround()||actor.isInWater()))
                    return Receipt.blocked("NEED_DRY_STANCE_AND_CAST_TARGET");
                before=held.copy();trace=new UseEvidence(actor,before);nearby().forEach(e->existing.add(e.getUUID()));
                evidence.put("before",ItemFacts.stack(actor.level(),before));
                var used=actor.gameMode.useItem(actor,actor.level(),held,hand);
                continuous=actor.isUsingItem();evidence.put("accepted",used.consumesAction());
                if(!used.consumesAction()&&!continuous)return Receipt.blocked("ITEM_USE_REFUSED",evidence);
                return null;
            }
            ticks++;
            if(before.is(Items.FISHING_ROD)){
                if(cast!=null)return fishTick();
                if(previous==null&&owns(actor.fishing)){
                    cast=actor.fishing;
                    evidence.put("cast",cast.getUUID().toString());
                    if(fish)return null;
                    // A cast-only action must keep the rod equipped until the caller reels in.
                    swap=null;
                    return Receipt.verified(evidence);
                }
                if(previous!=null&&actor.fishing==null&&!previous.isAlive()){
                    evidence.put("reeled",true);return Receipt.verified(evidence);
                }
            }
            if(continuous&&hold>0&&ticks>=hold&&actor.isUsingItem()){
                actor.releaseUsingItem();evidence.put("releasedAfter",ticks);
            }
            if(ticks>Math.max(100,hold+6))return Receipt.partial("EFFECT_UNCONFIRMED",evidence);
            if(continuous && actor.isUsingItem())return null;
            var after=actor.getItemInHand(hand);
            evidence.put("after",after.isEmpty()?Map.of("count",0):ItemFacts.stack(actor.level(),after));
            var entities=new ArrayList<Object>();
            for(var e:nearby())if(!existing.contains(e.getUUID()) && actor.hasLineOfSight(e)){
                var v=e.getDeltaMovement();
                entities.add(Map.of("entity",e.getUUID().toString(),"type",net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString(),
                        "position",List.of(e.getX(),e.getY(),e.getZ()),"velocity",List.of(v.x,v.y,v.z)));
                if(entities.size()==8)break;
            }
            evidence.put("newNearby",entities);
            if(trace.confirm(evidence)||!ItemStack.matches(before,after))return Receipt.verified(evidence);
            // A delayed interaction may not consume an item on its first tick.
            return ticks<6?null:Receipt.partial("EFFECT_UNCONFIRMED",evidence);
        }
        public boolean yieldForDefense(){return fish&&cast!=null&&reeled<0;}
        public void cancel(){
            if(fish&&reeled<0&&owns(cast)&&actor.fishing==cast&&cast.getHookedIn()==null&&actor.isAlive()
                    &&actor.getItemInHand(hand).is(Items.FISHING_ROD))
                actor.gameMode.useItem(actor,actor.level(),actor.getItemInHand(hand),hand);
            if(continuous&&actor.isUsingItem())actor.stopUsingItem();
            if(swap!=null){swap.close();swap=null;}
            if(fish&&owns(cast)&&actor.fishing==cast&&cast.getHookedIn()!=null
                    &&actor.getMainHandItem().is(Items.FISHING_ROD)){
                // Let vanilla abandon the line without pulling an animal towards us.
                for(int i=0;i<9;i++)if(!body.cargoSlot().test(i)&&!actor.getInventory().getItem(i).is(Items.FISHING_ROD)){
                    actor.getInventory().setSelectedSlot(i);break;
                }
            }
            if(actor.containerMenu!=actor.inventoryMenu&&before!=null)actor.closeContainer();
        }
        public Object progress(){return evidence;}
        public List<List<Integer>> recoveryTargets(){return look==null?List.of():List.of(WorldAccess.coords(look));}
    }
}
