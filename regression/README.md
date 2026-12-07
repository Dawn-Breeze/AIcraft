# 无模型回归

每轮由基准存档、用例脚本、模组版本确定。Python 只准备测试副本和归档证据。在游戏内启动后，测试模组按服务端游戏刻运行，直接派发 AICraft 作业并读取现场，整个用例无需模型或 API 密钥。

## 运行一轮

在 AICraft 仓库内执行。需要 Python 3.12 或更高版本。把第一行的路径换成实际的游戏实例，基准存档建议使用一个退出后的 26.3 测试世界。

~~~powershell
$saves = '..\.minecraft\versions\26.3-Fabric 0.20.1\saves'
.\build.ps1 -Regression
python .\regression\run.py inspect "$saves\wtest"
$run = python .\regression\run.py prepare --template "$saves\wtest" --saves $saves
~~~

把这次构建的 `aicraft-3.4.1+26.3.jar` 和 `aicraft-regression-3.4.1+26.3.jar` 放入同一测试实例的 `mods`。退出实例后再换包，测试实例里只留这一份 AICraft。测试模组需要同一次构建的 AICraft。

`prepare` 会输出新副本的路径。单人游戏列表可能有同名世界，以条目中显示的文件夹名 `aicraft-test-smoke-…` 确认打开的是新副本。进入主世界后执行 `/aicraft-regression run`，等待聊天里显示结果。每份副本运行一次，复测时重新执行 `prepare`。

退出测试世界后，把本轮结果归档。通过返回 0，测试失败或提前退出返回 1，准备或证据校验错误返回 2。

~~~powershell
python .\regression\run.py archive $run --out .\build\regression-results
~~~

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

`"fixture":"saved"` 适用于现成地形。夹具的坐标使用世界绝对坐标，`observer` 指定测试玩家的站位。`setBlock` 可在测试中途布置或移走障碍。读取现场的步骤可用 `withinTicks` 等待预期状态，工具步骤可用 `traceEveryTicks` 记录有限的实际位置和速度样本。

隔离实例启动时可传 JVM 参数 `-Daicraft.regression.autorun=true`。客户端载入带本轮清单的测试副本后会自动运行，报告写完即关闭客户端。

[正常直飞](scenes/void-flight.json) 和 [低于落台后的复飞](scenes/void-flight-go-around.json) 使用两块固定石台，需要一份空中航道无遮挡的主世界基准档。第二条用例在进场时把机器人移到落台外侧、低于台面的位置，随后验证实际接地与复飞次数。

[退出续送](scenes/transfer-reopen.json)、[更换同类型容器](scenes/transfer-replaced.json)、[未结写入已完成](scenes/transfer-unsettled-write.json) 和 [两端只保存了一侧](scenes/transfer-split-write.json) 包含 `restart`。手动运行时，脚本会在指定游戏刻暂停任务，随后退出并重开同一测试副本，再执行 `/aicraft-regression run`。自动模式会在匹配到指定状态的同一个游戏刻请求停服并退出客户端，再用同一存档启动即可续跑。重开时保留机器人和槽位，跳过重新布置夹具。[满箱与修改总量](scenes/transfer-revise.json) 和 [补货后续跑](scenes/transfer-replenish.json) 一次运行即可完成。

[随身扩容](scenes/portable-storage.json) 在普通背包全满时验证货源取货和实际掉落物拾取。用两个不同的内库存接收散装物品及装货的潜影盒，测试正常重开、关闭开关、原位读写和拒绝把两件常驻装备存入外部容器。[满背包合成](scenes/portable-crafting.json) 核对合成的成品进入常驻盒以及原料消耗。
