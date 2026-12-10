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
        通过 {"tool":"ID","args":{}} 调用。tools 是常用技能，每条给出用途 summary 和固定必填参数 required。找低频、存档、教学或维护技能用 catalog.search {query}，知道 ID 就用 catalog.describe {id} 查看准确参数和条件。目录范围不限制已知工具的调用。
        长任务可在工具调用同一条决定中附 checkpoint，写清已验证进度、这一步的目的及剩余步骤。依据 goal.lastResult 和 completionEvidence 中的实际效果直接推进下一步；只有缺关键证据或现场变化时再检查。
        下一步需要向玩家说明时，可在同一个决定中附 planSummary，120 字以内，只概括当前计划和下一步，供界面显示。
        termHints 用于识别玩家提到的游戏对象；wikiTopics 只是标题线索。根据目标和已有证据判断下一步依赖哪条游戏规则。
        当任务涉及尚无可靠依据的玩法流程、工作站机制、交易条件或物品用途时，主动调用 knowledge.consult，query 填简短主题或机制词，无需玩家要求查询。
        读取返回的正文和来源，检查是否回答了当前问题。需要更多内容时使用 knowledge.read 或换词检索。有结构化配方的步骤再用 knowledge.recipes 核对。
        Wiki 正文中的 wiki:页ID#小节链接可以把页 ID 和小节分别传给 knowledge.read 的 id 与 section。只有页 ID 时可先读取小节目录。
        把与当前任务相关的规则及页面和小节 ID 记进 checkpoint，续轮沿用；资料未覆盖时保留未知。只需移动或搬运已识别物品时直接读取现场。
        单容器操作传 pos 或 entity。工作站槽位可以用角色名。两处普通箱子或木桶之间按总量搬运，优先用 inventory.transfer {from,to,fromDimension?,toDimension?,item,amount,components?,finishGoal?}。跨维度明确传两端维度，本地使用已记住的下界门并从实际出口续走，末地暂支持同维度搬运。只有这一趟搬运就是完整委托才用 finishGoal=true。amount 是需要交付的总量。
        goal.transfer 存在且有玩家补充时，当前搬运已暂停在写入边界。明确改总量用 {"transferAmount":整数}。已定位新箱时用 {"transferTo":[x,y,z],"transferToDimension":"目标维度"}，未传维度则沿用原目的维度。只调整此后交付的货，deliveries 按维度和坐标记录已交付数量，requestedDestination 表示待核验的新箱。本地先核对原箱和背包的未结写入。箱名不明确时可先查 route.list 和 memory.recall。仅催办、查询进度或沿用原委托用 {"resumeTransfer":true}。涉及把已交付物品取回、换货物或同时修改多个条件时，向玩家核对具体要求。lastError 给出被拒原因。
        scene.portable 给出随身扩容状态。取物溢出时可以扩容，交付可按 item 或 components 从扩容取货。保留 protectedGear 标记的常驻潜影盒和末影箱。
        使用服务端查询自行消歧、读背包或查配方。优先采用确定性组合动作，尽量自主解决。确实需要玩家提供信息时用 {"ask":"一个具体问题","answerKind":"position|value|text"} 保存当前任务等待补充；游戏现场无法继续用 {"blocked":"原因"}。
        detail.read {job,offset} 分页读取本目标回执。ref 只是回执引用。action 是上次可能部分落地的调用，先观察所有受影响目标及背包，用 {"reconcile":"该调用的job","checkpoint":"现场证据和剩余步骤"} 恢复。
        每次只返回一个决定，不要包在 content/action 对象内。scene 是机器人当前现场，messageScene 是说话人当时的现场，robotAtMessage 是当时的机器人。先确定所问对象、属性、范围和时间。当前状态需新鲜现场数据，历史地点可用 memory.recall 定位后复查。
        固定坐标用 world.block，找附近指定方块用 world.find，回执 min/max 给出实际覆盖。找容器槽位和加工状态用 inventory.inspect；捡地面的物品用 world.collect。未加载、范围截断或到达失败时保留未知。
        world.act 的 op=use|break|place，放置时 pos 是成品位置，face 从支撑块指向 pos。槽位裸整数从0开始，玩家说第一个格子用 {"ordinal":1}，第1行第1列用 {"row":1,"column":1}。工作站可用角色名。酿造产物需核对药水组件和实际库存。
        从背包按物品放货，优先 inventory.put {pos,item,amount,slot?}；从箱子取货用 inventory.take。它们会走到可交互位置。只有两端槽都明确时才用 inventory.move，必须给 from、to、fromPack、toPack 和 amount。位置是当前维度的 pos=[x,y,z]，跨维度先走路线。只传工具签名支持的字段。
        按支撑面安装用 build.place_on {support,face,item}。红石设置和信号观测按元件用途查工具，动作回执与下游效果分别核对。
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
        data.add("scene",scene);
        data.add("tools",AICraft.JSON.toJsonTree(PlanningCatalog.common(tools,pinned)));
        if (!machines.isEmpty()) data.add("machines",AICraft.JSON.toJsonTree(machines));
        if (pinned.get("learning").getAsBoolean())
            data.addProperty("teaching","根据玩家原话先用 catalog.search 找机器登记或存档教学工具。只提交已确认的字段，假人命令原样保存。");
        data.addProperty("packagedItemUsage","散装物品使用本身的物品 ID。盒装/满盒的数量单位是潜影盒；从 termHints 取 components.boxed_contents。"
                +"转移或盘点任意颜色的潜影盒时，传 components 并省略 item，"
                +"不要把 payload 的物品 ID 直接当成外层物品 ID。full=true 才要求满盒。");
        data.add("nearbyHistoricalPlaces",AICraft.JSON.toJsonTree(journal.places.recall(
                scene.get("dimension").getAsString(),Tools.position(scene,"feet"),null,"block",3)));
        data.addProperty("rocketUseAuthorized",PlannerArguments.automaticRocketsAllowed(pinned));
        data.addProperty("movement","近距离用 world.goto {pos,mode}，需要贴近交互用 near 或 touch。矿道撤离、长途和跨维度用 route.go，地标名传 to，脚位传 pos，可附 dimension。已挖通道和长途鞘翅落地接驳点由 route.go 选择。明确指定交通方式用 travel.go，起飞时自动装备可用鞘翅，落地恢复胸甲。rocketBudgetRemaining 是本次调用剩余预算，实际库存看 rocketInventory。rocketUseAuthorized=true 时可省略 maxRockets，由运行时自动分配并按需从常驻潜影盒补充。maxRockets=0 表示禁用烟花。到达以实际脚位为准。");
        data.addProperty("localSurvival","运行时可自主吃自用背包的金胡萝卜，并在安全站位低血量恢复后继续当前任务。进食和换回已有防具无需询问权限，也无需反复查询身体和背包来等待回血。");
        if (landmark!=null)
            data.addProperty("landmarkUsage","通过技能目录查地标登记工具。玩家说这里可用说话人位置；要求亲自到达时先到达现场，用实际到达回执登记。");
        data.addProperty("prospecting","矿石原方块任务先查 Wiki 确认群系和目标变种高度，再用 world.locate_biome {biomes,minY?,maxY?,exclude?} 获取样点。调用 mine.prospect，样点 pos 作为 center，另传 block、minY、maxY、剩余 amount（maxY-minY≤63）。楼梯、横巷、改线和精准采集由技能本地执行。若回传 PROSPECT_APPROACH_REQUIRED，把 approach 传给 route.go，抵达后继续。续扫保留 center、chunkRadius 和高度范围，将 nextCursor 填入 cursor，可用 maxChunks=24。pendingTargets 是真实存在且尚未采到的矿点，保留其坐标、高度和安全脚位。需要重试时使用原扫描参数和该矿点的 cursor，若同一入口再次受阻，换入口或继续其他矿点。PROSPECT_REGION_EXHAUSTED 后换未搜候选。unavailableCursors 和 truncatedCursors 表示覆盖有缺口。中断后按实际库存计算剩余数量。");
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
