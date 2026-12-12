package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

final class MachineCheckpoints {
    private static final int DEFAULT_INTERVAL = 20;
    private static final int DEFAULT_HOLD = 200;
    private static final int CHANGE_HOLD = 400;
    private final Path file;
    private final MinecraftServer server;
    private final JsonObject definitions;
    private final Map<String, Watch> watches = new LinkedHashMap<>();

    MachineCheckpoints(MinecraftServer server, Path directory) {
        this.server = server;
        file = directory.resolve("checkpoints.json");
        definitions = MachineFiles.read(file);
    }

    void tick(long tick) {
        for (var item : definitions.entrySet()) {
            var watch = watches.get(item.getKey());
            if (watch == null) {
                try {
                    watch = watch(item.getValue().getAsJsonObject());
                    watches.put(item.getKey(), watch);
                } catch (IllegalArgumentException invalid) {
                    continue;
                }
            }
            watch.tick(tick);
        }
    }

    Object command(ServerPlayer player, String raw, Predicate<String> inUse) {
        var args = raw.strip().split("\\s+", 3);
        if (raw.isBlank() || args[0].equals("list")) {
            var rows = new LinkedHashMap<String, Object>();
            definitions.keySet().forEach(id -> rows.put(id, watches.containsKey(id) ? watches.get(id).snapshot() : Map.of("state", "unknown")));
            return rows;
        }
        if (args.length < 2) throw new IllegalArgumentException("用法 /aicraft checkpoint add|set|show|pin|unpin|remove <id> …");
        String id = MachineFiles.id(args[1]);
        return switch (args[0]) {
            case "add", "set" -> {
                if (args.length != 3) throw new IllegalArgumentException("缺少检查点规则。");
                if (args[0].equals("add") && definitions.has(id)) throw new IllegalArgumentException("检查点已存在，请用 set 修改。");
                if (!definitions.has(id) && definitions.size() >= 64) throw new IllegalArgumentException("检查点已经达到 64 个。");
                var definition = new JsonObject();
                definition.addProperty("dimension", WorldAccess.dimension(player.level()));
                definition.addProperty("rule", args[2]);
                if (definitions.has(id) && definitions.getAsJsonObject(id).has("pinned")) {
                    definition.add("pinned",definitions.getAsJsonObject(id).get("pinned"));
                }
                var watch = watch(definition);
                var next = definitions.deepCopy();
                next.add(id, definition);
                MachineFiles.write(file, next);
                definitions.add(id, definition);
                watches.put(id, watch);
                yield Map.of("id", id, "saved", true, "definition", definition);
            }
            case "show", "status" -> Map.of("definition", definition(id), "status",
                    watches.containsKey(id) ? watches.get(id).snapshot() : Map.of("state", "unknown"));
            case "pin", "unpin" -> {
                var definition=definition(id);
                boolean pin=args[0].equals("pin");
                definition.addProperty("pinned",pin);
                var next=definitions.deepCopy();
                next.add(id,definition);
                MachineFiles.write(file,next);
                definitions.add(id,definition);
                yield Map.of("id",id,"pinned",pin);
            }
            case "remove" -> {
                definition(id);
                if (inUse.test(id)) throw new IllegalArgumentException("这个检查点已关联机器，请先解除关联。");
                var next = definitions.deepCopy();
                next.remove(id);
                MachineFiles.write(file, next);
                definitions.remove(id);
                watches.remove(id);
                yield Map.of("removed", id);
            }
            default -> throw new IllegalArgumentException("用法 /aicraft checkpoint add|set|show|pin|unpin|remove <id> …");
        };
    }

    void edit(String id,String dimension,String rule,boolean pinned,String original) {
        MachineFiles.id(id);
        if(!original.equals(definitions.has(id)?definitions.get(id).toString():""))
            throw new IllegalArgumentException("检查点已存在或已被修改，请重新打开");
        if(!definitions.has(id)&&definitions.size()>=64)throw new IllegalArgumentException("检查点数量已达上限");
        var definition=new JsonObject();
        definition.addProperty("dimension",dimension);
        definition.addProperty("rule",rule.strip());
        definition.addProperty("pinned",pinned);
        var instance=watch(definition);
        var next=definitions.deepCopy();
        next.add(id,definition);
        MachineFiles.write(file,next);
        definitions.add(id,definition);
        watches.put(id,instance);
    }

