package dev.aicraft.v1;
import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.BlockPos;

final class Perception {
    static JsonObject anchor(ServerPlayer player) {
        var data = snapshot(player);
        var hit = RobotBody.hit(player);
        var eye=player.getEyePosition();
        var end=hit==null?eye.add(player.getViewVector(1f).scale(player.blockInteractionRange())):hit.getLocation();
        var looked=player.level().getEntities(player,new net.minecraft.world.phys.AABB(eye,end).inflate(1),e->e.isAlive()&&e.isPickable())
                .stream().filter(e->e.getBoundingBox().inflate(e.getPickRadius()).clip(eye,end).isPresent())
                .min(Comparator.comparingDouble(player::distanceToSqr));
        looked.ifPresent(e->data.add("focusEntity",AICraft.JSON.toJsonTree(Map.of("entity",e.getUUID().toString(),
                "type",net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString(),"pos",WorldAccess.coords(e.blockPosition())))));
        data.addProperty("facing",player.getDirection().getName());
        if(hit!=null)data.addProperty("focusFace",hit.getDirection().getName());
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
        data.add("environment",AICraft.JSON.toJsonTree(TerrainEnvironment.sample(actor.level(),actor.blockPosition())));
        if (actor.onGround()) {
            var pos = actor.getOnPos();
            var support = WorldAccess.state(actor.level(),pos);
            if (support != null) data.add("support",AICraft.JSON.toJsonTree(Map.of(
                    "position",WorldAccess.coords(pos),"block",WorldAccess.id(support))));
        }
        data.addProperty("health", actor.getHealth());
        data.addProperty("air",actor.getAirSupply());
        data.addProperty("inWater",actor.isInWater());
        data.addProperty("submerged",actor.isEyeInFluid(net.minecraft.tags.FluidTags.WATER));
        data.addProperty("food", actor.getFoodData().getFoodLevel());
        data.addProperty("held", WorldAccess.item(actor.getMainHandItem()));
        return data;
    }
    static JsonObject recovery(ServerPlayer actor, JsonObject action) {
        var scene = new JsonObject();
        scene.add("body", AICraft.JSON.toJsonTree(WorldAccess.body(actor)));
        var portable = PortableStorage.of(actor.getInventory());
        if (portable != null && portable.configured() && Set.of("inventory.take","inventory.put","pack.portable_move","craft.execute","mine.prospect")
                .contains(action.get("tool").getAsString()))
            scene.add("portable",AICraft.JSON.toJsonTree(portable.status(actor,true)));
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
            if ("mine.prospect".equals(action.get("tool").getAsString()) && action.has("progress")) {
                var progress=action.get("progress");
                if (progress.isJsonObject() && progress.getAsJsonObject().has("target")) {
                    var args=new JsonObject();
                    args.add("pos",progress.getAsJsonObject().get("target"));
                    observations.add(AICraft.JSON.toJsonTree(WorldAccess.block(actor.level(),Tools.position(args,"pos"))));
                }
            }
            if (action.has("entities")) for (var id : action.getAsJsonArray("entities")) {
                var entity = actor.level().getEntityInAnyDimension(UUID.fromString(id.getAsString()));
                if (entity instanceof net.minecraft.world.Container container && entity.level()==actor.level()
                        && MachineAccess.point(actor.level(),entity.blockPosition(),"read") && actor.isWithinEntityInteractionRange(entity,0)) {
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
        var portable = PortableStorage.of(actor.getInventory());
        if (portable != null && portable.configured()) data.add("portable",AICraft.JSON.toJsonTree(portable.status(actor,false)));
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

    static Map<String,Object> entities(ServerPlayer actor,BlockPos centerPos,String type,int radius,int vertical,boolean visibleOnly) {
        var world=actor.level();
        var center=centerPos==null?actor.position():net.minecraft.world.phys.Vec3.atCenterOf(centerPos);
        var volume=new net.minecraft.world.phys.AABB(center.x-radius,center.y-vertical,center.z-radius,
                center.x+radius,center.y+vertical,center.z+radius);
        var min=BlockPos.containing(volume.minX,volume.minY,volume.minZ);
        var max=BlockPos.containing(volume.maxX,volume.maxY,volume.maxZ);
        var unknown=new ArrayList<List<Integer>>();
        for (int x=min.getX()>>4;x<=(max.getX()>>4);x++) for (int z=min.getZ()>>4;z<=(max.getZ()>>4);z++) {
            if (world.getChunkSource().getChunkNow(x,z)==null || !world.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.pack(x,z))) {
                unknown.add(List.of(x,z));
            }
        }
        var candidates=world.getEntities(actor,volume,entity -> {
            var pos=entity.blockPosition();
            return entity.isAlive() && world.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4)!=null
                    && (type==null || type.equals(net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString()));
        }).stream().sorted(Comparator.comparingDouble(entity->entity.position().distanceToSqr(center))).toList();
        var hits=new ArrayList<Map<String,Object>>();
        boolean truncated=false;
        for (var entity : candidates) {
            boolean visible=WorldAccess.loadedRay(world,actor.getEyePosition(),entity.getEyePosition()) && actor.hasLineOfSight(entity);
            if (visibleOnly && !visible) continue;
            if (hits.size()==16) { truncated=true; break; }
            var hit = new java.util.LinkedHashMap<String,Object>(Map.of("entity",entity.getUUID().toString(),
                    "type",net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
                    "position",List.of(entity.getX(),entity.getY(),entity.getZ()),"visible",visible,
                    "distance",Math.sqrt(actor.distanceToSqr(entity)),
                    "threatening",entity instanceof net.minecraft.world.entity.Mob mob
                            && mob instanceof net.minecraft.world.entity.monster.Enemy && mob.getTarget()==actor));
            if (entity instanceof net.minecraft.world.entity.item.ItemEntity drop)
                hit.put("stack", ItemFacts.stack(world, drop.getItem()));
            hits.add(hit);
        }
        return Map.of("dimension",WorldAccess.dimension(world),"gameTime",world.getGameTime(),"min",WorldAccess.coords(min),
                "max",WorldAccess.coords(max),"scanComplete",unknown.isEmpty(),"unloadedChunks",unknown,
                "visibleOnly",visibleOnly,"truncated",truncated,"results",hits);
    }
}
