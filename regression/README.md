# 无模型回归

## 3.6.0 实测交接

以下为新增场景，尚未在游戏中运行。使用独立存档副本并保持初始路线簿为空。

| 场景 | 主要检查 |
| --- | --- |
| [主世界巡航](scenes/cruise-economy.json) | 连续三次 `route.go`，各段目标相距 100、500、1000 格，各自最多 3、5、6 枚普通烟花，要求一次起飞并到达。 |
| [下界屋顶巡航](scenes/cruise-nether-roof.json) | 明确指定鞘翅，1000 格、上限 6 枚，检查准确到达和滑翔次数。 |
| [人工末地门中转](scenes/end-transit-overworld.json) | 主世界出发，经两次末地门穿越回到主世界个人重生点，再走到目标。禁用烟花和珍珠。 |
| [下界孤立熔岩](scenes/prospect-nether-lava-pocket.json) | 从下界岩内部开挖到石英矿，确认矿石入包、岩浆源和相邻六块下界岩保持完整。 |

### 执行与归档

从 aicraft 目录运行。关闭基准存档 `wtest`，使用同次构建的 `aicraft-3.6.0+26.3.jar` 和 `aicraft-regression-3.6.0+26.3.jar`。脚本按源码清单版本选择现有构建，需要从当前源码重新编译时加 `-Build`。各场景串行使用独立存档。`-Plan` 只显示将运行的场景，不启动游戏或读取密钥。

~~~powershell
.\regression\run_360_handoff.ps1 -Plan
.\regression\run_360_handoff.ps1 -Suite Core
.\regression\run_360_handoff.ps1 -Suite Regression
~~~

先跑四个新增用例 `Core`，再跑旧功能复核 `Regression`。两组均无模型调用。可用独立 PowerShell 进程运行整组并把输出重定向到日志。等待脚本退出后再一次性读结论。

~~~powershell
$log = Join-Path $PWD ("build/qa-360-core-{0:yyyyMMdd-HHmmss}.log" -f (Get-Date))
pwsh -NoProfile -File .\regression\run_360_handoff.ps1 -Suite Core *> $log
$LASTEXITCODE
~~~

每轮从 `build/regression-results/<用例及运行编号>/result.json` 读退出状态、首个失败步骤、实际回执与游戏刻。`events.jsonl` 保留动作时间线。如果客户端提前退出且没有写报告，从脚本输出定位 `build/test-client-*`，读该实例的 `logs/latest.log` 和 `client-console-*.log`，区分环境问题与游戏步骤失败。

- **巡航验收。** 主世界起始实物库存是 14 枚，下界是 6 枚。用 `rockets-after-*` 步骤按前后库存计算每段实际用量，并与回执的 `rocketBudget - rocketBudgetRemaining`、`rocketsUsed` 对照。库存步骤记录数量，各段消耗需按表复核。另记录 `airDistance`、`glidingTicks`、`goArounds`、`glidePlan`、`touchdown` 和终点脚位，分别报告名义路程、起飞到接地的水平位移和落地后的补走距离。
- **垂滴叶卡点。** `Regression` 覆盖群系样点接近、分段掘进、两种垂滴叶的离线采集，以及隔墙僵尸后继续原掘进。上一轮在第二个矿区因骷髅触发 `THREAT_PERSISTS` 暂停，隔墙僵尸用例通过也无法验证这条分支。若需精确回归，另加会实际交战的骷髅夹具，验证威胁解除后原作业继续并实际拾取。
- **独立复核项。** 视距外末地入口用例先在入口区块加载时登记，确认卸载后再起飞。聊天用纯坐标指令检查 `local/route`、`tool/result` 和 `goal/completed`，带「禁止烟花」的同类指令用脚本规划器或测试实例核对进入规划路径。这两项未纳入脚本批跑。

真实模型的同种子垂滴叶复跑使用独立脚本 `run_dripleaf_delivery.ps1`。原入口 `run_360_handoff.ps1 -Suite Dripleaf` 仍可调用同一脚本。运行步骤、验收和与 3.5.0 的对照见[垂滴叶交付测试交接](DRIPLEAF_HANDOFF.md)。

每轮由基准存档、用例脚本、模组版本确定。Python 只准备测试副本和归档证据。在游戏内启动后，测试模组按服务端游戏刻运行，直接派发 AICraft 作业并读取现场，整个用例无需模型或 API 密钥。

