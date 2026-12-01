package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonElement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

final class Partner {
    private static final int ROUND_CALLS = 8, MAX_ROUNDS = 4;
    private static final Set<String> WORLD_ACTIONS = Set.of("world.goto", "world.act", "inventory.inspect", "inventory.move", "skills.run");
    private static final Set<String> RECOVERABLE_WRITES = Set.of("world.act", "inventory.move", "skills.run");
    private static final String SKILL_SAVE = "skills.save", SKILL_ACTIVATE = "skills.activate", SKILL_RUN = "skills.run";
    private static final Map<String, String> MANAGEMENT = Map.of(
            SKILL_SAVE, "保存候选。id、description、params 对象(字段: position|integer|boolean|string)、steps=[{tool,args}]。引用参数写成 {\"$arg\":\"字段\"}。",
            SKILL_ACTIVATE, "使指定修订成为日常调用默认。id、revision；0 停用。依据玩家的要求决定是否启用。",
            SKILL_RUN, "运行组合技能。id、inputs 参数对象，可选 revision 指定试用或旧版。",
            "task.track", "登记或续接目标后再派发游戏动作。goal 原意、constraints 字符串列表、newTask 布尔值。续接或修订填 false，恢复另一个目标可写其 id。可提供 completion、nextStep 字符串，bindings 对象。",
            "task.finish", "结束当前动作目标。evidence 为足以验证结果的本目标已结算作业 ID 列表，message 为交付说明。只在完成条件已满足时调用。",
            "task.reconcile", "记录中断写操作的现场复核。job 为 recovery 中的作业，evidence 为本次追加的实际读操作作业 ID；先核验其受影响位置和背包。",
            "task.stop", "停止并报告当前任务的已有进展。玩家要求取消时使用。",
            "history.receipt", "按 job ID 读取保存的工具回执。超长回执分段，提供 nextOffset 时可用 offset 续读。旧回执可解释相对数量，执行前复核现场。");

    private final MinecraftServer server;
    private final Tools tools = new Tools();
    private final Journal journal;
    private final SkillBook skills;
    private RobotBody body;
    private UUID owner;
    private Running running;
    private Turn turn;
    private CompletableFuture<String> inflight;
    private boolean closed;
    private int previousGeneration;

    private record CallKey(String tool, JsonObject args) {}
    private record Running(String job, String task, String tracked, String tool, JsonObject args, String dimension,
                           List<List<Integer>> targets, Work work, boolean agent, int generation) {}

    private static final class Turn {
        final String id = UUID.randomUUID().toString();
        final String instruction;
        final boolean review;
        final Map<String, Object> messageScene;
        final Knowledge.Hints hints;
        final Map<CallKey, Integer> repeated = new HashMap<>();
        final Set<CallKey> observations = new java.util.HashSet<>();
        String goal = "", interruptedGoal = "";
        String hintedObjective;
        Knowledge.Hints objectiveHints;
        int round = 1, calls, progress, checkpointProgress, emptyRounds;
        boolean continuation, sideQuestionAnswered;
        Turn(String instruction, boolean review, Map<String, Object> messageScene, Knowledge.Hints hints) {
            this.instruction = instruction; this.review = review; this.messageScene = messageScene; this.hints = hints;
        }
    }

    Partner(MinecraftServer server) {
        this.server = server;
        var folder = server.getWorldPath(LevelResource.ROOT).resolve("aicraft");
        journal = new Journal(folder);
        skills = new SkillBook(folder, tools);
        journal.append("runtime/open", null, Map.of("protocol", 2, "version", "1.1.0", "knowledge", tools.knowledge.version));
    }

    void spawn(ServerPlayer operator) {
        owner = operator.getUUID();
        ensureBody(operator);
        AICraft.reply(operator, RobotBody.NAME + " 已在线。");
    }

    private void ensureBody(ServerPlayer operator) {
        if (body != null && body.online()) return;
        if (body != null) body.remove();
        body = RobotBody.spawn(operator);
        previousGeneration = body.generation();
        journal.append("body/spawn", null, WorldAccess.body(body.player()));
    }

