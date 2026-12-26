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
    record PromptTool(String summary, List<String> required,List<String> anyOf) {
        PromptTool(String summary,List<String> required) { this(summary,required,null); }
    }
    private static List<String> alternatives(String id) {
        return switch (id) {
            case "knowledge.recipes" -> List.of("output","type");
            case "craft.execute" -> List.of("output","targets");
            case "world.interact","inventory.put","inventory.take","inventory.move" -> List.of("pos","entity");
            default -> null;
        };
    }
    private final Map<String, Tool> builtins = new LinkedHashMap<>();
    final Knowledge knowledge = new Knowledge();

    Tools() {
        SurvivalSkills.register(this);
        RedstoneSkills.register(this);
        CraftWork.register(this);
        TravelWork.register(this);
        LocalDefense.register(this);
        // Only Partner may issue the live, single-use authorization. Nested skills cannot replay it.
        register(EmergencyInput.TOOL,EmergencyInput.HELP,"op reason","ticks forward strafe jump sneak sprint look pos face",
                (body,args)->Work.immediate(()->Work.Receipt.blocked("DIRECT_EMERGENCY_ONLY")));
        register("world.survey", "测量指定 Y 层中与起点水平四邻连通、有碰撞形状的方块，含被覆盖的方块。pos 默认机器人实际支撑块，可选 block 或 #标签过滤，radius 1..48 默认16。返回面积、跨度、材质及覆盖标记。", "", "pos block radius",
                (body,args) -> {
                    var actor = body.player();
                    if (!args.has("pos") && !actor.onGround()) return Work.immediate(() -> Work.Receipt.blocked("NO_GROUNDED_ORIGIN"));
                    var pos = args.has("pos") ? position(args,"pos") : actor.getOnPos();
                    int radius = args.has("radius") ? integer(args.get("radius"),"radius",1,48) : 16;
                    return new SurfaceSurvey(actor.level(),pos,radius,args.has("block") ? blockFilter(selector(args,"block")) : state -> true);
                });
        register("body.status", "身体、实际支撑块、地表或洞穴环境、背包和装备", "", "",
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
        register("world.find", "按方块 ID、标签或容器条件搜索已加载区块，包含被遮挡方块，单查熔岩源时优先可取点，access 为直接可取 DIRECT、候选站位 POSSIBLE_STANCE、未确认或近期失败。limit 限制返回结果数（1..48）。block 为方块 ID、#标签或最多12项的数组，也可用 group 或 containers=true。center 默认脚位。radius 整数1..40，默认24。vertical 整数1..32 或相对 center 的 {min,max}（-32..32），默认16。item 和 components 只筛容器库存。结果 min/max 是实际覆盖边界。可传 properties 属性映射或 fluidSource 布尔筛选。返回方块属性，发现不代表持有",
                "", "center radius vertical block containers item components group limit properties fluidSource", Tools::scan);
        register("world.locate_biome", "找指定群系样点，未加载处由原版生成器预测，样点用于选区。biomes 为 1..16 个 ID。center 默认脚位，radius 32..6400 默认2048，step 16..128 默认32，minY/maxY 限定采样高度。limit 1..6 默认3，spacing 是候选间距，exclude 为已搜区坐标数组。候选 pos 是群系样点，不能直接当作站位。",
                "biomes", "center radius step minY maxY limit spacing exclude", BiomeLocate::new);
        register(ResourceGoal.TOOL,"按背包最终数量自动搜矿、掘进、拾取。item 为期望掉落物，target 1..256 为最终总数（已有3补至10填10），自动合并深层矿。主世界常见矿物按矿种选择默认高度，其余默认中心 -48..+24，可指定 minY/maxY，半径2区块。",
                "item target","center minY maxY chunkRadius maxDig",(body,a)->new Prospecting(body,ResourceGoal.expand(body.player(),a),new JsonObject(),null,null,()->{}));
        register("mine.prospect", "任务内自动前往 center 的 XZ 区域，按实际地形落脚后分批搜采。minY 和 maxY 都包含在搜索范围内，可覆盖整个维度的建造高度。采矿物本体用精准采集，普通掉落指定 drop，amount 1..256，小型垂滴叶用剪刀，大型垂滴叶可采茎，树叶用剪刀或精准采集。amount 是剩余数量。chunkRadius 0..8 默认4，maxChunks 1..24 默认12，maxDig 0..3000 默认3000。直接调用可用 approach 和 nextCursor 继续。",
                "center block minY maxY amount", "chunkRadius cursor maxChunks maxDig drop", Prospecting::new);
        register("world.tally", "统计已加载容器库存，itemTotals 覆盖全部匹配容器。范围参数同 world.find。block 或 group 可限定容器类型，containers=true 查任意容器；item 和 components 筛物资",
                "", "center radius vertical group block item components containers", Tools::tally);
        register("world.collect", "拾取附近已加载的掉落物。够不着时换安全脚位，必要时在掉落点附近开路或用背包方块垫脚。item 是物品 ID，count 为最低件数（默认1），radius 默认12、最大24，回执 collected 是实际拾取数。",
                "item", "count radius", GroundCollection::new);
        register("world.lava_survey","只读。pos 默认脚位，64格内已加载池面周围水平8、上下4格，采样真实取液射线与干岸、蒸发限制。toward 可选行进目标，dryWaypoint 是沿干地接近的候选脚位。shortCrossings 从当前脚位计算，非自动施工。","","pos toward",LavaSurvey::new);
        register("world.goto", "在当前维度到指定脚位、靠近方块或走到交互距离。pos 指定位置，mode=feet|near|top|touch。dryOnly=true 仅限 feet 干岸步行，无飞行、挖掘或搭桥。步行受阻时主动检查可达换乘点。maxPearls（0..4）默认0，默认按需使用随身烟花，可用 maxRockets 或 allowElytra 限制。near 可用 radius 1..4、vertical 0..3。",
                "pos mode", "block radius vertical maxPearls maxRockets allowElytra dryOnly", Tools::navigate);
        register("world.descend","从高处下降到已验证的较低落点。优先步行。allowBreak 允许受控开挖一格天然支撑，maxDamage 为可接受伤害上限0..10，默认0。每次落地后复评。","","allowBreak maxDamage",ControlledDescent::new);
        register("world.excavate","按安全楼梯连续掘进至指定高度。pos 为目标脚位，radius 为允许的水平偏差 0–48，默认 16，maxDig 默认 384。可选 bucketSource=[x,y,z] 指定要接近的水或熔岩源，需有空桶，取液脚位允许上下1格，终点必须能直接瞄准该源，不自动装桶。alternateSources=true允许失败后改用同池近邻熔岩源，按回执bucketSource取液。仅在允许采挖天然地形时使用。",
                "pos","radius maxDig bucketSource alternateSources",SafeExcavation::tunnel);
        register("world.cast_obsidian","pos 为生成格，需两层干燥不燃围挡和实底，备水桶及熔岩桶（已有熔岩源可省）。获准建模具时 prepareShell=true 可在干燥空模或已有源的安全实底周围用普通圆石补空气缺口，最多9格，不拆不排水。核实成块并回收水，生成不代表入包。","pos","prepareShell",ObsidianCast::start);
        register("world.act", "前往并以生存玩家操作一个方块。pos=[x,y,z]，op=use|break|place。break 自动从背包选择符合掉落条件的工具，可用 tool 指定物品 ID，toolMode=auto|held|silk_touch|fortune。block 是预期方块 ID。place 以 item 与 face 指定材料和支撑面，可从主背包补货。facing 指定朝向，properties 可指定 axis、half 等原版属性。核对实际结果",
                "pos op", "face block item tool toolMode facing properties temporary", Tools::act);
        register("inventory.inspect", "查看指定容器槽位，省略目标时查看自己的背包和装备。传 pos 或 entity 时会先走到可交互距离内。工作站同时返回方块状态和加工状态。",
                "", "pos entity", (body, args) -> {
                    if (args.size()==0) return Work.immediate(() -> Work.Receipt.verified(WorldAccess.body(body.player())));
                    var target = containerTarget(args);
                    return ContainerWork.inspect(body, target.position(), target.entity());
                });
        register("pack.portable_inventory", "查看常驻潜影盒和机器人自己的末影库存，分开列出背包绑定位置、内部槽位和物品。", "", "",
                (body,args) -> Work.immediate(() -> Work.Receipt.verified(PortableStorage.of(body.player().getInventory()).status(body.player(),true))));
        register("pack.portable_move", "在普通背包和本人的扩容库存之间按槽位移动。storage=shulker|ender，direction=store|withdraw，取出时可省略 packSlot 自动选空位或同组件堆。指定 item 可省略 slot 自动匹配单堆普通物品。packSlot=0..35，slot=扩容槽 0..26，amount=1..64。",
                "storage direction amount", "packSlot slot item", (body,args) -> {
                    var pocket = PortableStorage.Pocket.parse(string(args,"storage",16));
                    var direction = string(args,"direction",16);
                    if (!Set.of("store","withdraw").contains(direction)) throw new IllegalArgumentException("EXPECTED_STORE_OR_WITHDRAW");
                    int packSlot = direction.equals("withdraw")&&!args.has("packSlot")?-1:integer(args.get("packSlot"),"packSlot",0,35);
                    int slot = direction.equals("withdraw")&&args.has("item")&&!args.has("slot")?-1:integer(args.get("slot"),"slot",0,26);
                    int amount = integer(args.get("amount"),"amount",1,64);
                    return Work.immediate(() -> PortableStorage.of(body.player().getInventory()).move(body.player(),pocket,direction.equals("store"),packSlot,slot,amount,body.cargoSlot(),args.has("item")?ProjectDesk.itemId(string(args,"item",128)):null));
                });
        register(TransferWork.TOOL, "在普通箱子、陷阱箱或木桶间定量搬运。from、to 为 [x,y,z]，可分别加 fromDimension、toDimension，缺省为机器人当前维度。主世界和下界可用已知门往返，末地支持同维度搬运。amount 为总数量（1..100000）。指定 item 或 components；作业核对交付，支持暂停和恢复。只有该搬运就是完整委托才传 finishGoal=true。",
                "from to amount", "fromDimension toDimension item components finishGoal", (body,args) -> { throw new IllegalArgumentException("TRANSFER_REQUIRES_TASK"); });
        register("inventory.take", "从容器取物品到背包。pos=[x,y,z] 或 entity=UUID。slot 可用工作站角色名（如 ingredient、fuel、bottle_0）；省略时按 item 和可选 components 自动挑来源槽；也可以是 {row,column}，合成器按 3x3、箱子按 9 列解释。背包自动找同物品且组件相同的可叠加槽，否则第一个可用空槽。amount 1..100000，自动跨槽，item 指定物品 ID",
                "amount", "pos entity slot item components", Tools::take);
        register("inventory.put", "把背包物品放进容器。purpose=stash 限普通箱、木桶或潜影盒。熔炉输入按当前配方检查。pos=[x,y,z] 或 entity=UUID。slot 可用工作站角色名（如 ingredient、fuel、bottle_0）；省略时自动挑第一个可放位置（跳过合成器禁用槽）；也可以是 {row,column}。来源自动挑匹配 item 和可选 components 的背包槽。放进被禁用的合成器槽会返回 SLOT_DISABLED。amount 1..100000，自动跨槽，item 建议指定",
                "amount", "pos entity slot item components purpose", Tools::put);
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
        register("knowledge.recipes", "查配方，需 output 物品名或 type 配方类型。output 为物品 ID 或中英文名称，type 可按类型筛选（如 minecraft:brewing），至少给一项。components 可限定产物，如 potion_contents 对象中的 potion ID。精确的可酿药水返回从水瓶出发的步骤。nextOffset 可分页",
                "", "output type components offset", (body, args) -> {
                    var output = args.has("output") ? string(args, "output", 128) : null;
                    var type = optionalId(args, "type");
                    if (output == null && type == null) throw new IllegalArgumentException("OUTPUT_OR_TYPE_REQUIRED");
                    var filter = args.has("components") ? SkillBook.object(args, "components") : null;
                    if (filter != null && filter.toString().length() > 1800) throw new IllegalArgumentException("COMPONENTS_TOO_LARGE");
                    int start=offset(args);
                    return Work.immediate(() -> {
                        try { return Work.Receipt.verified(knowledge.recipes(output,type,filter,start)); }
                        catch (IllegalArgumentException invalid) {
                            return Work.Receipt.blocked("INVALID_RECIPE_QUERY",Map.of("reason",String.valueOf(invalid.getMessage())));
                        }
                    });
                });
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
        register("knowledge.read", "按页面 ID 查看离线 Wiki 目录或指定小节。id 为搜索结果 ID，省略 section 时列目录，有 section 时读取一个小节。可按 nextOffset 续读，maxChars 默认 1400、上限 2200。结果注明版本、来源修订及许可",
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

    Map<String,PromptTool> planningCatalog() {
        var result = new LinkedHashMap<String,PromptTool>();
        builtins.forEach((name,tool) -> result.put(name,
                new PromptTool(brief(tool.description()),tool.required().stream().sorted().toList(),alternatives(name))));
        return result;
    }

    static String brief(String description) {
        var text=description.strip();
        var first=text.split("[。\\r\\n]",2)[0].strip();
        if (first.isEmpty()) first=text;
        int length=first.codePointCount(0,first.length());
        return length<=80 ? first : first.substring(0,first.offsetByCodePoints(0,79)).stripTrailing()+"…";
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
        if (alternatives(id)!=null) description.put("anyOf",alternatives(id));
        if (tool.required().contains("slot") || tool.optional().contains("slot") || id.equals("inventory.move"))
            description.put("slotAddressing","Bare index is zero-based. First slot by player order is {\"ordinal\":1}; row and column are one-based.");
        return description;
    }

    boolean has(String id) { return builtins.containsKey(id); }

    void validateShape(String id, Set<String> fields) {
        var tool = builtins.get(id);
        if (tool == null) throw new IllegalArgumentException("UNKNOWN_TOOL " + id);
        var choices=alternatives(id);
        if (id.equals("craft.execute") && fields.contains("output"))
            for (String key:List.of("amount","delivery"))
                if (!fields.contains(key)) throw new IllegalArgumentException("MISSING "+key);
        if (choices!=null && java.util.Collections.disjoint(fields,choices))
            throw new IllegalArgumentException(id.equals("knowledge.recipes")?"OUTPUT_OR_TYPE_REQUIRED":"EXPECTED_ONE_OF "+choices);
        for (String field : tool.required) if (!fields.contains(field)) throw new IllegalArgumentException("MISSING " + field);
        for (String field : fields) {
            if (!tool.required.contains(field) && !tool.optional.contains(field)) throw new IllegalArgumentException("UNKNOWN_FIELD " + field);
        }
    }

    Work create(RobotBody body, String id, JsonObject args) {
        validateShape(id, args.keySet());
        if(id.equals("pack.clean")){
            optionalId(args,"item");
            integer(args.get("amount"),"amount",1,64);
        }
        return builtins.get(id).run.apply(body, args);
    }

    private static Work scan(RobotBody body, JsonObject args) { return scan(body, args, false); }

    private static Work tally(RobotBody body, JsonObject args) { return scan(body, args, true); }

    private static Work scan(RobotBody body, JsonObject args, boolean tally) {
        var actor = body.player();
        var bounds = ScanBounds.read(actor, args);
        var group = args.has("group") ? Vocabulary.resolve(string(args, "group", 32)) : null;
        if (group != null && args.has("block")) throw new IllegalArgumentException("GROUP_AND_BLOCK_BOTH_GIVEN");
        boolean hasBlock = args.has("block");
        String item = args.has("item") ? selector(args, "item") : null;
        var components = components(args);
        boolean filterComponents = components != null && !components.isEmpty();
        boolean containers = group != null ? group.containers() : args.has("containers") && bool(args, "containers");
        if (!containers && (item != null || filterComponents)) throw new IllegalArgumentException("ITEM_FILTER_REQUIRES_CONTAINERS; FOR_GROUND_ITEMS_USE_WORLD_COLLECT");
        if (!containers && !hasBlock && group == null) throw new IllegalArgumentException("SPECIFY_BLOCK_GROUP_OR_CONTAINERS");
        if (tally && !containers) throw new IllegalArgumentException("TALLY_REQUIRES_CONTAINERS_OR_GROUP");
        Predicate<BlockState> blockFilter = group != null ? group.filter() : hasBlock ? scanBlockFilter(args) : state -> true;
        if(args.has("fluidSource")){
            boolean source=bool(args,"fluidSource");
            blockFilter=blockFilter.and(s->!s.getFluidState().isEmpty()&&s.getFluidState().isSource()==source);
        }
        if(args.has("properties")){
            var wanted=new java.util.TreeMap<String,String>();
            for(var e:SkillBook.object(args,"properties").entrySet())wanted.put(e.getKey(),e.getValue().getAsString());
            if(wanted.isEmpty()||wanted.size()>16)throw new IllegalArgumentException("EXPECTED_BLOCK_PROPERTIES");
            blockFilter=blockFilter.and(s->WorldAccess.properties(s).entrySet().containsAll(wanted.entrySet()));
        }
        Predicate<ItemStack> itemFilter = item == null ? stack -> true : itemFilter(item);
        var world = actor.level();
        if (filterComponents) itemFilter = itemFilter.and(stack -> ItemFacts.matches(world, stack, components));
        var meta = group == null ? null : Vocabulary.describe(group);
        var scan = new WorldAccess.Scan(world, bounds.min(), bounds.max(), bounds.center(), blockFilter, itemFilter,
                containers, item != null || filterComponents, tally, meta);
        if (!containers && args.has("fluidSource") && bool(args,"fluidSource") && hasBlock
                && args.get("block").isJsonPrimitive()
                && Set.of("minecraft:lava","lava").contains(args.get("block").getAsString()))
            scan.preferLavaSources();
        int limit=args.has("limit")?integer(args.get("limit"),"limit",1,48):48;
        return () -> actor.level() != world ? Work.Receipt.blocked("DIMENSION_CHANGED")
                : scan.tick() && scan.rankSources(actor) ? Work.Receipt.verified(scan.result(limit)) : null;
    }

    private static Predicate<BlockState> scanBlockFilter(JsonObject args) {
        if (!(args.get("block") instanceof com.google.gson.JsonArray blocks)) return blockFilter(selector(args, "block"));
        if (blocks.isEmpty() || blocks.size() > 12) throw new IllegalArgumentException("EXPECTED_1_TO_12_BLOCK_SELECTORS");
        var selectors = new ArrayList<Predicate<BlockState>>();
        for (var entry : blocks) selectors.add(blockFilter(selector(entry, "block")));
        return state -> {
            for (var matches : selectors) if (matches.test(state)) return true;
            return false;
        };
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
        int radius = args.has("radius") ? integer(args.get("radius"), "radius", 1, 4) : 3;
        int vertical = args.has("vertical") ? integer(args.get("vertical"), "vertical", 0, 3) : 2;
        if(args.has("dryOnly")&&bool(args,"dryOnly")){
            if(mode!=Navigation.Mode.FEET)throw new IllegalArgumentException("DRY_ONLY_REQUIRES_FEET");
            var target=position(args,"pos");
            if(!LavaSurvey.dryLanding(body.player(),target))return Work.immediate(()->Work.Receipt.blocked("NO_DRY_LANDING"));
            return new Navigation(body,target,mode,optionalId(args,"block")).shoreWalk();
        }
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
                integer(args.get("amount"), "amount", 1, 100000), optionalId(args, "item"), components(args));
    }

    private static Work put(RobotBody body, JsonObject args) {
        var target = containerTarget(args);
        return ContainerWork.put(body, "stash".equals(Warehouse.get(args,"purpose","")), target.position(), target.entity(), args.get("slot"),
                integer(args.get("amount"), "amount", 1, 100000), optionalId(args, "item"), components(args));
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
        if ("break".equals(op)) {
            var tool = optionalId(args, "tool");
            var mode = args.has("toolMode") ? switch (string(args, "toolMode", 16)) {
                case "auto" -> HandInventory.Mining.AUTO;
                case "held" -> HandInventory.Mining.HELD;
                case "silk_touch" -> HandInventory.Mining.SILK_TOUCH;
                case "fortune" -> HandInventory.Mining.FORTUNE;
                default -> throw new IllegalArgumentException("INVALID_MINING_TOOL_MODE");
            } : HandInventory.Mining.AUTO;
            if (tool != null && mode == HandInventory.Mining.HELD) throw new IllegalArgumentException("TOOL_CONFLICTS_WITH_HELD_MODE");
            return new BreakWork(body, List.of(pos), tool, optionalId(args, "block"), mode);
        }
        if (args.has("toolMode")) throw new IllegalArgumentException("TOOL_MODE_REQUIRES_BREAK");
        var action = switch (op) {
            case "use" -> BlockWork.Operation.USE;
            case "place" -> BlockWork.Operation.PLACE;
            default -> throw new IllegalArgumentException("EXPECTED_USE_BREAK_PLACE");
        };
        if(item!=null&&PlayerUse.bucket(item)){
            if(!desired.isEmpty())throw new IllegalArgumentException("FLUID_HAS_NO_ORIENTATION");
            return PlayerUse.at(body,pos,item,face,optionalId(args,"block"),action==BlockWork.Operation.PLACE);
        }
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
        return selector(args.get(key), key);
    }

    private static String selector(JsonElement value, String key) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("EXPECTED_STRING " + key);
        String text = value.getAsString().strip();
        if (text.isEmpty() || text.length() > 128) throw new IllegalArgumentException("STRING_LENGTH " + key);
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
