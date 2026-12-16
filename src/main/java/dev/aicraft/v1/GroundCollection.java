package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.Vec3;

/** Walks to actual drops and counts only vanilla pickup events. */
final class GroundCollection implements Work {
    private static final int MAX_STANCES=6, STANCE_TICKS=80, MAX_OPENED=6;
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final Item item;
    private final String itemId;
    private final net.minecraft.world.phys.Vec3 origin;
    private final int radius, count, before;
    private final Stat<Item> statistic;
    private final Set<UUID> tried = new HashSet<>();
    private final Set<BlockPos> triedStances=new HashSet<>();
    private final List<BlockPos> attemptedFeet=new ArrayList<>(), opened=new ArrayList<>(), supports=new ArrayList<>();
    private ItemEntity target;
    private BlockPos observedDrop;
    private Navigation navigation;
    private DropRecovery recovery;
    private WaterWork water;
    private Object waterEvidence;
    private boolean waterTried;
    private int elapsed, contactTicks, approachTicks, anchors, breakLimit=MAX_OPENED;
    private String lastFailure;
    private Set<UUID> allowedDrops;

    GroundCollection(RobotBody body, JsonObject args) {
        this(body,args,body.player().position());
    }

    GroundCollection(RobotBody body,JsonObject args,Vec3 origin) {
        this.body = body;
        actor = body.player();
        world = actor.level();
        itemId = Tools.optionalId(args, "item");
        var key = Identifier.parse(itemId);
        if (!BuiltInRegistries.ITEM.containsKey(key)) throw new IllegalArgumentException("UNKNOWN_ITEM " + itemId);
        item = BuiltInRegistries.ITEM.getValue(key);
        this.origin = origin;
        radius = args.has("radius") ? Tools.integer(args.get("radius"), "radius", 1, 24) : 12;
        count = args.has("count") ? Tools.integer(args.get("count"), "count", 1, 64) : 1;
        statistic = Stats.ITEM_PICKED_UP.get(item);
        before = actor.getStats().getValue(statistic);
    }

    GroundCollection limitOpening(int blocks) {
        breakLimit=Math.clamp(blocks,0,MAX_OPENED);
        return this;
    }

    int openedCount() { return opened.size(); }
    @Override public boolean needsShore() { return water!=null; }

    GroundCollection onlyDrops(Set<UUID> drops) {
        allowedDrops=Set.copyOf(drops);
        return this;
    }

    @Override public Receipt tick() {
        if (actor != body.player() || actor.level() != world) return finish("BODY_CHANGED");
        if (water!=null) {
            var result=water.tick();
            if (result==null) return null;
            waterEvidence=result.evidence();
            water.cancel();
            water=null;
            if (!result.state().equals("verified")) lastFailure=result.code();
            if (result.code().equals("WATER_RETREAT_BLOCKED")) return finish(result.code());
            if (result.code().equals("DIVE_AIR_BUDGET") || result.code().equals("DIVE_AIR_RESERVE_REACHED"))
                skip(result.code());
        }
        if (collected() >= count) return Receipt.verified(progress());
        if (++elapsed > 1000) return finish("GROUND_COLLECTION_TIMEOUT");
        if (actor.containerMenu != actor.inventoryMenu) return finish("MENU_BUSY");
        if (target == null || target.isRemoved() || !target.getItem().is(item) || target.distanceToSqr(origin) > radius * radius) {
            resetApproach();
            var candidates = new ArrayList<ItemEntity>();
            world.getEntities(EntityTypeTest.forClass(ItemEntity.class), new net.minecraft.world.phys.AABB(origin, origin).inflate(radius),
                    entity -> !Discard.marked(entity) && !Discard.recent(entity) && entity.getItem().is(item) && !tried.contains(entity.getUUID())
                            && (allowedDrops==null || allowedDrops.contains(entity.getUUID()))
                            && WorldAccess.state(world, entity.blockPosition()) != null && entity.distanceToSqr(origin) <= radius * radius,
                    candidates, 128);
            target = candidates.stream().min(Comparator.comparingDouble(actor::distanceToSqr)).orElse(null);
            if (target == null) return finish(lastFailure == null ? "NO_MATCHING_GROUND_ITEM" : lastFailure);
        }
        if (!target.blockPosition().equals(observedDrop)) {
            resetApproach();
            observedDrop=target.blockPosition().immutable();
        }
        if (actor.getBoundingBox().inflate(1, .5, 1).intersects(target.getBoundingBox()) && actor.hasLineOfSight(target)) {
            cancel();
            if (!target.hasPickUpDelay()) {
                target.playerTouch(actor);
                if (collected() >= count) return Receipt.verified(progress());
                if (!target.isRemoved() && ++contactTicks >= 10) skip("VANILLA_PICKUP_REFUSED");
            } else if (++contactTicks>=60) skip("GROUND_ITEM_PICKUP_DELAY");
            return null;
        }
        contactTicks=0;
        if (recovery!=null) {
            var result=recovery.tick();
            if (result!=null) skip(result.code());
            return null;
        }
        if (navigation==null) {
            var approach=nextStance();
            if (!waterTried && actor.onGround() && (approach==null || !DropRecovery.visibleFrom(world,actor,approach,target))
                    && WaterWork.nearWater(world,target.blockPosition())) {
                startWater(target);
                return null;
            }
            if (approach==null) {
                recovery=new DropRecovery(body,target,opened,supports,breakLimit);
                return null;
            }
            triedStances.add(approach);
            attemptedFeet.add(approach);
            navigation=new Navigation(body,approach,Navigation.Mode.FEET,null).traversalOnly();
            approachTicks=0;
        }
        var arrival = navigation.tick();
        if (arrival!=null || ++approachTicks>=STANCE_TICKS) {
            if (arrival!=null && !arrival.state().equals("verified")) lastFailure=arrival.code();
            navigation.cancel();
            navigation=null;
        }
        return null;
    }

