# AICraft 3.7.0（Minecraft Java 26.3）

## 管理中心

进入未开放局域网的单人存档，按 **F8** 或输入 `/aicraft ui` 打开管理中心。左侧切换模块，滚轮或底部箭头翻页，编辑长文本时将鼠标移到输入框外再翻页。Esc 返回上一级。打开界面期间游戏继续运行。

![本地技能编辑示意，使用示例数据](control-center.svg)

| 页面 | 可以做什么 |
|---|---|
| 总览 | 查看当前任务、工程状态、机器数量和最近动态 |
| 任务 | 新建、排队、插队、暂停、恢复、补充回复、提升优先级、移除，修改搬运量或目的地 |
| 模型 | 分别保存 DeepSeek 与 OpenCode Go 的模型 ID、密钥、思考模式、推理强度和 JSON 模式。环境变量优先，留空沿用密钥。原有 `/aicraft config` 仍可用 |
| 本地技能 | 搜索当前存档的技能，查看来源与各版定义，编辑指南、参数和步骤，重载文件或让模型学习 |
| 机器 | 登记名称、维度和锚点，设置预热及超时、开关步骤、原料及产物区、检查点用途，盘点库存、处理告警、启停设备 |
| 检查点 | 从准星坐标填入模板，编辑规则、查看采样、固定到 HUD。修改后在机器页绑定为运行、正常或故障信号 |
| 工程 | 进入原理图、材料、物流、生产、复核和设置页，也可用 `/aicraft projects` 直达 |
| 路线地标 | 登记落脚点、入口、别名和单向连接，查看地标档案并前往 |
| 机器人 | 召唤、收回、查看背包，开关随身扩容以及绑定或解绑装备 |
| 工具 | 搜索工具和术语，查看参数要求，输入 JSON 后确认执行 |
| 显示 | 开关 HUD、工程进度、任务与机器状态、聊天任务面板及默认展开。F9 控制总开关，偏好保存在本机 `config/aicraft-display.json` |

### 修改 AI 在存档中记录的技能

1. 在「本地技能」选择技能和版本。默认打开最新版，顶部会单独标记正在启用的版本。「完整定义」可查看来源和机器绑定。
2. 补充操作指南，或点击「逐步编辑执行流程」增删步骤和调整顺序。选择工具后可查看参数说明。参数声明例如 `{"target":"position"}`，工具 `world.block` 的参数可填 `{"pos":{"$arg":"target"}}`。每步还可以填写结果校验。纯指南保留空步骤数组。
3. 「检查参数与步骤」检查字段、工具形状和参数引用，不会运行技能。确认后另存候选版本，再单独启用。选中旧版重新启用即可回退。「运行此版」会真实执行，参数值例如 `{"target":[100,64,300]}`。
4. 机器、检查点与技能按存档保存。若编辑期间出现版本冲突，先复制需要保留的草稿，再刷新。启动或关闭机器、删除档案和执行工具等操作需要再次点击确认。

## 3.7.0 原理图工程与独立备货

按 **F8 → 工程** 进入。工程任务与现有机器人作业共用一个身体，正在执行其他任务时需等它结束或暂停。以下功能已编译，未做游戏实测。

![材料页示意，示例数据](engineering-ui.svg)

### 工程操作

1. **原理图**。将文件放入当前实例 `schematics` 目录。填写原点、旋转、镜像，可选精确子区名称，点击文件导入。已安装兼容 Litematica 时可点“读取已保存投影”，读取选中放置的文件、原点和子区变换，投影改动须先保存到文件。可直接输入 `stone=128,glass=100` 建立独立物料单。按“上次工程”从当前存档快照恢复最近一次成功导入的图。
2. **物流**。准星指向箱子，打开界面，点击类型带入坐标，保存。工地登记交付箱，仓库登记普通货源，满盒与散货分别登记全物品的两个取货口。普通熔炉允许作为加工工位。可配置多个端口，每个坐标一次保存一种角色。点“移除”只删除端口配置。机器产物区从本存档机器档案自动发现，模型还可从地点记忆推荐容器与工作站。
3. **材料**。点物品查看已加载端口的现场读数，返回材料页可编辑策略。净需、备货、槽位填充、累计交付和损耗分别展示。全图备货允许不在工地。差量备货须现场可读。已交付货物被玩家拿走后保留历史记录。再次全量委托前在设置页点两次“新批次”清空本批交付记录。
4. **生产**。从材料页选择“规划备货”或“规划打印”。模型结合档案、存档技能摘要、地点记忆、当前世界配方、产物区与库存提出路线。逐页核对所有机器、批量、原料和中间加工，再一次确认。仅用库存跳过生产。模型未配置、计划不兼容或请求失败时也能选仅用库存。生产计划只对本次操作生效。
5. **复核**。查看填充记录、人工项与冲突。暂停后重新规划同一工程，机器人重新读取现场和交付账。普通缺块允许补放，已有异物不自动拆除。控制台关闭后左上角显示工程状态。开始执行后可以离开界面。
6. **设置**。可切换槽位实装、敏感组件、鞘翅飞掠、拆满盒、精确计数、现场差量和小量余量。默认不自动装填或接通敏感组件。机器实装前请隔离输入输出与启动信号。已运行的装置需要人工检查。

### 物流与材料规则

物流输入格式为 `类型 x y z [等候刻] [保留量]`。默认满盒等候 1400 刻，其余 120 刻。满盒保留按盒，其余按件。下列坐标只用于说明。

| 示例 | 用途 |
|---|---|
| `site 1200 64 -800` | 工地交付或打印补货 |
| `stock 100 65 300 0 64` | 普通仓储端口保留 64 件 |
| `bulk 102 65 302 1400 3` | 满盒口等候 70 秒（20 TPS），保留 3 盒 |
| `loose 104 65 302 120 0` | 等待散货补给，允许拆盒时可改取满盒 |
| `furnace 80 64 300` | 普通熔炉。执行器用真实原料与煤逐道加工，按产物回读推进 |

上游估计按已加载、方向明确的漏斗和投掷器反查，遇分流、混合滤材和未知区块保守截断。只能从登记或确认的箱口取货。保留量按出口当下可取库存执行。上游数字不能保证实际可提取量，不适用于所有自定义运输线路。非满盒余料留在机器人背包。背包里有未绑定空盒且备齐 27 组时可整盒打包。

材料页策略格式为 `物品ID normal|exact|hold|allow|skip [保留件] [最小生产批量件]`。例如 `cobblestone normal 0 17280` 表示缺货开机时倾向生产 10 满盒，受机器容量、等待期限及实测产量限制，余量留在输出端。normal 按普通规则备货，exact 按件，hold 暂缓，allow 明确允许贵重或特殊物品，skip 跳过。保留量与端口保留量取更严格者。基岩、屏障、光源、结构方块等有物品形式时默认待确认，允许后取货口也至少留一件。无方块物品映射的特殊结构人工处理。黄金、信标、彩色羊毛、树叶正常处理。树叶按图放置并设持久。暂缓、保留等设置按存档持久化，换图后请核对。

