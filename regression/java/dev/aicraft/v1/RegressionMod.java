package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.Container;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Development-only test entry point. The entire scenario runs on the integrated server thread. */
public final class RegressionMod implements ModInitializer {
    private static final Set<String> CALLS = Set.of("schematic.verify", "body.status", "world.goto", "route.mark", "route.alias", "route.list", "route.link",
            "route.cross", "route.plan", "route.go", "route.history", "route.resume", "inventory.put", "inventory.take", "inventory.inspect",
            "travel.go", "travel.assess", "inventory.move", "pack.portable_inventory", "pack.portable_move", "pack.count", "pack.equip", "craft.execute", "items.obtain", "world.block", "memory.recall", "trade.list", "trade.buy",
            "knowledge.search", "knowledge.consult", "knowledge.read", "knowledge.recipes", "inventory.wait_item", "world.act",
            "inventory.wait_processing", "build.place_on", "redstone.press", "machine.status", "machine.run",
            "world.locate_biome", "mine.prospect", "world.collect", "world.excavate", "world.interact");
    private final Map<MinecraftServer, Run> runs = new IdentityHashMap<>();
    private final boolean unattended = Boolean.getBoolean("aicraft.regression.autorun");
    private boolean autoStarted;

    @Override public void onInitialize() {
        if (unattended) FreshWorldFixture.install();
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, selection) -> dispatcher.register(
                Commands.literal("aicraft-regression").then(Commands.literal("run")
                        .executes(context -> start(context.getSource().getPlayerOrException())))));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var run = runs.get(server);
            if (run != null && run.tick()) {
                runs.remove(server);
                if (unattended) {
                    if (run.restarting) server.halt(false);
                    closeClient();
                }
            } else if (run == null && unattended && !autoStarted) {
                var owner = server.getPlayerList().getPlayers().stream()
                        .filter(player -> server.isSingleplayerOwner(player.nameAndId())).findFirst().orElse(null);
                if (owner != null && Files.isRegularFile(server.getWorldPath(LevelResource.ROOT)
                        .resolve("aicraft-regression").resolve("run.json"))) {
                    autoStarted = true;
                    if (start(owner) == 0) closeClient();
                }
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var run = runs.remove(server);
            if (run != null) run.finish("aborted", "WORLD_CLOSED");
        });
    }

    private static void closeClient() {
        var client = Minecraft.getInstance();
        client.execute(client::stop);
    }

    private int start(ServerPlayer owner) {
        var server = owner.level().getServer();
        var directory = server.getWorldPath(LevelResource.ROOT).resolve("aicraft-regression");
        try {
            var manifest = read(directory.resolve("run.json"));
            if (manifest.get("schema").getAsInt() != 1 || !Files.isRegularFile(directory.resolve("scene.json")))
                throw new IllegalArgumentException("请使用 prepare 创建测试存档。");
            var script = Files.readAllBytes(directory.resolve("scene.json"));
            if (!checksum(script).equals(manifest.get("sceneSha256").getAsString()))
                throw new IllegalArgumentException("用例文件已变化，请重新准备测试副本。");
            var restart = directory.resolve("restart.json");
            boolean resuming = Files.isRegularFile(restart) && !Files.exists(directory.resolve("result.json"));
            if (runs.containsKey(server) || !resuming && Files.exists(directory.resolve("started")))
                throw new IllegalStateException("这份测试副本已运行。重复测试请从基准存档创建新副本。");
            if (owner.level() != server.overworld()) throw new IllegalArgumentException("请在主世界启动测试。");
            var entry = FabricLoader.getInstance().getEntrypoints("main", ModInitializer.class).stream()
                    .filter(AICraft.class::isInstance).map(AICraft.class::cast).findFirst().orElseThrow();
            var partner = entry.localPartner(owner);
            if (!resuming && !partner.taskSuggestions(false).isEmpty()) throw new IllegalStateException("测试需要空任务队列。");
            var scene = JsonParser.parseString(new String(script, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var run = new Run(owner, partner, directory, manifest, scene, resuming ? read(restart) : null, unattended);
            if (resuming) Files.delete(restart);
            else Files.writeString(directory.resolve("started"), manifest.get("run").getAsString(), StandardOpenOption.CREATE_NEW);
            runs.put(server, run);
            AICraft.reply(owner, "开始回归 · " + manifest.get("run").getAsString());
            return 1;
        } catch (IOException | RuntimeException error) {
            AICraft.reply(owner, "无法启动回归 · " + error.getMessage());
            return 0;
        } catch (NoSuchMethodError oldBuild) {
            AICraft.reply(owner, "测试模组需要同一次构建生成的 AICraft JAR。");
            return 0;
        }
    }

    private static String checksum(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", error);
        }
    }

    private static JsonObject read(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static final class Run {
        final ServerPlayer owner;
        final Partner partner;
        final Path directory;
        final JsonObject manifest;
        final JsonObject scene;
        final JsonArray steps;
        final JsonArray observations;
        JsonArray trace = new JsonArray();
        Work tracedWork;
        boolean flightDisturbed, excavationObstructed;
        boolean excavationThreatSpawned;
        boolean restarting;
        final Map<String,String> jobs = new HashMap<>();
        final Map<String,ItemEntity> drops = new HashMap<>();
        final BlockPos origin;
        final boolean savedFixture;
        final boolean naturalFixture;
        final boolean transferFixture;
        final boolean portableFixture;
        final PlanningFixture planning;
        final LiveFixture live;
        final GoalLedger measuredLedger;
        final TransferProbe transferProbe;
        final boolean resumed;
        final boolean unattended;
        final long started;
        SurvivalProbe survivalProbe;
        BlockPos deliveryChest;
        ServerPlayer actor;
        int index;
        long stepStarted;
        String job;
        JsonElement actual;

        Run(ServerPlayer owner, Partner partner, Path directory, JsonObject manifest, JsonObject scene, JsonObject restart,
            boolean unattended) {
            this.owner = owner;
            this.partner = partner;
            this.directory = directory;
            this.manifest = manifest;
            this.scene = scene;
            this.unattended = unattended;
            steps = scene.getAsJsonArray("steps");
            if (steps.isEmpty()) throw new IllegalArgumentException("EMPTY_SCENE");
            String fixture = scene.has("fixture") ? Tools.string(scene, "fixture", 16) : "platform";
            savedFixture = fixture.equals("saved");
            naturalFixture = fixture.equals("natural");
            transferFixture = scene.has("transferTest") && Tools.bool(scene,"transferTest");
            portableFixture = scene.has("portableTest") && Tools.bool(scene,"portableTest");
            planning = scene.has("planningTest") && Tools.bool(scene,"planningTest") ? new PlanningFixture(partner,owner,ledger()) : null;
            live = scene.has("liveModelTest") && Tools.bool(scene,"liveModelTest") ? new LiveFixture(owner,partner,ledger()) : null;
            if (live != null && planning != null) throw new IllegalArgumentException("CONFLICTING_MODEL_FIXTURES");
            resumed = restart != null;
            if (resumed && (!transferFixture && !portableFixture || !restart.get("run").equals(manifest.get("run"))))
                throw new IllegalArgumentException("RESTART_CHECKPOINT_MISMATCH");
            index = resumed ? restart.get("next").getAsInt() : 0;
            observations = resumed ? restart.getAsJsonArray("observations") : new JsonArray();
            boolean measured = transferFixture && scene.has("measureTransfer") && Tools.bool(scene,"measureTransfer");
            measuredLedger = measured ? ledger() : null;
            transferProbe = measured ? new TransferProbe(resumed ? restart.getAsJsonObject("transferMetrics") : null) : null;
            origin = naturalFixture ? owner.blockPosition() : savedFixture ? BlockPos.ZERO : new BlockPos(2, 250, 2);
            started = resumed ? restart.get("worldTickStarted").getAsLong() : owner.level().getGameTime();
        }

        boolean tick() {
            try {
                if (owner.isRemoved() || owner.level().getServer().isPublished()
                        || live==null && owner.level()!=owner.level().getServer().overworld())
                    throw new IllegalStateException("OWNER_OR_WORLD_CHANGED");
                if (!transferFixture && planning==null && live==null && !partner.taskSuggestions(false).isEmpty())
                    throw new IllegalStateException("UNEXPECTED_QUEUED_TASK");
                if (actor == null) {
                    if (naturalFixture && time() - started < 100 && WorldAccess.spawnPosition(owner.level(),owner,owner.blockPosition(),true) == null) return false;
                    if (resumed) spawnActor();
                    else setup();
                    stepStarted = time();
                    return false;
                }
                if (survivalProbe != null) {
                    var active = owner.level().getServer().getPlayerList().getPlayerByName(RobotBody.NAME);
                    if (active != null) actor = active;
                    survivalProbe.observe(time() - started, actor);
                }
                var step = steps.get(index).getAsJsonObject();
                String op = Tools.string(step, "op", 16);
                if (transferProbe != null) transferProbe.capture(time(), actor, measuredLedger.goal, null);
                boolean complete = op.equals("call") ? call(step) : check(op, step);
                if (!complete) return false;
                if (transferProbe != null && (op.equals("restart") || op.equals("transferResume")
                        || op.equals("transferStart") && !step.has("expectRejection")))
                    transferProbe.capture(time(), actor, measuredLedger.goal, op);
                if (op.equals("transferStop")) partner.stop(owner);
                var observation = AICraft.JSON.toJsonTree(Map.of("id", step.get("id").getAsString(),
                        "tick", time() - started, "actual", actual)).getAsJsonObject();
                if (job != null) {
                    observation.addProperty("job", job);
                    jobs.put(step.get("id").getAsString(), job);
                }
                if (!trace.isEmpty()) observation.add("trace", trace);
                observations.add(observation);
                index++;
                stepStarted = time();
                job = null;
                actual = null;
                trace = new JsonArray();
                tracedWork = null;
                flightDisturbed = false;
                excavationObstructed = false;
                excavationThreatSpawned = false;
                if (op.equals("restart")) {
                    if (index >= steps.size()) throw new IllegalStateException("RESTART_REQUIRES_FOLLOWUP");
                    if (!unattended) partner.stop(owner);
                    var checkpoint = AICraft.JSON.toJsonTree(Map.of("run",manifest.get("run"),"next",index,
                            "observations",observations,"worldTickStarted",started)).getAsJsonObject();
                    if (transferProbe != null) checkpoint.add("transferMetrics", transferProbe.snapshot());
                    Files.writeString(directory.resolve("restart.json"), AICraft.JSON.toJson(checkpoint), StandardOpenOption.CREATE_NEW);
                    restarting = true;
                    AICraft.reply(owner,"已保存回归进度。退出并重开这份测试存档，再运行回归。");
                    return true;
                }
                return index == steps.size() && finish("passed", null);
            } catch (IOException | RuntimeException error) {
                if (job != null && partner.directReceipt(job) == null) partner.stop(owner);
                return finish("failed", error.getMessage());
            }
        }

        private long time() { return owner.level().getServer().overworld().getGameTime(); }

        private void setup() {
            var world = owner.level();
            if (naturalFixture) {
                var metadata = manifest.getAsJsonObject("world");
                if (!metadata.has("fresh") || !metadata.get("fresh").getAsBoolean()
                        || world.getSeed() != metadata.get("seed").getAsLong()
                        || world.getServer().getWorldData().isAllowCommands())
                    throw new IllegalStateException("FRESH_SURVIVAL_WORLD_REQUIRED");
                FreshWorldFixture.verifyRules(metadata, world.getServer());
                if (scene.has("naturalObserver")) {
                    var feet=position(scene,"naturalObserver");
                    if (!WorldAccess.standable(world,owner,feet))
                        throw new IllegalStateException("REFERENCE_SPAWN_NOT_STANDABLE");
                    move(owner,Vec3.atBottomCenterOf(feet));
                }
                if (WorldAccess.spawnPosition(owner.level(),owner,owner.blockPosition(),true) == null) {
                    if (scene.has("naturalObserver")) throw new IllegalStateException("REFERENCE_SPAWN_NO_ROBOT_STANCE");
                    var surface = FreshWorldFixture.nearbySurface(owner);
                    if (surface == null) throw new IllegalStateException("NO_SAFE_NATURAL_SURFACE_NEAR_SPAWN");
                    move(owner, Vec3.atBottomCenterOf(surface));
                }
                spawnActor();
                if (actor.gameMode() != GameType.SURVIVAL || !actor.getInventory().isEmpty() || !owner.getInventory().isEmpty())
                    throw new IllegalStateException("EMPTY_SURVIVAL_INVENTORY_REQUIRED");
                owner.setGameMode(GameType.SPECTATOR);
                if (scene.has("observerNightVision") && scene.get("observerNightVision").getAsBoolean())
                    owner.addEffect(new net.minecraft.world.effect.MobEffectInstance(
                            net.minecraft.world.effect.MobEffects.NIGHT_VISION,-1,0,false,false,false));
                if (scene.has("starterKit")) applyStarterKit(scene.getAsJsonObject("starterKit"));
                if (scene.has("inventory")) giveInventory();
                if (scene.has("naturalDelivery")) deliveryChest=placeDeliveryChest();
                if (scene.has("projection")) setupProjection(scene.getAsJsonObject("projection"));
                survivalProbe = new SurvivalProbe(actor);
                return;
            }
            if (!savedFixture) {
                if (world.isOutsideBuildHeight(origin.above(3))) throw new IllegalArgumentException("FIXTURE_HEIGHT_UNAVAILABLE");
                world.getChunk(origin.getX() >> 4, origin.getZ() >> 4);
                for (var cell : BlockPos.betweenClosed(origin.below(), origin.offset(11, -1, 11)))
                    world.setBlockAndUpdate(cell, Blocks.STONE.defaultBlockState());
                for (var cell : BlockPos.betweenClosed(origin, origin.offset(11, 2, 11)))
                    world.setBlockAndUpdate(cell, Blocks.AIR.defaultBlockState());
            }
            if (scene.has("platforms")) {
                for (var value : scene.getAsJsonArray("platforms")) buildPlatform(value.getAsJsonObject());
            }
            for (var value : scene.getAsJsonArray("blocks")) setBlock(value.getAsJsonObject());
            if (scene.has("portals"))
                for (var value : scene.getAsJsonArray("portals")) buildPortal(value.getAsJsonObject());
            var observer = Vec3.atBottomCenterOf(savedFixture ? position(scene, "observer") : origin.offset(10, 0, 10));
            world.getChunk(BlockPos.containing(observer).getX() >> 4, BlockPos.containing(observer).getZ() >> 4);
            move(owner, observer);
            spawnActor();
            move(actor,fixtureLevel(scene,"startDimension"),Vec3.atBottomCenterOf(position(scene,"start")));
            if (scene.has("respawnFeet")) {
                var spawn=net.minecraft.world.level.storage.LevelData.RespawnData.of(fixtureLevel(scene,"respawnDimension").dimension(),position(scene,"respawnFeet"),0,0);
                actor.setRespawnPosition(new ServerPlayer.RespawnConfig(spawn,true),false);
            }
            actor.getInventory().clearContent();
            if (scene.has("offhand")) actor.setItemSlot(EquipmentSlot.OFFHAND, item(scene.getAsJsonObject("offhand")));
            if (scene.has("wearElytra") && scene.get("wearElytra").getAsBoolean())
                actor.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
            if (scene.has("fillBackpack")) {
                var filler = item(scene.getAsJsonObject("fillBackpack"));
                for (int slot=0;slot<36;slot++) actor.getInventory().setItem(slot,filler.copy());
            }
            giveInventory();
        }

        private void giveInventory() {
            for (var value : scene.getAsJsonArray("inventory")) {
                var stock = value.getAsJsonObject();
                actor.getInventory().setItem(Tools.integer(stock.get("slot"), "slot", 0, 35),item(stock));
            }
        }

        private void setupProjection(JsonObject fixture) {
            var level = owner.level();
            var pos = position(fixture,"chest");
            if (!level.isEmptyBlock(pos) || !level.isEmptyBlock(pos.above())
                    || !level.setBlockAndUpdate(pos,Blocks.CHEST.defaultBlockState())
                    || !(level.getBlockEntity(pos) instanceof Container chest))
                throw new IllegalStateException("PROJECTION_CHEST_UNAVAILABLE " + pos);
            var stacks = kitSlots(fixture.getAsJsonArray("contents"),chest.getContainerSize());
            stacks.forEach((slot,stack) -> chest.setItem(slot,stack.copy()));
            chest.setChanged();
            verifyKitSlots(stacks,chest);
            var spec = AICraft.JSON.fromJson(fixture, PrintBlueprint.Spec.class);
            var root = java.nio.file.Path.of("schematics").toAbsolutePath().normalize();
            var file = root.resolve(spec.file()).normalize();
            if (!file.startsWith(root)) throw new IllegalArgumentException("INVALID_FIXTURE_PATH");
            try {
                var data = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(512L << 20));
                var row = new LivePlacements.Row("fixture", spec, 0, true, 0);
                partner.engineering.select(new LivePlacements.Capture(row, data, null), owner, true);
            } catch (java.io.IOException error) {
                throw new java.io.UncheckedIOException(error);
            }
        }

        private JsonElement projectionStatus() {
            if (owner.gameMode() != GameType.SPECTATOR || actor.gameMode() != GameType.SURVIVAL)
                throw new IllegalStateException("PROJECTION_GAME_MODE_MISMATCH");
            var desk = partner.engineering;
            if (desk.loading) return AICraft.JSON.toJsonTree(Map.of("ready",false));
            if (desk.plan == null) throw new IllegalStateException(desk.status);
            var main = desk.plan.spec.main();
            return AICraft.JSON.toJsonTree(Map.of("ready",true,"blocks",desk.plan.cells.size(),
                    "origin", WorldAccess.coords(main.origin()),"rotation",main.rotation(),"mirror",main.mirror()));
        }

        private BlockPos placeDeliveryChest() {
            var level=actor.level();
            var start=actor.blockPosition();
            BlockPos best=null;
            double distance=Double.MAX_VALUE;
            for (var cell : BlockPos.betweenClosed(start.offset(-5,-1,-5),start.offset(5,1,5))) {
                double score=cell.distSqr(start);
                if (score<4 || score>=distance || !WorldAccess.standable(level,actor,cell)) continue;
                var state=WorldAccess.state(level,cell);
                var above=WorldAccess.state(level,cell.above());
                if (state==null || !state.isAir() || above==null || !above.isAir()) continue;
                boolean adjacentChest=false;
                for (var side : Direction.Plane.HORIZONTAL) {
                    var neighbor=WorldAccess.state(level,cell.relative(side));
                    if (neighbor==null || neighbor.is(Blocks.CHEST)) { adjacentChest=true; break; }
                }
                if (adjacentChest) continue;
                best=cell.immutable();
                distance=score;
            }
            if (best==null || !level.setBlockAndUpdate(best,Blocks.CHEST.defaultBlockState()))
                throw new IllegalStateException("NO_SAFE_SPAWN_DELIVERY_CHEST");
            return best;
        }

        private JsonElement deliveryStatus(JsonObject step) {
            var level=owner.level().getServer().overworld();
            if (deliveryChest==null || !(level.getBlockEntity(deliveryChest) instanceof Container chest))
                throw new IllegalStateException("SPAWN_DELIVERY_CHEST_MISSING");
            String item=Tools.string(step,"item",100);
            int matching=0, total=0;
            for (int slot=0;slot<chest.getContainerSize();slot++) {
                var stack=chest.getItem(slot);
                total+=stack.getCount();
                if (item.equals(WorldAccess.item(stack))) matching+=stack.getCount();
            }
            return AICraft.JSON.toJsonTree(Map.of("pos",WorldAccess.coords(deliveryChest),"dimension",WorldAccess.dimension(level),
                    "item",item,"count",matching,"allItems",total,
                    "nearby",actor.level()==level && actor.blockPosition().distSqr(deliveryChest)<=25,"alive",actor.isAlive()));
        }

        private JsonObject liveActions(JsonObject step) {
            if (deliveryChest==null) return live.actions(step);
            var resolved=step.deepCopy();
            for (var raw : resolved.getAsJsonArray("actions")) {
                var action=raw.getAsJsonObject();
                if (action.has("text")) action.addProperty("text",action.get("text").getAsString()
                        .replace("{{delivery}}",WorldAccess.coords(deliveryChest).toString()));
            }
            return live.actions(resolved);
        }

        private void spawnActor() {
            partner.spawn(owner);
            actor = owner.level().getServer().getPlayerList().getPlayerByName(RobotBody.NAME);
            if (actor == null || !transferFixture && actor.level() != owner.level()) throw new IllegalStateException("FIXTURE_BOT_UNAVAILABLE");
        }

        private static void move(ServerPlayer player, Vec3 point) {
            move(player,player.level(),point);
        }

        private static void move(ServerPlayer player,net.minecraft.server.level.ServerLevel level,Vec3 point) {
            level.getChunk(BlockPos.containing(point));
            player.teleportTo(level, point.x, point.y, point.z, Set.of(), 0, 0, true);
            player.setDeltaMovement(Vec3.ZERO);
            player.setOnGround(true);
        }

        private net.minecraft.server.level.ServerLevel fixtureLevel(JsonObject step,String key) {
            if (!step.has(key)) return owner.level();
            var world=MachineFiles.level(owner.level().getServer(),Tools.optionalId(step,key));
            if (world==null) throw new IllegalArgumentException("FIXTURE_DIMENSION_UNAVAILABLE");
            return world;
        }

        private void buildPlatform(JsonObject platform) {
            var from = position(platform,"from");
            var to = position(platform,"to");
            var world = fixtureLevel(platform,"dimension");
            var state=Blocks.STONE.defaultBlockState();
            if (platform.has("block")) {
                var block=Identifier.parse(Tools.string(platform,"block",100));
                if (!BuiltInRegistries.BLOCK.containsKey(block)) throw new IllegalArgumentException("UNKNOWN_FIXTURE_BLOCK " + block);
                state=BuiltInRegistries.BLOCK.getValue(block).defaultBlockState();
            }
            long width = Math.abs(from.getX() - (long) to.getX()) + 1;
            long length = Math.abs(from.getZ() - (long) to.getZ()) + 1;
            if (from.getY() != to.getY() || width * length > 2048 || world.isOutsideBuildHeight(from)
                    || !world.getWorldBorder().isWithinBounds(from) || !world.getWorldBorder().isWithinBounds(to))
                throw new IllegalArgumentException("PLATFORM_OUTSIDE_FIXTURE_LIMITS");
            for (var cell : BlockPos.betweenClosed(from,to)) {
                world.getChunk(cell.getX() >> 4,cell.getZ() >> 4);
                world.setBlockAndUpdate(cell,state);
            }
        }

        private void buildPortal(JsonObject fixture) {
            var world=fixtureLevel(fixture,"dimension");
            var root=position(fixture,"pos");
            for (int x=-1;x<=2;x++) for (int y=-1;y<=3;y++) {
                var pos=root.offset(x,y,0);
                world.getChunk(pos);
                boolean frame=x==-1 || x==2 || y==-1 || y==3;
            if (frame) world.setBlock(pos,Blocks.OBSIDIAN.defaultBlockState(),18);
            }
        var state=Blocks.NETHER_PORTAL.defaultBlockState().setValue(NetherPortalBlock.AXIS,Direction.Axis.X);
        for (int x=0;x<=1;x++) for (int y=0;y<=2;y++) world.setBlock(root.offset(x,y,0),state,18);
        }

        private BlockPos position(JsonObject value, String key) {
            var offset = Tools.position(value, key);
            if (savedFixture || naturalFixture) return offset;
            if (offset.getX() < 0 || offset.getX() > 11 || offset.getY() < -1 || offset.getY() > 2
                    || offset.getZ() < 0 || offset.getZ() > 11)
                throw new IllegalArgumentException("POSITION_OUTSIDE_FIXTURE " + offset);
            return origin.offset(offset);
        }

        private JsonElement absolute(JsonElement value) {
            if (value.isJsonObject()) {
                var object = value.getAsJsonObject();
                if (object.size() == 1 && object.has("$pos"))
                    return AICraft.JSON.toJsonTree(WorldAccess.coords(position(object, "$pos")));
                if (object.size() == 1 && object.has("$job")) {
                    var job = jobs.get(Tools.string(object, "$job", 100));
                    if (job == null) throw new IllegalArgumentException("UNKNOWN_PRIOR_STEP_JOB");
                    return AICraft.JSON.toJsonTree(job);
                }
                if (object.size()==1 && object.has("$evidence")) {
                    var lookup=object.getAsJsonObject("$evidence");
                    String id=Tools.string(lookup,"step",100);
                    for (var entry : observations) {
                        var previous=entry.getAsJsonObject();
                        if (!id.equals(previous.get("id").getAsString())) continue;
                        JsonElement field=previous.getAsJsonObject("actual").get("evidence");
                        for (var part : Tools.string(lookup,"field",200).split("/")) {
                            if (field!=null && field.isJsonObject()) field=field.getAsJsonObject().get(part);
                            else if (field!=null && field.isJsonArray() && part.matches("[0-9]{1,4}")) {
                                int index=Integer.parseInt(part);
                                field=index<field.getAsJsonArray().size()?field.getAsJsonArray().get(index):null;
                            } else field=null;
                        }
                        if (field!=null) return field.deepCopy();
                        break;
                    }
                    throw new IllegalArgumentException("UNKNOWN_PRIOR_STEP_EVIDENCE " + id);
                }
                var result = new JsonObject();
                object.asMap().forEach((key, element) -> result.add(key, absolute(element)));
                return result;
            }
            if (value.isJsonArray()) {
                var result = new JsonArray();
                value.getAsJsonArray().forEach(element -> result.add(absolute(element)));
                return result;
            }
            return value;
        }

        private boolean call(JsonObject step) {
            if (job == null) {
                String tool = Tools.string(step, "tool", 50);
                if (!CALLS.contains(tool)) throw new IllegalArgumentException("TOOL_NOT_ENABLED_IN_REGRESSION " + tool);
                job = partner.direct(owner, tool, absolute(step.getAsJsonObject("args")).getAsJsonObject());
                if (step.has("traceEveryTicks") || step.has("disturbFlight") || step.has("obstructExcavation")
                        || step.has("excavationThreat"))
                    tracedWork = currentWork();
                stepStarted = time();
                return false;
            }
            var result = partner.directReceipt(job);
            if (result == null) {
                int timeout = Tools.integer(step.get("timeoutTicks"), "timeoutTicks", 1, 12000);
                long elapsed = time() - stepStarted;
                if (step.has("disturbFlight") && !flightDisturbed) disturbFlight(step.getAsJsonObject("disturbFlight"));
                if (step.has("obstructExcavation") && !excavationObstructed)
                    obstructExcavation(step.getAsJsonObject("obstructExcavation"));
                if (step.has("excavationThreat") && !excavationThreatSpawned)
                    spawnExcavationThreat(step.getAsJsonObject("excavationThreat"));
                if (step.has("traceEveryTicks")
                        && elapsed % Tools.integer(step.get("traceEveryTicks"), "traceEveryTicks", 1, 2400) == 0
                        && trace.size() < 128) {
                    var p = actor.position();
                    var v = actor.getDeltaMovement();
                    var sample = AICraft.JSON.toJsonTree(Map.of("tick", elapsed,
                            "position", java.util.List.of(p.x,p.y,p.z), "velocity", java.util.List.of(v.x,v.y,v.z),
                            "grounded", actor.onGround(), "gliding", actor.isFallFlying())).getAsJsonObject();
                    if (tracedWork != null) sample.add("progress", AICraft.JSON.toJsonTree(tracedWork.progress()));
                    trace.add(sample);
                }
                if (time() - stepStarted >= timeout) throw new IllegalStateException("JOB_TIMEOUT " + job);
                return false;
            }
            actual = result.getAsJsonObject("data").getAsJsonObject("receipt");
            if (step.has("disturbFlight") && !flightDisturbed)
                throw new IllegalStateException("FLIGHT_DISTURBANCE_DID_NOT_RUN");
            if (step.has("obstructExcavation") && !excavationObstructed)
                throw new IllegalStateException("EXCAVATION_OBSTRUCTION_DID_NOT_RUN");
            if (step.has("excavationThreat") && !excavationThreatSpawned)
                throw new IllegalStateException("EXCAVATION_THREAT_DID_NOT_SPAWN");
            compare(absolute(step.get("expect")), actual, "receipt");
            if (step.has("disturbFlight")) {
                var legs=actual.getAsJsonObject().getAsJsonObject("evidence").getAsJsonArray("legs");
                boolean recovered=legs.asList().stream().map(JsonElement::getAsJsonObject)
                        .map(leg -> leg.getAsJsonObject("flight").getAsJsonObject("flight"))
                        .anyMatch(pilot -> pilot!=null && pilot.get("goArounds").getAsInt()>0);
                if (!recovered) throw new IllegalStateException("FLIGHT_GO_AROUND_WAS_NOT_OBSERVED");
            }
            return true;
        }

        private void disturbFlight(JsonObject fault) {
            if (!(tracedWork instanceof ElytraJourney) || !actor.isFallFlying()) return;
            var progress = AICraft.JSON.toJsonTree(tracedWork.progress()).getAsJsonObject();
            var flight = progress.getAsJsonObject("flight");
            if (flight == null || !flight.has("flight")) return;
            var pilot = flight.getAsJsonObject("flight");
            if (!pilot.get("phase").getAsString().equals(Tools.string(fault,"phase",20))) return;
            var feet = position(fault,"pos");
            var velocity = fault.getAsJsonArray("velocity");
            actor.snapTo(Vec3.atBottomCenterOf(feet),actor.getYRot(),actor.getXRot());
            actor.setDeltaMovement(new Vec3(velocity.get(0).getAsDouble(),velocity.get(1).getAsDouble(),
                    velocity.get(2).getAsDouble()));
            flightDisturbed = true;
        }

        private boolean excavationAtCheckpoint(JsonObject fault) {
            if (!(tracedWork instanceof Prospecting)) return false;
            var progress = AICraft.JSON.toJsonTree(tracedWork.progress()).getAsJsonObject();
            var excavation = progress.getAsJsonObject("excavationProgress");
            return excavation!=null && absolute(fault.get("checkpoint")).equals(excavation.get("checkpoint"));
        }

        private void obstructExcavation(JsonObject fault) {
            if (!excavationAtCheckpoint(fault)) return;
            setBlock(fault);
            if (fault.has("health")) {
                actor.setHealth(fault.get("health").getAsFloat());
                actor.getFoodData().setFoodLevel(Tools.integer(fault.get("food"),"food",0,20));
                actor.getFoodData().setSaturation(0);
            }
            excavationObstructed = true;
        }

        private void spawnExcavationThreat(JsonObject fault) {
            if (!excavationAtCheckpoint(fault)) return;
            var feet=position(fault,"pos");
            var world=actor.level();
            var zombie=EntityTypes.ZOMBIE.create(world,EntitySpawnReason.COMMAND);
            if (zombie==null || !PortalCrossing.safe(actor,feet) || actor.blockPosition().distSqr(feet)>16)
                throw new IllegalStateException("NO_SAFE_EXCAVATION_THREAT_SPAWN");
            var point=Vec3.atBottomCenterOf(feet);
            zombie.snapTo(point.x,point.y,point.z,0,0);
            if (actor.hasLineOfSight(zombie)) throw new IllegalStateException("EXCAVATION_THREAT_NOT_SHELTERED");
            zombie.setNoAi(true);
            zombie.setPersistenceRequired();
            if (!world.addFreshEntity(zombie)) throw new IllegalStateException("THREAT_SPAWN_FAILED");
            zombie.setTarget(actor);
            excavationThreatSpawned=true;
        }

        private Work currentWork() {
            try {
                var field = Partner.class.getDeclaredField("work");
                field.setAccessible(true);
                return (Work) field.get(partner);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("TRACE_WORK_UNAVAILABLE", error);
            }
        }

        private boolean check(String op, JsonObject step) throws IOException {
            if (op.equals("wait")) {
                long elapsed = time() - stepStarted;
                if (elapsed < Tools.integer(step.get("ticks"),"ticks",1,2400)) return false;
                actual = AICraft.JSON.toJsonTree(Map.of("ticks",elapsed));
                return true;
            }
            actual = switch (op) {
                case "feet" -> AICraft.JSON.toJsonTree(Map.of("feet", WorldAccess.coords(actor.blockPosition()),
                        "grounded", actor.onGround(), "dimension", WorldAccess.dimension(actor.level())));
                case "excavationAudit" -> {
                    String source=Tools.string(step,"step",100);
                    var evidence=observations.asList().stream().map(JsonElement::getAsJsonObject)
                            .filter(row -> row.get("id").getAsString().equals(source))
                            .findFirst().orElseThrow().getAsJsonObject("actual").getAsJsonObject("evidence");
                    var passage=evidence.getAsJsonObject("passage");
                    int minimumStairs=Tools.integer(step.get("minimumStairs"),"minimumStairs",0,320);
                    yield AICraft.JSON.toJsonTree(Map.of("stairsMet",passage.get("stairs").getAsInt()>=minimumStairs,
                            "segmented",passage.get("segments").getAsInt()>1,
                            "reused",passage.get("reused").getAsInt()>0,
                            "rerouted",passage.get("reroutes").getAsInt()>0,"passage",passage));
                }
                case "defenseAudit" -> {
                    var file=directory.resolveSibling("aicraft").resolve("events.jsonl");
                    int starts=0, interruptions=0;
                    var results=new JsonArray();
                    for (var line : Files.readAllLines(file)) {
                        var event=JsonParser.parseString(line).getAsJsonObject();
                        switch (event.get("kind").getAsString()) {
                            case "defense/start" -> starts++;
                            case "defense/result" -> results.add(event.get("data"));
                            case "job/interrupted" -> interruptions++;
                        }
                    }
                    yield AICraft.JSON.toJsonTree(Map.of("starts",starts,"results",results,"interruptions",interruptions));
                }
                case "block" -> {
                    var state = fixtureLevel(step,"dimension").getBlockState(position(step,"pos"));
                    yield AICraft.JSON.toJsonTree(Map.of("block",WorldAccess.id(state),"properties",WorldAccess.properties(state)));
                }
                case "chunk" -> {
                    var pos = position(step, "pos");
                    yield AICraft.JSON.toJsonTree(Map.of("loaded",
                            fixtureLevel(step,"dimension").getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null));
                }
                case "routesEmpty" -> {
                    var file=directory.resolveSibling("aicraft").resolve("routes-v1.json");
                    boolean empty=!Files.exists(file);
                    if (!empty) {
                        var saved=read(file);
                        empty=saved.getAsJsonObject("points").isEmpty() && saved.getAsJsonArray("edges").isEmpty();
                    }
                    yield AICraft.JSON.toJsonTree(Map.of("empty",empty));
                }
                case "routeFlightAudit" -> {
                    var id=jobs.get(Tools.string(step,"step",64));
                    var evidence=partner.directReceipt(id).getAsJsonObject("data").getAsJsonObject("receipt").getAsJsonObject("evidence");
                    var flight=evidence.getAsJsonObject("flight");
                    var window=flight.getAsJsonObject("window");
                    int minimum=Tools.integer(step.get("minimumAirDistance"),"minimumAirDistance",1,2048);
                    long netherLegs=evidence.getAsJsonArray("legs").asList().stream().map(JsonElement::getAsJsonObject)
                            .filter(leg->leg.get("mode").getAsString().equals("nether")).count();
                    var result=new JsonObject();
                    result.addProperty("distanceMet",flight.get("airDistance").getAsInt()>=minimum);
                    result.addProperty("netherLegs",netherLegs);
                    result.addProperty("windowMoved",window.get("released").getAsInt()>0
                            && window.get("added").getAsInt()>window.get("peak").getAsInt());
                    result.addProperty("boundedWindow",window.get("peak").getAsInt()<100);
                    yield result;
                }
                case "setBlock" -> setBlock(step);
                case "setSlot" -> setSlot(step);
                case "packSlot" -> stack(actor.level(),actor.getInventory().getItem(Tools.integer(step.get("slot"),"slot",0,35)));
                case "equipment" -> stack(actor.level(),actor.getItemBySlot(EquipmentSlot.valueOf(Tools.string(step,"slot",12))));
                case "recoveryVitals" -> {
                    int consumed=actor.getStats().getValue(Stats.ITEM_USED.get(Items.GOLDEN_CARROT));
                    int slot=Tools.integer(step.get("foodSlot"),"foodSlot",0,35);
                    var stack=actor.getInventory().getItem(slot);
                    int total=Tools.integer(step.get("initialCarrots"),"initialCarrots",1,64);
                    yield AICraft.JSON.toJsonTree(Map.of("recovered",actor.getHealth()>=12,
                            "health",actor.getHealth(),"food",actor.getFoodData().getFoodLevel(),"carrotsEaten",consumed,
                            "foodAccountedFor",consumed>0 && stack.is(Items.GOLDEN_CARROT) && consumed+stack.getCount()==total));
                }
                case "offhand" -> stack(actor.level(), actor.getOffhandItem());
                case "setOffhand" -> {
                    actor.setItemSlot(EquipmentSlot.OFFHAND, item(step));
                    yield stack(actor.level(), actor.getOffhandItem());
                }
                case "hurtActor" -> {
                    var world = actor.level();
                    var totem = Stats.ITEM_USED.get(Items.TOTEM_OF_UNDYING);
                    int used = actor.getStats().getValue(totem);
                    actor.hurtServer(world, actor.damageSources().fall(), 1000);
                    yield AICraft.JSON.toJsonTree(Map.of("alive", actor.isAlive(), "totemsUsed", actor.getStats().getValue(totem) - used,
                            "offhand", WorldAccess.item(actor.getOffhandItem())));
                }
                case "itemCount" -> itemCount(step);
                case "projectionStatus" -> projectionStatus();
                case "survivalPack" -> SurvivalProbe.pack(actor);
                case "deliveryChest" -> deliveryStatus(step);
                case "collectionStatus" -> collectionStatus(step);
                case "kitStatus" -> kitStatus();
                case "killActor" -> {
                    actor.hurtServer(actor.level(), actor.damageSources().genericKill(), 1000);
                    yield AICraft.JSON.toJsonTree(Map.of("alive", actor.isAlive()));
                }
                case "drop" -> spawnDrop(step);
                case "removeDrop" -> {
                    var drop = drops.remove(Tools.string(step,"drop",64));
                    if (drop == null || drop.isRemoved()) throw new IllegalStateException("FIXTURE_DROP_MISSING");
                    drop.discard();
                    yield AICraft.JSON.toJsonTree(Map.of("removed",true));
                }
                case "groundItems" -> groundItems(step);
                case "guardProbe" -> {
                    var world=actor.level();
                    var center=position(step,"anchor");
                    var member=EntityTypes.ZOMBIE.create(world,EntitySpawnReason.COMMAND);
                    var pos=Vec3.atBottomCenterOf(center.offset(0,0,1));
                    member.snapTo(pos.x,pos.y,pos.z,0,0);
                    member.setPersistenceRequired();
                    member.setTarget(actor);
                    yield AICraft.JSON.toJsonTree(Map.of(
                        "protected",WorldGuard.protectedMob(member),
                        "ignored",member.getTarget()==null,
                        "near",MachineAccess.near(world,center.offset(24,0,0),20),
                        "far",MachineAccess.near(world,center.offset(25,0,0),20),
                        "trace",WorldGuard.circuit(Blocks.REPEATER.defaultBlockState()),
                        "plain",WorldGuard.circuit(Blocks.STONE.defaultBlockState())));
                }
                case "refreshTrades" -> {
                    for(var v:VillagerTrade.villagers(actor,partner.engineering.machines.hall("qa-hall")))
                        v.getOffers().getFirst().resetUses();
                    yield new JsonObject();
                }
                case "tradeFixture" -> {
                    var runtime=partner.engineering.machines;
                    var world=actor.level();
                    var anchor=actor.blockPosition();
                    for(int side:new int[]{-1,1}){
                        var v=EntityTypes.VILLAGER.create(world,EntitySpawnReason.COMMAND);
                        var point=Vec3.atBottomCenterOf(anchor.offset(1,0,side));
                        v.snapTo(point.x,point.y,point.z,0,0);
                        v.setNoAi(true);
                        var offers=v.getOffers();
                        offers.clear();
                        offers.add(new net.minecraft.world.item.trading.MerchantOffer(
                            new net.minecraft.world.item.trading.ItemCost(Items.EMERALD),new ItemStack(Items.GLASS,4),1,1,0f));
                        if(!world.addFreshEntity(v))throw new IllegalStateException("VILLAGER_SPAWN_FAILED");
                    }
                    String id="qa-hall";
                    var profile=new JsonObject();
                    profile.addProperty("id",id);profile.addProperty("revision",0);profile.addProperty("part","profile");
                    profile.addProperty("name","回归交易所");profile.addProperty("category","加工");profile.addProperty("template","村民交易所");
                    profile.addProperty("dimension",WorldAccess.dimension(world));profile.addProperty("anchor",Warehouse.xyz(anchor));
                    profile.addProperty("warmup","0");profile.addProperty("normalTimeout","0");
                    runtime.editMachine(owner,profile);
                    profile.addProperty("revision",runtime.revision(id));profile.addProperty("part","platforms");profile.addProperty("index",0);
                    profile.add("entry",AICraft.JSON.toJsonTree(Map.of("seed",Warehouse.xyz(anchor),"radius","3")));
                    runtime.editMachine(owner,profile);
                    profile.addProperty("revision",runtime.revision(id));profile.addProperty("part","traders");
                    runtime.editMachine(owner,profile);
                    partner.engineering.logistics.options.emeraldReserve=1;
                    yield AICraft.JSON.toJsonTree(Map.of("registered",runtime.hall(id).getAsJsonArray("traders").size()));
                }
                case "recordInlet" -> {
                    var pos=position(step,"pos");
                    var inv=owner.getInventory();
                    var sample=inv.getItem(8).copy();
                    var other=inv.getItem(7).copy();
                    if(owner.containerMenu!=owner.inventoryMenu||!(owner.level().getBlockEntity(pos) instanceof net.minecraft.world.level.block.entity.BarrelBlockEntity))
                        throw new IllegalStateException("EXPECTED_BARREL_AND_CLOSED_MENU");
                    try {
                        var stack=new ItemStack(Items.COBBLESTONE,5);
                        inv.setItem(8,stack.copy());
                        inv.setItem(7,stack.copy());
                        MachineRecording.start(owner,WorldAccess.dimension(owner.level()),true,false);
                        var hit=new net.minecraft.world.phys.BlockHitResult(Vec3.atCenterOf(pos),net.minecraft.core.Direction.UP,pos,false);
                        owner.gameMode.useItemOn(owner,owner.level(),ItemStack.EMPTY,net.minecraft.world.InteractionHand.MAIN_HAND,hit);
                        var menu=owner.containerMenu;
                        if(menu==owner.inventoryMenu)throw new IllegalStateException("BARREL_DID_NOT_OPEN");
                        int slot=menu.slots.size()-Tools.integer(step.get("fromEnd"),"fromEnd",1,2);
                        menu.clicked(slot,0,net.minecraft.world.inventory.ContainerInput.QUICK_MOVE,owner);
                        try {
                            var result=MachineRecording.finish(owner);
                            yield AICraft.JSON.toJsonTree(Map.of("accepted",true,"method",result.inlet().method(),
                                "correctBlock",Warehouse.xyz(pos).equals(result.inlet().pos()),"steps",result.steps()));
                        } catch(IllegalStateException failure){
                            if(!failure.getMessage().contains("第 9 格"))throw failure;
                            yield AICraft.JSON.toJsonTree(Map.of("accepted",false));
                        }
                    } finally {
                        MachineRecording.clear();
                        owner.closeContainer();
                        inv.setItem(8,sample);inv.setItem(7,other);
                    }
                }
                case "machine", "checkpoint" -> {
                    String action = Tools.string(step,"action",512);
                    owner.level().getServer().getCommands().performPrefixedCommand(owner.createCommandSourceStack(),"aicraft " + op + " " + action);
                    yield AICraft.JSON.toJsonTree(Map.of("action",action));
                }
                case "transferStart", "transferProgress", "transferAmount", "transferTo", "transferResume", "transferStop",
                     "transferCombat", "transferCancel" -> transferStep(op,step);
                case "spawnThreat" -> spawnTransferThreat(step);
                case "spawnCreeper" -> spawnCreeper(step);
                case "portableCommand", "portablePickup" -> portableStep(op,step);
                case "restart" -> portableFixture ? portableStep(op,step) : transferStep(op,step);
                case "slot" -> {
                    var pos=position(step,"pos");
                    var world=fixtureLevel(step,"dimension");
                    world.getChunk(pos);
                    var block = world.getBlockEntity(pos);
                    if (!(block instanceof Container inventory)) throw new IllegalStateException("CONTAINER_MISSING");
                    var stack = inventory.getItem(Tools.integer(step.get("slot"), "slot", 0, inventory.getContainerSize() - 1));
                    yield stack(world,stack);
                }
                case "routePoint" -> read(directory.resolveSibling("aicraft").resolve("routes-v1.json"))
                        .getAsJsonObject("points").get(Tools.string(step, "point", 64));
                case "routeTrip" -> read(directory.resolveSibling("aicraft").resolve("routes-v1.json")).get("lastTrip");
                case "routeEdge" -> routeEdge(step);
                case "routeReply" -> routeReply(step);
                case "liveStatus", "liveActions" -> {
                    if (live == null) throw new IllegalStateException("LIVE_FIXTURE_REQUIRED");
                    yield op.equals("liveActions") ? liveActions(step) : live.status();
                }
                case "planStart", "planReply", "planPending", "planContext", "planRevise", "planUpdate", "planInterrupt",
                        "planBlockSave", "planUnblockSave", "planCheckSave" -> {
                    if (planning==null) throw new IllegalStateException("PLANNING_FIXTURE_REQUIRED");
                    yield op.equals("planUpdate") ? transferStep("transferProgress",step)
                            : planning.step(op,absolute(step).getAsJsonObject());
                }
                case "archiveReceipt" -> PlanningFixture.archiveReceipt(directory.resolve("archive-fixture"));
                default -> throw new IllegalArgumentException("UNKNOWN_STEP " + op);
            };
            if (actual==null && op.startsWith("plan")) {
                int limit=step.has("withinTicks")?Tools.integer(step.get("withinTicks"),"withinTicks",1,2400):200;
                if (time()-stepStarted>=limit) throw new IllegalStateException("PLANNING_REQUEST_NOT_RECEIVED");
                return false;
            }
            if (step.has("expect")) {
                try {
                    compare(absolute(step.get("expect")), actual, op);
                } catch (IllegalStateException mismatch) {
                    if (op.equals("liveStatus")) {
                        var expected = step.getAsJsonObject("expect");
                        var status = actual.getAsJsonObject();
                        if (expected.has("current") && expected.get("current").equals(status.get("current"))
                                && expected.has("currentState") && expected.get("currentState").getAsString().equals("complete")
                                && Set.of("paused","waiting_input","cancelled").contains(status.get("currentState").getAsString()))
                            throw mismatch;
                    }
                    if (!Set.of("setBlock","liveActions").contains(op) && step.has("withinTicks") && time() - stepStarted
                            < Tools.integer(step.get("withinTicks"), "withinTicks", 1,
                                    naturalFixture && live != null ? 72000 : live == null ? 2400 : 18000)) return false;
                    throw mismatch;
                }
            }
            if (op.equals("planUpdate")) planning.step(op,step);
            return true;
        }

        private JsonElement portableStep(String op,JsonObject step) {
            if (!portableFixture || !Model.key().isBlank()) throw new IllegalStateException("PORTABLE_FIXTURE_REQUIRES_NO_MODEL_KEY");
            if (op.equals("portableCommand")) {
                String action = Tools.string(step,"action",40);
                if (!action.matches("on|off|status|bind (shulker|ender) [0-9]{1,2}|release (shulker|ender)"))
                    throw new IllegalArgumentException("PORTABLE_FIXTURE_COMMAND_NOT_ALLOWED");
                owner.level().getServer().getCommands().performPrefixedCommand(owner.createCommandSourceStack(),"aicraft quickshulker "+action);
            }
            if (op.equals("portablePickup")) {
                var entity = new ItemEntity(actor.level(),actor.getX(),actor.getY(),actor.getZ(),item(step));
                entity.setNoPickUpDelay();
                if (!actor.level().addFreshEntity(entity)) throw new IllegalStateException("FIXTURE_DROP_FAILED");
                entity.playerTouch(actor);
                int remaining = entity.isRemoved() ? 0 : entity.getItem().getCount();
                entity.discard();
                return AICraft.JSON.toJsonTree(Map.of("remaining",remaining));
            }
            return AICraft.JSON.toJsonTree(PortableStorage.of(actor.getInventory()).status(actor,true));
        }

        private JsonElement transferStep(String op,JsonObject step) throws IOException {
            if (!transferFixture || !Model.key().isBlank()) throw new IllegalStateException("TRANSFER_FIXTURE_REQUIRES_NO_MODEL_KEY");
            switch (op) {
                case "transferStart" -> {
                    String id;
                    try { id=partner.direct(owner,TransferWork.TOOL,absolute(step.getAsJsonObject("args")).getAsJsonObject()); }
                    catch (IllegalArgumentException rejected) {
                        if (!step.has("expectRejection")) throw rejected;
                        return AICraft.JSON.toJsonTree(Map.of("rejected",rejected.getMessage()));
                    }
                    if (step.has("expectRejection")) throw new IllegalStateException("TRANSFER_SHOULD_HAVE_BEEN_REJECTED");
                    if (step.has("faultAfterDelivery")) injectTransferFault(step.get("faultAfterDelivery").getAsInt());
                    return AICraft.JSON.toJsonTree(Map.of("job",id));
                }
                case "transferAmount" -> partner.transferAmount(owner,Tools.integer(step.get("amount"),"amount",1,TransferWork.MAX_AMOUNT));
                case "transferTo" -> {
                    var pos=position(step,"pos");
                    String command="aicraft transfer to "+pos.getX()+" "+pos.getY()+" "+pos.getZ();
                    if (step.has("dimension")) command+=" "+Tools.optionalId(step,"dimension");
                    owner.level().getServer().getCommands().performPrefixedCommand(owner.createCommandSourceStack(),command);
                }
                case "transferResume" -> partner.resume(owner);
                case "transferCancel" -> {
                    String id = ledger().id();
                    owner.level().getServer().getCommands().performPrefixedCommand(owner.createCommandSourceStack(),
                            "aicraft tasks remove " + id);
                }
                default -> { }
            }
            var task = measuredLedger == null ? read(directory.resolveSibling("aicraft").resolve("active-goal-v3.json"))
                    : measuredLedger.goal.deepCopy();
            task.addProperty("robotDimension",WorldAccess.dimension(actor.level()));
            if (op.equals("transferCombat")) task.addProperty("defending",defending());
            if (task.has("transfer")) {
                var state = AICraft.JSON.fromJson(task.get("transfer"),TransferWork.State.class);
                task.add("progress",AICraft.JSON.toJsonTree(state.summary()));
            } else if (task.has("lastResult")) {
                task.add("progress",task.getAsJsonObject("lastResult").getAsJsonObject("receipt").get("evidence"));
            }
            return task;
        }

        private boolean defending() {
            try {
                var field = Partner.class.getDeclaredField("defense");
                field.setAccessible(true);
                return field.get(partner) != null;
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("DEFENSE_FIXTURE_UNAVAILABLE",error);
            }
        }

        private JsonElement spawnTransferThreat(JsonObject step) throws IOException {
            var task = transferStep("transferProgress",step).getAsJsonObject();
            var progress = task.getAsJsonObject("progress");
            String dimension = task.get("robotDimension").getAsString();
            if (!(currentWork() instanceof TransferWork) || !task.get("state").getAsString().equals("active")
                    || !dimension.equals(Tools.optionalId(step,"dimension"))
                    || progress == null || progress.get("inTransit").getAsInt() <= 0)
                throw new IllegalStateException("THREAT_REQUIRES_ACTIVE_CROSS_DIMENSION_CARGO");
            for (var direction : Direction.Plane.HORIZONTAL) {
                var pos = actor.blockPosition().relative(direction);
                if (!PortalCrossing.safe(actor,pos)) continue;
                var world = actor.level();
                var zombie = EntityTypes.ZOMBIE.create(world,EntitySpawnReason.COMMAND);
                if (zombie == null) throw new IllegalStateException("THREAT_CREATION_FAILED");
                var point = Vec3.atBottomCenterOf(pos);
                zombie.snapTo(point.x,point.y,point.z,0,0);
                if (!actor.hasLineOfSight(zombie)) continue;
                zombie.setPersistenceRequired();
                if (!world.addFreshEntity(zombie)) throw new IllegalStateException("THREAT_SPAWN_FAILED");
                zombie.setTarget(actor);
                return AICraft.JSON.toJsonTree(Map.of("entity",zombie.getUUID().toString(),"dimension",dimension,
                        "inTransit",progress.get("inTransit"),"position",WorldAccess.coords(pos)));
            }
            throw new IllegalStateException("NO_SAFE_THREAT_SPAWN");
        }

        private JsonElement spawnCreeper(JsonObject step) {
            var pos=position(step,"pos");
            var world=actor.level();
            var creeper=EntityTypes.CREEPER.create(world,EntitySpawnReason.COMMAND);
            if (creeper==null || !PortalCrossing.safe(actor,pos)) throw new IllegalStateException("NO_SAFE_CREEPER_SPAWN");
            var center=Vec3.atBottomCenterOf(pos);
            creeper.snapTo(center.x,center.y,center.z,0,0);
            creeper.setPersistenceRequired();
            if (!world.addFreshEntity(creeper)) throw new IllegalStateException("CREEPER_SPAWN_FAILED");
            creeper.setTarget(actor);
            return AICraft.JSON.toJsonTree(Map.of("position",WorldAccess.coords(pos)));
        }

        private JsonElement collectionStatus(JsonObject step) {
            var level = owner.level().getServer().overworld();
            if (deliveryChest == null || !(level.getBlockEntity(deliveryChest) instanceof Container chest))
                throw new IllegalStateException("SPAWN_DELIVERY_CHEST_MISSING");
            var counts = new LinkedHashMap<String, Integer>();
            for (var id : step.getAsJsonArray("items")) counts.put(id.getAsString(), 0);
            for (Container storage : new Container[]{actor.getInventory(), actor.getEnderChestInventory(), chest}) {
                for (int slot = 0; slot < storage.getContainerSize(); slot++) {
                    var stack = storage.getItem(slot);
                    counts.computeIfPresent(WorldAccess.item(stack), (id, n) -> n + stack.getCount());
                    var contents = stack.get(DataComponents.CONTAINER);
                    if (contents == null) continue;
                    var items = NonNullList.withSize(27, ItemStack.EMPTY);
                    contents.copyInto(items);
                    for (var item : items)
                        counts.computeIfPresent(WorldAccess.item(item), (id, n) -> n + item.getCount());
                }
            }
            var missing = new JsonArray();
            counts.forEach((id, count) -> { if (count == 0) missing.add(id); });
            return AICraft.JSON.toJsonTree(Map.of("counts", counts, "missing", missing));
        }

        private JsonElement itemCount(JsonObject step) {
            Container inventory = actor.getInventory();
            if (step.has("pos")) {
                var pos = position(step,"pos");
                var world = fixtureLevel(step,"dimension");
                world.getChunk(pos);
                if (!(world.getBlockEntity(pos) instanceof Container storage)) throw new IllegalStateException("CONTAINER_MISSING");
                inventory = storage;
            }
            String item = Tools.optionalId(step,"item");
            int total = 0;
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(item)) total += stack.getCount();
            }
            if (step.has("minimum")) {
                int minimum = Tools.integer(step.get("minimum"), "minimum", 1, Integer.MAX_VALUE);
                return AICraft.JSON.toJsonTree(Map.of("item",item,"count",total,"minimumMet",total>=minimum));
            }
            return AICraft.JSON.toJsonTree(Map.of("count",total));
        }

        private JsonElement spawnDrop(JsonObject step) {
            var world = fixtureLevel(step,"dimension");
            var point = Vec3.atBottomCenterOf(position(step,"pos"));
            var entity = new ItemEntity(world,point.x,point.y + 0.15,point.z,item(step));
            entity.setNoGravity(true);
            entity.setDeltaMovement(Vec3.ZERO);
            entity.setPickUpDelay(step.has("delay") ? Tools.integer(step.get("delay"),"delay",0,32767) : 0);
            if (!world.addFreshEntity(entity)) throw new IllegalStateException("FIXTURE_DROP_FAILED");
            drops.put(Tools.string(step,"id",64),entity);
            return AICraft.JSON.toJsonTree(Map.of("entity",entity.getUUID().toString()));
        }

        private JsonElement groundItems(JsonObject step) {
            var world = fixtureLevel(step,"dimension");
            var min = position(step,"from");
            var max = position(step,"to");
            var area = new AABB(Vec3.atLowerCornerOf(min),Vec3.atLowerCornerOf(max.offset(1,1,1)));
            String item = Tools.optionalId(step,"item");
            int total = world.getEntitiesOfClass(ItemEntity.class,area,drop -> WorldAccess.item(drop.getItem()).equals(item))
                    .stream().mapToInt(drop -> drop.getItem().getCount()).sum();
            return AICraft.JSON.toJsonTree(Map.of("count",total));
        }

        private void injectTransferFault(int delivered) {
            try {
                var work = (TransferWork)currentWork();
                var field = TransferWork.class.getDeclaredField("save");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                var original = (java.util.function.Consumer<TransferWork.State>)field.get(work);
                java.util.function.Consumer<TransferWork.State> checkpoint = state -> {
                    if (state.delivered == delivered && !state.summary().containsKey("pending"))
                        throw new IllegalStateException("FIXTURE_WRITE_APPLIED_CHECKPOINT_NOT_SAVED");
                    original.accept(state);
                };
                field.set(work,checkpoint);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("TRANSFER_FAULT_SETUP_FAILED",error);
            }
        }

        private JsonElement setSlot(JsonObject step) {
            var pos=position(step,"pos");
            var world=fixtureLevel(step,"dimension");
            world.getChunk(pos);
            var block = world.getBlockEntity(pos);
            if (!(block instanceof Container inventory)) throw new IllegalStateException("CONTAINER_MISSING");
            int slot = Tools.integer(step.get("slot"),"slot",0,inventory.getContainerSize()-1);
            int last = step.has("through") ? Tools.integer(step.get("through"),"through",slot,inventory.getContainerSize()-1) : slot;
            var item = item(step);
            for (int i=slot;i<=last;i++) inventory.setItem(i,item.copy());
            inventory.setChanged();
            return stack(world,inventory.getItem(slot));
        }

        private static JsonElement stack(net.minecraft.server.level.ServerLevel world,ItemStack stack) {
            var result = ItemFacts.stack(world,stack);
            result.put("reserved",PortableStorage.reserved(stack));
            result.put("name",stack.getHoverName().getString());
            return AICraft.JSON.toJsonTree(result);
        }

        private void applyStarterKit(JsonObject kit) {
            var inventory = actor.getInventory();
            var ender = actor.getEnderChestInventory();
            var backpackItems = kitSlots(kit.getAsJsonArray("backpack"), 36);
            var enderItems = kitSlots(kit.getAsJsonArray("ender"), ender.getContainerSize());
            if (!ender.isEmpty()) throw new IllegalStateException("EMPTY_ENDER_INVENTORY_REQUIRED");
            backpackItems.forEach((slot, stack) -> inventory.setItem(slot, stack.copy()));
            enderItems.forEach((slot, stack) -> ender.setItem(slot, stack.copy()));
            verifyKitSlots(backpackItems, inventory);
            verifyKitSlots(enderItems, ender);
            var portable = PortableStorage.of(inventory);
            var bindings = kit.getAsJsonObject("portable");
            portable.bind(actor, PortableStorage.Pocket.SHULKER, Tools.integer(bindings.get("shulker"),"shulker",0,35));
            portable.bind(actor, PortableStorage.Pocket.ENDER, Tools.integer(bindings.get("ender"),"ender",0,35));
            portable.enabled(true);
            inventory.setChanged();
            ender.setChanged();
        }

        private Map<Integer, ItemStack> kitSlots(JsonArray rows, int size) {
            var items = new LinkedHashMap<Integer, ItemStack>();
            for (var value : rows) {
                var row = value.getAsJsonObject();
                int slot = Tools.integer(row.get("slot"),"slot",0,size-1);
                var expected = item(row);
                if (expected.isEmpty() || expected.getCount() > expected.getMaxStackSize())
                    throw new IllegalArgumentException("INVALID_KIT_STACK slot=" + slot);
                if (items.putIfAbsent(slot, expected) != null)
                    throw new IllegalArgumentException("DUPLICATE_KIT_SLOT slot=" + slot);
            }
            return items;
        }

        private static void verifyKitSlots(Map<Integer, ItemStack> items, Container inventory) {
            items.forEach((slot, expected) -> {
                if (!ItemStack.matches(expected, inventory.getItem(slot)))
                    throw new IllegalStateException("KIT_STACK_MISMATCH slot=" + slot);
            });
        }

        private JsonElement kitStatus() {
            var inventory = actor.getInventory();
            var ender = actor.getEnderChestInventory();
            var backpackItems = occupiedSlots(inventory, 36);
            var enderItems = occupiedSlots(ender, ender.getContainerSize());
            var armor = new LinkedHashMap<String, JsonElement>();
            for (var slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
                var equipped = actor.getItemBySlot(slot);
                if (!equipped.isEmpty()) armor.put(slot.getName(), stack(actor.level(), equipped));
            }
            return AICraft.JSON.toJsonTree(Map.of("backpack", backpackItems, "backpackFree", 36-backpackItems.size(),
                    "ender", enderItems, "armor", armor, "armorCount", armor.size(),
                    "mainhand", stack(actor.level(), actor.getMainHandItem()), "offhand", stack(actor.level(), actor.getOffhandItem()),
                    "portable", PortableStorage.of(inventory).status(actor, true)));
        }

        private Map<Integer, JsonElement> occupiedSlots(Container inventory, int size) {
            var items = new LinkedHashMap<Integer, JsonElement>();
            for (int slot = 0; slot < size; slot++) {
                var item = inventory.getItem(slot);
                if (!item.isEmpty()) items.put(slot, stack(actor.level(), item));
            }
            return items;
        }

        private ItemStack item(JsonObject fixture) {
            var key = Identifier.parse(Tools.string(fixture,"item",100));
            if (!BuiltInRegistries.ITEM.containsKey(key)) throw new IllegalArgumentException("UNKNOWN_FIXTURE_ITEM " + key);
            int count = Tools.integer(fixture.get("count"),"count",0,64);
            if (count==0) return ItemStack.EMPTY;
            var stack = new ItemStack(BuiltInRegistries.ITEM.getValue(key),count);
            if (fixture.has("damage")) stack.setDamageValue(Tools.integer(fixture.get("damage"), "damage", 0, stack.getMaxDamage() - 1));
            if (fixture.has("silkTouch") && Tools.bool(fixture, "silkTouch"))
                stack.enchant(owner.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SILK_TOUCH), 1);
            if (fixture.has("enchantments")) {
                var registry = actor.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
                fixture.getAsJsonObject("enchantments").entrySet().forEach(entry -> {
                    var enchantment = registry.getOrThrow(ResourceKey.create(Registries.ENCHANTMENT, Identifier.parse(entry.getKey())));
                    stack.enchant(enchantment, Tools.integer(entry.getValue(), "enchantment level", 1, enchantment.value().getMaxLevel()));
                });
            }
            if (fixture.has("waterBottle")) stack.set(DataComponents.POTION_CONTENTS,new PotionContents(Potions.WATER));
            if (fixture.has("name")) stack.set(DataComponents.CUSTOM_NAME,Component.literal(Tools.string(fixture,"name",75)));
            if (fixture.has("contents")) {
                var items = NonNullList.withSize(27,ItemStack.EMPTY);
                for (var raw : fixture.getAsJsonArray("contents")) {
                    var inner = raw.getAsJsonObject();
                    items.set(Tools.integer(inner.get("slot"),"slot",0,26),item(inner));
                }
                stack.set(DataComponents.CONTAINER,ItemContainerContents.fromItems(items));
            }
            return stack;
        }

        private GoalLedger ledger() {
            try {
                var field = Partner.class.getDeclaredField("ledger");
                field.setAccessible(true);
                return (GoalLedger) field.get(partner);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("GOAL_LEDGER_UNAVAILABLE", error);
            }
        }

        private JsonElement routeReply(JsonObject step) throws IOException {
            if (!Model.key().isBlank()) throw new IllegalStateException("ROUTING_FIXTURE_REQUIRES_NO_MODEL_KEY");
            // Seed a pending question in the actual Partner without opening a model session.
            var ledger = ledger();
            var player = owner.getUUID().toString();
            var scene = Perception.snapshot(owner);
            ledger.begin("定位要操作的平台", scene, player, false);
            ledger.awaitInput("平台的具体位置在哪里？", "position", 1);
            String waiting = ledger.id();
            String queued = ledger.enqueue("另一项独立任务", scene, player, false);
            try {
                partner.say(owner, Tools.string(step, "message", 100));
                var saved = read(ledger.file);
                var backlog = saved.getAsJsonArray("backlog");
                var updates = saved.getAsJsonArray("updates");
                var data = new JsonObject();
                data.addProperty("originalTaskRetained", waiting.equals(saved.get("id").getAsString()));
                data.addProperty("originalTaskUpdates", updates.size());
                data.addProperty("queuedCount", backlog.size());
                data.addProperty("queuedTaskRetained", queued.equals(backlog.get(0).getAsJsonObject().get("id").getAsString()));
                data.addProperty("queuedTaskUpdates", backlog.get(0).getAsJsonObject().getAsJsonArray("updates").size());
                if (!updates.isEmpty()) {
                    var update = updates.get(0).getAsJsonObject();
                    data.add("update", update.get("text"));
                    data.addProperty("answersOriginalQuestion", update.has("answerTo"));
                }
                return data;
            } finally {
                ledger.removeQueued(queued);
                ledger.finishCancellation(false);
            }
        }

        private JsonElement routeEdge(JsonObject step) throws IOException {
            var edges = read(directory.resolveSibling("aicraft").resolve("routes-v1.json")).getAsJsonArray("edges");
            for (var entry : edges) {
                var edge = entry.getAsJsonObject();
                if (edge.get("from").equals(step.get("from")) && edge.get("to").equals(step.get("to"))
                        && edge.get("mode").equals(step.get("mode"))) return edge;
            }
            return com.google.gson.JsonNull.INSTANCE;
        }

        private JsonElement setBlock(JsonObject step) {
            var position = position(step, "pos");
            var key = Identifier.parse(Tools.string(step, "block", 100));
            if (!BuiltInRegistries.BLOCK.containsKey(key)) throw new IllegalArgumentException("UNKNOWN_FIXTURE_BLOCK " + key);
            var world = fixtureLevel(step,"dimension");
            if (world.isOutsideBuildHeight(position) || !world.getWorldBorder().isWithinBounds(position))
                throw new IllegalArgumentException("POSITION_OUTSIDE_WORLD");
            world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            var state=BuiltInRegistries.BLOCK.getValue(key).defaultBlockState();
            if (step.has("persistent")) state=state.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.PERSISTENT,
                    Tools.bool(step,"persistent"));
            if (step.has("doublePlant") && Tools.bool(step,"doublePlant")
                    && state.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock)
                net.minecraft.world.level.block.DoublePlantBlock.placeAt(world,state,position,3);
            else world.setBlockAndUpdate(position,state);
            if (step.has("gatewayFrame") && Tools.bool(step,"gatewayFrame")) {
                net.minecraft.world.level.levelgen.feature.EndGatewayFeature.knownExit(position(step,"gatewayExit"),true)
                        .place(world,world.getChunkSource().getGenerator(),world.getRandom(),position);
            }
            if (step.has("gatewayExit") && world.getBlockEntity(position) instanceof net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity gate) {
                gate.setExitPosition(position(step,"gatewayExit"),true);
                gate.setChanged();
            }
            return AICraft.JSON.toJsonTree(Map.of("block", WorldAccess.id(world.getBlockState(position))));
        }

        private static void compare(JsonElement expected, JsonElement observed, String path) {
            if (expected.isJsonObject() && observed != null && observed.isJsonObject()) {
                expected.getAsJsonObject().asMap().forEach((key, value) ->
                        compare(value, observed.getAsJsonObject().get(key), path + "." + key));
                return;
            }
            if (expected.isJsonArray() && observed != null && observed.isJsonArray()
                    && expected.getAsJsonArray().size() == observed.getAsJsonArray().size()) {
                for (int entry = 0; entry < expected.getAsJsonArray().size(); entry++)
                    compare(expected.getAsJsonArray().get(entry), observed.getAsJsonArray().get(entry), path + "[" + entry + "]");
                return;
            }
            if (!expected.equals(observed))
                throw new IllegalStateException(path + " · expected " + expected + " · observed " + observed);
        }

        boolean finish(String status, String reason) {
            if (planning!=null) planning.reset();
            var result = new JsonObject();
            result.add("run", manifest.get("run"));
            result.add("scene", scene.get("id"));
            result.addProperty("status", status);
            result.addProperty("elapsedTicks", time() - started);
            result.add("origin", AICraft.JSON.toJsonTree(WorldAccess.coords(origin)));
            result.add("steps", observations);
            if (live != null) result.add("liveTasks",live.labels());
            if (transferProbe != null) result.add("transferMetrics", transferProbe.snapshot());
            if (survivalProbe != null) result.add("survivalMetrics", survivalProbe.report(actor));
            if (index < steps.size()) result.add("failedStep", steps.get(index).getAsJsonObject().get("id"));
            if (reason != null) result.addProperty("reason", reason);
            if (job != null) result.addProperty("job", job);
            if (actual != null) result.add("actual", actual);
            if (!trace.isEmpty()) result.add("trace", trace);
            try {
                var temporary = directory.resolve("result.pending");
                Files.writeString(temporary, AICraft.JSON.toJson(result) + "\n");
                try {
                    Files.move(temporary, directory.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException error) {
                    Files.move(temporary, directory.resolve("result.json"));
                }
                AICraft.reply(owner, "回归 " + status + " · " + index + "/" + steps.size());
            } catch (IOException error) {
                AICraft.LOG.error("event=regression_report_failed", error);
                AICraft.reply(owner, "回归报告写入失败 · " + error.getMessage());
            }
            return true;
        }
    }
}