## 运行一轮

在 AICraft 仓库内执行。需要 Python 3.12 或更高版本。把第一行的路径换成实际的游戏实例，基准存档建议使用一个退出后的 26.3 测试世界。

~~~powershell
$saves = '..\.minecraft\versions\26.3-Fabric 0.20.1\saves'
.\build.ps1 -Regression
python .\regression\run.py inspect "$saves\wtest"
$run = python .\regression\run.py prepare --template "$saves\wtest" --saves $saves
~~~

把这次构建的 `aicraft-<版本>.jar` 和 `aicraft-regression-<版本>.jar` 放入同一测试实例的 `mods`。退出实例后再换包，测试实例里只留这一份 AICraft。测试模组需要同一次构建的 AICraft。

`prepare` 会输出新副本的路径。单人游戏列表可能有同名世界，以条目中显示的文件夹名 `aicraft-test-smoke-…` 确认打开的是新副本。进入主世界后执行 `/aicraft-regression run`，等待聊天里显示结果。每份副本运行一次，复测时重新执行 `prepare`。

退出测试世界后，把本轮结果归档。通过返回 0，测试失败或提前退出返回 1，准备或证据校验错误返回 2。

~~~powershell
python .\regression\run.py archive $run --out .\build\regression-results
~~~

## 末地导航与飞控交接

以下场景在隔离存档中调用真实的 `route.plan`、`route.go` 或 `travel.go`。按 3.5.0 本轮归档，接手时优先看表中待复核项。

| 场景 | 本轮结果 |
|---|---|
| [人工末地门](scenes/artificial-end-portals.json) | 已通过。下界的活跃末地门进入末地，实体穿折跃门到外岛，从外岛人工末地门返回设在下界的个人重生点。 |
| [末地出入口与折跃门](scenes/end-portal-gateways.json) | 已通过。核对外岛区块起初未加载、规划、实际航段、原版基岩门框的珍珠穿越、珍珠数量和持久化单向连接。 |
| [三维度往返](scenes/nether-end-round-trip.json) | 已通过。走过下界、主世界、末地和外岛，再经主世界回到下界。 |
| [飞抵视距外的末地入口](scenes/flight-to-end-entrance.json) | 测试准备阶段的 `route.mark` 返回 `LANDMARK_UNLOADED`，尚未执行飞行段。复核时应先在门所在区块加载期间登记，待其卸载后再从远处出发。 |
| [下界门与滚动飞行](scenes/portal-rolling-elytra.json) | 本轮未取得完整通过回执。一轮报告观察者维度改变，末轮客户端提前退出。 |
| [窄口](scenes/precision-elytra-narrow.json)、[低顶自动导航](scenes/travel-auto-cave.json)、[长廊](scenes/precision-elytra-long.json)、[复飞](scenes/void-flight-go-around.json) | 后三项已在本轮构建通过。窄口在中间构建通过，末轮在 Windows 准备测试副本时遇到拒绝访问。 |

折跃门场景使用预设配对的真实方块。首次使用未绑定的天然主岛折跃门时，仍需独立验证原版生成出口之后的重新规划。

## 自动测量跨维度搬运

Windows 下可以由脚本自动启动隔离的 Fabric 客户端。关闭基准存档 `wtest` 后，在仓库执行。前三个场景依赖该档的实际地狱门和 `aicraft/routes-v1.json`。

~~~powershell
.\build.ps1 -Regression
python .\regression\benchmark.py --repeats 3
~~~

每轮串行运行，从基准地形重新复制一份世界。四个场景分别验证主世界到下界、同一路线载货重开、主世界经下界中转并绕过失效门、末地本地搬运及拒绝跨末地。可用 `--case nether-direct`、`--case nether-resume`、`--case via-nether` 或 `--case end-local` 选择子集，多次传入可组合。游戏位置或 Java 与默认值不一致时可用 `--minecraft`、`--profile`、`--java` 和 `--template` 指定环境。

每轮核对实物总数、容器写入次数、批次、过门顺序和重开次数。数据包括从派发到完成的累计执行刻、实际秒数、每批取货和交付、实际维度变化，以及客户端从启动到退出的总耗时。重开停顿从执行时间里扣除。报告写到 `build/transfer-benchmarks/`，包括 `summary.md`、`metrics.json` 和实际执行的场景。各轮的原始时间线和日志在 `build/regression-results/`，测试副本和客户端日志留在 `build/test-client-*`。脚本发现有用例失败时返回 1。