普通可堆叠 64 的材料，少于 10 件多备 1 或 2 件，10 到 32 件备 32 件，其后按组，大宗按 27 组向上取整。填充物参与备货余量，实装严格按原图槽位、物品组件和件数。改名物品必须有组件匹配的成品。无样板推断，不会自动复制容器 NBT 或生成物品。

### 执行范围

- 打印按 Y 层和区块排序，统一使用机器人手长范围内的服务端精准放置。免支撑面点击，仍核对实体碰撞、更新后存留和材料消耗。每台机器人每服务端刻最多提交一次放置尝试。门床按一次成套动作，移动和取货会降低平均速度。鞘翅飞掠依赖现有飞控、烟花、落点和实际航迹。
- 实体、复杂流体、特殊运行状态或没有物品映射的结构需要人工处理。飞行不保证所有悬空目标一次覆盖。库存数据缺失时只报告，不能还原原图没有提供的槽位。近似库存、历史记忆、模型建议和现场实测分开使用。普通熔炉与工作台支持配方加工，复杂专用机器依赖已教会的操作与可用产物收集区。
- 工程文件在 `<存档>/aicraft/engineering/`。原理图按内容摘要缓存，变换和维度参与工程标识。已加载部分分刻比对，未加载区块不计为已完成。超内存预算时选择较小子区。确认生产时会调用已配置的模型服务，规划上下文包括本地物资需求、机器和地点摘要、端口读数及候选配方。
- 可用聊天委托独立备货。工具包括 `schematic.inspect`、`supply.plan`、`supply.status`、`schematic.verify`。生产和施工经 F8 → 工程 → 生产确认后交给本地 `supply.prepare` 或 `schematic.print` 作业。

## 3.6.1 采集与合成

模型调用 mine.prospect 时，alsoProspect 可放在 args 内或决策顶层。组合采集会记录 siteRemaining，站位安全时可跳过暂不可采目标，继续同区其他目标。inventory.put 的 deliveryItems 也兼容这两种写法。普通赶路仍允许涉水，掘进前检查接近路径，水中恢复区分呼吸点和干燥站位。孢子花和垂根按可触及的悬挂目标采集。

craft.execute 支持 targets 物品 ID 到最终背包数量的映射。也可以传 {"family":"oak","amount":3} 制作橡木家族的 16 种木材制品，不含需要铁链的悬挂式告示牌。按当前世界的有序和无序网格配方展开材料，使用普通背包中的标准物品。可传 pos 指定工作台，否则优先使用附近工作台，必要时从背包放置并保留在原地。去皮要求有足够耐久的斧和相邻空位。中断后按 batchCounts 和 deficits 核对，再传原有最终目标补足。单品 output 模式仍按生产数量执行。

配方查询要求 output 或 type。world.find 支持 limit 1 到 48。鞘翅着陆时同时考虑触地点和预计滑行距离。以上改动尚待游戏内验证。

## 3.6.0 待实测改动

开阔直线航段使用 80 刻滑翔预测，比较平飞与俯冲后拉升的组合。只在当前已加载的航道上做决定，逐刻复核碰撞。高度不足时先调整姿态再加速，起飞、末端进场和复飞沿用原控制器。平地 500、1000 格的预检估算分别为 4、5 枚，实际消耗受地形、烟花持续时间、航段切分和复飞影响。可用 `maxRockets` 设置整趟上限，查看飞行回执的 `rocketsUsed`、`estimatedRockets` 和飞控的 `glidePlan`。

长途 `route.go` 同时考虑下界目标投影和起点方向的门。两端都在主世界或下界时，也会从已探测的人工末地门尝试经末地返回个人重生点。跨末地搬运的限制未变。直接说「去主世界 1000 80 2000」或「回基地」时，完整坐标和唯一登记的地标可以在本地派发，按实际到达回执结算。带额外要求或补充的任务仍由模型规划。

掘进分段建立水与熔岩的距离图，在搜索时给靠近流体的开挖动作增加代价。下界熔岩的代价更高。开挖时对自身和六邻格重新检查，普通导航自动清障也使用这项检查。未加载区域没有安全保证。

打开聊天后，右上角显示当前任务和待执行队列。按钮通过鼠标使用，聊天框保留键盘焦点。发送的 `@机器人` 消息和 `/aicraft` 命令会在聊天中带「[你]」显示。「+」把输入框切换到补充该任务的命令，「↑」提高优先级，「×」删除任务。删除当前任务后，列表立即移除该任务，空中降落和机器停机分别由本地流程收尾。

下方默认显示最近两条计划和调用记录，可展开查看模型请求、简要计划、工具调用与回执。关掉聊天后，右上角悬浮窗显示任务状态、等候数，以及最近动态或运行中的机器状态。按 F9 或点击聊天面板的「HUD」按钮即可开关这个悬浮窗。

明确的新指令按队列顺序执行。自然回答优先匹配当前和挂起任务的追问，「现在呢」可以让最近追问的任务重新检查现场。上下文不明确时会显示候选任务，选定后才登记归属。也可以用任务行「+」或 `/aicraft tasks reply <任务ID> <内容>` 明确补充，紧急任务用 `/aicraft urgent <内容>`。补充保留发言时的脚位与维度，当前动作按安全边界结算。

## 传送门和混合导航

`route.cross {pos?,dimension?}` 负责下界门的冷却、进入、传送确认和出门。省略坐标时会先找当前维度附近已加载的门。实际穿门会更新本存档的有向连接，并保留已验证的门旁站位。普通步行经过两处已确认的路点后也会记录通行方向。

`route.list {query?}` 按地标名称、ID 或别名查询，`route.go` 按已知路线执行。`route.history` 返回已走完的路段和实际终点，也能查看未走完的行程。`route.resume` 从当前脚位续行，`route.back` 返回原出发点。

`route.go` 可沿本次上线确认的采矿通道撤回地面，再规划长途路线。超过单段航程时，会按需加载附近的候选接驳区，核验中途落点后分段飞行，整趟共用烟花预算。

`route.mark` 分别记录地标所指的方块、可站立的脚位及支撑方块。说「记住这里」时取发言时的位置，说「记住这块基岩是副测试地点，站到它上面」时，任务同时核对地标和实到脚位。`route.alias` 为现有地标添加别名，修改已有地标位置需要 `replace=true`。

