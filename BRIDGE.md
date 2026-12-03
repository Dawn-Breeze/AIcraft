# 测试桥（1.1.1+bridge）

> 历史文档：单 jar 内嵌测试桥的试验说明。该试验在 1.1.1 已整体回退（见 [DEVLOG.md](DEVLOG.md)），当前测试夹具是独立模组 `localtest`，不随交付模组发布。

一个世界、两个假人、两条决策链：

| bot | 名字 | 决策来源 | 聊天 | 用途 |
|---|---|---|---|---|
| A | `LocalWorkerV1` | 直连 DeepSeek（`planner=deepseek-flash`） | 会说话 | 被测对象：1.1.0 的完整闭环 |
| B | `LocalWorkerB` | 外部会话（`planner=external-session`） | 不说话，只走桥 | 由测试方操作，作为对照 |

两者的解析、校验、执行、回执代码完全相同：A、B 都经 `Partner.executeReply` → `start` → `Work`，区别只在 `Planner.complete()` 是发 HTTP 还是写文件。

## 启动

1. 启动 26.3 客户端，进单人存档（需要主玩家在线；`allowed()` 要求单机且是存档主人）。
2. 打开作弊：`/gamemode creative` 或至少允许 `/tp`、`/give`、`/tick`。
3. `/aicraft spawn` 召唤 A（会回报 `LocalWorkerV1 已在线`）。
4. A 需要密钥：环境变量 `DEEPSEEK_API_KEY`，或 `config/aicraft.key`。
5. 之后对 A 说话：`@走到云杉原木上`。
6. B 由桥驱动：写一条 `{"op":"spawn","bot":"B"}`，再用 `say` 把自然语言喂给它。

## 目录

存档根下 `aicraft/`：

```
aicraft/
  A/                       A 的 journal（jsonl）
  B/                       B 的 journal
  bridge/
    commands.jsonl         进：测试方 → 游戏（一行一个 JSON）
    results.jsonl          出：每条命令的结果
    events.jsonl           出：plan/start、job/settled、answer、bridge/open
    state.json             出：感知快照（两个 bot + 主玩家），每 20 tick 刷新
    wire/                  出：A 的 DeepSeek 请求/响应原文
    plans/A/<id>-request.json  A 的模型视图（若换成外部）
    plans/B/<id>-request.json  B 的模型视图（完整 payload + context）
    plans/B/<id>-reply.json    进：测试方写回的答复
```

`state.json` 是"世界真实状态"（每个 bot 的位置、背包、8 格内容器与库存、附近实体、9×9 地表高度、最近计划与回执）；`plans/B/*-request.json` 是"模型视图"（和 DeepSeek 收到的同构，含 instruction、termHints、history、robot、operator、tools 等）。两份都给，才能区分"模型看不到"与"模型想错了"。

## 命令协议（`commands.jsonl`，追加一行）

| op | 字段 | 说明 |
|---|---|---|
| `say` | `bot`, `text` | 当作玩家对 bot 说话，走 `Partner.begin` → `plan()` |
| `raw` | `bot`, `tool`, `args` | 绕过模型直接调工具（`world.goto` 等） |
| `spawn` / `dismiss` / `stop` | `bot` | 召唤 / 移除 / 停止 |
| `move` | `bot`, `dir`(forward/back/left/right/up/down), `blocks` 1–64 | 测试用自由移动（逐格瞬移，不受碰撞） |
| `look` | `bot`, `at:[x,y,z]` 或 `yaw`/`pitch` | 转向 |
| `gamemode` | `bot`, `value`(survival/creative/adventure/spectator) | 切换 |
| `dump` / `status` | — | 立即写/回 `state.json` |

结果追加到 `results.jsonl`：`{"ok":true,...}` 或 `{"ok":false,"error":"TARGET_CHUNK_NOT_LOADED"}`。

## B 的回合流程

1. 我在 `commands.jsonl` 写入 `{"op":"say","bot":"B","text":"走到云杉原木上"}`。
2. B 的 `Partner.begin` → `plan()` 组装 context → `ExternalPlanner` 写 `plans/B/<id>-request.json`，并在 `events.jsonl` 记 `plan/start`。
3. 我读该文件（模型视图），同时读 `state.json`（世界真值），决定下一步，把答复写入 `plans/B/<id>-reply.json`：`{"content":"{\"tool\":\"world.goto\",\"args\":{...}}"}` 或裸文本。
4. 游戏下一 tick 读到，走与 A 完全相同的 `executeReply` 解析；被拒会记 `PLAN_REJECTED` 回执。
5. 作业结算写 `events.jsonl` 的 `job/settled`，`state.json` 的 `lastReceipt` 更新。

请求超时 600 秒；同一时刻每个 bot 最多一个未决请求。

## 审计 A

`wire/` 下每次调用两个文件：`NNNNNN-A-request.json`（完整 payload：model、messages、response_format、thinking、stream、max_tokens）与 `NNNNNN-A-response.json`（HTTP 状态、耗时、原始响应体）。这就是"钩子"：可以直接核对发给 API 的提示词与 API 返回的原文，而不依赖客户端日志。

## 注意

- 两个 bot 会互相挡路；测试时最好分区（A 在 8 格外）或串行（先让 B 停下再测 A）。
- B 的对话轮次由外部会话驱动，慢是正常的；对照时只比"结论与结局"，不比耗时。
- `move` 是瞬移，没有碰撞和掉落伤害；只用于摆位，不用来测寻路。
- 世界必须是单人存档副本；`/aicraft` 命令和桥都只在单机主人下生效。
- A、B 共用同一个 mod id（`aicraft`），不要把 0.13.0 的 jar 一起放进 mods。
