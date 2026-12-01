# AICraft 1.1.6 开发构建

Minecraft Java 26.3、Fabric Loader 0.20.1、Fabric API 0.167.0、Java 25。单人存档保持局域网关闭。本仓库是 AICraft 独立版（1.x）源码；v0.13.0 的旧实现保留在工作区、未纳入本仓库，两者模组 ID 不同，不要同时安装。AICraft 自行管理原版 `ServerPlayer`，Carpet 可以作为独立模组同装。机器人名 `LocalWorkerV1`；1.1.5 更名后其 UUID 派生前缀改为 `aicraft:v1:`，旧存档里由旧前缀生成的玩家数据不会自动沿用。

在 PowerShell 运行 `./build.ps1`，产物位于 `build/libs`。默认假设 `.minecraft` 实例位于仓库的上一级目录，可用 `-MinecraftRoot` 覆盖。构建仅使用实例中的 Minecraft、Fabric API 和启动器库。

版本历史、构建产物清单与哈希、以及设计决策备忘见 [DEVLOG.md](DEVLOG.md)。本仓库整体尚未声明开源许可证；`src/main/java/dev/aicraft/baritone/` 是 Baritone（LGPL-3.0）的服务端移植，许可证文本在 `src/main/resources/META-INF/licenses/`，分发时请一并保留。

## 1.1.0 的术语、证据与长任务

- 用 `/aicraft terms 把木桶旁边的桶拿走` 预览解析。第一个匹配组含「木桶」和其中的「桶」，第二个「桶」单独成组。每个命中保留原文位置、完整词标记、候选注册类别、ID 和短释义。实际聊天把原话、这些词义线索和发话时的准星快照发给规划模型。
- `knowledge.lookup` 支持本地名称与别名、`&ID`、`#标签`、`@命名空间`、`%创造页签`。百分号只查询页签说明，成员与交互仍要用具体注册项核验。`knowledge.recipes` 查询自带明确输出物品 ID 的原版 26.3 配方 JSON。镜像资料可以辅助规划，模组和数据包配方需另接运行时配方管理器。JEI 的描述、颜色、复合布尔检索和合成执行未接入。
- `world.find` 可用方块标签筛选，也可查已加载的容器内哪些位置存有指定物品或物品标签。容器结果只列最靠前的 48 个位置，每个带 `items` 槽位内容；`itemTotals` 的口径由 `itemTotalsScope` 说明（`all_matched_containers` 或 `containers_with_matching_items`），另有 `filled`、`nonEmptyContainers`、`nonEmptyTruncated`。使用带组件的物品时，槽位回执会带常用的药水、附魔、耐久、染色等组件。可把回执中的组件片段交回 `inventory.move` 校验来源。
- 每次动作委派登记目标 ID，最多自动推进 4 轮，每轮 8 次模型调用。连续两轮没有新的可核验进展则停止自动推进。新输入可以打断旧作业并修订目标，涉及中断的写操作要先用新回执复核。玩家可用 `/aicraft stop`，再用 `/aicraft resume` 或 `/aicraft resume <目标ID>` 恢复。存档重开后需要玩家恢复，任务会读取可见的历史证据和待复核作业。
- 下一轮模型上下文投影目标、少量近期回执和跨目标的带时间世界观察。完成游戏目标时，模型用 `task.finish` 引用本目标实际结算的作业。服务端检查作业归属和校验状态，模型依据当时的目标与回执作综合判断。

## 1.1.6 根命令改为 `/aicraft`

- 根命令由 `/partner` 改为 `/aicraft`，子命令不变：`spawn`、`status`、`stop`、`resume`、`terms`、`dismiss`、`learn`、`skills`、`config`、`do`。
- 旧 `/partner` 不再注册，避免与其它模组或旧版本的同名命令冲突；聊天里 `@` 开头的消息入口不变。
- 代码、提示文本与文档中的命令引用一并改为 `/aicraft`。

## 1.1.5 项目更名 AICraft

- 项目与模块名统一为 `AICraft`：mod id `aicraft`、Java 包 `dev.aicraft`、主类 `AICraft`、资源命名空间 `aicraft`、构建产物 `aicraft-<版本>.jar`。
- 数据位置随之改名：审计日志与技能库在 `<存档>/aicraft/`，DeepSeek 密钥文件为 `config/aicraft.key`。
- 机器人 UUID 的派生前缀改为 `aicraft:v1:`，旧存档里由旧前缀生成的 `LocalWorkerV1` 玩家数据不会自动沿用（有意的破坏性变更）。
- 本版不改变游戏内行为，与 1.1.4 的差异只有命名。

