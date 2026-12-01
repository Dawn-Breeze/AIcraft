# 开发日志（DEVLOG）

本仓库是 AICraft 独立版（`aicraft`）的源码仓库。Minecraft Java 26.3 + Fabric Loader 0.20.1 + Fabric API 0.167.0，机器人本身是模组自管的原版 `ServerPlayer`，可由模型规划，也可在关闭模型后继续执行已接受的服务端作业。

## 版本管理说明

本仓库从 **1.1.6 开始**纳入版本管理：仓库只有一个初始提交，内容就是 1.1.6 的源码与仓库文件。1.0.0–1.1.5 的源码快照只保留在本地 `build/libs/*-sources.zip`（`build/` 不入库），不以提交形式存在于本仓库；下面的时间线仅作为开发记录保留。设计讨论与故障诊断档案在仓库之外的工作区 `brigde/` 目录，未纳入本仓库。

构建产物（`build/libs/aicraft-<版本>.jar`）默认不入库，清单与哈希见下表，可对照本地 `build/libs` 或后续 GitHub Release。

## 版本时间线

| 版本 | 构建时间（+08:00） | jar 大小 | sha256（前 16 位） | 摘要 |
|---|---|---|---|---|
| 1.0.0 | 2026-12-01 13:40:11 | 260,593 B | `CF03900599D04F23` | 独立服务端玩家首个可运行构建 |
| 1.1.0 | 2026-12-01 19:05:46 | 381,647 B | `959625C331A05D37` | 术语解析、标签/配方查询、目标续轮 |
| 1.1.1+bridge | 2026-12-01 19:38:47 | 405,959 B | `381E006A5E66402D` | 试验：单 jar 内嵌测试桥（已回退） |
| 1.1.1 | 2026-12-01 20:59:48 | 388,690 B | `3467EDFA41F7D448` | `world.tally` 与容器上位词 |
| 1.1.2 | 2026-12-01 21:35:37 | 399,770 B | `172E26F71AB322C2` | 容器交互改为服务端直读写 |
| 1.1.3 | 2026-12-01 22:06:59 | 403,062 B | `A4E87B6E8EB35A54` | 合成器槽位启用/禁用 |
| 1.1.4 | 2026-12-01 22:29:43 | 402,718 B | `6F320EED72CC6981` | 删除 `world.place`，拆除走原版生存 |
| 1.1.5 | 2026-12-01 22:55:29 | 402,191 B | `023F2C1758E33AAF` | 项目更名 AICraft（mod id/包名/数据目录/产物名全部改名） |
| 1.1.6 | 2026-12-01 23:24:47 | 407,296 B | `EC125D55EB5765A1` | 根命令改为 `/aicraft`，新增游戏内模型密钥设置 |

完整 sha256：

- 1.0.0 `CF03900599D04F2320C1AF47CE02E9203BDA414EABDBB9093D72F2B73E4DD48F`
- 1.1.0 `959625C331A05D37C0D43AD44D1900467CA98F743EA63889F3490F764EA16ED2`
- 1.1.1+bridge `381E006A5E66402DE3A8D6796228843C2A4143965608C333BDA924A0BCC7C7C0`
- 1.1.1 `3467EDFA41F7D44844910F6F33D41D9DD19ECB46E9AABC2DCD8DA332A89B4037`
- 1.1.2 `172E26F71AB322C20139275E1A230ED6CDFC4D6FB9841DB77139EF8C1C52568F`
- 1.1.3 `A4E87B6E8EB35A54393BAD3CCBDAEB5106A243944CF26FB47EB79C82A7BC0A30`
- 1.1.4 `6F320EED72CC6981E1181AEE82627E717038FEE81A1113F1907F7EB26F7CF186`
- 1.1.5 `023F2C1758E33AAF01DA4DCF91FE2EDA415A2AB5B5378BA4CE3E78367A64363E`
- 1.1.6 `EC125D55EB5765A1D012BBAB2ADCF93C04EDD3B32D030CBDDFC0459AC49A8805`

## 1.0.0 独立服务端玩家

- 不再依赖 Carpet 假人：模组自行创建并管理原版 `ServerPlayer`（固定 UUID、独立玩家数据、死亡后按 UUID 重绑），可与 Carpet 同装。
- 分层：`AICraft`/`Partner`（会话与工具循环）、`RobotBody`（逐 tick 身体执行）、`Navigation`（FEET/NEAR/TOP/TOUCH 四种到达模式，寻路层移植 Baritone 算法）、`WorldAccess`（世界事实查询）、`Work`（带证据回执的作业）、`SkillBook`、`Journal`（`events.jsonl` 审计）。
- 技能：`world.find`、`world.goto`、`world.act`（use/break/place）、`inventory.move/inspect`、`body.status`、`task.track` 等；模型只是可选规划器，作业由服务端按 tick 推进。
- 已知问题（后续版本修复）：容器交互依赖 `MenuWork` 打开原版菜单，只支持箱子/陷阱箱/木桶；`break` 的完成判定依赖 `body.blockBreaks()`，但 `recordBreak()` 没有调用点，回执不可达；`world.act place` 用 `BlockPlaceContext` 校验，不能批量。

