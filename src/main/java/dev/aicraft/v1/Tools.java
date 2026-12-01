package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

final class Tools {
    record Tool(String description, Set<String> required, Set<String> optional, BiFunction<RobotBody, JsonObject, Work> run) {}
    private final Map<String, Tool> builtins = new LinkedHashMap<>();
    final Knowledge knowledge = new Knowledge();

    Tools() {
        register("body.status", "身体、实际支撑块、背包和装备", "", "",
                (body, args) -> Work.immediate(() -> Work.Receipt.verified(WorldAccess.body(body.player()))));
        register("world.block", "已加载位置事实和方块实体库存。pos=[x,y,z]。双箱按单个方块实体读",
                "pos", "", (body, args) -> {
                    var pos = position(args, "pos");
                    return Work.immediate(() -> Work.Receipt.verified(WorldAccess.block(body.player().level(), pos)));
                });
        register("world.find", "搜索已加载区块。center=[x,y,z]，radius 1..40，vertical 1..16。block 可写方块 ID 或 #标签；group 可写上位词组（容器/存储容器/加工容器/箱子/木桶/漏斗/潜影盒/熔炉/工作台…），group 与 block 二选一；containers=true 可单独使用或与 block 并用。仅查容器时可用 item（物品 ID 或 #标签）筛选有货容器，未知库存另计。容器结果的 items 字段是该容器内的物品清单",
                "center radius vertical", "block containers item group", Tools::scan);
        register("world.tally", "统计已加载区域内的容器与物资，只读、不打开容器。center=[x,y,z]，radius 1..40，vertical 1..16。group 指定上位词组（容器/存储容器/加工容器/箱子/木桶/漏斗/潜影盒/熔炉/工作台…），group 与 block 二选一；给了 item 只统计匹配物品。回执 itemTotals 覆盖全部匹配容器（itemTotalsScope 说明口径），另给 nonEmptyContainers 计数与 nonEmpty 列表（最多 48 个有货容器的位置与内容），group 回显解析结果",
                "center radius vertical", "group block item", Tools::tally);
        register("world.goto", "Baritone 行走。pos=[x,y,z]，mode=feet|near|top|touch。near 是侧向邻近落脚，radius 1..4 默认 1，vertical 0..3 默认 1。近旁、顶部或触及可用 block 校验目标方块 ID",
                "pos mode", "block radius vertical", Tools::navigate);
        register("world.act", "前往并以生存玩家操作一个方块。pos=[x,y,z]，op=use|break|place。break 按原版生存逐格挖掘（消耗耐久、正常掉落，一次一个）。block 是预期方块 ID。place 还需 item 与 face（支撑块朝向目标的面），物品在双手或快捷栏",
                "pos op", "face block item tool", Tools::act);
        register("inventory.inspect", "读取任意容器，不开菜单：箱子/陷阱箱（含双箱）/木桶/潜影盒/漏斗/发射器/投掷器/合成器/熔炉/高炉/烟熏炉/酿造台/唱片机/营火/装饰罐/雕纹书架，以及箱子矿车、箱子船。pos=[x,y,z] 或 entity=实体 UUID（二选一），会先走到可交互距离内。返回 slotCount、emptySlots、totals、occupied（每槽 slot 与物品）与 kind、roles（熔炉 input/fuel/output，酿造台 bottle_0..2/ingredient/fuel，合成器 grid/disabled 并另给 disabledSlots）",
                "", "pos entity", (body, args) -> {
                    var target = containerTarget(args);
                    return ContainerWork.inspect(body, target.position(), target.entity());
                });
        register("inventory.take", "从容器取物品到背包。pos=[x,y,z] 或 entity=UUID。slot 省略时自动挑第一个匹配 item 的容器槽（跳过合成器禁用槽）；也可以是 {row,column}，合成器按 3x3、箱子按 9 列解释。背包自动找同物品可叠加槽，否则第一个空槽。amount 1..64，item 指定物品 ID",
                "amount", "pos entity slot item components", Tools::take);
        register("inventory.put", "把背包物品放进容器。pos=[x,y,z] 或 entity=UUID。slot 省略时自动挑第一个可放位置（跳过合成器禁用槽）；也可以是 {row,column}。来源自动挑匹配 item 的背包槽。放进被禁用的合成器槽会返回 SLOT_DISABLED。amount 1..64，item 建议指定",
                "amount", "pos entity slot item components", Tools::put);
        register("inventory.move", "精确移动一个槽的指定数量。from/to 为零基槽或从一开始的 {row,column}（合成器 3x3、箱子 9 列、熔炉 3 槽一格），fromPack/toPack 布尔。背包快捷栏 0..8、主栏 9..35（行列按 9 列解释）。容器槽按 kind/roles 解释，双箱视为一个 54 槽容器。pos=[x,y,z] 或 entity=UUID。item 和 components 可核验来源",
                "from to fromPack toPack amount", "pos entity item components", Tools::move);
        register("inventory.configure", "设置合成器各网格槽位的启用/禁用（只对合成器有效，其他容器返回 NOT_CONFIGURABLE）。slots 为 0..8 的整数数组，disabled=true 禁用、false 启用。pos=[x,y,z] 或 entity=UUID。会先走到可交互距离，回执给出每槽 before/after 与当前 disabledSlots",
                "slots disabled", "pos entity", Tools::configure);
        register("knowledge.lookup", "查 Minecraft 术语。query 为名称/别名、&ID、#标签、@命名空间或 %创造页签名称；也可查上位词组（容器/存储容器/加工容器/箱子/木桶/漏斗/潜影盒/熔炉/工作台…）得到展开后的方块集合。kind 可指定 item、block、block_tag、item_tag、entity_type 等。%只查界面页签含义",
                "query", "kind", (body, args) -> Work.immediate(() -> Work.Receipt.verified(lookup(
                        string(args, "query", 128), args.has("kind") ? string(args, "kind", 24) : null))));
        register("knowledge.recipes", "查指定物品输出 ID 的内置原版 26.3 配方定义。结果为版本资料，可用于查工作站和原料，不表示现场或模组配方，也不会执行合成",
                "output", "", (body, args) -> Work.immediate(() -> Work.Receipt.verified(knowledge.recipes(
                        optionalId(args, "output")))));
    }

