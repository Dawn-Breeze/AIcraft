package dev.aicraft.v1;

import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorPresets;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelResource;

/** Launches the original Minecraft world generator for the isolated regression client. */
final class FreshWorldFixture {
    private static final List<GameRule<Boolean>> MONSTER_RULES = List.of(GameRules.SPAWN_MONSTERS, GameRules.SPAWN_PATROLS,
            GameRules.SPAWN_PHANTOMS, GameRules.SPAWN_WARDENS, GameRules.SPAWNER_BLOCKS_WORK, GameRules.RAIDS);

    private static boolean monstersDisabled(JsonObject world) {
        return world.has("noMonsters") && world.get("noMonsters").getAsBoolean();
    }

    private static boolean keepInventory(JsonObject world) {
        return world.has("keepInventory") && world.get("keepInventory").getAsBoolean();
    }

    private static boolean flatVoid(JsonObject world) {
        return world.has("worldPreset") && world.get("worldPreset").getAsString().equals("flat_void");
    }

    private static WorldDimensions voidDimensions(HolderLookup.Provider registries) {
        var preset = registries.lookupOrThrow(Registries.FLAT_LEVEL_GENERATOR_PRESET)
                .getOrThrow(FlatLevelGeneratorPresets.THE_VOID).value();
        return WorldPresets.createNormalWorldDimensions(registries)
                .replaceOverworldGenerator(registries, new FlatLevelSource(preset.settings()));
    }

    static void verifyRules(JsonObject world, MinecraftServer server) {
        if (monstersDisabled(world) && MONSTER_RULES.stream().anyMatch(server.getGlobalGameRules()::get))
            throw new IllegalStateException("MONSTER_SPAWN_RULES_STILL_ENABLED");
        if (keepInventory(world) && !server.getGlobalGameRules().get(GameRules.KEEP_INVENTORY))
            throw new IllegalStateException("KEEP_INVENTORY_NOT_ENABLED");
        if (flatVoid(world) && (!(server.overworld().getChunkSource().getGenerator() instanceof FlatLevelSource flat)
                || !flat.settings().getBiome().is(Biomes.THE_VOID)
                || flat.settings().getLayersInfo().stream().anyMatch(layer -> !layer.getBlockState().isAir())))
            throw new IllegalStateException("FLAT_VOID_GENERATOR_REQUIRED");
    }

    static BlockPos nearbySurface(ServerPlayer observer) {
        var world = observer.level();
        var origin = observer.blockPosition();
        BlockPos closest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (var column : BlockPos.betweenClosed(origin.offset(-24, 0, -24), origin.offset(24, 0, 24))) {
            if (world.getChunkSource().getChunkNow(column.getX() >> 4, column.getZ() >> 4) == null) continue;
            var feet = world.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
            double candidateDistance = origin.distSqr(feet);
            if (candidateDistance >= distance || !WorldAccess.standable(world, observer, feet)) continue;
            for (var direction : Direction.Plane.HORIZONTAL) {
                var neighbor = feet.relative(direction, 2);
                if (!WorldAccess.standable(world, observer, neighbor)) continue;
                closest = feet.immutable();
                distance = candidateDistance;
                break;
            }
        }
        return closest;
    }

    static void install() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            var path = server.getWorldPath(LevelResource.ROOT).resolve("aicraft-regression/run.json");
            if (!Files.isRegularFile(path)) return;
            try {
                var world = JsonParser.parseString(Files.readString(path)).getAsJsonObject().getAsJsonObject("world");
                if (!world.has("fresh") || !world.get("fresh").getAsBoolean()) return;
                if (monstersDisabled(world)) {
                    for (var rule : MONSTER_RULES) server.getGameRules().set(rule, false, null);
                    AICraft.LOG.info("event=regression_monster_spawning_disabled");
                }
                if (keepInventory(world)) server.getGameRules().set(GameRules.KEEP_INVENTORY, true, null);
            } catch (IOException error) {
                throw new IllegalStateException("FRESH_WORLD_MANIFEST_READ_FAILED", error);
            }
        });
        String name = System.getProperty("aicraft.regression.createWorld");
        if (name == null) return;
        if (!name.matches("aicraft-test-[a-z0-9_-]+-\\d{8}T\\d{6}Z-[0-9a-f]{8}"))
            throw new IllegalArgumentException("INVALID_FRESH_WORLD_NAME");
        boolean[] attempted = {false};
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (attempted[0] || !(client.gui.screen() instanceof TitleScreen title)) return;
            attempted[0] = true;
            try {
                var root = client.gameDirectory.toPath().resolve("saves").resolve(name);
                var manifest = JsonParser.parseString(Files.readString(root.resolve("aicraft-regression/run.json"))).getAsJsonObject();
                var world = manifest.getAsJsonObject("world");
                if (!world.get("fresh").getAsBoolean() || !name.equals("aicraft-test-" + manifest.get("run").getAsString())
                        || Files.exists(root.resolve("level.dat"))) throw new IllegalStateException("FRESH_WORLD_MANIFEST_MISMATCH");
                var difficulty = new LevelSettings.DifficultySettings(Difficulty.NORMAL, false, false);
                var settings = new LevelSettings(name, GameType.SURVIVAL, difficulty, false, WorldDataConfiguration.DEFAULT);
                boolean useVoid = flatVoid(world);
                var options = new WorldOptions(world.get("seed").getAsLong(), !useVoid, false);
                client.createWorldOpenFlows().createFreshLevel(name, settings, options,
                        useVoid ? FreshWorldFixture::voidDimensions : WorldPresets::createNormalWorldDimensions, title);
            } catch (IOException | RuntimeException error) {
                AICraft.LOG.error("event=regression_fresh_world_failed", error);
                client.stop();
            }
        });
    }
}