    private void startWater(ItemEntity drop) {
        waterTried=true;
        water=new WaterWork(body,drop.blockPosition(),feet -> DropRecovery.visibleFrom(world,actor,feet,drop),
                () -> () -> {
                    if (drop.isRemoved() || collected()>=count) return Receipt.verified(Map.of());
                    if (actor.getBoundingBox().inflate(1,.5,1).intersects(drop.getBoundingBox()) && actor.hasLineOfSight(drop)
                            && !drop.hasPickUpDelay()) drop.playerTouch(actor);
                    return drop.isRemoved() || collected()>=count?Receipt.verified(Map.of()):null;
                });
    }

    private BlockPos nextStance() {
        if (triedStances.size()>=MAX_STANCES) return null;
        var feet=actor.blockPosition();
        var drop=target.blockPosition();
        BlockPos visible=null, nearby=null;
        double visibleCost=Double.POSITIVE_INFINITY, nearbyCost=Double.POSITIVE_INFINITY;
        int exploredDirections=0;
        for (var tried : triedStances) exploredDirections|=1<<direction(tried,drop);
        for (var cell : BlockPos.betweenClosed(drop.offset(-3,-7,-3),drop.offset(3,2,3))) {
            if (feet.equals(cell) || triedStances.contains(cell) || !SafeExcavation.safeStanding(world,actor,cell)) continue;
            double travel=feet.distSqr(cell), distance=drop.distSqr(cell);
            boolean triedDirection=(exploredDirections&(1<<direction(cell,drop)))!=0;
            double cost=travel+distance*.3+(triedDirection?32:0);
            if (cost<visibleCost && DropRecovery.visibleFrom(world,actor,cell,target)) {
                visible=cell.immutable();
                visibleCost=cost;
            }
            int horizontal=Math.abs(cell.getX()-drop.getX())+Math.abs(cell.getZ()-drop.getZ());
            double anchorCost=horizontal*5+Math.abs(cell.getY()-drop.getY())+Math.sqrt(travel)*.25;
            if (anchorCost<nearbyCost) { nearby=cell.immutable(); nearbyCost=anchorCost; }
        }
        if (visible!=null) return visible;
        int horizontal=Math.abs(feet.getX()-drop.getX())+Math.abs(feet.getZ()-drop.getZ());
        if (horizontal<=2 && Math.abs(feet.getY()-drop.getY())<=7 || anchors>=2 || nearby==null) return null;
        anchors++;
        return nearby;
    }

    private static int direction(BlockPos feet,BlockPos drop) {
        return 3*(Integer.compare(feet.getX(),drop.getX())+1)+Integer.compare(feet.getZ(),drop.getZ())+1;
    }

    private void resetApproach() {
        cancel();
        triedStances.clear();
        observedDrop=null;
        waterTried=false;
        contactTicks=0;
        anchors=0;
    }

    private void skip(String failure) {
        tried.add(target.getUUID());
        lastFailure = failure;
        target = null;
        resetApproach();
    }

    private int collected() { return Math.max(0, actor.getStats().getValue(statistic) - before); }

    private Receipt finish(String code) {
        return collected() > 0 ? Receipt.partial(code, progress()) : Receipt.blocked(code, progress());
    }

    @Override public Map<String, Object> progress() {
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("item",itemId);
        evidence.put("collected",collected());
        evidence.put("requested",count);
        evidence.put("position",WorldAccess.coords(actor.blockPosition()));
        evidence.put("dimension",WorldAccess.dimension(world));
        evidence.put("attemptedStances",attemptedFeet.stream().limit(16).map(WorldAccess::coords).toList());
        evidence.put("opened",opened.stream().map(WorldAccess::coords).toList());
        evidence.put("supports",supports.stream().map(WorldAccess::coords).toList());
        if (lastFailure!=null) evidence.put("lastFailure",lastFailure);
        if (water!=null) evidence.put("water",water.progress());
        else if (waterEvidence!=null) evidence.put("water",waterEvidence);
        return evidence;
    }

    @Override public boolean yieldForDefense() {
        if (!actor.onGround() || water!=null) return false;
        resetApproach();
        return true;
    }

    @Override public void cancel() {
        if (navigation != null) navigation.cancel();
        if (recovery!=null) recovery.cancel();
        if (water!=null) water.cancel();
        navigation = null;
        recovery=null;
        water=null;
    }
}