    private void register(String id, String description, String required, String optional, BiFunction<RobotBody, JsonObject, Work> run) {
        var tool = new Tool(description, keys(required), keys(optional), run);
        if (builtins.putIfAbsent(id, tool) != null) throw new IllegalStateException("duplicate tool " + id);
    }

    private static Set<String> keys(String keys) { return keys.isEmpty() ? Set.of() : Set.of(keys.split(" ")); }

    Map<String, String> descriptions() {
        var result = new LinkedHashMap<String, String>();
        builtins.forEach((id, tool) -> result.put(id, tool.description));
        return result;
    }

    boolean has(String id) { return builtins.containsKey(id); }

    void validateShape(String id, Set<String> fields) {
        var tool = builtins.get(id);
        if (tool == null) throw new IllegalArgumentException("UNKNOWN_TOOL " + id);
        for (String field : tool.required) if (!fields.contains(field)) throw new IllegalArgumentException("MISSING " + field);
        for (String field : fields) {
            if (!tool.required.contains(field) && !tool.optional.contains(field)) throw new IllegalArgumentException("UNKNOWN_FIELD " + field);
        }
    }

    Work create(RobotBody body, String id, JsonObject args) {
        validateShape(id, args.keySet());
        return builtins.get(id).run.apply(body, args);
    }

    private static Work scan(RobotBody body, JsonObject args) { return scan(body, args, false); }

    private static Work tally(RobotBody body, JsonObject args) { return scan(body, args, true); }

    private static Work scan(RobotBody body, JsonObject args, boolean tally) {
        var center = position(args, "center");
        int radius = integer(args.get("radius"), "radius", 1, 40);
        int vertical = integer(args.get("vertical"), "vertical", 1, 16);
        var group = args.has("group") ? Vocabulary.resolve(string(args, "group", 32)) : null;
        if (group != null && args.has("block")) throw new IllegalArgumentException("GROUP_AND_BLOCK_BOTH_GIVEN");
        String block = group == null && args.has("block") ? selector(args, "block") : null;
        String item = args.has("item") ? selector(args, "item") : null;
        boolean containers = group != null ? group.containers() : args.has("containers") && bool(args, "containers");
        if (!containers && (block == null || item != null)) throw new IllegalArgumentException("SPECIFY_BLOCK_OR_CONTAINERS; ITEM_REQUIRES_CONTAINERS");
        if (tally && !containers) throw new IllegalArgumentException("TALLY_REQUIRES_CONTAINERS_OR_GROUP");
        Predicate<BlockState> blockFilter = group != null ? group.filter() : block == null ? state -> true : blockFilter(block);
        Predicate<ItemStack> itemFilter = item == null ? stack -> true : itemFilter(item);
        var actor = body.player();
        var world = actor.level();
        int low = Math.max(center.getY() - vertical, world.getMinY());
        int high = Math.min(center.getY() + vertical, world.getMaxY());
        if (low > high) throw new IllegalArgumentException("HEIGHT_OUTSIDE_DIMENSION");
        var meta = group == null ? null : Vocabulary.describe(group);
        var scan = new WorldAccess.Scan(world, new BlockPos(center.getX() - radius, low, center.getZ() - radius),
                new BlockPos(center.getX() + radius, high, center.getZ() + radius), center, blockFilter, itemFilter,
                containers, item != null, tally, meta);
        return () -> actor.level() != world ? Work.Receipt.blocked("DIMENSION_CHANGED")
                : scan.tick() ? Work.Receipt.verified(scan.result()) : null;
    }