授权使用烟花且有可验证的航道时，较长的混合位移可以先尝试鞘翅。直达受阻时会检查有限的侧向或上方航点，实际落地后按当前脚位步行收尾。自动模式中模型输出因长度截断会在下一次尝试降低推理开销。

显式鞘翅航程区分未加载的目标、未加载的航道和已加载但无法落脚。玩家要求直飞且坐标已知时，`travel.go method=elytra` 会临时异步加载最长 512 格航程的狭窄区块走廊，检查起飞、航道和最终落脚点。跨虚空直飞不要求中继平台。航程结算、取消或世界关闭时释放这些票据。自动暂停的任务保留在队列里，跟随它的新任务可继续。

## 本地防御、感知、寻路和地点记忆

本地防御锁定威胁机器人的敌对生物，必要时寻找有视线的近战站位。出手取决于原版攻击距离、冷却和目标可见性。低生命、多目标和近处苦力怕优先撤离；爆炸迫近或无法后退时可举副手盾。防御中的移动按纯通行搜路。回执记录实际命中、伤害、撤退与剩余威胁。

`world.find` 和 `world.tally` 先用区块段调色板过滤不可能命中的方块，再读取命中候选，回执区分覆盖格数和实际逐格扫描量。`world.entities` 可按实体类型查询机器人附近的 UUID、坐标和视线状态。

导航接近未加载区域时先走已知的可行前缀，在边界等待相关区块加载。前方通行形状改变或搜索遇到的区块加载时，在本地重算。回执给出原脚位、实际脚位、推进距离、已知前缀和未加载区块；`route.go` 也记录失败路段。未知边界的探索禁用挖掘、搭方块和高风险跳跃。

`memory.recall` 支持 `kind=block|stand|survey`，跨维度查询同时传维度 ID 和附近坐标 `near`。作业落地回执里的站位使用实际观测维度。日志重建时也会从旧的路线回执提取结算维度。

鞘翅先检查头顶净空，净空不足时会步行到附近的可用起飞点。起跳后用烟花垂直爬升至少 12 格，再交给巡航飞控转向和避障。进场时预测下降和接地，落地站稳后验收或步行收尾。掉到落台下方或明显飞过降落区时，检查烟花与航道后尝试拉升并重新进场。

低顶洞厅里的 `travel.assess` 可以报告 `PRECISION_CORRIDOR_CANDIDATE`。自动导航在步行受阻后会从当前脚位试飞并核验落点。长斜向走廊的净空按短段分刻计算，开阔飞行预测会复用转向限速后相同的姿态。

`route.plan` 和 `route.go` 都接受 `dimension`、`maxRockets`、`maxPearls`。例如 `/aicraft do route.plan {"dimension":"minecraft:the_end","pos":[1200,64,80],"maxPearls":2,"maxRockets":32}`。把工具名换成 `route.go` 执行。路线可飞到视距外的已知门站，再步行进门。使用过的入口和实际落点按方向存入路线簿。远方自建门可以先用 `route.mark` 记录安全脚位 `pos` 和门方块 `entrance`。

主世界和下界里的活跃末地传送门都可以进入末地。末地里的活跃末地传送门可供返回，包含主岛祭坛和外岛人工门；路线在原版实际重生落点继续。探测覆盖机器人附近、登记的门站、末地目标附近及主岛常见门位。折跃门单独读取已绑定的出口，首次穿越未绑定的主岛折跃门时仅估计出岛方向。可步入的门使用身体通行，基岩封顶的门需要可站立、可瞄准的投掷位置，以及快捷栏或副手中的珍珠和正数 `maxPearls` 预算。

## 无模型回归

开发时可用测试模组从基准存档复制出独立的一轮运行，按 JSON 脚本调用真实工具，核对游戏现场和持久化记录。步骤见 [无模型回归](regression/README.md)。

## 定量搬运

直接委托两个已知容器之间的搬运可以使用 `/aicraft do inventory.transfer {"from":[2,74,0],"to":[10,74,0],"item":"minecraft:cobblestone","amount":96}`。命令无需模型。来源和目的地可以分别指定 `fromDimension` 与 `toDimension`，省略时沿用机器人当前维度。主世界与下界之间使用已知传送门，主世界长途路线可经下界中转。末地支持同维度搬运。支持普通箱子（含双箱）、陷阱箱和木桶，每批用一个主背包空槽。

例如从主世界搬到下界，使用 `/aicraft do inventory.transfer {"from":[2,74,0],"fromDimension":"minecraft:overworld","to":[10,128,0],"toDimension":"minecraft:the_nether","item":"minecraft:cobblestone","amount":96}`。任务会先确认有已知的出发路线。若到达后发现旧门已不存在，路线执行器会尝试附近的其他已知门。跨进出末地的委托会在取货前拒绝。

`/aicraft tasks` 与 `/aicraft status` 显示已交付、在途和剩余数量。退出后重开用 `/aicraft resume`，修复缺料等阻塞后也用同一入口。`/aicraft transfer amount 80` 修改当前作业的总交付量并继续，在途多出的物品退回来源。删除任务会停止后续移动，已经拿到的物品留在机器人背包。

执行中可以补充「剩下的改送到……」，也可用 `/aicraft transfer to 10 128 0 minecraft:the_nether` 指定新箱。省略最后一个参数时使用发命令的玩家所在维度。原箱已交付的数量会继续计入总量，交付记录按维度和坐标保存。旧箱有待核对的写入时，机器人先核对原箱槽位与背包。两侧状态不一致会暂停，改送请求会留在存档，处理后用 `/aicraft resume` 继续。

发生未结槽位写入时，模组核对两端的完整物品及组件。两端均符合写入前状态才可以重做，均符合写入后状态才补记交付。存档重开时还会复核上次作业触及的槽位。若真值冲突，处理现场后再恢复。

## 随身背包扩容

先让机器人持有一只潜影盒和一个末影箱，再按机器人背包的零基槽号登记。例如 `/aicraft quickshulker bind shulker 9` 和 `/aicraft quickshulker bind ender 10`。两个位置可独立登记，绑定和开关随存档保存，默认关闭。

- `/aicraft quickshulker on|off|status` 控制或查看扩容。普通背包放不下时，拾取、普通容器取货和合成成品收存可把散装物品放进常驻盒，把装了货的潜影盒放进机器人的末影库存。
- `/aicraft do pack.portable_inventory {}` 可查看两处内槽。`/aicraft do pack.portable_move {"storage":"shulker","direction":"withdraw","slot":0,"packSlot":11,"amount":16}` 把常驻盒第 0 槽的 16 件物品取到机器人普通背包第 11 槽。对外存货时，带明确物品 ID 或组件条件的 `inventory.put` 可直接使用扩容库存。
- 关闭开关仍保留库存和装备保护。清空对应库存后可用 `/aicraft quickshulker release shulker` 或 `release ender` 解绑。常驻装备受保护，普通装货盒可以按整盒交付。