    void status(ServerPlayer operator) {
        if (body == null || !body.online()) AICraft.reply(operator, "机器人离线，可用 /aicraft spawn 召唤。");
        else AICraft.reply(operator, AICraft.JSON.toJson(WorldAccess.body(body.player())));
        var goal = journal.trackedTask();
        if (goal != null) AICraft.reply(operator, AICraft.JSON.toJson(goal));
    }

    void recordBreak(ServerPlayer actor, net.minecraft.core.BlockPos pos) {
        if (body != null && body.player() == actor) body.recordBreak(pos);
    }

    private void goalState(String turnId, String state, String reason) {
        var tracked = journal.trackedTask();
        if (tracked == null || "complete".equals(tracked.get("state").getAsString())) return;
        tracked.addProperty("state", state);
        tracked.addProperty("reason", reason);
        tracked.addProperty("revision", tracked.get("revision").getAsInt() + 1);
        journal.append("task/tracked", turnId, tracked);
    }

    void skills(ServerPlayer operator) {
        AICraft.reply(operator, AICraft.JSON.toJson(Map.of("builtins", tools.descriptions().keySet(), "saved", skills.describe())));
    }

    void learn(ServerPlayer operator) {
        begin(operator, "回顾可见的已结算游戏轨迹。找可复用且有游戏证据的做法，写成可替换参数的候选技能。证据不足请直接说明。", true);
    }

    void say(ServerPlayer operator, String text) {
        if (text.isBlank()) throw new IllegalArgumentException("请在 @ 后输入目标或问题。");
        begin(operator, text, false);
    }

    private void begin(ServerPlayer operator, String text, boolean review) {
        if (Model.key().isEmpty()) throw new IllegalStateException("缺少 DeepSeek 密钥，请用 /aicraft config 打开设置并保存。");
        owner = operator.getUUID();
        if (!review) ensureBody(operator);
        var previous = turn;
        cancelModel();
        if (!review && running != null && running.agent) cancelJob("PLAYER_UPDATE");
        var scene = operatorScene(operator);
        turn = new Turn(text, review, scene, tools.knowledge.hints(text));
        if (!review && previous != null) {
            turn.interruptedGoal = previous.goal.isEmpty() ? previous.interruptedGoal : previous.goal;
        }
        journal.append(review ? "learning/request" : "player", turn.id, Map.of("text", text, "scene", scene));
        if (!review) journal.append("language/terms", turn.id, turn.hints);
        if (running != null) {
            AICraft.reply(operator, "已收到更新，当前动作结算后继续。");
        } else {
            AICraft.reply(operator, review ? "正在复盘已有作业。" : "正在查看现场和任务。");
            plan();
        }
    }

    void resume(ServerPlayer operator) {
        resume(operator, null);
    }

    void resume(ServerPlayer operator, String id) {
        var goal = id == null ? journal.trackedTask() : journal.goal(id);
        if (goal == null || "complete".equals(goal.get("state").getAsString())) {
            throw new IllegalStateException("没有可恢复的目标。");
        }
        if (running != null || turn != null) throw new IllegalStateException("机器人正忙。");
        if (Model.key().isEmpty()) throw new IllegalStateException("缺少 DeepSeek 密钥。");
        owner = operator.getUUID();
        ensureBody(operator);
        String objective = goal.get("goal").getAsString();
        turn = new Turn("恢复已记录的目标。请先根据回执核对现场和可能已执行的操作。", false,
                operatorScene(operator), tools.knowledge.hints(objective));
        turn.goal = goal.get("id").getAsString();
        turn.continuation = true;
        if (id != null) journal.append("task/tracked", turn.id, goal);
        goalState(turn.id, "active", "OPERATOR_RESUME");
        journal.append("task/resume", turn.id, Map.of("goal", turn.goal));
        AICraft.reply(operator, "正在核对现场并恢复目标。");
        plan();
    }

    void terms(ServerPlayer operator, String text) {
        String json = AICraft.JSON.toJson(tools.knowledge.hints(text));
        AICraft.reply(operator, json.length() <= 3400 ? json : json.substring(0, 3300) + "…");
    }