## 自动运行加工、红石、机器和运输回归

在仓库根目录构建后，可以一次传入多个场景。客户端逐个启动，每个场景使用新的隔离副本。脚本打印已完成步骤、总游戏刻和客户端耗时。有失败时打印首个失败步骤及原因，并保留无模型的动作日志和现场证据。

~~~powershell
.\build.ps1 -Regression
python .\regression\run_client.py .\regression\scenes\brewing-fire-resistance.json .\regression\scenes\redstone-wall-dropper.json .\regression\scenes\craft-ground-eject.json .\regression\scenes\machine-checkpoints.json
python .\regression\run_client.py --seed-routes .\regression\scenes\transfer-from-nether.json .\regression\scenes\transfer-redirect-across-worlds.json
python .\regression\run_client.py .\regression\scenes\travel-auto-pearl.json
~~~

- [抗火酿造](scenes/brewing-fire-resistance.json) 查内置 Wiki，把原料按角色放入酿造台，读燃料和计时，等两轮原版加工，再核对交付桶中的药水组件。
- [贴壁红石](scenes/redstone-wall-dropper.json) 核对按钮和红石火把的实际方块、朝向及消耗，并记录按一次按钮后投掷器的库存和实际掉落物。
- [拾料抛出合成](scenes/craft-ground-eject.json) 核对脚边两批原料、背包原有成品和真正抛出的产物数量。
- [机器检查点](scenes/machine-checkpoints.json) 通过实际机器命令登记流程，核对缺料保护、开机延时、同一实体持续逗留、警报保留和玩家确认停机。
- [从下界起运](scenes/transfer-from-nether.json) 和 [在途跨维度改送](scenes/transfer-redirect-across-worlds.json) 使用 `wtest` 的真实门网，对照物理槽位和按维度记录的交付回执。
- [自动珍珠换乘](scenes/travel-auto-pearl.json) 布置断开的两处落台，只给一枚珍珠的使用预算，检查自动选择、落地后的实际脚位和剩余库存。

## 独立运行载货防御回归

在仓库根目录执行 `.\regression\run_transfer_defense.ps1`。已有本次构建时可加 `-SkipBuild`。用例使用 `wtest` 的已知传送门，每个场景单独复制存档，模型请求数为零。

[防御后续送](scenes/transfer-defense-resume.json) 在机器人从下界源桶取出首批货后放入锁定机器人的僵尸。核对防御期间货物和写入次数保持一致、实际击杀后自动续运、最终两批共 96 件入主世界目的箱。[防御中取消](scenes/transfer-defense-cancel.json) 经玩家任务删除命令取消搬运，再等待超过正常过门所需时间，核对 32 件在途货仍在机器人背包且目的箱为空。

## 使用真实 OpenCode Go 规划器

真实模型用例需要单行 OpenCode Go API 密钥。运行器每次启动客户端时读取密钥文件，用子进程环境传入。隔离实例的配置只写提供商、模型、思考档位和 JSON 模式。默认 `deepseek-v4.1-flash`、JSON 模式和自动思考。套件先串行跑四条离线规划回归，再跑真实模型。加 `-LongTaskOnly` 时仅实跑一轮三阶段物流。离线失败时直接停下。

~~~powershell
.\regression\run_planner_suite.ps1 -KeyFile ..\key.txt
~~~

[多阶段物流](scenes/live-long-logistics.json) 把 192 件圆石分批搬运，再合成 16 块木板并交付到指定槽，按实际回执核对顺序和实物。[多任务切换](scenes/live-task-switching.json) 在真实模型派发等待后，验证删除排队任务、提升优先级、取消正在执行的等待、补充挂起任务、自动接回及按新目的地交付。这些用例通过真实命令入口驱动单个机器人，等待中的任务可以让出执行权。

[自然聊天归属](scenes/live-chat-routing.json) 让模型主动追问坐标，安排另一项任务占用机器人，再从普通聊天回答原问题。要求答复准确落到原任务，并核对两份货物各自的目的箱。

[取消未回模型请求](scenes/live-cancel-pending.json) 在真实请求发出但尚未派发工具时删除任务，再执行另一项委托。归档检查被删任务没有工具调用，现场检查它的目的箱与背包数量。