## 等待加工、槽位和方块状态

`inventory.wait_item`、`inventory.wait_processing` 和 `world.wait_block` 都以游戏刻计时，读取所在维度中已加载的目标。`stableTicks` 要求连续观察到条件成立，`requireChange` 要求先看到观察值发生变化。同一次等待让出执行权后沿用原截止刻，观测中断会重新计算连续满足的刻数。容器卸载、身份变化和超时分别返回原因。

例如，等待酿造计时在一次变化后回到零。确认药水种类时，再检查对应 `bottle_0` 等槽位的 `potion_contents`。

```mcfunction
/aicraft do inventory.wait_processing {"pos":[0,64,0],"field":"remainingBrewTicks","op":"eq","value":0,"timeoutTicks":500,"requireChange":true}
```

放置作业同时核对原版预测的方块类型、请求的属性、实际成品和手持物品消耗。回执区分放置被拒、成品不符和效果待复核。

## 存档机器和检查点

机器和检查点命令可逐段按 Tab 补全。`/aicraft machine set <Tab>` 列出当前存档的机器 ID 和中文名，选中机器后可继续补全设置项。`/aicraft checkpoint add <新ID> <Tab>` 提示 `block` 或 `area`，后续沿原版方式补全坐标、方块及状态，实体条件支持 `@e[...]`。已有检查点、机器已绑定的检查点、任务 ID 和 `/aicraft do` 的工具名都可以按 Tab 查找。

机器按 ID 和中文名查重。`/aicraft machine add shuashiji “刷石机”` 即可登记，统一机器点位可选，各动作仍使用自己的坐标。用 `@注册机器` 或 `/aicraft teach` 教机器人时，先查现有机器，再补上玩家已经确认的资料。开关机步骤只在配置自动化时必填，用 `@补充机器 <ID>` 补齐。机器和检查点保存在当前存档的 `aicraft/machines/`。

以下坐标和假人名仅用于演示。步骤从上到下添加，`wait` 以游戏刻计，假人命令按玩家原文执行，连续命令至少相隔 20 游戏刻。假人命令需要已启用 Carpet 的 `/player`。

```mcfunction
/aicraft machine add cobble 刷石机
/aicraft machine set cobble on add lever on 1 64 0
/aicraft machine set cobble on add wait 200
/aicraft machine set cobble on add command /player MachineBot spawn at 2.5 64 0.5
/aicraft machine set cobble on add command /player MachineBot look at 3 64 0
/aicraft machine set cobble on add command /player MachineBot use
/aicraft machine set cobble off add command /player MachineBot kill
/aicraft machine set cobble off add wait 200
/aicraft machine set cobble off add lever off 1 64 0
```

检查点支持 `add`、`set`、`show`、`list`、`pin`、`unpin` 和 `remove`。`/aicraft checkpoint pin <ID>` 把独立检查点固定到自己的 HUD。只要存档正在运行，就监测区域内已有数据的区块，包括部分加载的区域；未观测到的部分仍标记为未知。`once` 后可选判定间隔和激活时长，`remain`、`change` 先填观测时长，再填这两个可选值。默认每 20 刻判定，激活保持 200 刻，`change` 默认保持 400 刻。实体 `remain` 单独追踪每个 UUID。`block` 也可用于单格实体检测，方块支持完整 ID、属性以及 `#标签`。

```mcfunction
/aicraft checkpoint add output area 0 64 0 8 66 8 once entity @e[type=minecraft:item]
/aicraft checkpoint add jam block 4 64 0 remain entity @e[type=minecraft:item] 200
/aicraft checkpoint add lamp block 5 64 0 change 200 from minecraft:redstone_lamp[lit=false] to minecraft:redstone_lamp[lit=true]
/aicraft checkpoint add powered block 1 64 0 remain minecraft:lever[powered=true] 20
/aicraft machine set cobble checkpoint add running powered
/aicraft machine set cobble checkpoint add normal output
/aicraft machine set cobble checkpoint add error jam
/aicraft machine start cobble
/aicraft machine show cobble
```

本地检查点会一直观测，`running` 条件命中时，HUD 也会显示玩家手动开机的机器。没有专门运行条件时，用 `normal` 的正向证据发现手动开机。模组开机后的验收默认等 100 刻启动，可通过 `machine set <ID> delay <刻数>` 调整。`machine set <ID> normal_timeout <刻数>` 可为正常条件设连续观测超时。`machine alert <ID> stop|ignore|handoff` 处理故障，`handoff` 后附说明。

可选的补充区和收集区分别配置两个角点，扫描已加载容器。自动开机前先核对消耗品最低数量。部分区域不可读且已确认库存不足时，暂缓开机并回报覆盖范围。收集区省略物品名时统计所有可读物品。没有某个区域可设为 `无`；机器人询问某个区域后可直接回复 `@无`，也可回复物品名称和两个角点。

```mcfunction
/aicraft machine set cobble supplies 2 64 0 4 66 2 盒装骨块 1
/aicraft machine set cobble products 5 63 0 8 65 2
/aicraft machine stock cobble
/aicraft machine set cobble products 无
```

`骨块` 按散装件数统计；`盒装骨块` 按装有骨块的同种物品潜影盒计，颜色不限；`满盒骨块` 要求潜影盒 27 槽都达到骨块堆叠上限。混装盒不会计作某种盒装物品，盒内骨块也不会加到散装数量里。抓取任意颜色的盒装物品时，可使用 `components:{"boxed_contents":{"item":"minecraft:bone_block","full":false}}` 并省略外层物品 ID。

鞘翅按当前位置和速度预测短程轨迹，选择有净空的落点，必要时从实际落点步行接近。飞行中取消会移除原任务并开始独立降落，避免把原任务留在列表中等待重进。

`/aicraft config` 的深度思考按钮可以在「关」「自动」「开」之间切换，每个提供商单独保存。自动档在复杂任务的首次规划、玩家修订、恢复未确认动作或遇到新阻塞时请求深度思考。同一任务修订中最多为两个新增的恢复或阻塞场景升档，同一故障的重复请求使用常规档。事件日志记录触发原因、提供商是否返回推理，以及可取得的 Token 用量。

`world.goto` 和 `travel.go` 的 `method:"auto"` 优先走地面。步行中断时，机器人从已搜索的可达站位和目标附近的可落脚点生成换乘候选，每次换乘后再从实际位置寻路。交互箱子、按钮和工作站时可用 `world.goto` 的 `mode:"touch"`。默认珍珠和烟花预算为零，回执仍可显示预检发现的替代位置。允许消耗时可传 `maxPearls` 和 `maxRockets`。