    void direct(ServerPlayer operator, String tool, JsonObject args) {
        owner = operator.getUUID();
        if (tool.equals("task.stop")) { stop(operator); return; }
        if (running != null || turn != null) throw new IllegalStateException("机器人忙，可用 /aicraft stop 停止任务。");
        if (requiresBody(tool)) ensureBody(operator);
        start(tool, args, null);
    }

    private void start(String tool, JsonObject args, Turn plannedBy) {
        if (plannedBy != null && plannedBy.review && !tool.equals(SKILL_SAVE)) {
            throw new IllegalArgumentException("LEARNING_MAY_ONLY_SAVE_CANDIDATES");
        }
        if (plannedBy != null && WORLD_ACTIONS.contains(tool) && plannedBy.goal.isEmpty()) {
            throw new IllegalArgumentException("TRACK_GOAL_BEFORE_WORLD_ACTION");
        }
        if (plannedBy != null && RECOVERABLE_WRITES.contains(tool) && journal.hasUnresolved(plannedBy.goal)) {
            throw new IllegalArgumentException("OBSERVE_AND_RECONCILE_INTERRUPTED_JOB_BEFORE_WRITING");
        }
        String task = plannedBy == null ? null : plannedBy.id;
        Work work = switch (tool) {
            case SKILL_SAVE -> Work.immediate(() -> skills.save(args, plannedBy == null ? "manual" : plannedBy.review ? "review" : "chat"));
            case SKILL_ACTIVATE -> Work.immediate(() -> skills.activate(args));
            case SKILL_RUN -> skills.run(requireBody(), args);
            case "task.track" -> Work.immediate(() -> trackTask(plannedBy, args));
            case "task.reconcile" -> Work.immediate(() -> reconcile(plannedBy, args));
            case "history.receipt" -> Work.immediate(() -> readReceipt(args));
            default -> tools.create(requiresBody(tool) ? requireBody() : null, tool, args);
        };
        String job = UUID.randomUUID().toString();
        String trackedId = plannedBy == null ? "" : plannedBy.goal;
        boolean worldAction = RECOVERABLE_WRITES.contains(tool) && plannedBy != null;
        boolean bodyRequired = requiresBody(tool);
        String dimension = bodyRequired ? WorldAccess.dimension(body.player().level()) : "";
        List<List<Integer>> targets = !worldAction ? List.of() : args.has("pos")
                ? List.of(WorldAccess.coords(Tools.position(args, "pos"))) : work.recoveryTargets();
        journal.append("tool/call", task, Map.of("job", job, "tracked", trackedId, "tool", tool, "args", args,
                "dimension", dimension, "worldAction", worldAction, "targets", targets));
        running = new Running(job, task, trackedId, tool, args, dimension, targets, work, plannedBy != null, bodyRequired ? body.generation() : -1);
    }

    private static boolean requiresBody(String tool) {
        return !tool.startsWith("knowledge.") && !tool.startsWith("task.") && !tool.equals("history.receipt")
                && !tool.equals(SKILL_SAVE) && !tool.equals(SKILL_ACTIVATE);
    }

