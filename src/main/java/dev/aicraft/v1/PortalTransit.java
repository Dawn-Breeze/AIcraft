package dev.aicraft.v1;

import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Captures completed vanilla portal transfers of the tracked robot. */
public final class PortalTransit {
    private static final Map<ServerPlayer, Arrival> tracked = new WeakHashMap<>();

    private static final Map<ThrownEnderpearl, Departure> gatewayPearls = new WeakHashMap<>();

    public record Departure(ServerLevel world, BlockPos entry, Vec3 position, String mode, long gameTime) {}
    public record Arrival(Departure departure, ServerLevel world, BlockPos feet) {}

    private PortalTransit() {}

    public static synchronized void pearlLanded(ThrownEnderpearl shot) {
        var departure=gatewayPearls.remove(shot);
        if (departure==null || !(shot.getOwner() instanceof ServerPlayer owner) || !tracked.containsKey(owner)) return;
        if (owner.level()==departure.world && owner.position().distanceToSqr(shot.oldPosition())<4
                && owner.position().distanceToSqr(departure.position)>16)
            tracked.put(owner,new Arrival(departure,owner.level(),owner.blockPosition().immutable()));
    }

    static synchronized void track(ServerPlayer actor) { tracked.putIfAbsent(actor, null); }
    static synchronized Arrival take(ServerPlayer actor) {
        return tracked.containsKey(actor) ? tracked.put(actor, null) : null;
    }

    public static synchronized Departure departing(Entity entity, ServerLevel source) {
        boolean pearl=entity instanceof ThrownEnderpearl shot && shot.getOwner() instanceof ServerPlayer owner && tracked.containsKey(owner);
        boolean robot=entity instanceof ServerPlayer actor && tracked.containsKey(actor);
        if ((!robot && !pearl) || entity.portalProcess==null) return null;
        var entry = entity.portalProcess.getEntryPosition().immutable();
        var state = WorldAccess.state(source, entry);
        if (state == null || pearl && !state.is(Blocks.END_GATEWAY)) return null;
        String mode;
        if (state.is(Blocks.NETHER_PORTAL)) mode = "nether";
        else if (state.is(Blocks.END_PORTAL)) mode = "end";
        else if (state.is(Blocks.END_GATEWAY)) mode = pearl?"gateway_pearl":"gateway";
        else return null;
        return new Departure(source, entry, entity.position(), mode, source.getGameTime());
    }

    public static synchronized void arrived(Entity entity, Departure departure) {
        if (departure==null) return;
        if (entity instanceof ThrownEnderpearl shot) {
            if (shot.level()==departure.world && shot.position().distanceToSqr(departure.position)>16)
                gatewayPearls.put(shot,departure);
            return;
        }
        if (!(entity instanceof ServerPlayer actor) || !tracked.containsKey(actor)) return;
        if (departure.mode.equals("gateway")) {
            if (actor.level()!=departure.world || actor.position().distanceToSqr(departure.position)<=64) return;
        } else if (actor.level()==departure.world) return;
        tracked.put(actor, new Arrival(departure, actor.level(), actor.blockPosition().immutable()));
    }
}