    Watch live(String id) { return watches.get(id); }

    Map<String,String> suggestions() {
        var result=new java.util.TreeMap<String,String>();
        definitions.entrySet().forEach(entry -> {
            var rule=entry.getValue().getAsJsonObject().get("rule").getAsString();
            result.put(entry.getKey(),rule.length()>110 ? rule.substring(0,109)+"…" : rule);
        });
        return result;
    }

    java.util.List<SessionFeed.Checkpoint> pinned() {
        return definitions.entrySet().stream().filter(entry -> {
            var value=entry.getValue().getAsJsonObject();
            return value.has("pinned") && value.get("pinned").getAsBoolean();
        }).map(entry -> {
            var watch=watches.get(entry.getKey());
            return new SessionFeed.Checkpoint(entry.getKey(),watch==null?"unknown":watch.state());
        }).toList();
    }

    JsonObject definition(String id) {
        if (!definitions.has(id)) throw new IllegalArgumentException("找不到检查点 " + id);
        return definitions.getAsJsonObject(id).deepCopy();
    }

    Watch watch(JsonObject definition) {
        var world = MachineFiles.level(server, definition.get("dimension").getAsString());
        if (world == null) throw new IllegalArgumentException("检查点维度不可用。");
        var input = new StringReader(definition.get("rule").getAsString());
        try {
            String scope = word(input);
            if (!scope.equals("block") && !scope.equals("area")) throw new IllegalArgumentException("范围应为 block 或 area。");
            BlockPos first = position(input);
            BlockPos last = scope.equals("area") ? position(input) : first;
            var min = new BlockPos(Math.min(first.getX(), last.getX()), Math.min(first.getY(), last.getY()), Math.min(first.getZ(), last.getZ()));
            var max = new BlockPos(Math.max(first.getX(), last.getX()), Math.max(first.getY(), last.getY()), Math.max(first.getZ(), last.getZ()));
            if (!world.getWorldBorder().isWithinBounds(min) || !world.getWorldBorder().isWithinBounds(max)
                    || world.isOutsideBuildHeight(min) || world.isOutsideBuildHeight(max)
                    || (long) max.getX() - min.getX() > 127 || (long) max.getY() - min.getY() > 127
                    || (long) max.getZ() - min.getZ() > 127) throw new IllegalArgumentException("检查区域超出世界范围或每轴 128 格。");
            String mode = word(input);
            if (!mode.equals("once") && !mode.equals("remain") && !mode.equals("change")) {
                throw new IllegalArgumentException("检查条件应为 once、remain 或 change。");
            }
            EntitySelector selector = null;
            Predicate<BlockState> predicate = null;
            boolean negate = false;
            if (!mode.equals("change")) {
                String filter = word(input);
                if (filter.equals("entity")) {
                    input.skipWhitespace();
                    int start = input.getCursor();
                    new EntitySelectorParser(input, true).parse();
                    String vanilla = input.getString().substring(start, input.getCursor());
                    if (!vanilla.equals("@e") && !vanilla.startsWith("@e[")) throw new IllegalArgumentException("实体检查使用 @e 选择器。");
                    String bounds = "x=" + min.getX() + ",y=" + min.getY() + ",z=" + min.getZ() + ",dx="
                            + (max.getX()-min.getX()) + ",dy=" + (max.getY()-min.getY()) + ",dz=" + (max.getZ()-min.getZ());
                    String options = vanilla.equals("@e") ? "" : vanilla.substring(3, vanilla.length() - 1).strip();
                    selector = new EntitySelectorParser(new StringReader("@e[" + bounds
                            + (options.isEmpty() ? "" : "," + options) + "]"), true).parse();
                } else {
                    if (scope.equals("area")) throw new IllegalArgumentException("方块状态检查使用 block 单格范围。");
                    negate = filter.equals("not");
                    predicate = blockFilter(world, negate ? word(input) : filter);
                }
            } else if (scope.equals("area")) throw new IllegalArgumentException("change 使用 block 单格范围。");
            int window = mode.equals("once") ? 1 : positive(input);
            input.skipWhitespace();
            int interval = nextNumber(input) ? positive(input) : DEFAULT_INTERVAL;
            input.skipWhitespace();
            int hold = nextNumber(input) ? positive(input) : mode.equals("change") ? CHANGE_HOLD : DEFAULT_HOLD;
            input.skipWhitespace();
            Predicate<BlockState> from = null, to = null;
            if (input.canRead() && mode.equals("change")) {
                if (!word(input).equals("from")) throw new IllegalArgumentException("变化条件用 from <方块状态> to <方块状态>。");
                from = blockFilter(world, word(input));
                if (!word(input).equals("to")) throw new IllegalArgumentException("变化条件用 from <方块状态> to <方块状态>。");
                to = blockFilter(world, word(input));
            }
            input.skipWhitespace();
            if (input.canRead()) throw new IllegalArgumentException("检查点存在多余参数。");
            return new Watch(world, min, max, mode, selector, negate ? predicate.negate() : predicate, from, to, window, interval, hold);
        } catch (CommandSyntaxException error) {
            throw new IllegalArgumentException("检查点语法错误 " + error.getRawMessage().getString(), error);
        }
    }