## 1.1.0 术语、查询与长任务

- 本地 Minecraft 术语重叠匹配（`/aicraft terms` 预览）：保留原文位置、完整词标记、候选注册类别与 ID，把原话、准确 ID、短释义和歧义候选一起发给规划模型。
- `knowledge.lookup` 支持本地名称/别名、`&ID`、`#标签`、`@命名空间`、`%创造页签`；`knowledge.recipes` 查原版 26.3 配方 JSON。
- `ItemFacts`：槽位行列写法（`{row,column}`）与常见物品组件（药水、附魔、耐久、染色等）。
- 目标检查点与自动续轮：每条新目标最多自动推进 4 轮、每轮最多 8 次模型调用；连续两轮无新进展停止；`task.finish` 必须引用本目标实际结算的作业。
- 已知问题：跨目标世界事实只补 3 条旧回执；候选 ID 每轮重排。

## 1.1.1+bridge 试验（未发布）

- 为在同一个 jar 内同时跑测试桥与交付 bot，临时加入 `Bridge`/`Perception`/`Session`/`Wire`/`Planner`/`DeepSeekPlanner`/`ExternalPlanner`。
- 结果：交付树被污染（7 个 bridge 文件混入 `dev/aicraft/v1`），测试 bot 的命令在重启后会重放，`state.json` 体积失控。下一个提交整体回退，测试夹具改为独立模组（仓库外的 `localtest`，提供 `LocalWorkerB` 与文件桥）。
- 该实验的源码未进入本仓库（仓库从 1.1.6 起版），仅作记录。

## 1.1.1 容器统计与上位词

- 回退内嵌桥：删除 7 个 bridge 文件，从 1.1.0 的源码快照恢复被覆盖的文件。
- 新增 `world.tally`：`matched`、`containerTypes`、`filled`、`itemTotals`、`nonEmpty`（最多 48 条）、`nonEmptyTruncated`；`world.find` 的容器结果内联 `items` 并给出 `itemTotalsScope`。
- `Vocabulary` 16 组上位词：容器、存储容器、加工容器、箱子、木桶、漏斗、潜影盒、末影箱、熔炉、高炉、烟熏炉、酿造台、发射器、投掷器、合成器、工作台。
- 修复：重启重放旧命令（`commandOffset = Files.size(commands)`）；桥状态文件缩小为 8 条摘要。
- 实测（测试存档 `wtest`，半径 16/垂直 8「容器」）：75 个容器全是木桶、7 个有货，与存档 NBT 真值一致；「加工容器」解析为 4 种方块、命中 0，回答明确说明范围内没有。

## 1.1.2 服务端直读写容器

- `ContainerWork`：直接读写服务端 `Container`，不再打开菜单。覆盖全部方块容器（箱子、陷阱箱、木桶、漏斗、熔炉、高炉、烟熏炉、发射器、投掷器、合成器、潜影盒、酿造台等）与实体容器（箱子矿车/运输船，按 UUID）；双箱自动合并为 `CompoundContainer`（54 槽），另一半缺失返回 `DOUBLE_CHEST_INCOMPLETE`。
- `inventory.inspect/take/put/move` 四技能；槽位语义 `roles`（熔炉 `input/fuel/output`、酿造台五槽、合成器九格 `grid`/`disabled` 等）；10 种拒绝码；省略槽位时自动挑同物品槽或空槽。
- 新增 `world.place`：`direct`/`item`/`auto` 三模式、`cells` 批量、`replace`、`perTick`，逐格回执 `PLACED/OCCUPIED/ALREADY_PLACED/MISSING_ITEM/SET_FAILED/CHUNK_UNLOADED`；删除 `MenuWork`。
- 实测：65 格石头地板一次直写 verified；漏斗 put/take 往返（空槽 5→4→5）；双箱显式 `type=left/right` 合并 54 槽；熔炉/酿造台/发射器/投掷器/潜影盒/木桶槽位全部读取正确；物品模式放 1 格扣 1 个石头。
- 缺陷：`mode=direct` 可直接写入空气来删除方块，绕过原版破坏流程（后续在 1.1.4 移除该通道）。

## 1.1.3 合成器槽位启用/禁用

- 新增 `inventory.configure {slots:[0..8], disabled}`：只对合成器有效，非合成器返回 `NOT_CONFIGURABLE`，逐槽回执 `before/after` 与当前 `disabledSlots`，回读不符返回 `CONFIGURE_NOT_VERIFIED`。
- `inventory.inspect` 读取真实禁用状态（`CrafterBlockEntity.isSlotDisabled`），`roles` 给 `grid`/`disabled` 并附 `disabledSlots`；向禁用槽 `put`/`move` 返回 `SLOT_DISABLED`；自动挑槽跳过禁用槽；`{row,column}` 对 9 槽合成器按 3×3 解释。
- 本版按要求只修功能、未在游戏内实测。

