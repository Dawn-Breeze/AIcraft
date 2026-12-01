# AICraft 1.1.6（开发构建）

AICraft 是一个运行在 Minecraft Java 26.3 单人存档里的服务端 AI 玩家模组：你离线或忙碌时，它继续留在存档里执行已接受的任务。机器人是模组自己管理的原版 `ServerPlayer`（名字 `LocalWorkerV1`），可以与 Carpet 同装，不依赖客户端外挂或 mineflayer。

- 平台：Minecraft Java 26.3、Fabric Loader 0.20.1、Fabric API 0.167.0、Java 25；存档保持局域网关闭。
- 模型只是可选的规划器：配置 DeepSeek 后由模型选择目标与工具；不配置时，已接受的服务端作业仍按 tick 继续执行。
- 任务是否完成以真实方块、背包和容器状态为准，模型自述不作为依据。
- 本仓库是 1.x 独立实现；0.x 旧版（v0.13.0）是另一代代码，模组 ID 不同，不要同时安装。

构建产物清单、哈希与逐版变更见 [DEVLOG.md](DEVLOG.md)。

## 构建

在 PowerShell 中运行 `./build.ps1`，产物在 `build/libs`。默认假设 `.minecraft` 实例位于仓库的上一级目录，可用 `-MinecraftRoot` 覆盖。构建只使用实例里的 Minecraft、Fabric API 与启动器库，不需要 Gradle。

## 命令与配置

- 根命令 `/aicraft`，子命令：`spawn`、`status`、`stop`、`resume`、`terms`、`dismiss`、`learn`、`skills`、`config`、`do`。单独输入 `/aicraft` 等同 `/aicraft status`。
- 1.1.6 之前根命令是 `/partner`，现已不再注册，避免与其它模组或旧版 jar 的同名命令冲突；所有提示文本与文档已同步为 `/aicraft`。
- 在单人存档里运行 `/aicraft config`，在游戏窗口中填写 DeepSeek API 密钥并点「保存并使用」：输入掩码显示，只接受 8–256 位字母、数字或 `.` `_` `-`，写入实例的 `config/aicraft.key`（临时文件 + 原子移动）。检测到旧版 `config/localbot.key` 时可一键沿用；已设置环境变量 `DEEPSEEK_API_KEY` 时环境变量优先，窗口的输入与保存会置灰。
- 聊天入口：以 `@` 开头的消息进入 Agent，例如 `@机器人 走到我指着的方块旁，告诉我脚下是什么`。

## 当前能力

### 世界事实查询

- `world.find`：按方块、方块标签（如 `#minecraft:logs`）或容器内容查询已加载区域，返回命中位置、实际范围、未加载区块数与容器槽位内容。容器结果最多列 48 个位置，`itemTotals` 的口径由 `itemTotalsScope` 说明。
- `world.tally`：只做统计不列长表，回执给 `matched`（容器数）、`containerTypes`（按类型计数）、`filled`（有货容器数）、`itemTotals`（物品合计），以及最多 48 条 `nonEmpty`（超出时 `nonEmptyTruncated:true`）。
- `Vocabulary` 解析上位词（容器、存储容器、加工容器、箱子、木桶、漏斗、潜影盒、末影箱、熔炉、高炉、烟熏炉、酿造台、发射器、投掷器、合成器、工作台），回执用 `group` 回显解析结果。`group` 与 `block` 不能同时给；`world.tally` 必须给 `group` 或 `containers:true`。
- `knowledge.lookup` 支持本地名称与别名、`&ID`、`#标签`、`@命名空间`、`%创造页签`；`knowledge.recipes` 查询自带明确输出物品 ID 的原版 26.3 配方 JSON。JEI 的描述、颜色、复合布尔检索和合成执行未接入。
- 实测（半径 16、垂直 8）：75 个容器全是木桶、7 个有货，与存档 NBT 真值一致；「加工容器」解析为 4 种方块、命中 0。

### 导航

- `world.goto`：`feet` 走到脚位、`near` 走到旁边、`top` 登上顶面、`touch` 接近并转向可触及位置；可带 `block` 校验对象类型。回执含路径节点数、实际脚位、脚下支撑和失败原因（如 `NO_ROUTE`）。

### 方块操作（原版生存规则）

- 放置只有 `world.act {op:"place"}`：单格；`pos` 是实际放置格，`face` 是支撑块朝向放置格的面，`item` 必须在手或快捷栏。先走到可交互距离并转向命中点，服务端用 `BlockPlaceContext` 校验，成功才扣一个物品。
- 拆除只有 `world.act {op:"break"}`：逐格、按原版挖掘。`BreakWork` 走到可交互距离并持续对准，按 `BlockState.getDestroyProgress` 累加进度，满 1 才调用 `ServerPlayerGameMode.destroyBlock`（消耗主手工具耐久、按原版掉落），随后回读确认方块变空气，并记录工具耐久差与新增掉落物；一次只拆一格，超时 2400 tick。可选 `tool` 指定换到主手的工具。
- 1.1.2–1.1.3 曾有 `world.place`（可直写/覆盖方块、批量放置），1.1.4 已整体删除，不再有绕过生存流程的入口。