    private static Predicate<BlockState> blockFilter(ServerLevel world, String filter) throws CommandSyntaxException {
        var spec = BlockStateParser.parseForTesting(world.registryAccess().lookupOrThrow(Registries.BLOCK), filter, false);
        return spec.map(
                block -> state -> state.is(block.blockState().getBlock()) && block.properties().entrySet().stream()
                        .allMatch(entry -> entry.getValue().equals(state.getValue(entry.getKey()))),
                tag -> state -> tag.tag().contains(state.getBlock().builtInRegistryHolder())
                        && WorldAccess.properties(state).entrySet().containsAll(tag.vagueProperties().entrySet()));
    }

    private static BlockPos position(StringReader input) throws CommandSyntaxException {
        input.skipWhitespace();
        int x = input.readInt();
        input.skipWhitespace();
        int y = input.readInt();
        input.skipWhitespace();
        return new BlockPos(x, y, input.readInt());
    }

    private static String word(StringReader input) {
        input.skipWhitespace();
        int start = input.getCursor();
        while (input.canRead() && !Character.isWhitespace(input.peek())) input.skip();
        if (input.getCursor() == start) throw new IllegalArgumentException("检查点缺少参数。");
        return input.getString().substring(start, input.getCursor());
    }

    private static int positive(StringReader input) throws CommandSyntaxException {
        input.skipWhitespace();
        int count = input.readInt();
        if (count < 1 || count > 72000) throw new IllegalArgumentException("时间应为 1 至 72000 游戏刻。");
        return count;
    }

    private static boolean nextNumber(StringReader input) {
        return input.canRead() && (Character.isDigit(input.peek()) || input.peek() == '-');
    }

    final class Watch {
        private final ServerLevel world;
        private final BlockPos min, max;
        private final String mode;
        private final EntitySelector selector;
        private final Predicate<BlockState> filter;
        private final Predicate<BlockState> from, to;
        private final int window, interval, hold;
        private final Map<UUID, Long> present = new HashMap<>();
        private long nextCheck, activeUntil, blockSince = -1, lastChange = -1;
        private long now;
        private boolean known;
        private int loadedChunks,totalChunks,readableEntityChunks;
        private BlockState previous;
        private Map<String, Object> evidence = Map.of();
        private Map<String, Object> pending = Map.of();

        private Watch(ServerLevel world, BlockPos min, BlockPos max, String mode, EntitySelector selector,
                      Predicate<BlockState> filter, Predicate<BlockState> from, Predicate<BlockState> to,
                      int window, int interval, int hold) {
            this.world = world;
            this.min = min;
            this.max = max;
            this.mode = mode;
            this.selector = selector;
            this.filter = filter;
            this.from = from;
            this.to = to;
            this.window = window;
            this.interval = interval;
            this.hold = hold;
        }