`route.go` 可以从附近发现已点亮的下界门，临时加载可能的远端出口，并在实际穿门后按实测落点续走。授权 `maxRockets` 后，可比较步行、下界中转和最后一段鞘翅飞行。长飞会预加载目的地附近并随飞行向前加载区块，落地后步行到目标。示例 `/aicraft do route.go {"pos":[6200,246,3200],"dimension":"minecraft:overworld","maxRockets":48}`。

### 自动选工具和补货

`world.act` 挖掘前会从普通背包和快捷栏选择能按原版规则取得掉落的工具。默认优先普通掉落，并在同类掉落候选中优先剩余耐久至少 3 的工具。可传 `tool` 限定物品，或用 `toolMode` 指定 `held`、`silk_touch` 或 `fortune`。最后一把合适工具只要还有耐久就可继续使用。放置材料只剩一件时，可以从普通背包合并同物品、同组件的库存，也可直接从主背包取用材料。

机器人在线时会用普通背包的不死图腾填补空副手，消耗后由服务端补上备用图腾。副手已有物品时保留原物，搬运结算占用的背包槽和常驻扩容装备受保护。日志的 `gear/totem_refill` 记录发生过的补位。

找附近方块可用 `world.find {block}`。默认以机器人脚位为中心，可给 `center` 并用 `vertical:{"min":0,"max":24}` 搜索中心上方，实际范围看回执的 `min` 和 `max`。地面物品用 `world.collect {item,count?}` 收集。模型制作需要 3×3 的物品时，可复用当前维度附近已记忆、经现场复核的工作台。

在 `/aicraft config` 中可切换 DeepSeek 和 OpenCode Go、编辑模型 ID，并为每个提供商保存各自的密钥。留空密钥会继续使用该提供商已有的凭据。请求日志记录提供商、模型、是否请求深度思考和响应耗时。

空参数的 `inventory.inspect` 可以直接读取机器人背包。`pack.equip` 从背包按原版规则穿戴装备，回读实际装备栏。现场问答已引用有效字段但漏写占位符时，模组直接用回执读数生成答复。存档技能的验收字段兼容旧版的 `evidence/` 前缀。

玩家每条聊天指令都会立即插队成为当前目标：正在执行的作业先结算，旧目标挂起到队列并可在完成当前目标后自动接回；重复同一指令只刷新现场，不会重复排入队列。

## 3.2.0 本地防御、跨维度路线与模型配置

活动任务遇到可见且正在威胁机器人的敌对生物时，机器人可在本地暂停步行或路线段。正常攻击使用原版攻击距离和冷却，副手有盾时可以格挡。低血量、多目标或苦力怕近身时优先尝试撤退。处理完毕后从现场继续；持续危险会暂停任务并保存进度。

路线保存在各存档的 `aicraft/routes-v1.json`。用 `route.mark` 登记地标（`pos` 是足点，`entrance` 是门方块），用 `route.link` 登记有向边。模式有 `walk`、`nether`、`end`、`gateway`、`gateway_pearl`。下界屋顶和屋顶下方使用各自的三维地标及连接。用 `route.plan` 查看路线，用 `route.go` 执行，可用 `to` 指定名称，或用 `pos` 配合可选 `dimension` 指定目的地。折跃门投珍珠需要显式设置 `maxPearls`。去程和回程各自登记。路段成功后会记录实测耗时，出门偏离预期时从实际位置重算。

实例的 `config/aicraft-model.json` 可配置 DeepSeek 深度思考。

```json
{"provider":"deepseek","model":"deepseek-flash","thinking":"auto","effort":"high"}
```

`thinking` 支持 `off`、`auto`、`on`。自动模式在技能学习、错误恢复、有检查点的任务等场合加大推理预算。DeepSeek 继续使用 `DEEPSEEK_API_KEY` 或 `config/aicraft.key`。

OpenCode Go 使用 `{"provider":"opencode-go","model":"deepseek-v4.1-flash","thinking":"auto","jsonMode":true}` 形式。该模型可通过回归套件连接真实 OpenCode Go。密钥来自 `OPENCODE_API_KEY` 或 `config/aicraft-opencode.key`，也可通过游戏内配置入口填入。模型 ID 和推理参数以提供商支持为准。

```text
/aicraft do route.mark {"id":"基地门","dimension":"minecraft:overworld","pos":[20,64,31],"entrance":[20,64,30]}
/aicraft do route.mark {"id":"下界东站","dimension":"minecraft:the_nether","pos":[3,129,5],"entrance":[3,129,4],"region":"roof"}
/aicraft do route.link {"from":"基地门","to":"下界东站","mode":"nether"}
/aicraft do route.plan {"to":"下界东站"}
```

示例坐标需换成实际的门与足点。登记联通关系后，可以用自然语言指示机器人前往命名地点。开放式长通道可由本地逐段寻路，拐弯、岔道或高度变化处适合登记中间站。

本版也包含红石交互与定向放置、每世界技能热插拔、拾料合成与产物抛出，以及步行／珍珠／鞘翅位移技能。

AICraft 是一个运行在 Minecraft Java 26.3 单人存档里的服务端 AI 玩家模组：你离线或忙碌时，它继续留在存档里执行已接受的任务。机器人是模组自己管理的原版 `ServerPlayer`（名字 `LocalWorkerV1`），可以与 Carpet 同装，不依赖客户端外挂或 mineflayer。

- 平台：Minecraft Java 26.3、Fabric Loader 0.20.1、Fabric API 0.167.0、Java 25；存档保持局域网关闭。
- 模型只是可选的规划器：配置 DeepSeek 后由模型选择目标与工具；不配置时，已接受的服务端作业仍按 tick 继续执行。
- 任务是否完成以真实方块、背包和容器状态为准，模型自述不作为依据。
- 2.0.0 延续 1.x 独立玩家、技能修订与事件日志；0.x 旧版（v0.13.0）是另一代代码，模组 ID 不同，不要同时安装。

构建产物清单、哈希与逐版变更见 [DEVLOG.md](DEVLOG.md)。

## 开发中：支撑面放置与红石交互

下列技能在工作区源码中，供下次构建使用。`build.place_on` 的 `support` 是支撑方块，`face` 是该方块被点击的面。例如投掷器在 `[38,-60,30]`，它的北面对应的成品位置是 `[38,-60,29]`。机器人需要能走到可点击该面的位置，放置物品需在手中或快捷栏。

```text
/aicraft do build.faces {"pos":[38,-60,29]}
/aicraft do build.place_on {"support":[38,-60,30],"supportBlock":"minecraft:dropper","face":"north","item":"minecraft:stone_button"}
/aicraft do redstone.press {"pos":[38,-60,29]}
```

