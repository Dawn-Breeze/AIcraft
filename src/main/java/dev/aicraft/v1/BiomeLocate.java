package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;

/** A nearest-first search of vanilla biome samples. This work never requests a terrain chunk. */
final class BiomeLocate implements Work {
    private static final int MAX_SAMPLES = 240_000;
    private record Column(int x, int z) {
        long distance() { return (long)x*x + (long)z*z; }
    }

    private final ServerLevel world;
    private final BlockPos origin;
    private final Set<ResourceKey<Biome>> biomes = new HashSet<>();
    private final List<BlockPos> excluded = new ArrayList<>();
    private final List<BlockPos> matches = new ArrayList<>();
    private final List<Map<String,Object>> candidates = new ArrayList<>();
    private final PriorityQueue<Column> pending = new PriorityQueue<>(Comparator.comparingLong(Column::distance)
            .thenComparingInt(Column::x).thenComparingInt(Column::z));
    private final Set<Column> seen = new HashSet<>();
    private final int radius, step, spacing, limit, minY, maxY;
    private int columns, samples;

    BiomeLocate(RobotBody body, JsonObject args) {
        world = body.player().level();
        origin = args.has("center") ? Tools.position(args,"center") : body.player().blockPosition().immutable();
        if (!world.getWorldBorder().isWithinBounds(origin)) throw new IllegalArgumentException("SEARCH_CENTER_OUTSIDE_WORLD");
        radius = option(args,"radius",32,6400,2048);
        step = option(args,"step",16,128,32);
        spacing = option(args,"spacing",64,1024,160);
        limit = option(args,"limit",1,6,3);
        minY = option(args,"minY",world.getMinY(),world.getMaxY(),world.getMinY());
        maxY = option(args,"maxY",minY,world.getMaxY(),world.getMaxY());
        var ids = args.get("biomes");
        if (ids==null || !ids.isJsonArray() || ids.getAsJsonArray().isEmpty() || ids.getAsJsonArray().size()>16)
            throw new IllegalArgumentException("EXPECTED_1_TO_16_BIOME_IDS");
        var registry = world.registryAccess().lookupOrThrow(Registries.BIOME);
        for (var id : ids.getAsJsonArray()) {
            if (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("EXPECTED_BIOME_ID");
            var identifier = Identifier.tryParse(id.getAsString());
            if (identifier==null) throw new IllegalArgumentException("INVALID_BIOME_ID");
            var key = ResourceKey.create(Registries.BIOME, identifier);
            if (registry.get(key).isEmpty()) throw new IllegalArgumentException("UNKNOWN_BIOME " + identifier);
            biomes.add(key);
        }
        if (args.has("exclude")) {
            var points = args.get("exclude");
            if (!points.isJsonArray() || points.getAsJsonArray().size()>24)
                throw new IllegalArgumentException("EXPECTED_UP_TO_24_EXCLUDED_BIOME_POSITIONS");
            for (var point : points.getAsJsonArray()) {
                var position = new JsonObject();
                position.add("pos",point);
                excluded.add(Tools.position(position,"pos"));
            }
        }
        add(0,0);
    }

    @Override public Receipt tick() {
        long deadline = System.nanoTime()+2_000_000L;
        int checked = 0;
        while (!pending.isEmpty() && candidates.size()<limit && samples<MAX_SAMPLES) {
            var column = pending.remove();
            add(column.x-step,column.z);
            add(column.x+step,column.z);
            add(column.x,column.z-step);
            add(column.x,column.z+step);
            inspect(column);
            if (++checked>=96 || System.nanoTime()>=deadline) break;
        }
        if (!pending.isEmpty() && candidates.size()<limit && samples<MAX_SAMPLES) return null;
        return candidates.isEmpty() && !pending.isEmpty() ? Receipt.partial("BIOME_SAMPLE_BUDGET",progress())
                : Receipt.verified(progress());
    }

    private void add(int x,int z) {
        var point = new Column(x,z);
        if (point.distance()<=(long)radius*radius && seen.add(point)) pending.add(point);
    }

    private void inspect(Column column) {
        int x=origin.getX()+column.x, z=origin.getZ()+column.z;
        if (!world.getWorldBorder().isWithinBounds(x+.5,z+.5)
                || excluded.stream().anyMatch(p -> close(p,x,z)) || matches.stream().anyMatch(p -> close(p,x,z))) return;
        columns++;
        var chunk = world.getChunkSource().getChunkNow(x>>4,z>>4);
        int qx=QuartPos.fromBlock(x), qz=QuartPos.fromBlock(z);
        for (int y=minY; samples<MAX_SAMPLES; y=Math.min(y+16,maxY)) {
            int qy=QuartPos.fromBlock(y);
            var biome = chunk==null ? world.getUncachedNoiseBiome(qx,qy,qz) : chunk.getNoiseBiome(qx,qy,qz);
            samples++;
            var key = biome.unwrapKey().orElse(null);
            if (biomes.contains(key)) {
                var pos = new BlockPos(x,y,z);
                matches.add(pos);
                candidates.add(Map.of("pos",WorldAccess.coords(pos),"biome",key.identifier().toString(),
                        "distance",Math.round(Math.sqrt(column.distance())),
                        "source",chunk==null?"generator_sample":"loaded_chunk"));
                return;
            }
            if (y==maxY) return;
        }
    }

    private boolean close(BlockPos p,int x,int z) {
        long dx=(long)p.getX()-x, dz=(long)p.getZ()-z;
        return dx*dx+dz*dz<(long)spacing*spacing;
    }

    static int option(JsonObject args,String key,int min,int max,int fallback) {
        return args.has(key) ? Tools.integer(args.get(key),key,min,max) : fallback;
    }

    @Override public Map<String,Object> progress() {
        return Map.of("dimension",WorldAccess.dimension(world),"position",WorldAccess.coords(origin),"radius",radius,
                "step",step,"minY",minY,"maxY",maxY,"columns",columns,"samples",samples,
                "scanComplete",pending.isEmpty(),"candidates",List.copyOf(candidates));
    }
}