    private Object lookup(String query, String kind) {
        try {
            var group = Vocabulary.resolve(query);
            var result = new LinkedHashMap<String, Object>(Vocabulary.describe(group));
            result.put("aliases", group.aliases());
            return result;
        } catch (IllegalArgumentException unknownGroup) {
            return knowledge.lookup(query, kind);
        }
    }

    private static Work navigate(RobotBody body, JsonObject args) {
        var mode = mode(args);
        if (mode != Navigation.Mode.NEAR && (args.has("radius") || args.has("vertical"))) {
            throw new IllegalArgumentException("RADIUS_AND_VERTICAL_REQUIRE_NEAR");
        }
        int radius = args.has("radius") ? integer(args.get("radius"), "radius", 1, 4) : 1;
        int vertical = args.has("vertical") ? integer(args.get("vertical"), "vertical", 0, 3) : 1;
        return new Navigation(body, position(args, "pos"), mode, optionalId(args, "block"), null, radius, vertical);
    }

    private record ContainerTarget(BlockPos position, UUID entity) {}

    private static ContainerTarget containerTarget(JsonObject args) {
        boolean hasPosition = args.has("pos"), hasEntity = args.has("entity");
        if (hasPosition && hasEntity) throw new IllegalArgumentException("POS_AND_ENTITY_BOTH_GIVEN");
        if (!hasPosition && !hasEntity) throw new IllegalArgumentException("SPECIFY_POS_OR_ENTITY");
        if (hasPosition) return new ContainerTarget(position(args, "pos"), null);
        try {
            return new ContainerTarget(null, UUID.fromString(string(args, "entity", 64)));
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("INVALID_ENTITY_UUID");
        }
    }

    private static JsonObject components(JsonObject args) {
        if (!args.has("components")) return null;
        JsonObject components = SkillBook.object(args, "components");
        ItemFacts.checkFields(components);
        return components;
    }

    private static Work move(RobotBody body, JsonObject args) {
        boolean from = bool(args, "fromPack"), to = bool(args, "toPack");
        var target = containerTarget(args);
        return ContainerWork.move(body, target.position(), target.entity(),
                new ContainerWork.Move(from, args.get("from"), to, args.get("to"),
                        integer(args.get("amount"), "amount", 1, 64),
                        optionalId(args, "item"), components(args)));
    }

    private static Work take(RobotBody body, JsonObject args) {
        var target = containerTarget(args);
        return ContainerWork.take(body, target.position(), target.entity(), args.get("slot"),
                integer(args.get("amount"), "amount", 1, 64), optionalId(args, "item"), components(args));
    }

    private static Work put(RobotBody body, JsonObject args) {
        var target = containerTarget(args);
        return ContainerWork.put(body, target.position(), target.entity(), args.get("slot"),
                integer(args.get("amount"), "amount", 1, 64), optionalId(args, "item"), components(args));
    }