    private Work.Receipt trackTask(Turn current, JsonObject args) {
        String goal = Tools.string(args, "goal", 1500);
        boolean fresh = Tools.bool(args, "newTask");
        var items = args.get("constraints");
        if (items == null || !items.isJsonArray() || items.getAsJsonArray().size() > 12) {
            throw new IllegalArgumentException("EXPECTED_CONSTRAINTS_ARRAY");
        }
        var constraints = new java.util.ArrayList<String>();
        for (var item : items.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString() || item.getAsString().length() > 400) {
                throw new IllegalArgumentException("EXPECTED_SHORT_CONSTRAINT");
            }
            constraints.add(item.getAsString());
        }
        String requestedId = args.has("id") ? Tools.string(args, "id", 48) : null;
        if (fresh && requestedId != null) throw new IllegalArgumentException("NEW_TASK_DOES_NOT_TAKE_ID");
        if (requestedId != null && current != null && !current.goal.isEmpty() && !current.goal.equals(requestedId)) {
            throw new IllegalArgumentException("GOAL_ALREADY_BOUND_FOR_THIS_INPUT");
        }
        var prior = requestedId == null ? journal.trackedTask() : journal.goal(requestedId);
        if (requestedId != null && (prior == null || "complete".equals(prior.get("state").getAsString()))) {
            throw new IllegalArgumentException("NO_SUCH_OPEN_GOAL");
        }
        boolean create = fresh || prior == null || "complete".equals(prior.get("state").getAsString());
        if (create && current != null && (current.continuation || !current.goal.isEmpty())) {
            return Work.Receipt.blocked("GOAL_ALREADY_BOUND_FOR_THIS_INPUT");
        }
        String id = create ? UUID.randomUUID().toString() : prior.get("id").getAsString();
        var tracked = create ? new JsonObject() : prior;
        int revision = create ? 1 : prior.get("revision").getAsInt() + 1;
        tracked.addProperty("id", id);
        tracked.addProperty("revision", revision);
        tracked.addProperty("goal", goal);
        tracked.add("constraints", AICraft.JSON.toJsonTree(constraints));
        tracked.addProperty("state", "active");
        tracked.remove("reason");
        for (String field : List.of("completion", "nextStep")) {
            if (args.has(field)) tracked.addProperty(field, Tools.string(args, field, 1200));
        }
        if (args.has("bindings")) {
            var bindings = SkillBook.object(args, "bindings");
            if (bindings.toString().length() > 1800) throw new IllegalArgumentException("BINDINGS_TOO_LARGE");
            tracked.add("bindings", bindings);
        }
        if (current != null) {
            if (create) tracked.addProperty("initialInstruction", current.instruction);
            journal.append("task/tracked", current.id, tracked);
            current.goal = id;
        } else journal.append("task/tracked", null, tracked);
        return Work.Receipt.verified(tracked);
    }

    private Work.Receipt readReceipt(JsonObject args) {
        var receipt = journal.receipt(Tools.string(args, "job", 48));
        if (receipt == null) return Work.Receipt.blocked("UNKNOWN_OR_EVICTED_JOB");
        String text = receipt.toString();
        if (text.length() <= 5200 && !args.has("offset")) return Work.Receipt.verified(receipt);
        int offset = args.has("offset") ? Tools.integer(args.get("offset"), "offset", 0, text.length()) : 0;
        int end = Math.min(text.length(), offset + 3800);
        if (end > offset && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return Work.Receipt.verified(Map.of("jsonFragment", text.substring(offset, end),
                "length", text.length(), "offset", offset, "nextOffset", end < text.length() ? end : -1));
    }

    private Work.Receipt reconcile(Turn current, JsonObject args) {
        if (current == null || current.goal.isEmpty()) return Work.Receipt.blocked("TASK_NOT_BOUND");
        String job = Tools.string(args, "job", 48);
        var pending = journal.unresolved(current.goal, job);
        if (pending == null) return Work.Receipt.blocked("NO_SUCH_INTERRUPTED_JOB");
        var proof = evidence(current, args);
        var detail = pending.getAsJsonObject("data");
        var remaining = new java.util.HashSet<JsonElement>();
        if (detail.has("targets")) detail.getAsJsonArray("targets").forEach(remaining::add);
        else if (detail.getAsJsonObject("args").has("pos")) remaining.add(detail.getAsJsonObject("args").get("pos"));
        String dimension = detail.has("dimension") ? detail.get("dimension").getAsString() : "";
        boolean backpack = false;
        for (var row : proof) {
            if (row.get("seq").getAsLong() <= pending.get("seq").getAsLong()) continue;
            var result = row.getAsJsonObject("data");
            var value = result.getAsJsonObject("receipt").get("evidence");
            if (!value.isJsonObject()) continue;
            var observed = value.getAsJsonObject();
            if (!observed.has("dimension") || !dimension.isEmpty() && !dimension.equals(observed.get("dimension").getAsString())) continue;
            String tool = result.get("tool").getAsString();
            if (tool.equals("body.status") && observed.has("backpack")) backpack = true;
            if (Set.of("world.block", "inventory.inspect").contains(tool)) remaining.remove(observed.get("position"));
        }
        if (!remaining.isEmpty() || !backpack) return Work.Receipt.blocked("NEED_FRESH_TARGET_AND_BODY_OBSERVATION",
                Map.of("positions", remaining, "backpackObserved", backpack));
        journal.append("job/reconciled", current.id, Map.of("job", job, "tracked", current.goal, "evidence", args.get("evidence")));
        return Work.Receipt.verified(Map.of("job", job));
    }

    private List<JsonObject> evidence(Turn current, JsonObject args) {
        var ids = args.get("evidence");
        if (ids == null || !ids.isJsonArray() || ids.getAsJsonArray().isEmpty() || ids.getAsJsonArray().size() > 20) {
            throw new IllegalArgumentException("EXPECTED_EVIDENCE_JOB_IDS");
        }
        var rows = new ArrayList<JsonObject>();
        for (var id : ids.getAsJsonArray()) {
            if (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("EXPECTED_JOB_ID");
            var row = journal.receipt(id.getAsString());
            if (row == null) throw new IllegalArgumentException("UNKNOWN_EVIDENCE_JOB");
            var data = row.getAsJsonObject("data");
            var receipt = data.getAsJsonObject("receipt");
            if (!current.goal.equals(data.get("tracked").getAsString()) || !receipt.get("state").getAsString().equals("verified")
                    || !requiresBody(data.get("tool").getAsString())) throw new IllegalArgumentException("EVIDENCE_NOT_VERIFIED_FOR_THIS_GOAL");
            if (receipt.get("evidence") instanceof JsonObject seen
                    && (seen.has("loaded") && !seen.get("loaded").getAsBoolean()
                        || seen.has("scannedCells") && seen.get("scannedCells").getAsInt() == 0)) {
                throw new IllegalArgumentException("EVIDENCE_HAS_NO_WORLD_COVERAGE");
            }
            rows.add(row);
        }
        return rows;
    }

    private RobotBody requireBody() {
        if (body == null || !body.online() || !body.player().isAlive()) throw new IllegalStateException("BODY_UNAVAILABLE");
        return body;
    }

    private void plan() {
        Turn current = turn;
        if (current == null || running != null || inflight != null || closed) return;
        if (current.calls == ROUND_CALLS && !nextRound(current)) return;
        String key = Model.key();
        if (key.isEmpty()) { finish("model_error", "未读取到 DeepSeek 密钥。"); return; }
        var context = new LinkedHashMap<String, Object>();
        context.put("instruction", current.instruction);
        context.put("mode", current.review ? "review_candidates_only" : current.sideQuestionAnswered ? "resume_after_question" : "task");
        context.put("task", current.id);
        context.put("termHints", current.hints);
        context.put("messageScene", current.messageScene);
        if (current.goal.isEmpty() && !current.interruptedGoal.isEmpty()) context.put("interruptedGoal", current.interruptedGoal);
        context.put("planning", Map.of("round", current.round, "maxRounds", current.review || current.goal.isEmpty() ? 1 : MAX_ROUNDS,
                "remainingCallsThisRound", ROUND_CALLS - ++current.calls,
                "remainingCallsInRun", (current.review || current.goal.isEmpty() ? 0 : MAX_ROUNDS - current.round) * ROUND_CALLS
                        + ROUND_CALLS - current.calls, "boundGoal", current.goal, "continuation", current.continuation));
        context.put("history", journal.context());
        if (current.goal.isEmpty() && !current.review) context.put("recentGoals", journal.recentGoals());
        var tracked = journal.trackedTask();
        if (tracked != null) {
            String id = tracked.get("id").getAsString();
            context.put("trackedTask", tracked);
            context.put("goalReceipts", journal.taskReceipts(id));
            context.put("recovery", journal.unresolved(id));
            String objective = tracked.get("goal").getAsString();
            if (!current.goal.isEmpty() && !objective.equals(current.instruction)) {
                if (!objective.equals(current.hintedObjective)) {
                    current.hintedObjective = objective;
                    current.objectiveHints = tools.knowledge.hints(objective);
                }
                context.put("goalTermHints", current.objectiveHints);
            }
        }
        context.put("tools", current.review ? Map.of(SKILL_SAVE, MANAGEMENT.get(SKILL_SAVE)) : toolSchema());
        context.put("savedSkills", skills.describe());
        if (body != null && body.online()) {
            context.put("robot", WorldAccess.body(body.player()));
            context.put("historicalWorldObservations", journal.memory(WorldAccess.dimension(body.player().level())));
        }
        var operator = operator();
        if (operator != null) context.put("operator", operatorScene(operator));
        var prompt = Model.messages(context);
        String request = UUID.randomUUID().toString();
        journal.append("model/request", current.id, Map.of("request", request, "model", Model.ID, "messages", prompt));
        var future = Model.request(key, prompt);
        inflight = future;
        future.whenComplete((output, error) -> server.execute(() -> {
            if (closed || turn != current || inflight != future) return;
            inflight = null;
            executeReply(current, request, output, error);
        }));
    }

    private static Map<String, Object> operatorScene(ServerPlayer operator) {
        var scene = new LinkedHashMap<String, Object>();
        scene.put("position", WorldAccess.coords(operator.blockPosition()));
        scene.put("dimension", WorldAccess.dimension(operator.level()));
        var pointed = RobotBody.hit(operator);
        if (pointed != null) {
            var pos = pointed.getBlockPos();
            scene.put("pointingAt", WorldAccess.coords(pos));
            var state = WorldAccess.state(operator.level(), pos);
            if (state != null) scene.put("pointedBlock", WorldAccess.id(state));
        }
        return scene;
    }

    private boolean nextRound(Turn current) {
        var goal = journal.trackedTask();
        boolean eligible = !current.review && !current.goal.isEmpty() && goal != null
                && current.goal.equals(goal.get("id").getAsString()) && "active".equals(goal.get("state").getAsString());
        current.emptyRounds = current.progress == current.checkpointProgress ? current.emptyRounds + 1 : 0;
        String reason = !eligible ? "ROUND_CALL_LIMIT" : current.emptyRounds >= 2 ? "NO_VERIFIED_PROGRESS"
                : current.round == MAX_ROUNDS ? "RUN_BUDGET_LIMIT" : "CONTINUE";
        journal.append("task/round", current.id, Map.of("goal", current.goal, "round", current.round, "reason", reason,
                "progress", current.progress - current.checkpointProgress, "calls", current.calls,
                "revision", goal == null ? 0 : goal.get("revision").getAsInt()));
        if (!reason.equals("CONTINUE")) {
            if (eligible) goalState(current.id, reason.equals("NO_VERIFIED_PROGRESS") ? "blocked" : "paused", reason);
            String message = switch (reason) {
                case "NO_VERIFIED_PROGRESS" -> "连续两轮没有取得可验证的新进展，目标已保留。可补充条件或用 /aicraft resume 重新查看现场。";
                case "RUN_BUDGET_LIMIT" -> "本次任务的模型调用额度已用完，已保留目标和回执。可用 /aicraft resume 继续。";
                default -> "本轮模型调用额度已用完。";
            };
            finish(reason, message);
            return false;
        }
        current.checkpointProgress = current.progress;
        current.round++;
        current.calls = 0;
        current.continuation = true;
        return true;
    }

    private Map<String, String> toolSchema() {
        var all = new LinkedHashMap<>(tools.descriptions());
        all.putAll(MANAGEMENT);
        return all;
    }

    private void executeReply(Turn current, String request, String output, Throwable error) {
        try {
            if (error != null) {
                Throwable cause = error.getCause() == null ? error : error.getCause();
                String code = cause instanceof IllegalStateException && cause.getMessage() != null
                        && cause.getMessage().matches("[A-Z0-9_]{2,50}") ? cause.getMessage() : "MODEL_REQUEST_FAILED";
                journal.append("model/error", current.id, Map.of("request", request, "code", code));
                if (!current.goal.isEmpty()) goalState(current.id, "paused", code);
                finish("model_error", "模型调用未完成（" + code + "）。");
                return;
            }
            journal.append("model/reply", current.id, Map.of("request", request, "output", output));
            var response = JsonParser.parseString(output).getAsJsonObject();
            if (response.keySet().equals(Set.of("message", "continueGoal"))) {
                replyAndContinue(current, response);
                return;
            }
            if (response.keySet().equals(java.util.Set.of("message"))) {
                String message = Tools.string(response, "message", 16_000);
                if (!current.goal.isEmpty()) goalState(current.id, "paused", "MODEL_REPORT");
                finish("answered", message);
                return;
            }
            if (!response.keySet().equals(java.util.Set.of("tool", "args"))) throw new IllegalArgumentException("EXPECTED_MESSAGE_OR_TOOL_ARGS");
            String tool = Tools.string(response, "tool", 80);
            var args = SkillBook.object(response, "args");
            if (tool.equals("task.stop") && !current.review) {
                goalState(current.id, "paused", "OPERATOR_REQUEST");
                finish("cancelled", "已停止当前任务。");
                return;
            }
            if (tool.equals("task.finish") && !current.review) {
                complete(current, args);
                return;
            }
            var call = new CallKey(tool, args);
            if (current.repeated.merge(call, 1, Integer::sum) > 2) throw new IllegalArgumentException("REPEATED_CALL_CHANGE_TARGET_OR_STRATEGY");
            start(tool, args, current);
        } catch (RuntimeException e) {
            String reason = e instanceof IllegalArgumentException ? e.getMessage() : "PLAN_OR_TOOL_UNAVAILABLE";
            if (!(e instanceof IllegalArgumentException)) AICraft.LOG.warn("event=plan_rejected task={}", current.id, e);
            try {
                journal.append("tool/result", current.id, Map.of("tool", "plan", "receipt", Work.Receipt.blocked("PLAN_REJECTED", String.valueOf(reason))));
            } catch (RuntimeException logFailure) { fail(logFailure); }
        }
    }

    private void replyAndContinue(Turn current, JsonObject reply) {
        String id = Tools.string(reply, "continueGoal", 48);
        var tracked = journal.trackedTask();
        if (current.review || !current.goal.isEmpty() || !current.interruptedGoal.equals(id) || tracked == null
                || !id.equals(tracked.get("id").getAsString()) || !"active".equals(tracked.get("state").getAsString())) {
            throw new IllegalArgumentException("NO_RUNNING_GOAL_TO_CONTINUE_AFTER_QUESTION");
        }
        String message = Tools.string(reply, "message", 16_000);
        journal.append("answer", current.id, Map.of("state", "side_question", "text", message, "continuingGoal", id));
        current.goal = id;
        current.continuation = true;
        current.sideQuestionAnswered = true;
        AICraft.reply(operator(), message);
    }

    private void complete(Turn current, JsonObject args) {
        var goal = journal.trackedTask();
        if (goal == null || !current.goal.equals(goal.get("id").getAsString()) || journal.hasUnresolved(current.goal)) {
            throw new IllegalArgumentException("NO_ACTIVE_OR_RECONCILED_GOAL");
        }
        String message = Tools.string(args, "message", 16_000);
        evidence(current, args);
        goalState(current.id, "complete", "MODEL_AND_RECEIPTS");
        journal.append("task/completed", current.id, Map.of("goal", current.goal, "evidence", args.get("evidence")));
        finish("verified", message);
    }

    void tick() {
        try {
            if (body != null) {
                body.tick();
                if (!body.online()) {
                    cancelJob("BODY_DISCONNECTED");
                    body.remove();
                    body = null;
                } else if (body.generation() != previousGeneration) {
                    previousGeneration = body.generation();
                    journal.append("body/respawn", null, WorldAccess.body(body.player()));
                }
            }
            if (running != null) {
                var job = running;
                Work.Receipt settle;
                try {
                    settle = job.generation < 0 || body != null && body.generation() == job.generation && body.player().isAlive()
                            ? job.work.tick() : Work.Receipt.blocked("BODY_CHANGED", job.work.progress());
                } catch (IllegalArgumentException e) {
                    settle = Work.Receipt.blocked("INVALID_TOOL_ARGUMENT", String.valueOf(e.getMessage()));
                }
                if (settle != null) {
                    job.work.cancel();
                    running = null;
                    journal.append("tool/result", job.task, Map.of("job", job.job, "tracked", job.tracked,
                            "tool", job.tool, "args", job.args, "receipt", settle, "dimension", job.dimension, "targets", job.targets));
                    if (turn != null && turn.id.equals(job.task)) noteProgress(turn, job, settle);
                    if (!job.agent) {
                        String result = AICraft.JSON.toJson(settle);
                        AICraft.reply(operator(), result.length() <= 1600 ? result
                                : result.substring(0, 1500) + "… 完整回执在 events.jsonl，作业 " + job.job);
                    }
                }
            }
            plan();
        } catch (RuntimeException e) { fail(e); }
    }

    private static void noteProgress(Turn turn, Running job, Work.Receipt receipt) {
        var call = new CallKey(job.tool, job.args);
        if (!receipt.state().equals("verified") || !requiresBody(job.tool)) return;
        if (RECOVERABLE_WRITES.contains(job.tool)) {
            turn.progress++;
            turn.repeated.remove(call);
            turn.repeated.keySet().removeIf(key -> Set.of("world.find", "world.block", "inventory.inspect", "body.status").contains(key.tool));
            return;
        }
        if (receipt.evidence() instanceof Map<?, ?> evidence
                && (Boolean.FALSE.equals(evidence.get("loaded")) || Integer.valueOf(0).equals(evidence.get("scannedCells")))) return;
        if (turn.observations.add(call)) turn.progress++;
    }

    private void finish(String state, String text) {
        if (turn == null) return;
        String task = turn.id;
        turn = null;
        journal.append("answer", task, Map.of("state", state, "text", text));
        AICraft.reply(operator(), text);
    }

    private void cancelModel() {
        var pending = inflight;
        inflight = null;
        if (pending != null) pending.cancel(true);
    }

    private void cancelJob(String reason) {
        var job = running;
        running = null;
        if (job == null) return;
        job.work.cancel();
        journal.append("job/interrupted", job.task, Map.of("job", job.job, "tracked", job.tracked, "tool", job.tool,
                "args", job.args, "dimension", job.dimension, "reason", reason, "progress", job.work.progress(), "targets", job.targets));
    }

    private ServerPlayer operator() { return owner == null ? null : server.getPlayerList().getPlayer(owner); }

    void stop(ServerPlayer operator) {
        cancelModel();
        cancelJob("OPERATOR_STOP");
        if (body != null) body.stop();
        goalState(turn == null ? null : turn.id, "paused", "OPERATOR_STOP");
        if (turn != null) finish("cancelled", "已停止任务，保留已发生的效果。");
        else AICraft.reply(operator, "已停止动作。");
    }

    void dismiss(ServerPlayer operator) {
        stop(operator);
        if (body != null) { body.remove(); body = null; }
        AICraft.reply(operator, "机器人已离线。");
    }

    private void fail(RuntimeException error) {
        AICraft.LOG.error("event=runtime_failure", error);
        cancelModel();
        try { cancelJob("RUNTIME_ERROR"); }
        catch (RuntimeException cleanup) { error.addSuppressed(cleanup); }
        try { if (body != null) body.remove(); }
        catch (RuntimeException cleanup) { error.addSuppressed(cleanup); }
        body = null;
        turn = null;
        AICraft.reply(operator(), "机器人因执行异常停止，请查看 latest.log。");
    }

    void close() {
        closed = true;
        cancelModel();
        try { cancelJob("WORLD_STOP"); }
        catch (RuntimeException error) { AICraft.LOG.warn("event=job_cleanup_failed", error); }
        try { if (body != null) body.remove(); }
        catch (RuntimeException error) { AICraft.LOG.warn("event=body_cleanup_failed", error); }
    }
}
