package dev.aicraft.v1;
import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.BlockPos;

final class Perception {
    static JsonObject anchor(ServerPlayer player) {
        var data = snapshot(player);
        var hit = RobotBody.hit(player);
        if (hit != null) data.add("focus", AICraft.JSON.toJsonTree(WorldAccess.coords(hit.getBlockPos())));
        if (hit != null) {
            var state = WorldAccess.state(player.level(), hit.getBlockPos());
            if (state != null) data.addProperty("focusBlock", WorldAccess.id(state));
        }
        return data;
    }
    static JsonObject snapshot(ServerPlayer actor) {
        var data = new JsonObject();
        data.addProperty("dimension", WorldAccess.dimension(actor.level()));
        data.addProperty("tick", actor.level().getGameTime());
        data.add("feet", AICraft.JSON.toJsonTree(WorldAccess.coords(actor.blockPosition())));
        data.addProperty("grounded",actor.onGround());
        if (actor.onGround()) {
            var pos = actor.getOnPos();
            var support = WorldAccess.state(actor.level(),pos);
            if (support != null) data.add("support",AICraft.JSON.toJsonTree(Map.of(
                    "position",WorldAccess.coords(pos),"block",WorldAccess.id(support))));
        }
        data.addProperty("health", actor.getHealth());
        data.addProperty("food", actor.getFoodData().getFoodLevel());
        data.addProperty("held", WorldAccess.item(actor.getMainHandItem()));
        return data;
    }
    static JsonObject recovery(ServerPlayer actor, JsonObject action) {
        var scene = new JsonObject();
        scene.add("body", AICraft.JSON.toJsonTree(WorldAccess.body(actor)));
        boolean covered = action.get("dimension").getAsString().equals(WorldAccess.dimension(actor.level()));
        var observations = new com.google.gson.JsonArray();
        if (covered) {
            for (var target : action.getAsJsonArray("targets")) {
                var args = new JsonObject();
                args.add("pos", target);
                var observed = AICraft.JSON.toJsonTree(WorldAccess.block(actor.level(), Tools.position(args,"pos"))).getAsJsonObject();
                observations.add(observed);
                covered &= observed.get("loaded").getAsBoolean();
            }
            if (action.has("entities")) for (var id : action.getAsJsonArray("entities")) {
                var entity = actor.level().getEntityInAnyDimension(UUID.fromString(id.getAsString()));
                if (entity instanceof net.minecraft.world.Container container && entity.level()==actor.level()
                        && actor.isWithinEntityInteractionRange(entity,0)) {
                    observations.add(AICraft.JSON.toJsonTree(Map.of("entity",id,"inventory",WorldAccess.inventory(actor.level(),container))));
                } else covered=false;
            }
        }
        scene.add("observations",observations);
        scene.addProperty("covered",covered);
        return scene;
    }

    static JsonObject nearby(ServerPlayer actor) {
        var data = snapshot(actor);
        var sample = new LinkedHashMap<String,String>();
        var feet = actor.blockPosition();
        for (var direction : net.minecraft.core.Direction.values()) {
            BlockPos pos = feet.relative(direction);
            var state = WorldAccess.state(actor.level(), pos);
            sample.put(direction.getName(), state == null ? "unknown" : WorldAccess.id(state));
        }
        data.add("adjacentToFeet", AICraft.JSON.toJsonTree(sample));
        return data;
    }
}