    private static Work configure(RobotBody body, JsonObject args) {
        var target = containerTarget(args);
        var array = args.get("slots");
        if (array == null || !array.isJsonArray() || array.getAsJsonArray().isEmpty()) {
            throw new IllegalArgumentException("MISSING slots (non-empty array of 0..8)");
        }
        var slots = new java.util.LinkedHashSet<Integer>();
        for (var element : array.getAsJsonArray()) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("EXPECTED_NUMBER slots[]");
            int slot = element.getAsInt();
            if (slot < 0 || slot > 8) throw new IllegalArgumentException("SLOT_OUT_OF_RANGE slots[] " + slot);
            slots.add(slot);
        }
        var ordered = new int[slots.size()];
        int index = 0;
        for (int slot : slots) ordered[index++] = slot;
        return ContainerWork.configure(body, target.position(), target.entity(), ordered, bool(args, "disabled"));
    }

    private static Work act(RobotBody body, JsonObject args) {
        var op = string(args, "op", 8);
        Direction face = args.has("face") ? Direction.byName(string(args, "face", 8)) : null;
        String item = optionalId(args, "item");
        if (face == null && args.has("face")) throw new IllegalArgumentException("INVALID_FACE");
        if (item != null && !BuiltInRegistries.ITEM.containsKey(Identifier.parse(item))) throw new IllegalArgumentException("UNKNOWN_ITEM");
        var pos = position(args, "pos");
        if ("break".equals(op)) return new BreakWork(body, List.of(pos), optionalId(args, "tool"), optionalId(args, "block"));
        var action = switch (op) {
            case "use" -> BlockWork.Operation.USE;
            case "place" -> BlockWork.Operation.PLACE;
            default -> throw new IllegalArgumentException("EXPECTED_USE_BREAK_PLACE");
        };
        if (action == BlockWork.Operation.PLACE && (item == null || face == null)) throw new IllegalArgumentException("PLACE_REQUIRES_FACE_AND_ITEM");
        return new BlockWork(body, pos, action, face, optionalId(args, "block"), item);
    }

    private static Navigation.Mode mode(JsonObject args) {
        try { return Navigation.mode(string(args, "mode", 12)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("MODE_EXPECTED_FEET_NEAR_TOP_TOUCH"); }
    }

    private static String selector(JsonObject args, String key) {
        String text = string(args, key, 128);
        boolean tag = text.startsWith("#");
        var id = Identifier.tryParse(tag || text.startsWith("&") ? text.substring(1) : text);
        if (id == null) throw new IllegalArgumentException("INVALID_ID_OR_TAG " + key);
        return (tag ? "#" : "") + id;
    }

    private static Predicate<BlockState> blockFilter(String value) {
        if (value.startsWith("#")) {
            var tag = TagKey.create(BuiltInRegistries.BLOCK.key(), Identifier.parse(value.substring(1)));
            if (BuiltInRegistries.BLOCK.get(tag).isEmpty()) throw new IllegalArgumentException("UNKNOWN_BLOCK_TAG " + value);
            return state -> state.is(tag);
        }
        var id = Identifier.parse(value);
        if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("UNKNOWN_BLOCK " + value);
        var block = BuiltInRegistries.BLOCK.getValue(id);
        return state -> state.is(block);
    }

    private static Predicate<ItemStack> itemFilter(String value) {
        if (value.startsWith("#")) {
            var tag = TagKey.create(BuiltInRegistries.ITEM.key(), Identifier.parse(value.substring(1)));
            if (BuiltInRegistries.ITEM.get(tag).isEmpty()) throw new IllegalArgumentException("UNKNOWN_ITEM_TAG " + value);
            return stack -> stack.is(tag);
        }
        var id = Identifier.parse(value);
        if (!BuiltInRegistries.ITEM.containsKey(id)) throw new IllegalArgumentException("UNKNOWN_ITEM " + value);
        var item = BuiltInRegistries.ITEM.getValue(id);
        return stack -> stack.is(item);
    }

    static String string(JsonObject object, String key, int max) {
        var value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("EXPECTED_STRING " + key);
        String text = value.getAsString().strip();
        if (text.isEmpty() || text.length() > max) throw new IllegalArgumentException("STRING_LENGTH " + key);
        return text;
    }

    static String optionalId(JsonObject args, String key) {
        if (!args.has(key)) return null;
        var id = Identifier.tryParse(string(args, key, 128));
        if (id == null) throw new IllegalArgumentException("INVALID_ID " + key);
        return id.toString();
    }

    static boolean bool(JsonObject args, String key) {
        var value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("EXPECTED_BOOLEAN " + key);
        return value.getAsBoolean();
    }

    static int integer(JsonElement value, String key, int min, int max) {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int n = value.getAsBigDecimal().intValueExact();
                if (n >= min && n <= max) return n;
            } catch (ArithmeticException ignored) {}
        }
        throw new IllegalArgumentException("EXPECTED_INTEGER " + key + " [" + min + "," + max + "]");
    }

    static BlockPos position(JsonObject object, String key) {
        var value = object.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 3) throw new IllegalArgumentException("EXPECTED_POSITION " + key);
        var pos = value.getAsJsonArray();
        return new BlockPos(integer(pos.get(0), key + ".x", -29_999_900, 29_999_900),
                integer(pos.get(1), key + ".y", -2048, 2047), integer(pos.get(2), key + ".z", -29_999_900, 29_999_900));
    }
}