在同一支撑面的空位放壁挂红石火把时，传入物品 `minecraft:redstone_torch`。水平面向的结果必须是 `minecraft:redstone_wall_torch`，其 `facing` 与支撑块朝外的面一致。按钮及拉杆支持侧面、顶部和底部。中继器和比较器从支撑块顶面安装，可传原版状态属性 `facing`。安装后用 `redstone.configure` 传入元件的 `pos` 和 `delay:1..4` 或 `mode:"compare"/"subtract"`。重复设置相同值时点击数为零。

`build.faces` 列出邻接支撑及从当前眼位能否点击，具体物品可否附着由安装时的原版放置规则判断。按钮回执证明按钮已按下，下游装置的物品转移或信号响应需单独观察。

## 3.1.0 观测、地点记忆与多任务

机器人发言时可引用本目标工具回执中的字段。服务端解析字段，并在使用历史记录、区域未测完或库存未知时附上提示。玩家发话时的位置、指向和机器人的支撑块分别记录。容器检查可以同时读取工作站的加工状态。

`world.survey` 从实际支撑块或指定坐标测量同一 Y 层水平四邻连通的有碰撞方块，包括被其他方块覆盖的部分。返回格数、材质计数、东西和南北跨度、观测时段及边界是否测全。`memory.recall` 按维度、方块 ID 和距离查历史位置，也可以用 `surveys:true` 查以前的测量。每个世界从自己的事件日志重建最多 8192 条地点记录。

| 命令 | 作用 |
|---|---|
| `/aicraft tasks` | 查看当前、挂起和排队任务的指令、状态及 ID |
| `/aicraft queue <任务>` | 登记独立任务 |
| `/aicraft urgent <任务>` | 在安全的动作边界优先处理，原任务保留进度 |
| `/aicraft resume <任务ID>` | 恢复指定任务 |

聊天中的插问、补充、追加任务和替换目标由规划器区分。每个任务单独保存现场、更新、检查点和最近回执。`inventory.wait_item` 支持 `minCount` 和等待空槽。机器人可在等待槽位时执行其他就绪任务，返回后按原期限复查；离开期间的瞬时变化可能错过。

## 3.0.3 方块状态与定向放置

`world.block` 返回原版 `properties`，例如 `facing`、`axis`、`lit`、`powered` 和作物的 `age`。酿造台的 `processing` 提供剩余燃料使用次数和酿造进度。熔炉、高炉、烟熏炉提供剩余燃烧刻数和当前加工进度。这些值均为查询时的服务端快照。`includeData:true` 可额外查看方块实体的存储字段，较长字段会列入 `omittedDataFields`。

```text
/aicraft do world.block {"pos":[37,-60,30],"includeData":true}
/aicraft do world.act {"pos":[3,74,0],"op":"place","item":"minecraft:furnace","face":"up","facing":"north"}
/aicraft do world.act {"pos":[4,74,0],"op":"place","item":"minecraft:oak_log","face":"east","properties":{"axis":"x"}}
```

示例坐标需对应存档中的可交互位置。`face` 指实际点击的支撑面，`facing` 或 `properties` 指放置后的目标状态。放置前用原版方法核对当前支撑面和可用朝向，落地后回读 `actualProperties`。若该支撑面无法产生所需状态，程序停止本次放置。

## 3.0.2 通用玩法查阅和精确槽位

模型可主动调用只读技能 `knowledge.consult {"query":"村民交易"}` 查阅玩法。它检索本地 Wiki 并读出匹配小节，附来源和备选条目；规划器依据正文决定是否继续查证。名词库负责识别对象。玩家照常表达目标即可。

精确放入箱子第二行第三列 4 个圆石的示例为 `/aicraft do inventory.put {"pos":[2,74,0],"slot":{"row":2,"column":3},"item":"minecraft:cobblestone","amount":4}`。该格的零基索引是 11。双箱采用原版组合顺序。工作站可用 inspect 返回的唯一角色名定位。取放和精确移动回执列出两端实际槽号、变化前后堆叠和数量。背包数字 0..8 是快捷栏，背包行列地址从主背包左上角（数字 9）开始。

## 3.0.1 玩法 Wiki 与酿造

发布 JAR 内置 1,397 篇精简中文 Wiki、188 篇英文 Wiki 和 3 篇 Java 26.3 配方附录。Wiki 页面保留来源和固定修订，配方与物品组件以 `knowledge.recipes` 为准。模型用 `knowledge.search` 搜索玩法，用 `knowledge.read` 阅读小节和跟随包内链接。实例中若已有 `config/aicraft-wiki-26.3.json`，加载时优先使用该文件。

`inventory.put`、`take`、`move` 支持用 `bottle_0`、`ingredient`、`fuel` 等角色名寻址。每次调用都要传容器坐标 `pos` 或实体 UUID `entity`。新增 `inventory.wait_item`，可按游戏刻等待指定槽内出现目标药水组件。

若 3.0.0 留有错误的酿造计划，可用 `/aicraft new 酿造抗火药水` 发起独立委托；若存在未结写入，先恢复并复核。模型拒绝原因和收到的工具参数现在会写入事件日志的 `model/rejected` 条目。

## 3.0.0 运行时

单人存档加载时建立调度器，存档主人进入后续接 active 目标。游戏刻推进本地作业，模型仅在空闲的决策点被唤醒。普通聊天保留发话时的位置和准星，活动作业结算后处理追加消息。需要立即停手请用 `/aicraft stop` 或 `@停下`。暂停目标用 `/aicraft resume` 恢复。作业边界可以是一整个搬运任务。明确切换委托可用 `/aicraft new <新目标>`，运行中的动作或待复核写入须先结算。

每个存档在 `aicraft/active-goal-v3.json` 原子保存当前目标、追加指令、检查点、末次回执和可能未结算的写入。约每 20 个有效游戏刻保存有变化的写作业进度。恢复时重新读取背包与相关位置，让规划器决定剩余量；未加载位置或无法读取的实体会阻止复核。旧版的角色和已保存技能可继续使用，旧版未结目标需要重新委派。

规划输入包括身体及脚位六邻格、发话现场、术语与知识入口、工具名称和任务证据。详细契约按需查询，长回执按作业 ID 分页。历史证据从约 24000 字符的剩余空间中选取，目标和复核数据优先，因此该值是历史填充预算。长任务按进展持续调度，取消固定四轮上限；传输或协议错误有限次退避重试，同一操作连续重复且缺乏已识别进展时暂停。世界存档与任务日志分别落盘，恢复时核对当前世界。

## 2.0.0 生存技能

游戏内用 `/aicraft skills` 查看目录。以下技能可从聊天、`/aicraft do` 或已保存的组合技能调用。示例坐标需替换为当前存档的位置。