[离线槽位规划回归](scenes/planning-slot-address.json) 模拟模型把「第一个格子」填成裸数字 `1`，并先后提交错误维度和冗余当前维度。测试核对发往不同维度的请求未写入、第一格实际写入、第二格仍为空，以及当前任务收到可用于结束的作业回执。

[自动思考离线回归](scenes/planning-auto-budget.json) 检查输出截断后的常规重试、首次复杂规划、连续相同阻塞、修订预算和工具回执投影。三阶段物流另核验实际模型返回了两种推理状态，且深度思考请求在一到三次之间。

[生存卡点回归](scenes/planning-survival-recovery.json) 通过真实规划入口重放日志中的超范围搜索和过滤器写法。后续验证放置工作台时主动让出目标格，3×3 合成复用已记忆的工作台，并核对地面煤实际进入背包。

用例日志保存在 `build/regression-results/`。`live-model.json` 汇总提供商响应、计划决策、思考档位、任务修订、模型响应时间和取消后是否还有工具调用。`result.json` 保留场景步骤和实际世界证据。真实模型输出有波动，场景未通过时会保留首次失败和模型反馈。

## 空背包取得铁镐

从仓库根目录运行 `.\regression\run_iron_pickaxe.ps1`。脚本构建测试模组，随机选取一个 64 位种子并用原版生成器创建普通难度生存世界。机器人在自然地形空手出生，只有一条取得铁镐的目标。默认在测试玩家旁召唤，若缺少立足点，测试玩家先移到附近可站立的天然地表再召唤，随后进入旁观模式。世界启用原版结构生成，关闭奖励箱和作弊。重测同一地形时传 `-Seed <报告中的种子>`，已有同次构建时可加 `-SkipBuild`。

脚本默认通过 OpenCode Go 使用 `deepseek-v4.1-flash`，每次启动时从仓库父目录的 `key.txt` 读取密钥。可用 `-KeyFile` 指定其他文件。机器人有 36,000 游戏刻完成任务。模型主动暂停、请求人工回答或超时会记录为失败。通过需要原任务正常结束，且测试模组从机器人真实背包或快捷栏中读到 `minecraft:iron_pickaxe`。

加 `-NoMonsters` 可在新世界启动前关闭自然怪物、巡逻队、幻翼、监守者、刷怪笼和袭击。被动生物保持原版规则。归档会从实际存档复核上述规则。

`result.json` 的 `survivalMetrics` 包含起点和终点的实物库存、血量、饱食度、死亡次数，以及原木、工具与铁料首次进入背包的游戏刻。用例允许机器人自行决定获得途径，首次观察到的物品用于分析耗时。`run.json` 和 `world-after.json` 分别记录创建种子与实际存档的种子。

## 生存装备 Kit

~~~powershell
.\regression\run_survival_kit.ps1
~~~

脚本用随机种子创建独立的原版生存世界，召唤机器人后载入 [下界合金生存 Kit](kits/netherite-survival.json)。四件盔甲、鞘翅和剑都从背包开始，主手留空，已有的图腾补位逻辑会把一枚图腾移到副手。脚本在测试世界开启死亡保留库存，归档会核对实际存档规则。

常用食物、烟花和珍珠各一组放快捷栏，另一组放进常驻潜影盒。末影库存放一盒 64 个烟花和 64 个经验瓶，普通背包留另外 8 个空潜影盒。这样空盒可以直接取用，末影库存也可以通过现有扩容工具取出已装物资的备用盒。末影箱和常驻潜影盒都绑定为机器人专用装备。图腾补位后、穿戴盔甲前，普通背包、常驻潜影盒和末影库存分别有 9、24 和 26 个空槽。

默认离线验证两种扩容库存的取放、胸甲与鞘翅来回切换、死亡重生后装备存留。用 `-Seed` 复现种子，用 `-SkipBuild` 重用测试构建。其他自然世界用例可用 `-Scene` 同样载入这一套物资，也可直接给 `run_client.py` 传 `--kit <配置文件>`，搭配相应用例的模型参数。

## 自动选工具与图腾补位

~~~powershell
.\build.ps1 -Regression
python .\regression\run_client.py .\regression\scenes\survival-auto-inventory.json .\regression\scenes\survival-totem-refill.json .\regression\scenes\survival-totem-cargo.json
~~~

