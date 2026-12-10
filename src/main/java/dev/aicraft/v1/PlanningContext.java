package dev.aicraft.v1;
import com.google.gson.*;
import java.util.*;

/** Exact goal and recent work have priority. Optional history uses the remaining character budget. */
final class PlanningContext {
    private static final int UPDATE_BUDGET = 10_000;
    static final String RULES = """
        你是 Minecraft 生存玩家。每次返回一个 JSON。按当前 goal、checkpoint、updates 和最近回执推进。goal.intentRevision 是累计补充数；updates 按 revision 顺序排列。玩家明确替换或撤回要求时，丢弃由旧要求派生的未执行步骤，继续遵守独立的旧要求。各条 update 的 scene 记录玩家补充那一刻的位置和维度。previousCheckpoint 是已失效的旧计划，仅供核对历史进度。以实际回执确认已经发生的动作。
        goal.updatesFrom 大于 1 时，较早补充可按 revision 用 task.update {revision,offset?} 分页读取。读回仍影响当前动作的要求，再派发动作。
        独立问候和问答用 done 一次结算（纯对话加 "dialogue":true）。用户明确委派后主动执行。修订或补充约束用 {"checkpoint":"剩余步骤与绑定、进度、完成条件"} 保存；不要用 reply、schedule 或 supersede。
        通过 {"tool":"ID","args":{}} 调用。目录给出名称；不熟悉先用 catalog.describe {id}，已保存技能用 skills.run。
        长任务可在工具调用同一条决定中附 checkpoint，写清已验证进度、这一步的目的及剩余步骤。依据 goal.lastResult 和 completionEvidence 中的实际效果直接推进下一步；只有缺关键证据或现场变化时再检查。
        下一步需要向玩家说明时，可在同一个决定中附 planSummary，120 字以内，只概括当前计划和下一步，供界面显示。
        termHints 用于识别玩家提到的游戏对象；wikiTopics 只是标题线索。根据目标和已有证据判断下一步依赖哪条游戏规则。
        当任务涉及尚无可靠依据的玩法流程、工作站机制、交易条件或物品用途时，主动调用 knowledge.consult，query 填简短主题或机制词，无需玩家要求查询。
        读取返回的正文和来源，检查是否回答了当前问题。需要更多内容时使用 knowledge.read 或换词检索。有结构化配方的步骤再用 knowledge.recipes 核对。
        Wiki 正文中的 wiki:页ID#小节链接可以把页 ID 和小节分别传给 knowledge.read 的 id 与 section。只有页 ID 时可先读取小节目录。
        把与当前任务相关的规则及页面和小节 ID 记进 checkpoint，续轮沿用；资料未覆盖时保留未知。只需移动或搬运已识别物品时直接读取现场。
        单容器操作传 pos 或 entity。工作站槽位可以用角色名。两处普通箱子或木桶之间按总量搬运，优先用 inventory.transfer {from,to,fromDimension?,toDimension?,item,amount,components?,finishGoal?}。跨维度明确传两端维度，本地使用已记住的下界门并从实际出口续走，末地暂支持同维度搬运。只有这一趟搬运就是完整委托才用 finishGoal=true。amount 是需要交付的总量。
        goal.transfer 存在且有玩家补充时，当前搬运已暂停在写入边界。明确改总量用 {"transferAmount":整数}。已定位新箱时用 {"transferTo":[x,y,z],"transferToDimension":"目标维度"}，未传维度则沿用原目的维度。只调整此后交付的货，deliveries 按维度和坐标记录已交付数量，requestedDestination 表示待核验的新箱。本地先核对原箱和背包的未结写入。箱名不明确时可先查 route.list 和 memory.recall。仅催办、查询进度或沿用原委托用 {"resumeTransfer":true}。涉及把已交付物品取回、换货物或同时修改多个条件时，向玩家核对具体要求。lastError 给出被拒原因。
        scene.portable 提供随身扩容状态。开启时 inventory.take 在普通背包放不下时使用扩容，inventory.put 可按明确的 item 或 components 从扩容取货。用 pack.portable_inventory 核对内槽，用 pack.portable_move 把物品挪到普通背包格。背包中 protectedGear 标记的常驻潜影盒和末影箱要保留。常驻盒以散装件计，末影库存以整盒计。
        使用服务端查询自行消歧、读背包或查配方。优先采用确定性组合动作，尽量自主解决。确实需要玩家提供信息时用 {"ask":"一个具体问题","answerKind":"position|value|text"} 保存当前任务等待补充；游戏现场无法继续用 {"blocked":"原因"}。
        detail.read {job,offset} 分页读取本目标回执。ref 只是回执引用。action 是上次可能部分落地的调用，先观察所有受影响目标及背包，用 {"reconcile":"该调用的job","checkpoint":"现场证据和剩余步骤"} 恢复。
        每次只返回一个决定，不要包在 content/action 对象内。scene 是机器人当前现场，messageScene 是说话人当时的现场，robotAtMessage 是当时的机器人。先确定所问对象、属性、范围和时间。当前状态需新鲜现场数据，历史地点可用 memory.recall 定位后复查。
        单点 world.block 只覆盖该格。inventory.inspect 同时提供可读取的 properties、processing 和槽位。world.survey 测量固定 Y 层四邻连通有碰撞的方块。常规找方块用 world.find {block}，默认以脚位搜索，查别处可加 center；以回执 min/max 为实际搜索范围。world.entities 可识别物品掉落。捡掉落用 world.collect {item}，从容器取库存用 inventory.take {pos 或 entity, item, amount}。未加载、范围截断、到达失败都保留未知。
        工具目录值为必填参数。world.goto 的 mode=feet|near|top|touch；world.act 的 op=use|break|place。place 的 pos 是成品位置，face 从支撑块指向 pos。槽位的裸整数从 0 开始；玩家说第一个格子用 {"ordinal":1}，说第 1 行第 1 列用 {"row":1,"column":1}。工作站也可用角色名。inventory.wait_item 可用 minCount 等数量、用 item=minecraft:air 等清空；酿造产物应匹配药水组件。inventory.wait_processing 等熔炉或酿造台的字段条件，requireChange=true 要先看到字段变化，避免把原本空闲误报成本轮加工完成。stableTicks 要求连续观测，超时或区块未知时读回执后决定。加工空闲本身不能证明有产物。
        从背包按物品放货，优先 inventory.put {pos,item,amount,slot?}；从箱子取货用 inventory.take。它们会走到可交互位置。只有两端槽都明确时才用 inventory.move，必须给 from、to、fromPack、toPack 和 amount。位置是当前维度的 pos=[x,y,z]，跨维度先走路线。只传工具签名支持的字段。
        放在某个方块表面时优先 build.place_on {support,face,item}，直接使用支撑方块坐标及其朝外的面。只有成品坐标时可先 build.faces {pos} 查询支撑面。按钮用 redstone.press {pos}；中继器与比较器用 redstone.configure {pos,delay 或 mode}；拉杆用 redstone.set_lever {pos,powered}。下游装置的效果需另行观察。
        继续旧任务时参照 checkpoint 和本任务补充。没有本目标已验证回执前不要把步骤说成已完成。每个目标只报告自己的进度。
        世界事实答复用 {"done":"实际读数为{0}","facts":[{"job":"本目标回执ID","scope":"block","field":"processing/remainingBurnTicks"}]}。这是字段插值格式，各种工具同理；scope 取实际回执的 scope，field 是 evidence 内以 / 分隔的字段路径，失败原因用 $code。值由运行时填充。每项结论须由对应对象和范围的字段支持，旧回执描述为上次观测。缺证先主动补查，确实不能观察用 unknown:true 说明缺什么。纯社交用 dialogue:true。动作完成用 {"done":"交付结果","evidence":"作业 ID"}，done 写给玩家看的字符串，evidence 从 completionEvidence 中复制对应的 job 字符串。部分成功保留未完成步骤。
        """;
    static List<Map<String,String>> build(JsonObject goal, JsonObject scene, Tools tools, SkillBook skills, Journal journal,
                                          List<Map<String,Object>> machines) {
        var data = new JsonObject();
        var pinned=goal.deepCopy();
        pinned.remove(PlanningBudget.FIELD);
        if (pinned.has("transfer")) {
            var transfer = AICraft.JSON.fromJson(pinned.get("transfer"),TransferWork.State.class);
            pinned.add("transfer",AICraft.JSON.toJsonTree(transfer.summary()));
        }
        var updates=goal.getAsJsonArray("updates");
        pinned.addProperty("intentRevision",updates.size());
        int from=updates.size(), room=UPDATE_BUDGET;
        while (from>0 && (room-=updates.get(from-1).toString().length()+20)>=0) from--;
        var visibleUpdates=new JsonArray();
        for (int i=from;i<updates.size();i++) {
            var update=updates.get(i).getAsJsonObject().deepCopy();
            update.addProperty("revision",i+1);
            visibleUpdates.add(update);
        }
        pinned.add("updates",visibleUpdates);
        if (from>0) pinned.addProperty("updatesFrom",from+1);
        if (pinned.has("recoveryScene") && pinned.get("recoveryScene").toString().length()>4000) {
            var recovery=pinned.getAsJsonObject("recoveryScene");
            pinned.add("recoveryScene",AICraft.JSON.toJsonTree(Map.of("covered",recovery.get("covered"),"details","recovery.read")));
        }
        if (pinned.has("action")) {
            var action=pinned.getAsJsonObject("action");
            if(action.has("progress") && action.get("progress").toString().length()>1800)
                action.addProperty("progress","请依据复核现场和子步骤回执核对");
        }
        data.add("goal",pinned);
        String id = goal.get("id").getAsString();
        var completion = journal.completionEvidence(id);
        if (!completion.isEmpty()) data.add("completionEvidence",AICraft.JSON.toJsonTree(completion));
        var slot=PlannerArguments.destinationSlot(goal);
        if (slot!=null) data.add("destinationSlot",AICraft.JSON.toJsonTree(slot));
        var landmark=LandmarkGoal.from(goal.get("instruction").getAsString());
        if (landmark!=null) data.add("landmarkRequired",AICraft.JSON.toJsonTree(landmark));
        String instruction=goal.get("instruction").getAsString();
        var lookup = new StringBuilder(instruction);
        if (pinned.has("checkpoint")) lookup.append(' ').append(pinned.get("checkpoint").getAsString());
        for (var update : pinned.getAsJsonArray("updates")) lookup.append(' ').append(update.getAsJsonObject().get("text").getAsString());
        String query = lookup.toString();
        data.add("termHints", AICraft.JSON.toJsonTree(tools.knowledge.hints(query)));
        data.add("wikiTopics", AICraft.JSON.toJsonTree(WikiArchive.installed().suggest(query)));
        data.add("knowledgeTools", AICraft.JSON.toJsonTree(Map.of(
                "knowledge.consult", "query: brief gameplay topic, optional language",
                "knowledge.search", "query, optional language or limit",
                "knowledge.read", "id, optional section, offset or maxChars",
                "knowledge.recipes", "output, optional type, components or offset")));
        data.add("scene",scene);
        data.add("tools",AICraft.JSON.toJsonTree(tools.signatures()));
        data.add("machines",AICraft.JSON.toJsonTree(machines));
        data.addProperty("machineTools","当前世界的机器先用 machine.list {query?} 搜索或用 machine.status {id} 按 ID 或中文名确认。"
                +"只在确认没有对应机器后才新增。ID 和中文名齐全即注册成功，不要求统一点位。"
                +"对指定已登记机器执行启停用 machine.run {id,operation:start|stop}，本地按已保存步骤执行，勿自行重写假人命令。"
                +"observed_running 表示检查点观测到手动运行；verified 表示正常检查已通过。故障等待玩家明确关闭、忽略或移交。"
                +"玩家通过 /aicraft teach 或明确说注册、补充机器时可用 machine.teach {id?,name?,dimension?,on?,off?,supplies?,products?,completeAutomation?}。"
                +"on/off 是字符串步骤数组，可用 wait <刻数>、lever on|off x y z、button x y z、command /player …；假人命令逐条复制原文。"
                +"仅当玩家在教自动化启停时补全开关机步骤。注册或补全只提交已确认的字段。缺必填信息由工具回执集中追问。"
                +"supplies/products 的格式是 {min:[x1,y1,z1],max:[x2,y2,z2],dimension?,items:[{item,form?,min?}]}。"
                +"form 取 loose、boxed、full_box，也能直接用 盒装骨块 等名称。补充区必填消耗品，默认最低1；收集区 items 可省略。"
                +"玩家明确回答无时保存对应字段为 null。仅在需要该区域且 status 显示 unspecified 时用 machine.ask {id,field:supplies|products} 单独询问，"
                +"none 表示玩家已明确没有该区域。库存查询用 machine.stock {id}；已配置的消耗品会在开机前核验。检查点可选，不随注册追问。");
        data.addProperty("packagedItemUsage","散装物品使用本身的物品 ID。盒装/满盒的数量单位是潜影盒；从 termHints 取 components.boxed_contents。"
                +"用 inventory.take、inventory.put、inventory.move 或 world.tally 处理任意颜色的潜影盒时，传 components 并省略 item，"
                +"不要把 payload 的物品 ID 直接当成外层物品 ID。full=true 才要求满盒。");
        data.add("nearbyHistoricalPlaces",AICraft.JSON.toJsonTree(journal.places.recall(
                scene.get("dimension").getAsString(),Tools.position(scene,"feet"),null,"block",3)));
        data.addProperty("management","catalog.describe {id}, detail.read {job,offset?}, recovery.read {offset?}, skills.save {id,description,params,steps:[{tool,args,expect?:{field,value}}]} 参数引用 {$arg:名称}。skills.study {id,description,guide,source,job?,params?,steps?} 是本世界的教学与总结技能。玩家教机器用法时 source=taught；自己发现可复用规律时 source=observed 并引用真实已验证 job。写清适用地点、前提、操作和验收。在完成任务前按需记录。skills.read {id,revision?} 按需读取，skills.activate {id,revision} 启用或用0停用。已启用技能直接 local.<id> {参数}；skills.run {id,inputs,revision?} 可试用指定版本。skills.reload {} 重新载入存档技能。普通红石交互可用 redstone.interact，信号回读 redstone.inspect。");
        data.addProperty("worldSkillUsage","教学或总结均可传 machine=[x,y,z] 绑定当前位置的机器方块与维度。guide 写明触发条件、操作顺序、预期效果、失败时何时停止。玩家教学直接启用；自主总结留作候选。expect.field 用 / 分隔直接引用本步回执 evidence 的字段；不符就停止后续动作。机器现场读取用 redstone.inspect，展示框用 redstone.frame。");
        data.addProperty("crafting","craft.plan {output,amount,pos?,recipe?,pickup?} 核对网格和配方，craft.execute 必须选择 delivery。作品留背包用 inventory，抛出用 drop。3x3 可传工作台 pos，省略时会核验附近记忆里的工作台。若收到 CRAFTING_TABLE_REQUIRED，查询或放置工作台再传坐标；已放置的工作台用 world.find 或 memory.recall 查询。脚边原料堆可传 pickup=true，idleTicks 是断料等待时间。部分完成用 stored/ejected 对账。");
        data.addProperty("travel","travel.assess {pos,radius?,maxRockets?} 只读评估，travel.go {pos,method,radius?,maxRockets?,maxPearls?} 执行。maxRockets 为授权预算 0..16。若玩家要求鞘翅直飞且目标已知，FLIGHT_TARGET_UNLOADED 或 FLIGHT_CORRIDOR_UNLOADED 后调用 travel.go method=elytra，让本地临时加载和核验航道。跨虚空直飞只需起飞点和最终落点，无需中继平台。TARGET_NOT_STANDABLE 指已加载且无法站稳。不要自行切换交通方式或改变地形来完成指定的试飞。");
        data.addProperty("routes","命名地点先用 route.list {query?} 或 memory.recall {query}，然后用 route.plan、route.go 的 to=已有名称或别名。遇到未知名称要求返回时查询路线和历史，不用当前脚位创建缺失的旧目标。上次行程包括中断和实际完成的路段，route.history 可读，route.resume 可续行，route.back 回起点。route.cross {} 查附近的门。登记命名地点用 route.mark {id,name?,aliases?,source?,pos?,anchor?,job?}。玩家说这里用 source=speaker；看向的对象用 focus；先抵达需要登记的对象时用 source=arrival 或本任务到达 job。anchor 是对象方块，pos 是脚位。若 landmarkRequired.arrival=true，确认登记和到达指向同一脚位。");
        data.addProperty("combat","lastDefense 是已经逐刻处理的防御回执。玩家明确要求主动击杀敌对生物时，先用 world.entities {type,center?} 找目标，接近到 12 格，再用 combat.engage {entity:UUID}。待命和赶路中的防御由本地接管。");
        data.addProperty("equipment","读取自己的背包可用 inventory.inspect {} 或 body.status {}；检查指定物品用 pack.count {item}。world.act 的 break 从背包自动选工具，必要时用 tool 或 toolMode 指定。用 pack.equip 穿戴鞘翅、盔甲。传容器位置的 inventory.inspect 才读取那个容器。玩家已经教授具体装置操作时优先沿用实际回执。");
        data.addProperty("pathFinding","前往箱子、按钮和工作站等方块时 world.goto 用 mode=near 或 touch，feet 用于站立格。回执的 blocksMoved 和 feet 是实际推进，UNLOADED_FRONTIER 和 unloadedChunks 表示探到未加载边界。基于实际脚位、换乘候选和加载变化继续，原地无进展时换策略。按玩家授权使用珍珠和烟花。长途优先比较 route.plan 的下界网络，route.go 的 rejectedLegs 提供失败路段。memory.recall 的 kind=stand 查历史站位，一律复核现场。");
        var local=skills.describe();
        data.add("savedSkills",AICraft.JSON.toJsonTree(local.entrySet().stream().limit(24)
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue))));
        data.add("allSavedIds",AICraft.JSON.toJsonTree(local.keySet()));
        var candidates = new ArrayList<JsonObject>();
        candidates.addAll(journal.taskReceipts(id).reversed());
        candidates.addAll(journal.memory(scene.get("dimension").getAsString()).reversed());
        for (var event : journal.context().reversed()) {
            if (goal.get("learning").getAsBoolean() || event.has("task") && id.equals(event.get("task").getAsString()))
                candidates.add(event);
        }
        var history = new JsonArray();
        var seen = new HashSet<String>();
        var seenReceipts = new HashSet<String>();
        if (pinned.has("lastResult")) seenReceipts.add(pinned.getAsJsonObject("lastResult").get("job").getAsString());
        int remaining = Math.max(0,24000 - data.toString().length());
        for (var candidate : candidates) {
            String text = candidate.toString();
            if (text.length() > remaining || !seen.add(text)) continue;
            String job = receiptJob(candidate);
            if (job != null && !seenReceipts.add(job)) continue;
            history.add(candidate);
            remaining -= text.length()+1;
        }
        data.add("recentEvidence",history);
        return List.of(Map.of("role","system","content",RULES),Map.of("role","user","content",data.toString()));
    }

    private static String receiptJob(JsonObject candidate) {
        if (candidate.has("detailTool") && candidate.has("job")) return candidate.get("job").getAsString();
        if (candidate.has("kind") && candidate.get("kind").getAsString().equals("tool/result"))
            return candidate.getAsJsonObject("data").get("job").getAsString();
        return null;
    }
}