## 1.1.1 的容器统计与上位词

- `world.tally` 统计一个区域内所有容器的装载情况，不返回逐个容器长列表：回执给 `matched`（容器数）、`containerTypes`（按方块类型计数）、`filled`（有货容器数）、`itemTotals`（物品合计）、`nonEmpty`（有货容器及其槽位内容，最多 48 条，超出时 `nonEmptyTruncated:true`）。`world.find` 的容器回执同样带 `results[].items`、`filled`、`nonEmptyContainers` 与 `itemTotalsScope`。
- 上位词由 `Vocabulary` 解析，回执在 `group` 里回显解析结果（`{term,id,kind,blocks,containers}`，`kind` 为 `hypernym_runtime` 表示按运行时"有方块实体"判定，`block_set` 表示固定方块集合，例如「加工容器」→ 熔炉/高炉/烟熏炉/酿造台）。现有组：容器、存储容器、加工容器、箱子、木桶、漏斗、潜影盒、末影箱、熔炉、高炉、烟熏炉、酿造台、发射器、投掷器、合成器、工作台（非容器）。
- `world.find` 与 `world.tally` 都接受 `group`，不能同时给 `group` 和 `block`（`GROUP_AND_BLOCK_BOTH_GIVEN`）；`world.tally` 必须给 `group` 或 `containers:true`（`TALLY_REQUIRES_CONTAINERS_OR_GROUP`）；未知词返回 `UNKNOWN_GROUP <词>; known=[...]`。`knowledge.lookup` 会先查词表，再回落到注册表/标签查询。

实测（半径 16、垂直 8，「容器」）：75 个容器全是木桶、7 个有货，与存档 NBT 直接读取的真值一致；「加工容器」解析为 4 种方块、命中 0，回答明确说明范围内没有。

## 1.1.4 移除 world.place：只保留原版生存拆除与单格放置

- `world.place` 已删除，`PlaceWork` 一并删除：不再有任何直接改世界、覆盖方块或批量直写的入口。想清掉方块只能先拆、想放方块只能按原版放置规则放。
- 放置只剩 `world.act {op:"place"}`：单格，`pos` 是实际放置格，`face` 是支撑块朝向放置格的面，`item` 在手上/快捷栏，先走到可交互距离并转向命中点，服务端用 `BlockPlaceContext` 校验 `canPlace()` 与目标格，成功才扣一个物品。
- `world.act {op:"break"}` 改为逐格走原版生存挖掘：`BreakWork` 先用 `Navigation(Mode.TOUCH)` 走到可交互距离并持续对准，每 tick 累加 `BlockState.getDestroyProgress`，进度满 1 才调 `ServerPlayerGameMode.destroyBlock`（消耗主手工具耐久、按原版掉落），随后回读方块确认变空气、记录工具耐久差与新增掉落物；一次只拆一格，`MINING_TIMEOUT=2400` tick。可选 `tool` 指定换到主手的工具。
- 为什么改 break：旧的 break 依赖客户端/服务端破坏事件与 `body.blockBreaks()`，但 `RobotBody.recordBreak()` 从未被调用，实测会误报 `CHANGE_WITHOUT_PLAYER_BREAK`，也不消耗耐久、不可信。

## 1.1.2 的容器交互（world.place 已移除）