[自动工具和材料](scenes/survival-auto-inventory.json) 核对低耐久石镐留存、健康石镐挖出的粗铁、精准采集挖出的矿石方块，以及连续放置时同组件材料的实际数量。[图腾补位](scenes/survival-totem-refill.json) 用原版致命伤害消耗两枚图腾，核对副手、背包、使用统计及备用耗尽后的状态。[在途图腾](scenes/survival-totem-cargo.json) 验证目标箱满时货物留在原槽，腾出空间后交付。

## 陌生门接长途鞘翅

在仓库根目录运行 `.\regression\run_portal_rolling_elytra.ps1`。测试从空路线记忆开始，先检查主世界出口、目标和中途走廊区块处于未加载状态。机器人经两次原版穿门走下界上层，在主世界连续飞行至少 930 格。脚本核对滑翔只启动一次、飞行区块窗口向前滚动，最终落地后走到精确坐标。测试场地只布置出口平台和目标跑道，主世界飞行途中没有中继台。

## 群系定位与精准采集

~~~powershell
.\build.ps1 -Regression
python .\regression\run_client.py .\regression\scenes\biome-prospecting.json
python .\regression\run_client.py --timeout 260 .\regression\scenes\prospect-segmented-tunnel.json
python .\regression\run_client.py --seed=-4222347025592123086 --no-monsters .\regression\scenes\biome-natural-survey.json
~~~

三个用例都可以离线运行。`biome-prospecting` 验证未加载区块、掘进限额、续扫、跳过贴熔岩的矿点及实际入包数量。`prospect-segmented-tunnel` 验证预算用尽时能沿实体楼梯返回、再次下探能复用原通道、前方新增障碍后会本地改线，以及能从地表下挖 35 层收集两块深层绿宝石矿石。`biome-natural-survey` 在原版新世界以群系样点探查安全的地表接近点。

真实模型全流程用例运行 `.\regression\run_deepslate_emerald.ps1`。它从随机种子创建独立生存世界，发放生存 Kit，在出生点旁放一个空箱，再通过 OpenCode Go 提交三块深层绿宝石矿石的收集和交付目标。地形和矿点使用原版生成。脚本结束时核对模型的任务状态、机器人位置和箱内实物。默认从仓库上一级的 `key.txt` 读取密钥，可通过 `-KeyFile` 覆盖。用 `-Seed` 重放同一世界，用 `-NoMonsters` 隔离怪物干扰。

## 每轮实际做什么

- 准备阶段读取 `level.dat` 的游戏版本和数据版本，从 `data/minecraft/world_gen_settings.dat` 读取种子，登记各维度区块目录。从关闭的基准世界复制地形、数据和数据包，记录文件哈希。测试副本从空的 AICraft 任务、路线和日志开始。
- 默认用例在主世界 `[2, 250, 2]` 的固定场地搭石台、基岩和木桶，放入固定数量的物品。机器人走到基岩上方、登记地标与别名、走开后按别名返回，再向木桶第二行第三列放 4 个圆石。
- 测试读取 AICraft 的工具回执、机器人的站位、实际槽位和 `routes-v1.json` 文件。超时使用游戏刻。失败记录首个失败点、作业 ID 和实际返回值。
- 归档核对脚本哈希、报告与作业 ID，保存场景、结果、工具日志、路线表和结束世界概况。测试副本仍留在游戏的 `saves` 中，需要离线复盘地形时可保留整份副本。

流程参考了竞赛工程的《日志与世界文件分析工具说明》第 1 节和第 3.5 节。竞赛脚本用 `Level.Sections[].Blocks` 读取 1.11.2 方块。这里由 26.3 服务端直接读取区块中的方块及容器状态，归档阶段只读世界元数据、区块目录和 AICraft 的持久化记录。

## 修改每轮脚本

用 [smoke.json](scenes/smoke.json) 作为模板，另存为自己的用例，通过 `prepare --scene <文件>` 选择。场地坐标相对于固定原点。工具参数中的 `{"$pos":[7,0,2]}` 会换算为实际坐标。`block`、`feet`、`slot` 分别读取方块、落脚和槽位，`routePoint` 直接从磁盘读地标记录。`call` 等同一次手动工具调用，可配置预期回执和游戏刻超时。