        void tick(long tick) {
            now = tick;
            boolean evaluate = tick >= nextCheck;
            if (evaluate) nextCheck = tick + interval;
            countCoverage();
            known = loadedChunks>0;
            if (!known) {
                previous = null;
                present.clear();
                pending = Map.of();
                blockSince = lastChange = -1;
                activeUntil = 0;
                return;
            }
            if (mode.equals("once") && !evaluate) return;
            if (selector != null) observeEntities(tick, evaluate);
            else observeBlock(tick, evaluate);
            if (evaluate && known && !pending.isEmpty()) {
                activate(tick, pending);
                pending = Map.of();
            }
        }

        private void countCoverage() {
            loadedChunks=0;
            totalChunks=0;
            readableEntityChunks=0;
            for (int x = min.getX() >> 4; x <= (max.getX() >> 4); x++) {
                for (int z = min.getZ() >> 4; z <= (max.getZ() >> 4); z++) {
                    totalChunks++;
                    if (world.getChunkSource().getChunkNow(x,z)==null) continue;
                    loadedChunks++;
                    if (selector!=null && world.areEntitiesLoaded(ChunkPos.pack(x,z))) readableEntityChunks++;
                }
            }
        }

        private void observeEntities(long tick, boolean evaluate) {
            try {
                var source = server.createCommandSourceStack().withLevel(world).withPosition(Vec3.atLowerCornerOf(min));
                var matches = selector.findEntities(source);
                var seen = new HashSet<UUID>();
                for (var entity : matches) {
                    var pos=entity.blockPosition();
                    if (pos.getX()<min.getX() || pos.getX()>max.getX() || pos.getY()<min.getY() || pos.getY()>max.getY()
                            || pos.getZ()<min.getZ() || pos.getZ()>max.getZ()
                            || world.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4)==null) continue;
                    var uuid = entity.getUUID();
                    seen.add(uuid);
                    long since = present.computeIfAbsent(uuid, key -> tick);
                    if (mode.equals("once") || tick - since + 1 >= window) {
                        pending = Map.of("entity", uuid.toString(), "type", net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
                                "continuousTicks", tick - since + 1, "observedTick", tick);
                    }
                }
                present.keySet().retainAll(seen);
            } catch (CommandSyntaxException error) {
                known = false;
                present.clear();
                pending = Map.of();
                activeUntil = 0;
            }
        }

        private void observeBlock(long tick, boolean evaluate) {
            var state = WorldAccess.state(world, min);
            if (state == null) {
                known = false;
                previous = null;
                blockSince = lastChange = -1;
                activeUntil = 0;
                return;
            }
            if (mode.equals("change")) {
                if (previous != null && previous != state && (from == null || from.test(previous) && to.test(state))) {
                    lastChange = tick;
                    evidence = Map.of("from", blockEvidence(previous), "to", blockEvidence(state), "changedTick", tick);
                }
                previous = state;
                if (evaluate && lastChange >= 0 && tick - lastChange < window) activate(tick, evidence);
            } else {
                boolean matches = filter.test(state);
                if (!matches) blockSince = -1;
                else if (blockSince < 0) blockSince = tick;
                if (matches && tick - blockSince + 1 >= window) pending = blockEvidence(state);
            }
        }

        private Map<String, Object> blockEvidence(BlockState state) {
            return Map.of("position", WorldAccess.coords(min), "block", WorldAccess.id(state), "properties", WorldAccess.properties(state));
        }

        private void activate(long tick, Map<String, Object> observation) {
            activeUntil = tick + hold;
            evidence = observation;
        }

        boolean active() { return known && now < activeUntil; }
        boolean known() { return known && loadedChunks==totalChunks && (selector==null || readableEntityChunks==totalChunks); }
        String state() { return active() ? "active" : known() ? "inactive" : "unknown"; }
        Map<String, Object> snapshot() {
            return Map.of("state",state(),"loadedChunks",loadedChunks,"totalChunks",totalChunks,
                    "readableEntityChunks",selector==null?loadedChunks:readableEntityChunks,
                    "remainingTicks", active() ? activeUntil - now : 0, "evidence", evidence);
        }
    }
}