| 技能 | 用途和参数例 |
| --- | --- |
| `pack.count` | 按物品和可选组件盘点 36 格背包。`{"item":"coal"}` |
| `pack.restock_slot` | 从自身背包补快捷栏并保留其他物品。`{"item":"coal","slot":2,"target":16}` |
| `pack.select_tool` | 依据目标方块、基础挖速、掉落要求及剩余耐久，从快捷栏选工具。`{"pos":[1,73,0],"minDurability":8}` |
| `farm.inspect` | 查看小麦、甜菜根、胡萝卜或马铃薯的成熟度与种子。`{"pos":[1,74,-2]}` |
| `farm.harvest_replant` | 单格收种。需要一份可用的快捷栏或副手种子。若收后补种失败，回执保留已收割状态。`{"pos":[1,74,-2]}` |
| `redstone.set_lever` | 设为预期状态，重复请求可零点击完成。`{"pos":[0,74,2],"powered":true}` |
| `world.wait_block` | 本地按游戏刻等待指定方块及可选属性，超时或卸载时结束。`{"pos":[0,74,2],"block":"lever","property":"powered","value":"true","timeoutTicks":200}` |
| `storage.restock` | 在已加载的木桶、单箱或潜影盒间补到目标库存。支持组件筛选，要求一个空背包槽。例如 `{"source":[2,74,0],"destination":[-2,74,0],"item":"cobblestone","target":64}` |

可以对机器人说“把这个桶里的圆石补到 64 个，从旁边那个箱子取”。一次调用会按实际库存计算缺口，多次搬运由游戏线程推进。若货源不足，回执列出实送量、最后观察到的目的库存及在途件数；中断后先核对两端与机器人背包。农作物按原版掉落，收割回执与背包实收分别核验。拉杆状态只证明开关已经到位，整台机器是否产出要另行观察。

安装时在游戏关闭后将模组 JAR 放入目标 Fabric 实例的 `mods`，同一实例只保留一个 `aicraft` 版本。原有存档技能与机器人身份沿用原路径。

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
- 实测（半径 16、垂直 8）：75 个容器全是木桶、7 个有货，与存档 NBT 真值一致；「加工容器」解析为 4 种方块、命中 0。

### 导航

- `world.goto`：`feet` 走到脚位、`near` 走到旁边、`top` 登上顶面、`touch` 接近并转向可触及位置；可带 `block` 校验对象类型。回执含路径节点数、实际脚位、脚下支撑和失败原因（如 `NO_ROUTE`）。

### 方块操作（原版生存规则）

`world.locate_biome` 在机器人当前维度按距离抽样群系。传入一组群系 ID，可以用 `minY` 和 `maxY` 限定地下高度。未加载区域由原版生成器提供样点。回执里 `source=generator_sample` 表示生成预测，`source=loaded_chunk` 表示区块读取。

`mine.prospect` 把样点的 `pos` 作为 `center`，按方块 ID 与高度范围分批搜实际区块。任务中的远距离搜索会先围绕样点 XZ 加载地形、选择地表接驳点并自行前往，抵达后在请求的高度带搜寻和下探。手动调用仍可逐批执行并获取地表接驳点 `approach`。技能可走现成洞穴，也可从已验证落脚点分段开挖楼梯和横巷。每次可推进最多 1000 步，默认最多挖开 3000 个通道方块。`pendingTargets` 保留已发现但尚未采到的目标。矿石用精准采集，小型垂滴叶用剪刀，结果按实际入包数量核对。

收集深层绿宝石矿石时可用下列调用。群系和高度可先用内置 Wiki 核对。机器人的实际脚位到达后，把工具回传的样点填入 `center`。

```mcfunction
/aicraft do world.locate_biome {"biomes":["minecraft:windswept_hills","minecraft:windswept_forest","minecraft:windswept_gravelly_hills","minecraft:meadow","minecraft:cherry_grove","minecraft:grove","minecraft:snowy_slopes","minecraft:jagged_peaks","minecraft:frozen_peaks","minecraft:stony_peaks"],"minY":-16,"maxY":8}
/aicraft do mine.prospect {"center":[1024,-16,768],"block":"minecraft:deepslate_emerald_ore","minY":-16,"maxY":8,"amount":3,"maxChunks":12}
```

未完成时，用相同 `center`、`chunkRadius` 和高度范围，把 `nextCursor` 传给下一轮的 `cursor`，`amount` 改成还差的件数。可以通过 `unavailableCursors` 和 `truncatedCursors` 查看覆盖缺口。达到挖掘限额时游标保留在当前区块，继续前可核对目标和剩余补给。

- 放置只有 `world.act {op:"place"}`：单格；`pos` 是实际放置格，`face` 是支撑块朝向放置格的面，`item` 必须在手或快捷栏。先走到可交互距离并转向命中点，服务端用 `BlockPlaceContext` 校验，成功才扣一个物品。
- 拆除只有 `world.act {op:"break"}`：逐格、按原版挖掘。`BreakWork` 走到可交互距离并持续对准，按 `BlockState.getDestroyProgress` 累加进度，满 1 才调用 `ServerPlayerGameMode.destroyBlock`（消耗主手工具耐久、按原版掉落），随后回读确认方块变空气，并记录工具耐久差与新增掉落物；一次只拆一格，超时 2400 tick。可选 `tool` 指定换到主手的工具。
- 1.1.2–1.1.3 曾有 `world.place`（可直写/覆盖方块、批量放置），1.1.4 已整体删除，不再有绕过生存流程的入口。

### 容器交互

- `ContainerWork` 直接读写服务端 `Container`，不打开菜单：覆盖全部方块容器（箱子、陷阱箱、木桶、漏斗、熔炉、高炉、烟熏炉、发射器、投掷器、合成器、潜影盒、酿造台等）与实体容器（箱子矿车、运输船，用 `entity` 传 UUID）。双箱自动合并为 `CompoundContainer`（54 槽、`doubleChest:true`），另一半缺失返回 `DOUBLE_CHEST_INCOMPLETE`。
- 四个技能：`inventory.inspect {pos|entity}` 读槽位；`inventory.take` 从容器取到背包；`inventory.put` 从背包放入容器；`inventory.move` 在同一容器内或背包内重排。`slot` 可写整数（从 0 开始）或 `{row,column}`（从 1 开始），省略时自动挑同物品槽、可叠加槽或空槽。
- 槽位语义：熔炉/高炉/烟熏炉为 `input/fuel/output`，酿造台为 `bottle_0..2/ingredient/fuel`，合成器前 9 格为 `grid`、其余为 `disabled`（1.1.3 起可用 `inventory.configure {slots:[0..8],disabled}` 真正禁用/启用，`inspect` 回 `disabledSlots`，向禁用槽放入返回 `SLOT_DISABLED`），唱片机为 `disc`，饰纹陶罐为 `item`，其余为 `slot`。
- 拒绝码：`SLOT_INVALID`、`SOURCE_SLOT_NOT_FOUND`、`DESTINATION_SLOT_NOT_FOUND`、`SOURCE_EMPTY`、`SOURCE_ITEM_MISMATCH`、`SOURCE_COMPONENTS_MISMATCH`、`DESTINATION_OCCUPIED_BY_OTHER_ITEM`、`SOURCE_TOO_SMALL`、`DESTINATION_FULL`、`DESTINATION_REJECTS_ITEM`、`NOT_A_CONTAINER`、`ENTITY_OUT_OF_RANGE`、`SLOT_DISABLED`、`TRANSFER_NOT_VERIFIED`。
- 实测（测试存档）：漏斗 put 1 个生成蛋后 `emptySlots 5→4`，再 take 回来 `4→5`；双箱显式 `type=left/right` 后合并为 54 槽；熔炉、酿造台、发射器、投掷器、潜影盒、木桶的槽位全部读取正确；`world.tally` 汇总出 11 个容器、2 个有货、云杉原木共 1441。