- 容器交互不再打开菜单：`ContainerWork` 直接读写服务端 `Container`，因此覆盖所有方块容器（箱子、陷阱箱、木桶、漏斗、熔炉、高炉、烟熏炉、发射器、投掷器、合成器、潜影盒、酿造台等）与实体容器（箱子矿车、运输船，用 `entity` 传 UUID）。双箱自动合并为 `CompoundContainer`（54 槽），`doubleChest:true`；另一半缺失返回 `DOUBLE_CHEST_INCOMPLETE`。
- 四个容器的入库/出库技能：`inventory.inspect {pos|entity}`；`inventory.take {pos|entity, amount, slot?, item?, components?}`（容器→背包）；`inventory.put {...}`（背包→容器）；`inventory.move` 保留原语义（同一容器内或背包内重排）。`slot` 省略时自动挑：源侧找同物品槽，目标侧找可叠加槽否则第一个空槽。每次调用仍只涉及一个容器。
- 回执槽位语义：熔炉/高炉/烟熏炉给 `roles=[input,fuel,output]`，酿造台 `[bottle_0,bottle_1,bottle_2,ingredient,fuel]`，合成器前 9 格 `grid`、其后 `disabled`，唱片机 `disc`，饰纹陶罐 `item`，其余 `slot`。写后回执带 `from`/`to` 的 `before`/`after` 槽内容，槽数或物品等于请求才 `verified`。
- 拒绝码：`SLOT_INVALID`、`SOURCE_SLOT_NOT_FOUND`、`DESTINATION_SLOT_NOT_FOUND`、`SOURCE_EMPTY`、`SOURCE_ITEM_MISMATCH`、`SOURCE_COMPONENTS_MISMATCH`、`DESTINATION_OCCUPIED_BY_OTHER_ITEM`、`SOURCE_TOO_SMALL`、`DESTINATION_FULL`、`DESTINATION_REJECTS_ITEM`、`NOT_A_CONTAINER`、`ENTITY_OUT_OF_RANGE`、`TRANSFER_NOT_VERIFIED`。
- ~~`world.place`~~：1.1.2 曾新增，**1.1.4 已删除**（不再支持 `cells`/`mode`/`replace`/`perTick`）。放置请用 `world.act {op:"place"}`。
- 容器的批量放置能力没有替代入口；需要多格施工时，目前只能逐格 `world.act place`，后续若做 `world.build` 也必须遵守「先拆后放、放置走原版规则、拆除走原版生存」。

实测（`wtest`，容器部分）：漏斗 `put` 1 个生成蛋后 `emptySlots 5→4` 且再 `take` 回来 5→5；双箱 `type=left/right` 两半合并 54 槽；熔炉 3 槽 roles、酿造台 5 槽 roles、发射器/投掷器 9 槽、潜影盒/木桶 27 槽全部读取正确；`world.tally` 汇总出 11 个容器、2 个有货、云杉原木共 1441。（1.1.2 当时的 `world.place` 直写测试已随该技能删除而作废。）

## 游戏内验收

作业命令的 JSON 中坐标是当前维度的方块坐标，下面坐标需要换成实际现场。先做无需模型的验收，再配置 DeepSeek。

1. 在测试档、局域网关闭的情况下，用 `/aicraft spawn` 召唤，`/aicraft status` 查看脚位、脚下支撑、血量、饥饿和背包。同一份构建分别在无 Carpet 和同装 Carpet 时验收。检查已有 Carpet 假人的命令、移动和退出。
2. 用 `/aicraft do world.find {"center":[0,-60,0],"radius":24,"vertical":6,"block":"minecraft:spruce_log"}` 查墙后的方块。可换成 `"#minecraft:logs"` 查方块类别。查容器时设置 `"containers":true`，按需给 `"block":"minecraft:barrel"`、`"item":"#minecraft:planks"`。另一个入口 `/aicraft do world.tally {"center":[0,-60,0],"radius":16,"vertical":8,"group":"容器"}` 只给统计：容器数与类型、有货容器、物品合计。查看实际范围、未加载区块、命中数、物品合计和最近位置。合计按方块实体统计，双箱的两半各算一个方块实体。未开启的随机战利品箱列在未知库存计数中。
3. 用 `/aicraft do world.goto {"pos":[2,-60,2],"mode":"feet"}` 测试走到脚位。`near` 用于走到旁边，`top` 用于登上顶面，`touch` 用于接近并转向可触及位置。加入 `"block":"minecraft:spruce_log"` 验证对象类型。分别观察可到达、障碍、缺口与实际脚位的回执。
4. 用 `/aicraft do inventory.inspect {"pos":[2,-61,2]}` 直接读容器槽位（箱子、木桶、漏斗、熔炉、发射器、潜影盒、合成器、酿造台等任意方块容器，无需开菜单）。用 `/aicraft do inventory.take {"pos":[2,-61,2],"amount":1,"item":"minecraft:stone"}` 从容器取一件到背包，`inventory.put` 反向放入；省略 `slot` 时由服务端自动挑槽。`inventory.move` 用于同一容器内或背包内重排，数字槽号从零开始，行列从一开始。实体容器改用 `"entity":"<UUID>"`。测试后核对 `from/to` 的 before/after 与背包真值。
4b. ~~`world.place`~~ 已移除。放单格用 `/aicraft do world.act {"pos":[2,-55,2],"op":"place","face":"up","block":"minecraft:stone","item":"minecraft:stone"}`（必须可站立/可达、目标是空气或可替换方块、物品在手上或快捷栏）；放错了要先 `/aicraft do world.act {"pos":[2,-55,2],"op":"break"}` 按原版挖掘拆掉。
5. 用 `/aicraft do world.act {"pos":[2,-61,2],"op":"use","block":"minecraft:barrel"}` 验证方块使用。`break` 现在逐格走原版生存挖掘（进度、工具耐久、原版掉落，一次一格，可选 `"tool":"minecraft:iron_pickaxe"`）；`place` 的 `pos` 是实际放置格，`face` 是支撑块朝向放置格的面，`item` 必须在主手、副手或快捷栏。需要换到快捷栏时先调用 `inventory.move`。
6. 在测试场景观察受伤、死亡、掉落和原版重生，重生后用 `/aicraft status` 查身体。用 `/aicraft dismiss` 退出机器人，重开存档并召唤，核对独立背包保存。当前能复用同维度且仍安全的已保存脚位。跨维度或旧脚位不可用时在玩家附近重建身体。
7. 运行 `/aicraft terms 走到云杉原木旁边`，检查「云杉原木」与「原木」的重叠候选。配置 DeepSeek 后用同一句以及另一个方块的不同说法，核对模型请求里的 ID、实际搜索及落点。可用 `/aicraft do knowledge.recipes {"output":"minecraft:barrel"}` 查配方资料。
8. 发出涉及多个位置和槽位的长任务。让它跨过第一轮预算，再在执行中改变数量或目标。检查 `task/round` 是否记录续跑、新指令是否改变了后续动作，以及 `task/completed` 引用的回执。用 `/aicraft stop` 或关闭测试档中断，再从 `/aicraft resume` 复核现场，确认已经转移的物品未被重复移动。

