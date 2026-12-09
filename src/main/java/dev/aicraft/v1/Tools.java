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
        SurvivalSkills.register(this);
        RedstoneSkills.register(this);
        CraftWork.register(this);
        TravelWork.register(this);
        LocalDefense.register(this);
        register("world.survey", "测量指定 Y 层中与起点水平四邻连通、有碰撞形状的方块，含被覆盖的方块。pos 默认机器人实际支撑块，可选 block 或 #标签过滤，radius 1..48 默认16。返回面积、跨度、材质及覆盖标记。", "", "pos block radius",
                (body,args) -> {
                    var actor = body.player();
                    if (!args.has("pos") && !actor.onGround()) return Work.immediate(() -> Work.Receipt.blocked("NO_GROUNDED_ORIGIN"));
                    var pos = args.has("pos") ? position(args,"pos") : actor.getOnPos();
                    int radius = args.has("radius") ? integer(args.get("radius"),"radius",1,48) : 16;
                    return new SurfaceSurvey(actor.level(),pos,radius,args.has("block") ? blockFilter(selector(args,"block")) : state -> true);
                });
        register("body.status", "身体、实际支撑块、背包和装备", "", "",
                (body, args) -> Work.immediate(() -> Work.Receipt.verified(WorldAccess.body(body.player()))));
        register("world.block", "读取已加载方块的 ID、结构化 properties（方向、轴和其他原版状态）、工作站 processing（酿造进度、余燃料次数或熔炉燃烧与加工刻数）和库存。includeData=true 读取额外方块实体字段。双箱按单个方块实体读取。",
                "pos", "includeData", (body, args) -> {
                    var pos = position(args, "pos");
                    return Work.immediate(() -> Work.Receipt.verified(WorldAccess.block(body.player().level(), pos, args.has("includeData") && bool(args, "includeData"))));
                });
        register("world.entities","读取当前维度已加载的实体；center 可选且距机器人最多 96 格。返回 UUID、类型、位置、可见性及覆盖。radius 1..24，vertical 1..16。","","center type radius vertical visibleOnly",
                (body,args) -> {
                    String type=optionalId(args,"type");
                    if (type!=null && !BuiltInRegistries.ENTITY_TYPE.containsKey(Identifier.parse(type))) throw new IllegalArgumentException("UNKNOWN_ENTITY_TYPE");
                    int radius=args.has("radius")?integer(args.get("radius"),"radius",1,24):12;
                    int vertical=args.has("vertical")?integer(args.get("vertical"),"vertical",1,16):6;
                    boolean visible=args.has("visibleOnly") && bool(args,"visibleOnly");
                    BlockPos center=args.has("center")?position(args,"center"):null;
                    return Work.immediate(() -> center!=null && center.distSqr(body.player().blockPosition())>96*96
                            ? Work.Receipt.blocked("ENTITY_SEARCH_CENTER_OUT_OF_RANGE")
                            : Work.Receipt.verified(Perception.entities(body.player(),center,type,radius,vertical,visible)));
                });
        register("world.find", "搜索已加载区块。center=[x,y,z]，radius 1..40，vertical 1..16。block 可写方块 ID 或 #标签；group 可写上位词组（容器/存储容器/加工容器/箱子/木桶/漏斗/潜影盒/熔炉/工作台…），group 与 block 二选一；containers=true 可单独使用或与 block 并用。仅查容器时可用 item（物品 ID 或 #标签）和 components 对象筛选有货容器，未知库存另计。容器结果的 items 字段是该容器内的物品清单",
                "center radius vertical", "block containers item components group", Tools::scan);
        register("world.tally", "统计已加载区域内的容器与物资，只读、不打开容器。center=[x,y,z]，radius 1..40，vertical 1..16。group 指定上位词组（容器/存储容器/加工容器/箱子/木桶/漏斗/潜影盒/熔炉/工作台…），group 与 block 二选一；可按 item 和 components 只统计匹配物品。回执 itemTotals 覆盖全部匹配容器（itemTotalsScope 说明口径），另给 nonEmptyContainers 计数与 nonEmpty 列表（最多 48 个有货容器的位置与内容），group 回显解析结果",
                "center radius vertical", "group block item components containers", Tools::tally);
        register("world.goto", "前往 pos，mode=feet|near|top|touch。方块旁用 near，需可交互用 touch。步行受阻时主动检查可达换乘点。maxPearls（0..4）和 maxRockets（0..16）均默认0，可选 allowElytra。near 可用 radius 1..4、vertical 0..3。",
                "pos mode", "block radius vertical maxPearls maxRockets allowElytra", Tools::navigate);
        register("world.act", "前往并以生存玩家操作一个方块。pos=[x,y,z]，op=use|break|place。break 按原版生存逐格挖掘（消耗耐久、正常掉落，一次一个）。block 是预期方块 ID。place 还需 item 与 face（支撑块朝向目标的面），物品在双手或快捷栏。可选 facing 指定成品朝向，properties 对象可指定 axis、half 等原版属性。用原版规则试算，核对实际状态",
                "pos op", "face block item tool facing properties", Tools::act);
        register("inventory.inspect", "无参数时读取机器人背包和装备。传 pos 或 entity 时读取指定容器，会先走到可交互距离内。工作站同时返回槽位、方块状态和加工状态。",
                "", "pos entity", (body, args) -> {
                    if (args.size()==0) return Work.immediate(() -> Work.Receipt.verified(WorldAccess.body(body.player())));
                    var target = containerTarget(args);
                    return ContainerWork.inspect(body, target.position(), target.entity());
                });
        register("pack.portable_inventory", "查看常驻潜影盒和机器人自己的末影库存，分开列出背包绑定位置、内部槽位和物品。", "", "",
                (body,args) -> Work.immediate(() -> Work.Receipt.verified(PortableStorage.of(body.player().getInventory()).status(body.player(),true))));
        register("pack.portable_move", "在普通背包和本人的扩容库存之间按槽位移动。storage=shulker|ender，direction=store|withdraw，packSlot=0..35，slot=扩容槽 0..26，amount=1..64。",
                "storage direction packSlot slot amount", "", (body,args) -> {
                    var pocket = PortableStorage.Pocket.parse(string(args,"storage",16));
                    var direction = string(args,"direction",16);
                    if (!Set.of("store","withdraw").contains(direction)) throw new IllegalArgumentException("EXPECTED_STORE_OR_WITHDRAW");
                    int packSlot = integer(args.get("packSlot"),"packSlot",0,35);
                    int slot = integer(args.get("slot"),"slot",0,26);
                    int amount = integer(args.get("amount"),"amount",1,64);
                    return Work.immediate(() -> PortableStorage.of(body.player().getInventory()).move(body.player(),pocket,direction.equals("store"),packSlot,slot,amount));
                });
        register(TransferWork.TOOL, "在普通箱子、陷阱箱或木桶间定量搬运。from、to 为 [x,y,z]，可分别加 fromDimension、toDimension，缺省为机器人当前维度。主世界和下界可用已知门往返，末地支持同维度搬运。amount 为总数量（1..100000）。指定 item 或 components；作业核对交付，支持暂停和恢复。只有该搬运就是完整委托才传 finishGoal=true。",
                "from to amount", "fromDimension toDimension item components finishGoal", (body,args) -> { throw new IllegalArgumentException("TRANSFER_REQUIRES_TASK"); });
        register("inventory.take", "从容器取物品到背包。pos=[x,y,z] 或 entity=UUID。slot 可用工作站角色名（如 ingredient、fuel、bottle_0）；省略时按 item 和可选 components 自动挑来源槽；也可以是 {row,column}，合成器按 3x3、箱子按 9 列解释。背包自动找同物品且组件相同的可叠加槽，否则第一个可用空槽。amount 1..64，item 指定物品 ID",
                "amount", "pos entity slot item components", Tools::take);
        register("inventory.put", "把背包物品放进容器。pos=[x,y,z] 或 entity=UUID。slot 可用工作站角色名（如 ingredient、fuel、bottle_0）；省略时自动挑第一个可放位置（跳过合成器禁用槽）；也可以是 {row,column}。来源自动挑匹配 item 和可选 components 的背包槽。放进被禁用的合成器槽会返回 SLOT_DISABLED。amount 1..64，item 建议指定",
                "amount", "pos entity slot item components", Tools::put);
        register("inventory.move", "精确移动一个槽的指定数量。from/to 为零基槽、容器角色名或从一开始的 {row,column}（合成器 3x3、箱子 9 列、熔炉 3 槽一格），fromPack/toPack 布尔。背包快捷栏 0..8、主栏 9..35（行列按 9 列解释）。容器槽按 kind/roles 解释，双箱视为一个 54 槽容器。pos=[x,y,z] 或 entity=UUID。item 和 components 可核验来源",
                "from to fromPack toPack amount", "pos entity item components", Tools::move);
        register("inventory.wait_item", "只读等待已加载容器槽位中匹配 item 和 components 的物品达到 minCount（默认1）；item=minecraft:air 等待槽位为空。stableTicks 要求连续满足，requireChange=true 要先观察到槽内容变化。传 pos 或 entity、slot、item、timeoutTicks（1..12000）。",
                "slot item timeoutTicks", "pos entity components minCount stableTicks requireChange", (body, args) -> {
                    var target = containerTarget(args);
                    boolean empty = "minecraft:air".equals(optionalId(args,"item"));
                    if (empty && (args.has("components") || args.has("minCount"))) throw new IllegalArgumentException("EMPTY_SLOT_HAS_NO_COUNT_OR_COMPONENTS");
                    return ContainerWork.waitItem(body, target.position(), target.entity(), args.get("slot"),
                            empty ? "minecraft:air" : SurvivalSkills.item(args), components(args),ObservationWait.Settings.from(args),
                            args.has("minCount") ? integer(args.get("minCount"),"minCount",1,99) : 1);
                });
        register("inventory.wait_processing", "只读等待已加载的熔炉或酿造台字段达到条件。op=eq|gte|lte，field 例如 remainingBrewTicks、remainingFuelUses、remainingBurnTicks、cookProgressTicks。requireChange=true 要先观测字段变化，stableTicks 要求连续满足。产物用 inventory.wait_item 核验。",
                "pos field op value timeoutTicks","stableTicks requireChange",(body,args) ->
                        ContainerWork.waitProcessing(body,position(args,"pos"),string(args,"field",64),string(args,"op",8),
                                integer(args.get("value"),"value",0,Integer.MAX_VALUE),ObservationWait.Settings.from(args)));
        register("inventory.configure", "设置合成器各网格槽位的启用/禁用（只对合成器有效，其他容器返回 NOT_CONFIGURABLE）。slots 为 0..8 的整数数组，disabled=true 禁用、false 启用。pos=[x,y,z] 或 entity=UUID。会先走到可交互距离，回执给出每槽 before/after 与当前 disabledSlots",
                "slots disabled", "pos entity", Tools::configure);
        register("knowledge.lookup", "查名称/别名、&ID、#标签、@命名空间、%创造页签，或容器等上位词。kind 可指定 item、block、potion、entity_type 等。保留同名候选的 ID、英文名、限定名和组件，nextOffset 可续读",
                "query", "kind offset", (body, args) -> Work.immediate(() -> Work.Receipt.verified(lookup(
                        string(args, "query", 128), args.has("kind") ? string(args, "kind", 24) : null,
                        offset(args)))));
        register("knowledge.recipes", "查原版 Java 26.3 配方。output 为物品 ID 或中英文名称，type 可按类型筛选（如 minecraft:brewing），至少给一项。components 可限定产物，如 potion_contents 对象中的 potion ID。精确的可酿药水返回从水瓶出发的步骤。nextOffset 可分页",
                "", "output type components offset", (body, args) -> Work.immediate(() -> {
                    var output = args.has("output") ? string(args, "output", 128) : null;
                    var type = optionalId(args, "type");
                    if (output == null && type == null) throw new IllegalArgumentException("OUTPUT_OR_TYPE_REQUIRED");
                    var filter = args.has("components") ? SkillBook.object(args, "components") : null;
                    if (filter != null && filter.toString().length() > 1800) throw new IllegalArgumentException("COMPONENTS_TOO_LARGE");
                    return Work.Receipt.verified(knowledge.recipes(output, type, filter, offset(args)));
                }));
        register("knowledge.consult", "查阅一种玩法的机制或操作流程。query 填简短的主题词，返回最相关小节的正文、来源和备选条目。", "query", "language",
                (body, args) -> Work.immediate(() -> {
                    String language = args.has("language") ? string(args, "language", 2) : null;
                    if (language != null && !Set.of("zh","en").contains(language)) throw new IllegalArgumentException("EXPECTED_WIKI_LANGUAGE");
                    var result = WikiArchive.installed().consult(string(args,"query",128), language);
                    return result.containsKey("section") ? Work.Receipt.verified(result) : Work.Receipt.blocked("WIKI_LOOKUP_FAILED", result);
                }));
        register("knowledge.search", "搜索离线 Java 26.3 Minecraft Wiki。query 使用短玩法词、中文别名或英文名。language 可限制 zh 或 en。返回 page ID、命中小节 ID、摘要和来源",
                "query", "language limit", (body, args) -> Work.immediate(() -> {
                    var language = args.has("language") ? string(args, "language", 2) : null;
                    if (language != null && !Set.of("zh", "en").contains(language)) throw new IllegalArgumentException("EXPECTED_WIKI_LANGUAGE");
                    var limit = args.has("limit") ? integer(args.get("limit"), "limit", 1, 6) : 4;
                    return Work.Receipt.verified(WikiArchive.installed().search(string(args, "query", 128), language, limit));
                }));
        register("knowledge.read", "读取离线 Wiki。id 为搜索结果 ID，省略 section 时列目录，有 section 时读取一个小节。可按 nextOffset 续读，maxChars 默认 1400、上限 2200。结果注明版本、来源修订及许可",
                "id", "section offset maxChars", (body, args) -> Work.immediate(() ->
                        Work.Receipt.verified(WikiArchive.installed().read(string(args, "id", 96),
                                args.has("section") ? string(args, "section", 200) : null, offset(args),
                                args.has("maxChars") ? integer(args.get("maxChars"), "maxChars", 200, 2200) : 1400))));
    }

    void register(String id, String description, String required, String optional, BiFunction<RobotBody, JsonObject, Work> run) {
        var tool = new Tool(description, keys(required), keys(optional), run);
        if (builtins.putIfAbsent(id, tool) != null) throw new IllegalStateException("duplicate tool " + id);
    }

    private static Set<String> keys(String keys) { return keys.isEmpty() ? Set.of() : Set.of(keys.split(" ")); }

    Map<String, String> descriptions() {
        var result = new LinkedHashMap<String, String>();
        builtins.forEach((id, tool) -> result.put(id, tool.description));
        return result;
    }

    Map<String,String> signatures() {
        var result = new LinkedHashMap<String,String>();
        builtins.forEach((name,tool) -> result.put(name, String.join(" ",tool.required.stream().sorted().toList())));
        return result;
    }

    Map<String, Object> describe(String id) {
        var tool = builtins.get(id);
        if (tool == null) return null;
        String target = id.equals(TransferWork.TOOL) ? "Provide from/to positions and their respective dimensions when specified." :
                id.equals("inventory.inspect") ? "Omit both for own backpack. For a container provide pos or entity." :
                id.equals("inventory.wait_processing") ? "Provide the block position in the current dimension." :
                id.startsWith("inventory.") ? "For a container provide one of pos=[x,y,z] in the current dimension or entity=UUID." : "";
        var description = new LinkedHashMap<String,Object>();
        description.put("description",tool.description());
        description.put("required",tool.required().stream().sorted().toList());
        description.put("optional",tool.optional().stream().sorted().toList());
        description.put("targetRule",target);
        if (tool.required().contains("slot") || tool.optional().contains("slot") || id.equals("inventory.move"))
            description.put("slotAddressing","Bare index is zero-based. First slot by player order is {\"ordinal\":1}; row and column are one-based.");
        return description;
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
        var components = components(args);
        boolean filterComponents = components != null && !components.isEmpty();
        boolean containers = group != null ? group.containers() : args.has("containers") && bool(args, "containers");
        if (!containers && (block == null || item != null || filterComponents)) {
            throw new IllegalArgumentException("SPECIFY_BLOCK_OR_CONTAINERS; ITEM_REQUIRES_CONTAINERS");
        }
        if (tally && !containers) throw new IllegalArgumentException("TALLY_REQUIRES_CONTAINERS_OR_GROUP");
        Predicate<BlockState> blockFilter = group != null ? group.filter() : block == null ? state -> true : blockFilter(block);
        Predicate<ItemStack> itemFilter = item == null ? stack -> true : itemFilter(item);
        var actor = body.player();
        var world = actor.level();
        if (filterComponents) itemFilter = itemFilter.and(stack -> ItemFacts.matches(world, stack, components));
        int low = Math.max(center.getY() - vertical, world.getMinY());
        int high = Math.min(center.getY() + vertical, world.getMaxY());
        if (low > high) throw new IllegalArgumentException("HEIGHT_OUTSIDE_DIMENSION");
        var meta = group == null ? null : Vocabulary.describe(group);
        var scan = new WorldAccess.Scan(world, new BlockPos(center.getX() - radius, low, center.getZ() - radius),
                new BlockPos(center.getX() + radius, high, center.getZ() + radius), center, blockFilter, itemFilter,
                containers, item != null || filterComponents, tally, meta);
        return () -> actor.level() != world ? Work.Receipt.blocked("DIMENSION_CHANGED")
                : scan.tick() ? Work.Receipt.verified(scan.result()) : null;
    }

    private Object lookup(String query, String kind, int offset) {
        if (kind == null || kind.equals("group")) {
            try {
                var group = Vocabulary.resolve(query);
                var result = new LinkedHashMap<String, Object>(Vocabulary.describe(group));
                result.put("aliases", group.aliases());
                return result;
            } catch (IllegalArgumentException unknownGroup) {
                // Continue with the terminology index.
            }
        }
        return knowledge.lookup(query, kind, offset);
    }

    private static Work navigate(RobotBody body, JsonObject args) {
        var mode = mode(args);
        if (mode != Navigation.Mode.NEAR && (args.has("radius") || args.has("vertical"))) {
            throw new IllegalArgumentException("RADIUS_AND_VERTICAL_REQUIRE_NEAR");
        }
        int radius = args.has("radius") ? integer(args.get("radius"), "radius", 1, 4) : 1;
        int vertical = args.has("vertical") ? integer(args.get("vertical"), "vertical", 0, 3) : 1;
        return MixedNavigation.create(body,args,mode,optionalId(args,"block"),radius,vertical);
    }

    private record ContainerTarget(BlockPos position, UUID entity) {}

    private static ContainerTarget containerTarget(JsonObject args) {
        boolean hasPosition = args.has("pos"), hasEntity = args.has("entity");
        if (hasPosition && hasEntity) throw new IllegalArgumentException("POS_AND_ENTITY_BOTH_GIVEN");
        if (!hasPosition && !hasEntity) throw new IllegalArgumentException("SPECIFY_POS_OR_ENTITY: include pos=[x,y,z] or entity=UUID in args");
        if (hasPosition) return new ContainerTarget(position(args, "pos"), null);
        try {
            return new ContainerTarget(null, UUID.fromString(string(args, "entity", 64)));
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("INVALID_ENTITY_UUID");
        }
    }

    static JsonObject components(JsonObject args) {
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
            int slot = integer(element, "slots[]", 0, 8);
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
        var desired = placementProperties(args);
        if (!op.equals("place") && (args.has("facing") || args.has("properties"))) {
            throw new IllegalArgumentException("ORIENTATION_REQUIRES_PLACE");
        }
        if ("break".equals(op)) return new BreakWork(body, List.of(pos), optionalId(args, "tool"), optionalId(args, "block"));
        var action = switch (op) {
            case "use" -> BlockWork.Operation.USE;
            case "place" -> BlockWork.Operation.PLACE;
            default -> throw new IllegalArgumentException("EXPECTED_USE_BREAK_PLACE");
        };
        if (action == BlockWork.Operation.PLACE && (item == null || face == null)) throw new IllegalArgumentException("PLACE_REQUIRES_FACE_AND_ITEM");
        return new BlockWork(body, pos, action, face, optionalId(args, "block"), item, desired);
    }

    static Map<String,String> placementProperties(JsonObject args) {
        var desired = new LinkedHashMap<String, String>();
        if (args.has("properties")) {
            var properties = SkillBook.object(args, "properties");
            if (properties.size() > 12) throw new IllegalArgumentException("TOO_MANY_PLACEMENT_PROPERTIES");
            for (var entry : properties.entrySet()) {
                if (!entry.getKey().matches("[a-z0-9_]{1,40}") || !entry.getValue().isJsonPrimitive()
                        || !entry.getValue().getAsString().matches("[a-z0-9_-]{1,40}")) {
                    throw new IllegalArgumentException("INVALID_PLACEMENT_PROPERTY " + entry.getKey());
                }
                desired.put(entry.getKey(), entry.getValue().getAsString());
            }
        }
        if (args.has("facing")) {
            String facing = string(args, "facing", 8);
            if (Direction.byName(facing) == null || desired.containsKey("facing") && !desired.get("facing").equals(facing))
                throw new IllegalArgumentException("INVALID_PLACEMENT_FACING");
            desired.put("facing", facing);
        }
        return desired;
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

    private static int offset(JsonObject args) {
        return args.has("offset") ? integer(args.get("offset"), "offset", 0, 500_000) : 0;
    }

    static BlockPos position(JsonObject object, String key) {
        var value = object.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 3) throw new IllegalArgumentException("EXPECTED_POSITION " + key);
        var pos = value.getAsJsonArray();
        return new BlockPos(integer(pos.get(0), key + ".x", -29_999_900, 29_999_900),
                integer(pos.get(1), key + ".y", -2048, 2047), integer(pos.get(2), key + ".z", -29_999_900, 29_999_900));
    }
}
