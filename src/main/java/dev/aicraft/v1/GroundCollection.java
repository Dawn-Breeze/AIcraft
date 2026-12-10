package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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

/** Walks to actual drops and counts only vanilla pickup events. */
final class GroundCollection implements Work {
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final Item item;
    private final String itemId;
    private final net.minecraft.world.phys.Vec3 origin;
    private final int radius, count, before;
    private final Stat<Item> statistic;
    private final Set<UUID> tried = new HashSet<>();
    private ItemEntity target;
    private BlockPos approach;
    private Navigation navigation;
    private int elapsed, contactTicks;
    private String lastFailure;
    private boolean traversalOnly;
    private Set<UUID> allowedDrops;

    GroundCollection(RobotBody body, JsonObject args) {
        this.body = body;
        actor = body.player();
        world = actor.level();
        itemId = Tools.optionalId(args, "item");
        var key = Identifier.parse(itemId);
        if (!BuiltInRegistries.ITEM.containsKey(key)) throw new IllegalArgumentException("UNKNOWN_ITEM " + itemId);
        item = BuiltInRegistries.ITEM.getValue(key);
        origin = actor.position();
        radius = args.has("radius") ? Tools.integer(args.get("radius"), "radius", 1, 24) : 12;
        count = args.has("count") ? Tools.integer(args.get("count"), "count", 1, 64) : 1;
        statistic = Stats.ITEM_PICKED_UP.get(item);
        before = actor.getStats().getValue(statistic);
    }

    GroundCollection traversalOnly() {
        traversalOnly=true;
        return this;
    }

    GroundCollection onlyDrops(Set<UUID> drops) {
        allowedDrops=Set.copyOf(drops);
        return this;
    }

    @Override public Receipt tick() {
        if (actor != body.player() || actor.level() != world) return finish("BODY_CHANGED");
        if (collected() >= count) return Receipt.verified(progress());
        if (++elapsed > 300) return finish("GROUND_COLLECTION_TIMEOUT");
        if (actor.containerMenu != actor.inventoryMenu) return finish("MENU_BUSY");
        if (target == null || target.isRemoved() || !target.getItem().is(item) || target.distanceToSqr(origin) > radius * radius) {
            cancel();
            var candidates = new ArrayList<ItemEntity>();
            world.getEntities(EntityTypeTest.forClass(ItemEntity.class), new net.minecraft.world.phys.AABB(origin, origin).inflate(radius),
                    entity -> entity.getItem().is(item) && !tried.contains(entity.getUUID())
                            && (allowedDrops==null || allowedDrops.contains(entity.getUUID()))
                            && WorldAccess.state(world, entity.blockPosition()) != null && entity.distanceToSqr(origin) <= radius * radius,
                    candidates, 128);
            target = candidates.stream().min(Comparator.comparingDouble(actor::distanceToSqr)).orElse(null);
            contactTicks = 0;
            if (target == null) return finish(lastFailure == null ? "NO_MATCHING_GROUND_ITEM" : lastFailure);
        }
        if (actor.getBoundingBox().inflate(1, .5, 1).intersects(target.getBoundingBox()) && actor.hasLineOfSight(target)) {
            cancel();
            if (!target.hasPickUpDelay()) {
                target.playerTouch(actor);
                if (collected() >= count) return Receipt.verified(progress());
                if (!target.isRemoved() && ++contactTicks >= 10) skip("VANILLA_PICKUP_REFUSED");
            }
            return null;
        }
        var position = target.blockPosition();
        if (navigation == null || !position.equals(approach)) {
            cancel();
            approach = position.immutable();
            var mode = WorldAccess.standable(world, actor, approach) ? Navigation.Mode.FEET : Navigation.Mode.NEAR;
            navigation = new Navigation(body, approach, mode, null);
            if (traversalOnly) navigation.traversalOnly();
        }
        var arrival = navigation.tick();
        if (arrival != null && !arrival.state().equals("verified")) skip(arrival.code());
        else if (arrival != null && ++contactTicks >= 10) skip("GROUND_ITEM_OUTSIDE_PICKUP_REACH");
        return null;
    }

    private void skip(String failure) {
        tried.add(target.getUUID());
        lastFailure = failure;
        target = null;
        cancel();
    }

    private int collected() { return Math.max(0, actor.getStats().getValue(statistic) - before); }

    private Receipt finish(String code) {
        return collected() > 0 ? Receipt.partial(code, progress()) : Receipt.blocked(code, progress());
    }

    @Override public Map<String, Object> progress() {
        return Map.of("item", itemId, "collected", collected(), "requested", count,
                "position", WorldAccess.coords(actor.blockPosition()), "dimension", WorldAccess.dimension(world));
    }

    @Override public boolean yieldForDefense() { return navigation == null || navigation.yieldForDefense(); }

    @Override public void cancel() {
        if (navigation != null) navigation.cancel();
        navigation = null;
    }
}