### 容器交互

- `ContainerWork` 直接读写服务端 `Container`，不打开菜单：覆盖全部方块容器（箱子、陷阱箱、木桶、漏斗、熔炉、高炉、烟熏炉、发射器、投掷器、合成器、潜影盒、酿造台等）与实体容器（箱子矿车、运输船，用 `entity` 传 UUID）。双箱自动合并为 `CompoundContainer`（54 槽、`doubleChest:true`），另一半缺失返回 `DOUBLE_CHEST_INCOMPLETE`。
- 四个技能：`inventory.inspect {pos|entity}` 读槽位；`inventory.take` 从容器取到背包；`inventory.put` 从背包放入容器；`inventory.move` 在同一容器内或背包内重排。`slot` 可写整数（从 0 开始）或 `{row,column}`（从 1 开始），省略时自动挑同物品槽、可叠加槽或空槽。
- 槽位语义：熔炉/高炉/烟熏炉为 `input/fuel/output`，酿造台为 `bottle_0..2/ingredient/fuel`，合成器前 9 格为 `grid`、其余为 `disabled`（1.1.3 起可用 `inventory.configure {slots:[0..8],disabled}` 真正禁用/启用，`inspect` 回 `disabledSlots`，向禁用槽放入返回 `SLOT_DISABLED`），唱片机为 `disc`，饰纹陶罐为 `item`，其余为 `slot`。
- 拒绝码：`SLOT_INVALID`、`SOURCE_SLOT_NOT_FOUND`、`DESTINATION_SLOT_NOT_FOUND`、`SOURCE_EMPTY`、`SOURCE_ITEM_MISMATCH`、`SOURCE_COMPONENTS_MISMATCH`、`DESTINATION_OCCUPIED_BY_OTHER_ITEM`、`SOURCE_TOO_SMALL`、`DESTINATION_FULL`、`DESTINATION_REJECTS_ITEM`、`NOT_A_CONTAINER`、`ENTITY_OUT_OF_RANGE`、`SLOT_DISABLED`、`TRANSFER_NOT_VERIFIED`。
- 实测（`wtest`）：漏斗 put 1 个生成蛋后 `emptySlots 5→4`，再 take 回来 `4→5`；双箱显式 `type=left/right` 后合并为 54 槽；熔炉、酿造台、发射器、投掷器、潜影盒、木桶的槽位全部读取正确；`world.tally` 汇总出 11 个容器、2 个有货、云杉原木共 1441。

### 术语解析与长任务

- `/aicraft terms <句子>` 预览本地术语解析：重叠匹配（如「木桶」与其中的「桶」）、原文位置、完整词标记、候选注册类别/ID 与短释义；聊天时把原话、这些词义线索和发话时的准星快照一起发给模型。
- 每次动作委派登记目标 ID，最多自动推进 4 轮、每轮 8 次模型调用；连续两轮没有新的可核验进展则停止自动推进。新输入可以打断旧作业并修订目标，涉及中断的写操作要先复核回执。`/aicraft stop` 停止，`/aicraft resume` 或 `/aicraft resume <目标ID>` 恢复；存档重开后需要玩家恢复。
- 模型上下文投影目标、少量近期回执和跨目标的带时间世界观察。完成游戏目标时模型用 `task.finish` 引用本目标实际结算的作业，服务端检查作业归属与校验状态。

### 技能与日志

- `/aicraft skills` 查看技能目录；`skills.save` 热登记候选，`skills.run {id,revision}` 指定版本试用，`skills.activate {id,revision}` 启用（`revision:0` 停用）；`/aicraft learn` 从最近的已结算轨迹提炼候选。组合技能按序调用内置原语，可用 `{"$arg":"参数名"}` 替换步骤参数；候选与启用指针存于 `<存档>/aicraft/skills.json`，运行固定使用开始时绑定的版本。
- `<存档>/aicraft/events.jsonl` 记录 `language/terms`、`task/tracked`、`task/round`、`job/interrupted`、`job/reconciled`、模型请求和工具结算；密钥不写入日志。服务端异常看实例 `logs/latest.log`。以动作回执和存档现场核对任务，尤其是游戏崩溃后原版存档尚未保存的变化。

热登记示例（先建候选，再试用，最后启用）：

```text
/aicraft do skills.save {"id":"check-container","description":"接近并查指定容器槽位","params":{"target":"position"},"steps":[{"tool":"inventory.inspect","args":{"pos":{"$arg":"target"}}}]}
/aicraft do skills.run {"id":"check-container","revision":1,"inputs":{"target":[2,-61,2]}}
/aicraft do skills.activate {"id":"check-container","revision":1}
```