### 术语解析与长任务

- `/aicraft terms <句子>` 预览本地术语解析：重叠匹配（如「木桶」与其中的「桶」）、原文位置、完整词标记、候选注册类别/ID 与短释义；聊天时把原话、这些词义线索和发话时的准星快照一起发给模型。
- 每次动作委派登记目标 ID，最多自动推进 4 轮、每轮 8 次模型调用；连续两轮没有新的可核验进展则停止自动推进。新输入可以打断旧作业并修订目标，涉及中断的写操作要先复核回执。`/aicraft stop` 停止，`/aicraft resume` 或 `/aicraft resume <目标ID>` 恢复；存档重开后需要玩家恢复。
- 模型上下文投影目标、少量近期回执和跨目标的带时间世界观察。完成游戏目标时模型用 `task.finish` 引用本目标实际结算的作业，服务端检查作业归属与校验状态。

### 原版知识与离线 Wiki

- `knowledge.lookup` 查询本地中英文名称、别名、`&ID`、`#标签`、`@命名空间` 和 `%创造页签`。同名候选各自返回 `id`、`kinds`、`englishName`、`qualifier` 和适用的 `components`。例如 `Music Disc` 用曲名与物品 ID 区分，`Smithing Template` 用纹饰或升级名称区分。`Potion of Swiftness` 的常规、延长与强化变体通过 `potion_contents.potion` 区分。命中过多可用 `nextOffset` 续读。
- `knowledge.recipes` 按产物、配方类型和组件查 JAR 内置的 Java 26.3 原版定义。按类型查询也能查到产物随输入变化的配方。可酿造的精确药水会附从水瓶出发的可行配方链。存档里的数据包、模组和运行时条件要按现场核验。
- `inventory.take`、`inventory.put` 自动挑来源槽时同时核对物品 ID 和组件。自动选目标槽时核对完整组件、槽位规则和容量。`world.find`、`world.tally` 也可按组件筛选容器中的物品。
- Wiki 知识包放在游戏实例的 `config/aicraft-wiki-26.3.json`，更新后重启游戏。内置术语和配方在缺少 Wiki 包时仍可查询。Wiki `knowledge.search` 返回段落入口，`knowledge.read` 返回目录或一个小节，通过 `nextOffset` 分段读取。回执附 Wiki 页、修订号、时间与许可。
- 内容来自中文和英文 Minecraft Wiki。导入以 2026-09-21 UTC 为切点，位于 Java 26.3 正式版与首个 26.4 快照之间。保留正文、列表和表格，过滤常见导航、历史和独立基岩版章节。历史修订展开的模板可能来自当前站点，引用涉及精确配方时优先核对 26.3 原版数据。
- 用工作区已有 Markdown 更新内置包时，运行 `python pack-wiki-markdown.py build/wiki-zh-markdown --base src/main/resources/aicraft/aicraft-wiki-26.3.json.gz --output src/main/resources/aicraft/aicraft-wiki-26.3.json.gz` 后重新构建。Wiki 保留原页修订与修改说明，文本沿用 [CC BY-NC-SA 3.0](https://creativecommons.org/licenses/by-nc-sa/3.0/)。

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
10. `/aicraft do knowledge.search {"query":"麦秆床"}` 和 `/aicraft do knowledge.search {"query":"附魔台"}`，从结果任选 `id` 和 `section` 传给 `/aicraft do knowledge.read {"id":"<命中 ID>","section":"<小节 ID>"}`。检查完整回执的 `gameVersion`、`revisionUrl` 和正文。
11. `/aicraft do knowledge.lookup {"query":"Smithing Template","kind":"item"}` 检查同名物品的 ID 和限定名。`/aicraft do knowledge.lookup {"query":"Potion of Swiftness","kind":"potion"}` 检查同 ID 的三个药水组件。
12. `/aicraft do knowledge.recipes {"output":"minecraft:potion","type":"minecraft:brewing","components":{"potion_contents":{"potion":"minecraft:fire_resistance"}}}`，核对两次配方转换。背包分别放水瓶和另一种药水，再用 `inventory.put` 携带水瓶的组件，核对 `from.before` 取得的是水瓶。

## 版本变更摘要

仓库从 1.1.6 起纳入版本管理，详细记录与哈希见 [DEVLOG.md](DEVLOG.md)。

- **3.7.0**：管理中心（F8 / `/aicraft ui`）、原理图工程与独立备货、批量合成、水源作业、批量勘探、精密鞘翅与投影交付回归。
- **3.6.1**：组合采集/交付参数兼容、橡木家族批量合成、配方查询校验、鞘翅着陆滑行估算。
- **3.6.0**：滑翔 80 刻预测、下界/末地门长途路线、流体代价掘进、聊天任务面板与插队指令。
- **3.5.0**：鞘翅飞控融合，起飞/降落/复飞按真实碰撞逐刻校准，隐蔽地形预加载走廊。
- **3.4.9**：涉水拾取、降落进场与本地防御。
- **3.4.8**：自动前往群系样点的 XZ 区域，再搜索目标高度带，支持剪刀采集小型垂滴叶和本地解困拾取。
- **3.4.7**：垂直起飞、附近起飞点重试、矿道撤离、长途鞘翅分段，以及隔墙威胁确认后的原作业续跑。
- **1.2.0**：Java 26.3 离线 Wiki、原版酿造配方、同名物品与组件识别。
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

词表随 JAR 发布。更新参考词表后，可用 Python 标准库脚本 `generate-knowledge.py --jar <游戏JAR> --terms <名词表Markdown> --output <src/main/resources/aicraft/knowledge-26.3.json>` 重新生成，再重新构建。中文语言文件的默认来源是游戏实例资产索引，也可通过 `--zh-lang` 指定。