默认用例覆盖步行、根据到达回执登记地标、记录有向步行边、按别名导航和精确槽位。`{"$job":"walk-to-landmark"}` 可以引用前面某个工具步骤的作业 ID。读取步行边与最后一趟行程可分别使用 `routeEdge` 和 `routeTrip`。

[queue-reply.json](scenes/queue-reply.json) 在无密钥的测试实例里布置一项等待回复的任务和另一项排队任务，然后用真实消息入口发送「现在呢」和「就是刚才那个」，核对补充落到原任务、队列长度不变。

[planning-revision.json](scenes/planning-revision.json) 通过真实规划入口注入固定模型回复。先保存送往旧箱的计划，第四次补充改目标后再交付旧请求的回复，核对旧动作没有被派发、第一条限制仍在上下文。搬运到一半重开同一存档，检查新箱的累计交付和旧箱的实际槽位。用例还验证了近期缓存淘汰后的中文回执可在当前进程和重新载入日志后读取。

[planning-history-page.json](scenes/planning-history-page.json) 用超过内联预算的补充验证 `task.update` 的分页、Unicode 原文和待处理标记。

[wiki-bundled.json](scenes/wiki-bundled.json) 在没有外部 Wiki 覆盖文件的实例里，通过真实知识工具查询 JAR 内的新中文页、英文页和配方附录，并按编码小节跳转。

`"fixture":"saved"` 适用于现成地形。夹具的坐标使用世界绝对坐标，`observer` 指定测试玩家的站位。`setBlock` 可在测试中途布置或移走障碍。读取现场的步骤可用 `withinTicks` 等待预期状态，工具步骤可用 `traceEveryTicks` 记录有限的实际位置和速度样本。

隔离实例启动时可传 JVM 参数 `-Daicraft.regression.autorun=true`。客户端载入带本轮清单的测试副本后会自动运行，报告写完即关闭客户端。

[正常直飞](scenes/void-flight.json) 和 [低于落台后的复飞](scenes/void-flight-go-around.json) 使用两块固定石台，需要一份空中航道无遮挡的主世界基准档。第二条用例在进场时把机器人移到落台外侧、低于台面的位置，随后验证实际接地与复飞次数。

[退出续送](scenes/transfer-reopen.json)、[更换同类型容器](scenes/transfer-replaced.json)、[未结写入已完成](scenes/transfer-unsettled-write.json) 和 [两端只保存了一侧](scenes/transfer-split-write.json) 包含 `restart`。手动运行时，脚本会在指定游戏刻暂停任务，随后退出并重开同一测试副本，再执行 `/aicraft-regression run`。自动模式会在匹配到指定状态的同一个游戏刻请求停服并退出客户端，再用同一存档启动即可续跑。重开时保留机器人和槽位，跳过重新布置夹具。[满箱与修改总量](scenes/transfer-revise.json) 和 [补货后续跑](scenes/transfer-replenish.json) 一次运行即可完成。

[在途改送](scenes/transfer-redirect.json) 在原箱已收到 64 件、机器人还携带 32 件时补充目的地。重开后模拟原箱存档与回执不一致，核对新箱保持为空，恢复原箱状态后才送完余量。[待核对时改送](scenes/transfer-redirect-pending.json) 用真实命令改目的地并模拟一侧写入未保存。它会验证核对失败时暂停，待恢复实况后只结算一次旧箱交付，再送剩下的货物。[改回原箱](scenes/transfer-redirect-return.json) 验证重新选中旧箱时继续校验其旧槽位，分箱交付量按箱累计。

[主世界到下界](scenes/transfer-nether.json) 和 [主世界经下界中转](scenes/transfer-via-nether.json) 使用 `wtest` 的两组真实传送门和独立副本中的已知门网。准备好副本后复制模板的 `aicraft/routes-v1.json` 到副本的 `aicraft` 目录再启动。[末地搬运](scenes/transfer-end.json) 在副本配置末地测试场地，验证两个末地箱子的实际交付与跨末地边界拒绝行为。

[随身扩容](scenes/portable-storage.json) 在普通背包全满时验证货源取货和实际掉落物拾取。用两个不同的内库存接收散装物品及装货的潜影盒，测试正常重开、关闭开关、原位读写和拒绝把两件常驻装备存入外部容器。[满背包合成](scenes/portable-crafting.json) 核对合成的成品进入常驻盒以及原料消耗。