## 游戏内验收

作业命令的 JSON 中坐标是当前维度的方块坐标，下面的坐标要换成实际现场。先做无需模型的验收，再配置 DeepSeek。

1. 在测试档、局域网关闭时用 `/aicraft spawn` 召唤，`/aicraft status` 查看脚位、脚下支撑、血量、饥饿和背包。同一份构建分别在无 Carpet 和同装 Carpet 时各验一次。
2. `/aicraft do world.find {"center":[0,-60,0],"radius":24,"vertical":6,"block":"minecraft:spruce_log"}` 查墙后的方块；换 `"#minecraft:logs"` 查类别；查容器时加 `"containers":true`、`"block":"minecraft:barrel"` 或 `"item":"#minecraft:planks"`。再用 `/aicraft do world.tally {"center":[0,-60,0],"radius":16,"vertical":8,"group":"容器"}` 核对容器数、有货容器与物品合计；未开启的战利品箱计入未知库存。
3. `/aicraft do world.goto {"pos":[2,-60,2],"mode":"feet"}` 走到脚位；`near`/`top`/`touch` 各试一次，并观察可到达、障碍、缺口与实际脚位的回执。
4. `/aicraft do inventory.inspect {"pos":[2,-61,2]}` 读任意容器槽位；`inventory.take` 取一件到背包、`inventory.put` 放回，省略 `slot` 时核对自动挑槽；`inventory.move` 测试容器内与背包内重排；实体容器改用 `"entity":"<UUID>"`。测试后核对 `from/to` 的 before/after 与背包真值。
5. `/aicraft do world.act {"pos":[2,-61,2],"op":"use"}` 验证方块使用；`op:"place"` 放单格（目标必须是空气或可替换方块，物品在手上/快捷栏）；`op:"break"` 按原版挖掘拆掉，核对工具耐久与掉落物。
6. 观察受伤、死亡、掉落和原版重生，重生后用 `/aicraft status` 查身体；`/aicraft dismiss` 退出机器人，重开存档再召唤，核对独立背包保存。
7. `/aicraft terms 走到云杉原木旁边` 检查「云杉原木」与「原木」的重叠候选；配置 DeepSeek 后用同一句和另一种说法，核对模型请求里的 ID、实际搜索与落点。
8. 发出涉及多个位置和槽位的长任务，跨过第一轮预算后改变数量或目标；检查 `task/round` 是否记录续跑、新指令是否改变后续动作，以及 `task/completed` 引用的回执。用 `/aicraft stop` 中断后从 `/aicraft resume` 复核现场，确认已转移的物品没有被重复移动。
9. `/aicraft config` 打开设置窗口，验证掩码输入、保存后立即生效、旧版密钥沿用按钮，以及已设置环境变量时的置灰提示。

## 版本变更摘要

仓库从 1.1.6 起纳入版本管理，详细记录与哈希见 [DEVLOG.md](DEVLOG.md)。

- **1.1.6**：根命令改为 `/aicraft`，修复命令对存档主人不可见的问题，新增 `/aicraft config` 游戏内设置密钥。
- **1.1.5**：项目与模块改名 AICraft（mod id `aicraft`、包 `dev.aicraft`、数据目录 `<存档>/aicraft/`、产物 `aicraft-<版本>.jar`）；机器人 UUID 前缀改为 `aicraft:v1:`，旧玩家数据不沿用。
- **1.1.4**：删除 `world.place`/`PlaceWork`，拆除改走 `BreakWork` 的原版生存挖掘；放置只保留 `world.act {op:"place"}` 单格。
- **1.1.3**：合成器槽位禁用/启用（`inventory.configure`、`disabledSlots`、`SLOT_DISABLED`、自动挑槽跳过禁用槽）。
- **1.1.2**：容器交互改为服务端直读写 `Container`，覆盖全部方块/实体容器，双箱合并 54 槽。
- **1.1.1**：`world.tally` 容器统计与 `Vocabulary` 上位词。
- **1.1.0**：本地术语重叠匹配、标签/配方查询、目标检查点与自动续轮。

## 后续计划

自主定期学习、自动晋升、定时工位调度、组合技能的分支与循环、远程面板尚未实现。设计讨论保存在开发工作区，未纳入本仓库。

## 许可与第三方代码

本仓库整体尚未声明开源许可证。`src/main/java/dev/aicraft/baritone/` 是 Baritone（LGPL-3.0）的服务端移植/适配，相关许可证与说明文本保存在 `src/main/resources/META-INF/licenses/`；分发二进制时请一并保留这些声明。

词表随 JAR 发布。更新参考词表后，可用 Python 标准库脚本 `generate-knowledge.py --jar <游戏JAR> --terms <名词表Markdown> --output <src/main/resources/aicraft/knowledge-26.3.json>` 重新生成，再重新构建。运行模组不需要 Python、JEI 或本地模型。