## 1.1.4 删除 world.place，拆除走原版生存

- 删除 `world.place` 工具与 `PlaceWork`：不再允许直接改世界、覆盖方块或批量直写；`world.act {op:"place"}` 保留单格原版放置（先到可交互距离、`BlockPlaceContext.canPlace()` 校验、成功才扣物品）。
- `world.act {op:"break"}` 改走新 `BreakWork`：逐格处理，走到可交互距离并持续对准，按 `BlockState.getDestroyProgress` 累积进度，满 1 才调用 `ServerPlayerGameMode.destroyBlock`（消耗主手工具耐久、按原版掉落），回读确认方块变空气，记录工具耐久差与新增掉落物；一次一格，`MINING_TIMEOUT=2400` tick。可选 `tool` 指定换到主手的工具。
- 删除 `BlockWork` 的 BREAK 分支：旧路径依赖 `RobotBody.blockBreaks()` 与从未被调用的 `recordBreak()`，实测会误报 `CHANGE_WITHOUT_PLAYER_BREAK`。
- 尚未在新客户端实测（构建、部署完成：`mods/aicraft-1.1.4+26.3.jar`）。

## 1.1.5 项目更名 AICraft

- 仓库与模块名统一为 `AICraft`：mod id `aicraft`、Java 包 `dev.aicraft`、主类 `AICraft`、资源命名空间 `aicraft`、构建产物 `aicraft-<版本>.jar`；Baritone 移植包同步为 `dev.aicraft.baritone`。
- 数据位置改名：审计日志与技能库目录 `<存档>/aicraft/`，DeepSeek 密钥文件 `config/aicraft.key`。
- 机器人 UUID 派生前缀改为 `aicraft:v1:`，旧存档里此前生成的 `LocalWorkerV1` 玩家数据不会自动沿用；这是有意的破坏性变更。
- 游戏内行为未改动，与 1.1.4 的差异只有命名；测试夹具 `localtest` 的反射类名与日志路径同步更新。

## 1.1.6 根命令改为 `/aicraft`，游戏内设置模型密钥

- 根命令由 `/partner` 改为 `/aicraft`，子命令不变（`spawn`/`status`/`stop`/`resume`/`terms`/`dismiss`/`learn`/`skills`/`config`/`do`）；单独输入 `/aicraft` 等同 `status`。旧 `/partner` 不再注册，避免与其它模组或旧版 jar 的同名命令冲突；聊天里 `@` 开头的入口不变。
- 修复命令对存档主人不可见：原 `.requires(AICraft::allowed)` 里含 `PlayerList.getPlayer(uuid) == player` 的校验，而原版在把加入中的玩家放进 `PlayerList` 之前就下发命令树，导致命令注册成功但对主人不可用。新增 `commandVisible()` 只判断单机、未公开、存档主人，执行时仍走完整的 `allowed()` 校验。
- 新增 `/aicraft config`：客户端打开 `ModelSettings` 屏幕，输入框掩码显示，只接受 8–256 位 `[A-Za-z0-9._-]`；保存走临时文件 + `ATOMIC_MOVE` 写入 `config/aicraft.key`，不覆盖其它文件。若检测到旧版 `config/localbot.key`，提供「沿用旧版密钥」；已设置 `DEEPSEEK_API_KEY` 时输入与保存置灰并提示环境变量优先。专用的服务端上没有屏幕，改为回复密钥文件路径。
- `Model` 拆出 `environmentKey()`/`keyFile()` 供设置界面读取；移除 `Partner.config(ServerPlayer)`，聊天里的缺密钥提示改为引导 `/aicraft config`。
- README、BRIDGE、DEVLOG 与项目上下文文档同步为 `/aicraft` 与新的配置方式；构建产物 `aicraft-1.1.6+26.3.jar`。

## 设计决策备忘

- **服务端身体而非客户端 bot**：机器人是真实的 `ServerPlayer`，物品、耐久、掉落、容器都按原版规则走服务端；不依赖客户端渲染或输入模拟。
- **模型可关**：模型只做目标选择与工具调用，作业由服务端 `Work` 逐 tick 执行，回执以真实方块/背包/容器状态为准；模型自述不作为完成依据。
- **复用 Baritone**：不重写寻路，服务端移植其算法与执行器结构；LGPL-3.0 声明保留在 `src/main/resources/META-INF/licenses/`。
- **容器直读写**：菜单是客户端 UI，服务端机器人直接操作 `Container`，因此能覆盖全部容器类型且不依赖打开菜单。
- **不做结果导向的“直接改世界”**：任何破坏、放置都必须走原版生存流程；宁可多花时间，也不允许出现无掉落、无耐久的“凭空删除/覆盖”。

## 许可与第三方代码

本仓库整体尚未选择开源许可证。`src/main/java/dev/aicraft/baritone/` 是 Baritone（LGPL-3.0）的服务端移植/适配，相关许可证与说明文本保存在 `src/main/resources/META-INF/licenses/`；分发二进制时请一并保留这些声明。
