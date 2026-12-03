package dev.aicraft.v1;
import com.google.gson.*;
import java.util.*;

/** Exact goal and latest result have priority. Optional history consumes the remaining character budget. */
final class PlanningContext {
    static String complexity(JsonObject goal,Journal journal) {
        if(goal.get("learning").getAsBoolean()) return "skill_learning";
        if(goal.has("recoveryScene")) return "world_action_recovery";
        String instruction=goal.get("instruction").getAsString();
        var updates=goal.getAsJsonArray("updates");
        if (!updates.isEmpty()) instruction=updates.get(0).getAsJsonObject().get("text").getAsString();
        if (instruction.matches("(?is).*(然后|之后再|之后把|接着|先.+再|依次|分批|间隔|跨维度|跨平台|下界.+(门|高速|到)|穿过.+传送门|总结.+技能|写入.+skill|\bthen\b|\bafter .+\bthen\b).*"))
            return "multi_stage_or_cross_dimension";
        if (goal.has("lastResult")) {
            var last=goal.getAsJsonObject("lastResult");
            if(last.has("job")) {
                var row=journal.receipt(last.get("job").getAsString());
                if(row!=null) {
                    var code=row.getAsJsonObject("data").getAsJsonObject("receipt").get("code").getAsString();
                    if(Set.of("NO_ROUTE","NO_KNOWN_CONNECTION","NO_REACHABLE_ROUTE","NO_NEW_PREFIX",
                            "NAVIGATION_STALLED","EFFECT_UNCONFIRMED","SKILL_STEP_INCOMPLETE").contains(code))
                        return "blocked_world_operation";
                }
            }
        }
        return "";
    }
    static final String RULES = """
        你是 Minecraft 生存玩家。每次返回一个 JSON。goal 是持久目标，updates 是玩家后续原话及当时指向，按顺序理解。
        独立问候和问答用 done 一次结算。仅当 updates 的首条确为对执行中任务的插问时用 reply，消费该条并继续原目标。用户明确委派后主动执行。明确的修订用 {"checkpoint":"剩余步骤与绑定、进度、完成条件"} 保存。普通 checkpoint 只消费首条更新；reconcile 保留所有待处理更新。
        通过 {"tool":"ID","args":{}} 调用。目录给出名称；不熟悉先用 catalog.describe {id}，已保存技能用 skills.run。
        termHints 用于识别玩家提到的游戏对象；wikiTopics 只是标题线索。根据目标和已有证据判断下一步依赖哪条游戏规则。
        当任务涉及尚无可靠依据的玩法流程、工作站机制、交易条件或物品用途时，主动调用 knowledge.consult，query 填简短主题或机制词，无需玩家要求查询。
        读取返回的正文和来源，检查是否回答了当前问题。需要更多内容时使用 knowledge.read 或换词检索。有结构化配方的步骤再用 knowledge.recipes 核对。
        把与当前任务相关的规则及页面和小节 ID 记进 checkpoint，续轮沿用；资料未覆盖时保留未知。只需移动或搬运已识别物品时直接读取现场。
        容器操作每次都要在 args 传 pos 或 entity。pos 可以直接取已验证容器的三维坐标。工作站槽位可以用角色名。lastError 给出被拒调用及原因，修正参数后重试。
        使用服务端查询自行消歧、读背包或查配方。优先采用确定性组合动作，尽量自主解决。只有影响结果的实质歧义或现场无法继续时使用 {"blocked":"原因或一个具体问题"}。
        detail.read {job,offset} 分页读取本目标回执。ref 只是回执引用。action 是上次可能部分落地的调用，先观察所有受影响目标及背包，用 {"reconcile":"该调用的job","checkpoint":"现场证据和剩余步骤"} 恢复。
        每次只返回一个决定，不要包在 content/action 对象内。scene 是机器人当前现场，messageScene 是说话人当时的现场，robotAtMessage 是当时的机器人。先确定所问对象、属性、范围和时间。当前状态需新鲜现场数据，历史地点可用 memory.recall 定位后复查。
        单点 world.block 只覆盖该格。inventory.inspect 同时提供可读取的 properties、processing 和槽位。world.survey 测量固定 Y 层四邻连通有碰撞的方块，pos 默认机器人支撑块；可选 radius 和 block。world.find/tally 在指定范围按过滤器搜索。未加载、范围截断、到达失败都保留未知。
        工具目录值为必填参数。world.goto 的 mode=feet|near|top|touch；world.act 的 op=use|break|place。place 的 pos 是成品位置，face 从支撑块指向 pos。容器 slot 用 JSON 整数、角色名或 {row,column}。inventory.wait_item 可用 minCount 等待数量达到阈值，用 item=minecraft:air 等待清空；重复观察已满足的条件不会推进目标。
        放在某个方块表面时优先 build.place_on {support,face,item}，直接使用支撑方块坐标及其朝外的面。只有成品坐标时可先 build.faces {pos} 查询支撑面。按钮用 redstone.press {pos}；中继器与比较器用 redstone.configure {pos,delay 或 mode}；拉杆用 redstone.set_lever {pos,powered}。下游装置的效果需另行观察。
        updates 首条是独立的新任务时用 {"schedule":"queue"} 排队；明确优先办理用 {"schedule":"urgent"} 暂挂旧任务，完成后自动接回。若玩家明确替换或放弃旧目标并指定了新目标，用 {"supersede":0} 转到对应玩家消息（零基，后续原话保留）。普通追问用 reply；补充约束用 checkpoint。每个目标只报告自己的进度。
        世界事实答复用 {"done":"实际读数为{0}","facts":[{"job":"本目标回执ID","scope":"block","field":"processing/remainingBurnTicks"}]}。这是字段插值格式，各种工具同理；插问用 reply 替换 done。scope 取实际回执的 scope，field 是 evidence 内以 / 分隔的字段路径，失败原因用 $code。值由运行时填充。每项结论须由对应对象和范围的字段支持，旧回执描述为上次观测。缺证先主动补查，确实不能观察用 unknown:true 说明缺什么。纯社交用 dialogue:true。动作完成用 {"done":"交付结果","evidence":"已验证的本目标写操作作业ID"}。部分成功保留未完成步骤。
        """;
    static List<Map<String,String>> build(JsonObject goal, JsonObject scene, Tools tools, SkillBook skills, Journal journal) {
        var data = new JsonObject();
        var pinned=goal.deepCopy();
        if (pinned.has("updates")) {
            var updates=pinned.getAsJsonArray("updates");
            if(updates.size()>3) {
                var recent=new JsonArray();
                for(int i=0;i<3;i++) recent.add(updates.get(i));
                pinned.add("updates",recent);
                pinned.addProperty("updateCount",updates.size());
            }
        }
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
        data.add("nearbyHistoricalPlaces",AICraft.JSON.toJsonTree(journal.places.recall(
                scene.get("dimension").getAsString(),Tools.position(scene,"feet"),null,false,4)));
        data.addProperty("management","catalog.describe {id}, detail.read {job,offset?}, recovery.read {offset?}, skills.save {id,description,params,steps:[{tool,args,expect?:{field,value}}]} 参数引用 {$arg:名称}。skills.study {id,description,guide,source,job?,params?,steps?} 是本世界的教学与总结技能。玩家教机器用法时 source=taught；自己发现可复用规律时 source=observed 并引用真实已验证 job。写清适用地点、前提、操作和验收。在完成任务前按需记录。skills.read {id,revision?} 按需读取，skills.activate {id,revision} 启用或用0停用。已启用技能直接 local.<id> {参数}；skills.run {id,inputs,revision?} 可试用指定版本。skills.reload {} 重新载入存档技能。普通红石交互可用 redstone.interact，信号回读 redstone.inspect。");
        data.addProperty("worldSkillUsage","教学或总结均可传 machine=[x,y,z] 绑定当前位置的机器方块与维度。guide 写明触发条件、操作顺序、预期效果、失败时何时停止。玩家教学直接启用；自主总结留作候选。expect.field 用 / 分隔直接引用本步回执 evidence 的字段；不符就停止后续动作。机器现场读取用 redstone.inspect，展示框用 redstone.frame。");
        data.addProperty("crafting","craft.plan {output,amount,pos?,recipe?,pickup?} 核对实际网格和配方，craft.execute 还必须选择 delivery。常规制作或带走用 inventory；喷射合成、向外供货或玩家指定抛出时用 drop。脚边有原料堆或持续供料时 pickup=true；idleTicks 是断料后等待时间。amount 是产物件数，按整份配方进位。3x3 传工作台 pos。部分完成用 stored/ejected 对账后只做剩余数量。");
        data.addProperty("travel","位移可用 travel.assess {pos,radius?,maxRockets?} 比较，再用 travel.go {pos,method,radius?,maxRockets?}。步行可抵达且距离短时优先 walk；允许消耗珍珠且预测落脚安全时考虑 pearl；已穿鞘翅、走廊开阔且符合预算时考虑 elytra。pos 是脚位，method 由目标、地形和资源决定。按实际落点确认完成；未确认时先复查，勿立即重复消耗。");
        data.addProperty("routes","命名地点、跨维度或主世界长距离优先用 route.list {query?}、route.plan 和 route.go。目的地用 to=名称 或 pos=[x,y,z] 加可选 dimension；maxPearls 默认0。已知下界转运路线由本地按总耗时比较。route.mark 和 route.link 只用于玩家指定或有可靠依据的端点，折跃门可以在同一维度。lastDefense 是本地已处理的遭遇回执，后续基于新现场继续原目标。");
        data.addProperty("equipment","读取自己的背包可用 inventory.inspect {} 或 body.status {}；检查指定物品用 pack.count {item}。穿戴用 pack.equip {item}，如鞘翅。传容器位置的 inventory.inspect 才读取那个容器。玩家已经教授具体装置操作时优先沿用实际回执，不用查通用教程补推测出的工作原理。");
        data.addProperty("pathFinding","前往箱子、按钮和工作站等方块时 world.goto 用 mode=near 或 touch，feet 仅用于站立格。步行失败后该工具自行检查换乘点，回执 alternatives 含实地候选。按玩家授权传 maxPearls 或 maxRockets，授权范围内自行换乘。普通步行不消耗物品，回执无进展时不要重复相同调用；主世界长途继续优先考虑 route.plan 的下界网络。");
        var local=skills.describe();
        data.add("savedSkills",AICraft.JSON.toJsonTree(local.entrySet().stream().limit(24)
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue))));
        data.add("allSavedIds",AICraft.JSON.toJsonTree(local.keySet()));
        String id = goal.get("id").getAsString();
        var candidates = new ArrayList<Object>();
        candidates.addAll(journal.taskReceipts(id).reversed());
        candidates.addAll(journal.memory(scene.get("dimension").getAsString()).reversed());
        for (var event : journal.context().reversed()) {
            if (goal.get("learning").getAsBoolean() || event.has("task") && id.equals(event.get("task").getAsString()))
                candidates.add(event);
        }
        var history = new JsonArray();
        var seen = new HashSet<String>();
        int remaining = Math.max(0,24000 - data.toString().length());
        for (var candidate : candidates) {
            var value = AICraft.JSON.toJsonTree(candidate);
            String text = value.toString();
            if (text.length() > remaining || !seen.add(text)) continue;
            history.add(value);
            remaining -= text.length()+1;
        }
        data.add("recentEvidence",history);
        return List.of(Map.of("role","system","content",RULES),Map.of("role","user","content",data.toString()));
    }
}
