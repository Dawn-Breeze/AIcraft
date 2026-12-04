package dev.aicraft.v1;

import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Captures completed vanilla portal transfers of the tracked robot. */
public final class PortalTransit {
    private static final Map<ServerPlayer, Arrival> tracked = new WeakHashMap<>();

    public record Departure(ServerLevel world, BlockPos entry, Vec3 position, String mode, long gameTime) {}
    public record Arrival(Departure departure, ServerLevel world, BlockPos feet) {}

    private PortalTransit() {}

    static synchronized void track(ServerPlayer actor) { tracked.putIfAbsent(actor, null); }
    static synchronized Arrival take(ServerPlayer actor) {
        return tracked.containsKey(actor) ? tracked.put(actor, null) : null;
    }

    public static synchronized Departure departing(ServerPlayer actor, ServerLevel source) {
        if (!tracked.containsKey(actor) || actor.portalProcess == null) return null;
        var entry = actor.portalProcess.getEntryPosition().immutable();
        var state = WorldAccess.state(source, entry);
        if (state == null) return null;
        String mode;
        if (state.is(Blocks.NETHER_PORTAL)) mode = "nether";
        else if (state.is(Blocks.END_PORTAL)) mode = "end";
        else if (state.is(Blocks.END_GATEWAY)) mode = "gateway";
        else return null;
        return new Departure(source, entry, actor.position(), mode, source.getGameTime());
    }

    public static synchronized void arrived(ServerPlayer actor, Departure departure) {
        if (departure == null || !tracked.containsKey(actor)) return;
        if (departure.mode.equals("gateway")) {
            if (actor.level()!=departure.world || actor.position().distanceToSqr(departure.position)<=64) return;
        } else if (actor.level()==departure.world) return;
        tracked.put(actor, new Arrival(departure, actor.level(), actor.blockPosition().immutable()));
    }
}