## 聊天、技能与日志

- 在单人存档中运行 `/aicraft config`，粘贴 DeepSeek API 密钥并点「保存并使用」。从旧版升级且留有 `config/localbot.key` 时，可以点「沿用旧版密钥」。保存后立即生效，文件位于当前实例的 `config/aicraft.key`。若已通过 `DEEPSEEK_API_KEY` 设置，仍优先读取环境变量。
- `@` 开头的消息进入 Agent，例如 `@机器人 走到我指着的方块旁，告诉我脚下是什么`。`/aicraft stop` 取消模型和当前作业，已发生的世界效果保留。
- `/aicraft skills` 查看技能目录。`skills.save` 会热登记候选，可以通过 `skills.run` 指定 `revision` 试用；`skills.activate` 指定启用版本，`revision:0` 停用。`/aicraft learn` 从最近的已结算轨迹请求模型提炼候选。此入口只允许保存候选。
- 当前组合技能支持按序调用内置原语，以及用 `{"$arg":"参数名"}` 替换步骤的参数。候选版本和启用指针存于 `<存档>/aicraft/skills.json`，运行固定使用开始时绑定的版本。
- `<存档>/aicraft/events.jsonl` 记录 `language/terms`、`task/tracked`、`task/round`、`job/interrupted`、`job/reconciled`、模型实际请求和工具结算。服务端异常见实例 `logs/latest.log`。日志包含对话和游戏数据，密钥不写入日志。以动作回执和存档现场核对任务，尤其是游戏崩溃后原版存档尚未保存的变化。

不使用模型也可以先试热登记。下面三个命令先创建候选，再明确试用，最后将该修订启用。

```text
/aicraft do skills.save {"id":"check-container","description":"接近并查指定容器槽位","params":{"target":"position"},"steps":[{"tool":"inventory.inspect","args":{"pos":{"$arg":"target"}}}]}
/aicraft do skills.run {"id":"check-container","revision":1,"inputs":{"target":[2,-61,2]}}
/aicraft do skills.activate {"id":"check-container","revision":1}
```

词表随 JAR 发布。更新参考 Markdown 后，可用 Python 标准库脚本 `generate-knowledge.py --jar <游戏JAR> --terms <名词表Markdown> --output <src/main/resources/aicraft/knowledge-26.3.json>` 重新生成，然后重新构建。运行模组无需 Python、JEI 或本地模型。

自主定期学习、自动晋升、定时工位调度、组合技能的分支与循环和远程面板仍是后续实施项。完整设计见 [重建架构](../brigde/重建讨论/server-agent-architecture.md)、[在线技能](../brigde/重建讨论/live-skills.md) 和 [自然语言与长任务](../brigde/重建讨论/next-agent-language-and-long-tasks.md)。
