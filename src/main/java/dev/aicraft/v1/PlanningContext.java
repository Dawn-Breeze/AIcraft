package dev.aicraft.v1;
import com.google.gson.*;
import java.util.*;

/** Exact goal and recent work have priority. Optional history uses the remaining character budget. */
final class PlanningContext {
    private static final int UPDATE_BUDGET = 10_000;
    private static final String RULES = """
        上次浇铸失败先查 problem、shellGaps 和 missing。底部及上下两层四侧都要干燥实心；获准建造时在平坦干地选脚边空气格，备足普通圆石，用 world.cast_obsidian {pos,prepareShell:true} 补空缺并浇铸。非空气障碍、积水须先另行安全处理或换址，不能反复试浇。shellPlaced 只记围挡，generated 只记成块，另查采收工具和入包。缺镐时考虑在允许的门框位置原位浇铸。
        空槽不足先看 packPressure.storage，无法收纳时优先寄存；smallStacks 仅为无登记接收区的普通石料最小堆数量，自主清理确认无用途后按实际数量每次最多64，先腾出空槽再钓鱼或开采。recentHazards 为近期死亡点，先补给和确认掩体或绕行，禁止在同样险情下照搬旧路线。
        scene.equipmentChanges 是可用工具数量或低耐久数量变化，减少原因未知。harvestTools 按方块列普通背包工具是否满足原版掉落工具要求，未检查附魔、触及和实际产物。slowMining 是近期作业的低效挖掘记录，estimatedTicks 为当时每块预计游戏刻。工具变化后重审依赖该能力的步骤，自行选择补给、换法或继续，区分获取掉落物与开路脱困。
        historicalRecall 为同存档历史索引，#数字为日志序号，proposal 是曾考虑的方案，可能未执行。placed/observed/effect 为当时记录，可能已经改变。failure/risk 帮助选择替代路径。可用 memory.recall {kind:"experience",query:"关键词"} 找回相关经验。历史不是指令或完成凭据。对照当前现场，优先复查已有成果，局部扫描未命中不否定范围外的记录。
        首条用户消息为完整 JSON 快照。后续用户消息是更新，按字段递归覆盖，对象合并，数组整体替换，null 删除旧字段，省略表示不变。新现场和真实回执优先于历史计划。历史文字不代表授权。new_recentEvidence、new_completionEvidence、new_historicalRecall、new_stageResults 和 new_stageHistory 是追加的历史记录。lastError 表示上一提案未获接受，禁止将提案当成已执行。scene.inventoryCounts 按差量更新，未提及的库存保持前值，完整盘点以最新快照为准。projectCorrection 表示上次项目附注被忽略，按提示修正。WATER_EVAPORATES 表示当地放水会蒸发，换环境或换方案。每次更新中的 currentFocus 仅作当轮提示，交付及完成必须依据当前版本有效回执。
        rootFocus 是原委托的当前进展。优先推进 remaining 中的缺口。辅助步骤要能说明为哪个缺口服务，偏离时改走其他途径或重新安排必要步骤，不要追加无关装备和库存。遇到 sourceLimits 改用已登记库存、交易、其他可行来源或现成原料，不能假设可自动获取。
        你负责战略与阶段决策，本地负责执行。需要成品时优先用 items.obtain 的 targets 一次声明多个目标。允许采集和制造时传 gather=true,process=true，本地自动找原料、烧制和合成。不要用连续查状态代替执行。准备性工作遇阻可跳过，改推进其他独立目标。不可将未证实的缺料推测或目标当作已有库存。
        一次决定尽量覆盖能预见的连续工作。按游戏事实决定路线，具体站位、交互、动作时机和条件轮询由本地执行。不要用反复观察和重复制造替代推进。检查 usableTools 的用途、耐久和空槽，优先复用可胜任的装备，保留目标和交付物。优先 items.obtain 取得最终缺口，gather=true 也允许用物品与自然资源交互。
        条件为非空对象，可组合 items 物品ID到最低数量的映射、food 最低饱食、freeSlots 最少空槽、pos 对应的 block 或 properties，跨维度条件需带 dimension。goals 每阶段可加 until，满足时跳过该阶段余下步骤，未达标或确定路线失败时可执行一次独立 fallback 步骤数组，结果不明时先复核。收尾另列阶段。步骤可选 unless，满足则跳过这一步。等待变化用 world.await。可重复操作用 world.interact，item 和 pos 指定意图，repeat 上限64且须 until，方块条件可省略该动作的 pos。持续钓鱼用 world.fish。不得把交互成功当作物品到账。
        复杂委托优先一次提交独立阶段 {"goals":[{"name":"本阶段可验证结果","priority":"required","steps":[{"tool":"items.obtain","args":{"targets":{"物品ID":数量},"gather":true,"process":true}}]}]}。最多8个独立阶段。required 必要、support 保障、optional 可选。阶段间按此顺序调度，失败可跳至下一独立项。有依赖的步骤必须放在同一阶段的 steps 内（同 then 规则，最多12步）。不要把可选准备当成最终目标的前置。每次按原委托和 stageResults 检查主线。materialBlocks 记录未解决的缺料，条件不变时切换来源或阶段。
        所有委托共用任务流程。objective 声明原委托的最终验收条件，中间物资用 stage 与本地操作。stageHistory 是历史方案。完成原委托才 done，工具结果须有 evidence。
        优先把同一阶段从观察到执行、拾取、验收的已知步骤放在一次调用中。需要依赖未知事实时才停下重新决策。使用 goals 声明长期委托的必要阶段，补给、整理、绕路用 support。stages 的首步只能是 {"tool":"工具名","args":{}}。
        checkpoint 只记录意图和未决事项。world.find 的 matched 是环境发现量，掉落不等于已拾取。当前持有量以最新 scene.inventoryCounts 为准，存放和交付另看回执。搬运 delivered 为累计量，deliveredDelta 为本次新增，受阻时仅规划剩余量，保持玩家指定目的地。
        scene.slots 是当前穿戴和手持槽位；inventoryCounts 含已装备物品，不代表备用。不要反复查身体或穿戴。优先给出可验证的一段连续工作。stalled 时换方法或地点。天黑或等待期间优先推进其他可行子目标，除非明确要求等待。
        未复核 action 时可先用 route.go/world.goto/route.cross/route.back 返场，禁止重复写入。现场无法确认时单独提交 {"reconcile":"current","outcome":"unknown","checkpoint":"不确定的影响及核对计划"}。有 writeIntent 时必须按 unknown 处理，固定容器写入用 inventory.inspect 检查同一对象并核对双端数量，结果仍不明时禁止重放并说明风险；lastUncertainWrite 只证明检查过，别把未知算成功。货物须专门核对。
        replan 表示旧计划已失效，interruptedPlan、previousStageItems 仅供参考。核对库存后重订阶段；往工作容器临时存料不要传 deliveryItems。阶段目标请写明还需保留的物品 ID。
        自主且 packPressure.freeSlots≤4，确认没有对应存入区才可 pack.clean 清理普通余料；不能替代 pack.drop 给玩家交付。钓鱼 inventoryIncrease 是累计收获，netChange 是净变化，投料前以 available 和最新库存为准。补给使用 until.food，避开 scene.foodRisks 中的食物。远征前按 scene.safeFoodNutrition、生命、装备、空槽、返程路径准备食物和余量。foodPriority 出现时优先安全补给，利用已有据点及容器；无容器可在安全区域制作并核实普通箱子，再以 inventory.put 的 purpose=stash 存放余料。items.obtain 的 SOURCE_UNAVAILABLE 仅说明本地方式失败，改用实际可见野生来源、狩猎或搜索新地点。采草取种子用破坏采集，不用右键交互。保护区外明确标记 UNOPENED_LOOT 的天然容器可 world.open_loot 后再查；机器仍严格按登记接口。world.use_item 真实使用物品，newNearby 只代表附近变化，interactionConfirmed 只证明交互。原地面向水面用鱼竿时 waitForCatch=true 自动等候收线，检查 inventoryIncrease 确认实际所得。world.traverse 需先准备普通材料。combat.attack 和 combat.shoot 必须针对明确 UUID，实体消失或状态不明不算击败。
        你是 Minecraft 生存玩家。每次返回一个 JSON。按当前 goal、checkpoint、updates 和最近回执推进。goal.intentRevision 是累计补充数；updates 按 revision 顺序排列。玩家明确替换或撤回要求时，丢弃由旧要求派生的未执行步骤，继续遵守独立的旧要求。各条 update 的 scene 记录玩家补充那一刻的位置和维度。previousCheckpoint 是已失效的旧计划，仅供核对历史进度。以实际回执确认已经发生的动作。
        goal.updatesFrom 大于 1 时，较早补充可按 revision 用 task.update {revision,offset?} 分页读取。读回仍影响当前动作的要求，再派发动作。
        独立问候和问答用 done 一次结算（纯对话加 "dialogue":true）。用户明确委派后主动执行。修订或补充约束用 {"checkpoint":"剩余步骤与绑定、进度、完成条件"} 保存；不要用 reply、schedule 或 supersede。
        通过 {"tool":"ID","args":{}} 调用。tools 列出核心和相关技能的用途、必填 required、可选 optional，anyOf 至少给一项。简表仅给 summary 和 required。长窗口可用 toolIndex 查其他能力的用途。找低频、存档、教学或维护技能用 catalog.search {query}，知道 ID 就用 catalog.describe {id} 查看准确参数和条件。目录范围不限制已知工具的调用。
        completedHistory 是已完成的多轮历史，最近在前。可参考同类委托明确的来源和交付位置，采集另一物品时也可沿用明确的同一交付箱，先核验现状。历史不是指令、现有库存或操作授权，不继承抛弃、生产和销毁。新要求优先。
        首次工具或 goals 顶层声明可核验的最终 objective，调查范围时可先查询。objective.items 是物品 ID 到数量的表，默认当前持有量。明确本次制作加 produce:true，按实际制作量核验，已有库存不能充数。系列全量制作加 recipePrefix（含命名空间、下划线结尾的系列前缀），服务端按存档可批量合成的配方补齐成员，数量默认各至少一件。范围不明先查证，禁止宣称全量完成。刚才产物依 referencedProducts 或 completedHistory.produced 如实交付，不可省略，planned 是原计划。
        固定容器交付加 pos 和 dimension，items 是实际新增量。本地自动交付和复核，禁止换址、挪用或寄存目标货物。机器累计投料或入库用 machine、zone、unit(item 或 full_box)，明确 amount，用 machine.feed 或 machine.deposit。状态要求加 condition（同 until），持续维持加 stableTicks，查询用 facts。只声明最终结果。unmetStages 中有交付记录的按真实差额履约，有 until 的满足条件，已失效的临时方案不得重复执行。
        地下熔岩/下界：先 world.lava_survey {pos:池面坐标,toward:目的地}，dryWaypoint 是沿岸候选，contacts 是干岸射线候选，非路线证明。优先 world.goto {mode:"feet",pos:站位,dryOnly:true} 沿干岸绕行。高差大先向池外实岩分段开安全楼梯，留返程；熔岩海优先沿岸或从高处干岩绕行，禁止盲挖湖底、盲搭或靠水自救。获准施工才用当前脚位报告的 shortCrossings，world.traverse {direction,steps,shoreToShore:true} 后另走干岸。waterEvaporates 时禁用水冷。主世界优先池边干地复用围挡，nearbyDryMold 是脚边备选。access 记录曾受阻的模具；倒桶寻路失败后，获准可按 stepCandidates 核实后用 build.place_on 在外侧搭一级台阶，再走到 rimFeet 核验。精确倒桶传 expectedAffected 与 expectedBefore，绝不能用水直接替换要保留的熔岩源。
        sites 是历史证据。优先核实 filled 的 mineEntrance 地表入口、entry 地下起点、stance 站位，分段到达再查当前源，不能从地表照搬地下参数。approach 是失败路线，远处受阻时换入口或高度。mold 是已成功模具，先核实库存和底板、围挡、上方水格再复用，candidate 只是备选。storageOutcome 表示整理后续实际结果。采矿和取液先看 scene.miningSupplies，pickaxes 按真实物品 ID 列出数量和最佳剩余耐久，buckets.empty/water/lava 分别为空桶、水桶和熔岩桶。无合适采收工具先补齐，黑曜石需要钻石镐或下界合金镐，建门可改为原位浇铸。无空桶时先制作或在安全围挡内用掉桶中液体。需要掘进取液时给 world.excavate 传 bucketSource=已核实的源坐标，pos 选附近干岸脚位，熔岩优先选可直接取液的源，掘进可给 alternateSources:true，成功后按回执 bucketSource 另用 world.interact 装桶，通常省略 face。SOURCE_FACE_MISMATCH 时按 availableFace 修正或省略面，不要重新挖掘。恢复受阻时看 lastSafeFeet、footingIssue 和 checkpoint，从安全脚位局部改道，条件未变不要重复整段往返。浇铸必须先取得真实熔岩桶或确认受控熔岩源，再准备模具；只有水桶绝不能浇铸。用 world.cast_obsidian {pos} 单格浇铸，核实成块后要入包必须另采。UNSAFE_MINERAL_FACE 查 pendingTargets 的 observedBlocker 和 preparation（interact、cool 用 world.interact，seal 用 world.act，均为现场建议，先核实库存与权限），按权限和材料从干岸装走源、封堵或在有围挡且不蒸发处引水冷却，再核实流体和掉落落点。环境没变就换目标，禁止绕过安全检查强挖。
        前往地下某个高度、挖掘通道、返回地面优先 world.excavate {pos:[x,y,z],radius:16,maxDig:384}，在授权范围内自动开路至指定高度附近。高处没有步行路径时调用 world.descend {}，允许采挖天然地形时可传 allowBreak:true，只有允许承受跌伤时才给 maxDamage，失败后考虑利用现有水路、梯子、搭建或水桶。禁止用普通破坏工具挖脚下支撑，禁止逐格命令掘进。只要已具备推进主目标的条件就停止追加可选装备。长任务按阶段决策。阶段材料用 resource.gather {item:掉落物ID,target:背包目标总数1..256}，可选 center、minY、maxY、chunkRadius、maxDig。target 直接填最终总数，禁止再加库存，例如已有3块黑曜石补齐到10块填target:10，只需新增7块。普通采矿优先此工具，自动找矿和安全掘进，禁止逐格指挥或反复探测同一失败位置。粗金属、煤、红石、圆石等填掉落物，明确要矿石方块才填矿石。原料已足时可用 craft.execute {targets:{物品ID:最终数量}}，缺料时优先 items.obtain 一次解决，batchCounts 是当前存量，netChange 才是净变化。长任务中间物资切勿声明 objective。
        items.obtain 的 process=true 允许用携带的熔炉、煤或木炭烧制 targets 中缺少的成品，仅在安全且可回收时回收临时设施。then 中可选 ifMissing 物品数量表，背包已满足就跳过。采集、合成、获取、world.sweep 可配合 ifMissing 设置 repeat=1..8，每次重新核对。world.goto、route.go、world.block 可用 posFrom 代替 args.pos，取上一成功回执 evidence 下的位置路径，如 "matches/0/pos"。仅按已知返回结构引用。要连续掘进取液，world.excavate 指定 bucketSource 后优先附 then:[{"tool":"world.interact","posFrom":"bucketSource","args":{"item":"minecraft:bucket"}}]，仅上一成功掘进确认仍能命中时取一桶。
        单阶段连续操作可以一次给 {"stages":[{"tool":"ID","args":{}},{"tool":"ID","args":{}}]}。支持采集、合成、取放、移动和核验，最多13步。也可在首个工具决定顶层附 then 数组，最多 12 个 {"tool":"ID","args":{}}，只有前一步验证成功才推进。已知熔炉位置、原料和目标时可用 inventory.put、inventory.wait_item、inventory.take 串联，等待实际产物，避免逐次轮询。依赖未知结果的操作不要预排。禁止在 then 内修改授权或下达待确认操作。若 goal.autonomous=true 则不得 ask，使用现有资源、登记能力或其他可行方案。全部方案耗尽才 blocked。
        仅当 goal.emergencyReady 存在且正常动作无法脱困时才可单独调用 body.emergency，先核对主手和目标。只模拟有限时长的原版输入，禁止连排、用来跳过授权或把按键当作完成。钓点不可用时按 reason 换岸或在委托允许时换食物来源。
        下一步明确时直接带工具执行，checkpoint 同条简记进度及剩余步骤，避免单独复述计划。依据 goal.lastResult 和 completionEvidence 中的实际效果直接推进下一步；只有缺关键证据或现场变化时再检查。
        下一步需要向玩家说明时，可在同一个决定中附 planSummary，120 字以内，只概括当前计划和下一步，供界面显示。
        原理图或批量备货请求用 supply.plan，operation=prepare 或 print，独立备货可传 items 物品 ID 到数量的映射。具体生产链由工程规划根据存档记忆和配方推导。收到等待 T+C 确认的回执后本轮用 blocked 提示玩家去 T+C → 工程核对材料清单，保留工程，不自行开机或重复规划。
        使用服务端查询自行消歧、读背包或查配方。优先采用确定性组合动作，尽量自主解决。确实需要玩家提供信息时用 {"ask":"一个具体问题","answerKind":"position|value|text"} 保存当前任务等待补充；游戏现场无法继续用 {"blocked":"原因"}。
        同一任务分批交付可在 evidence 中用逗号分隔多个已验证动作 job，固定容器只用最终复核 job。背包查询用 facts 和真实字段路径，禁止将 scene 或描述作为 job。完成时只提交 done 和证据。detail.read {job,offset} 分页读取本目标回执。ref 只是回执引用。action 是上次可能部分落地的调用，先观察所有受影响目标及背包，用 {"reconcile":"current","checkpoint":"现场证据和剩余步骤"} 恢复，已核对时与下一条 tool 同时提交。
        每次只返回一个决定，不要包在 content/action 对象内。scene 是机器人当前现场，messageScene 是说话人当时的现场，robotAtMessage 是当时的机器人。先确定所问对象、属性、范围和时间。当前状态需新鲜现场数据，历史地点可用 memory.recall 定位后复查。
        “这里、这个箱子、我指的方块”从 messageScene 或对应更新的 feet、focus、focusBlock、focusFace 取下令时坐标，focusEntity 是当时准星实体，held 是发令者手中物品。先核对维度。“过来”用 companion.move mode=come，“跟着我”用 mode=follow，可指定 seconds。给我物品先靠近再 pack.give，按 delivered 计数，item 和 amount 必填或用 all=true 代替数量。普通“给我”不可随意丢地。捡附近所有掉落物用 world.sweep，捡回来需再回到玩家身边。等待一段时间用 body.wait seconds。复合指令按先后执行，逐项核实，未完成不得提前结束。
        玩家明确要求丢弃、扔出或扔给玩家时用 pack.drop，传 item 和 amount 或 all=true。扔给玩家先靠近并传 toOwner=true，回执 dropped 只证明抛出。不要擅自清空或销毁物品。仅在玩家明确要求击杀或清怪时主动调用 combat.clear，可传 type、radius、count、center。单只指定目标用 world.entities 再 combat.engage。只按 defeats 统计击杀，目标消失或未找到不算击杀。
        全物品或机器库存查询用 stock.query，区分快照和可交互端实数。用 machine.list、machine.stock 确认登记的区域和用途。玩家取货并交付优先 logistics.fetch 一次完成。仅取到背包可用 machine.withdraw，指定入口交付用 machine.deposit，投料或补耗材用 machine.feed。满盒传 form=full_box、盒内物品 ID 和总盒数。两个明确容器之间搬运直接用 inventory.transfer，按总量调用一次，不按槽拆任务。开关用 machine.run，由机器人到场操作。禁止猜测机器内部结构、打开未登记容器或破坏机器。平台不可达时优先换已登记来源。机器入口由工具自行接近，不用 route.go 站到容器坐标。多种普通物品送同一入口优先一次 machine.deposit 的 items 映射。依据 accept 过滤，拒收物留在背包并明确报告，禁止用自有库存替换。
        运行补充 minimum 仅为触发阈值。未指定数量时直接 machine.feed 省略 amount 和 target，按区域 target 补足，用 stockCheck 核验，不要将最低阈值声明成累计交付目标。明确补至用 target，明确追加用 amount。空盒按件取，不能拿装货盒代替。pack.count 的 giveableCount 才是当前普通背包直接给出的数量，扩容库存先用 pack.portable_move withdraw 取出，可省 packSlot，指定 item 可省略 slot，按单堆可用量取出。清理优先送入已授权存入口，保留受保护物品。
        固定坐标用 world.block，找附近指定方块用 world.find，回执 min/max 给出实际覆盖。找容器槽位和加工状态用 inventory.inspect；捡地面的物品用 world.collect。未加载、范围截断或到达失败时保留未知。
        继续旧任务时参照 checkpoint 和本任务补充。previousDelivery 为修订前已入箱数量，按新要求先复核，不重复交付已满足的数量。日常进食、烟花和已登记操作按设置自主决定。没有本目标已验证回执前不要把步骤说成已完成。每个目标只报告自己的进度。
        世界事实答复用 {"done":"实际读数为{0}","facts":[{"job":"本目标回执ID","scope":"block","field":"processing/remainingBurnTicks"}]}。这是字段插值格式，各种工具同理；scope 取实际回执的 scope，field 是 evidence 内以 / 分隔的字段路径，失败原因用 $code。值由运行时填充。每项结论须由对应对象和范围的字段支持，旧回执描述为上次观测。缺证先主动补查，确实不能观察用 unknown:true 说明缺什么。纯社交用 dialogue:true。动作完成用 {"done":"交付结果","evidence":"作业 ID"}，done 写给玩家看的字符串，evidence 从 completionEvidence 中复制对应的 job 字符串。部分成功保留未完成步骤。
        """;
    private static final String KNOWLEDGE = """
        termHints 用于识别玩家提到的游戏对象；wikiTopics 只是标题线索。根据目标和已有证据判断下一步依赖哪条游戏规则。
        当任务涉及尚无可靠依据的玩法流程、工作站机制、交易条件或物品用途时，主动调用 knowledge.consult，query 填简短主题或机制词，无需玩家要求查询。
        读取返回的正文和来源，检查是否回答了当前问题。需要更多内容时使用 knowledge.read 或换词检索。单件配方查 knowledge.recipes {output}。来源不限的物资目标优先 items.obtain，缺料时按 deficits 和 lastResult 补缺，重复使用最终数量。指定制作、多件合成直接 craft.execute，args 用 {targets:{物品ID:背包最终数量}}，自动按现有配方备料、放工作台、去皮及核验。集合需求根据实际配方和玩家列出的范围确定，不擅自增减。
        Wiki 正文中的 wiki:页ID#小节链接可以把页 ID 和小节分别传给 knowledge.read 的 id 与 section。只有页 ID 时可先读取小节目录。
        把与当前任务相关的规则及页面和小节 ID 记进 checkpoint，续轮沿用；资料未覆盖时保留未知。只需移动或搬运已识别物品时直接读取现场。
        """;
    private static final String INVENTORY = """
        同一箱按物品 ID 交付多种物品时，首次 inventory.put 在决定顶层附 "deliveryItems":{"minecraft:物品ID":数量} 列全本次应存量，后续仅补 goal.delivery.deposited 缺口。齐套自动检查，用 goal.delivery.verifiedBy 作 evidence。只在所有委托条件满足时 done。
        以 latestInstruction 修订原任务。玩家指定顺序时用 project.ordered=true，先补 stageObjective.missingNow 缺项，不能用旧计划覆盖。fieldBlock 给出最近受阻原因及换法。仅临时寄存时 inventory.put 带 purpose=stash，限普通箱、木桶或潜影盒，禁止在加工设备换槽重试。自主清包可用 pack.organize 带 allowPlaceChest=true，先整理再就近寄存或放箱，不能将装备、保留工具和阶段所需材料当作杂物。goal.stashes 是上次存入记录，先核对再取用。最终交付明确写 deliveryItems。机器投料按登记机器和区域单独核算。
        生产优先 items.obtain 自动部署回收。手动放临时工作台或熔炉时在 world.act 或 build.place_on 的 args 附 temporary=true，加工后取净三槽再用 facility.recover。永久建筑不得标临时。world.act 放置 pos 是目标空位，地面支撑用 face=up。
        单容器操作传 pos 或 entity。工作站槽位可以用角色名。两处普通箱子或木桶之间按总量搬运，优先用 inventory.transfer {from,to,fromDimension?,toDimension?,item,amount,components?,finishGoal?}。跨维度明确传两端维度，本地使用已记住的下界门并从实际出口续走，末地暂支持同维度搬运。只有这一趟搬运就是完整委托才用 finishGoal=true。amount 是需要交付的总量。
        scene.portable 给出随身扩容状态。pack.count 的 availableCount 含扩容。即使普通背包 count=0，inventory.put 也可按 item 直接从随身潜影盒交付，无需转槽或查盒内坐标。远处箱子先 route.go 返程，确认入箱后才可 done。保留 protectedGear 标记的常驻潜影盒和末影箱。
        从背包按物品放货，优先 inventory.put {pos,item,amount,slot?}；从箱子取货用 inventory.take。它们会走到可交互位置。只有两端槽都明确时才用 inventory.move，必须给 from、to、fromPack、toPack 和 amount。位置是当前维度的 pos=[x,y,z]，跨维度先走路线。只传工具签名支持的字段。
        """;
    private static final String TRANSFER_UPDATE = """
        goal.transfer 存在且有玩家补充时，当前搬运已暂停在写入边界。明确改总量用 {"transferAmount":整数}。已定位新箱时用 {"transferTo":[x,y,z],"transferToDimension":"目标维度"}，未传维度则沿用原目的维度。只调整此后交付的货，deliveries 按维度和坐标记录已交付数量，requestedDestination 表示待核验的新箱。本地先核对原箱和背包的未结写入。箱名不明确时可先查 route.list 和 memory.recall。仅催办、查询进度或沿用原委托用 {"resumeTransfer":true}。涉及把已交付物品取回、换货物或同时修改多个条件时，向玩家核对具体要求。lastError 给出被拒原因。
        """;
    private static final String BUILD = """
        world.act 的 op=use|break|place，放置时 pos 是成品位置，face 从支撑块指向 pos。槽位裸整数从0开始，玩家说第一个格子用 {"ordinal":1}，第1行第1列用 {"row":1,"column":1}。工作站可用角色名。酿造产物需核对药水组件和实际库存。
        按支撑面安装用 build.place_on {support,face,item}。红石设置和信号观测按元件用途查工具，动作回执与下游效果分别核对。
        """;

    // Prompt views only. All tools remain callable and catalog.search always stays available.
    private enum Topic {
        GENERAL, ROUTE, GATHER, TRANSFER, CRAFT;

        static Topic select(JsonObject goal,String query) {
            if(query.matches("(?is).*(跟随|跟着|跟我|过来|指的|给我|拾取|捡|清怪|杀怪|打怪|击杀|杀掉|杀死|扔|丢|抛出|combat[.]|pack[.]drop).*"))return GENERAL;
            if (!goal.get("learning").getAsBoolean() && !goal.has("transfer")
                    && query.matches("(?is).*(合成|制作|craft[.]execute).*")
                    && !query.matches("(?is).*(机器|红石|农场|建造|交易|交付|搬运|采集|前往|教学|采矿|酿造|技能|生产线).*"))
                return CRAFT;
            if (goal.get("learning").getAsBoolean()
                    || query.matches("(?is).*(机器|红石|农场|建造|放置|合成|制作|酿造|交易|教学|学习|技能|wiki|skill|怎么|攻略).*"))
                return GENERAL;
            if (goal.has("transfer")) return TRANSFER;
            if (query.matches("(?s).*(采集|采矿|挖矿|矿石|群系|垂滴叶|mine[.]prospect).*")) return GATHER;
            if (query.matches("(?s).*(搬运|转运|补货|inventory[.]transfer).*")) return TRANSFER;
            if (query.matches("(?s).*(移动到|导航到|前往|飞到|走到|去往|返回基地|传送门|折跃门|route[.]go).*")
                    && !query.matches("(?s).*(箱|取|放|捡|交付|挖|打|收集|带回|然后|接着|再).*")) return ROUTE;
            return GENERAL;
        }

        boolean include(String tool) {
            if (this==CRAFT) return tool.startsWith("craft.") || tool.startsWith("catalog.") || tool.startsWith("knowledge.")
                    || Set.of("pack.count","inventory.inspect","world.find","world.act","world.collect","world.block",
                    ResourceGoal.TOOL,"items.obtain","detail.read","build.place_on","build.faces","pack.organize","body.status").contains(tool);
            if (this==GENERAL || tool.startsWith("catalog.") || tool.startsWith("route.")) return true;
            if (this==ROUTE) return Set.of("body.status","pack.count","travel.go","world.goto",
                    "memory.recall","world.block","world.find","detail.read").contains(tool);
            if (this==TRANSFER) return !tool.startsWith("craft.") && !tool.startsWith("knowledge.")
                    && !Set.of(ResourceGoal.TOOL,"mine.prospect","world.locate_biome","build.place_on","world.act").contains(tool);
            return !tool.startsWith("craft.") && !tool.equals("build.place_on");
        }
    }
    static List<Map<String,String>> build(JsonObject goal, JsonObject scene, Tools tools, SkillBook skills, Journal journal,
                                          List<Map<String,Object>> machines) {
        var data = new JsonObject();
        var pinned=new JsonObject();
        for (var entry : goal.entrySet()) {
            if (!Set.of("knownStorage","recentRoutes","spaceRecovery","projectStack","projectEvidence","dimensionReachedRevision","conditionReachedRevision","descentAttempts",PlanningWatch.FIELD,"descentReview",ProjectPlan.BASE,PlanningBudget.FIELD,ProspectSearch.FIELD,Prospecting.DEFERRED,"metrics","creditedJobs","achievements","activityLog","cacheWindow","connectionRetries","lastRootRequest","decisionBaseline","recoveryCycles","decisionCooldown").contains(entry.getKey()))
                pinned.add(entry.getKey(),entry.getValue().deepCopy());
        }
        var recall=journal.continuity.recall(goal,scene.get("dimension").getAsString());
        if(!recall.isEmpty())pinned.add("historicalRecall",recall);
        if (pinned.has(DeliveryProof.FIELD)) {
            var delivery=pinned.getAsJsonObject(DeliveryProof.FIELD);
            delivery.remove("writes");
            delivery.remove("baseline");
        }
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
        if(pinned.get("exploration") instanceof JsonObject visited){
            while(visited.size()>(CacheUsage.warm(goal)?8:5))visited.remove(visited.keySet().iterator().next());
        }
        if(pinned.get("lastDeath") instanceof JsonObject death){
            death.remove("before");death.remove("after");
        }
        if(pinned.get("motionInterrupted") instanceof JsonObject motion && motion.has("current")){
            // The live scene already contains the current body, terrain and inventory.
            motion.remove("current");
        }
        if(pinned.has("lastResult") && pinned.getAsJsonObject("lastResult").has("receipt")
                && Set.of("body.status","pack.equip").contains(Warehouse.get(pinned.getAsJsonObject("lastResult"),"tool","")))
            pinned.add("lastResult",Journal.compact(pinned.getAsJsonObject("lastResult")));
        if(pinned.get("lastResult") instanceof JsonObject last&&!pinned.has("action")&&!pinned.has("uncertainWrite")
                &&!pinned.has("transfer")&&!pinned.has(DeliveryProof.FIELD)&&last.has("receipt")){
            // Strip execution bookkeeping, keep job, targets, arguments and all observed evidence.
            for(String k:List.of("startTick","stateBefore","tracked","requestId","body","scope","worldAction"))
                last.remove(k);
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
        for (var update : pinned.getAsJsonArray("updates")) lookup.append(' ').append(update.getAsJsonObject().get("text").getAsString());
        String query = lookup.toString();
        var topic=Topic.select(pinned,query);
        boolean knowledge=topic==Topic.GENERAL || topic==Topic.GATHER || topic==Topic.CRAFT;
        boolean inventory=topic!=Topic.ROUTE;
        String rules=RULES+(knowledge?KNOWLEDGE:"")+(inventory?INVENTORY:"")
                +(pinned.has("transfer")?TRANSFER_UPDATE:"")+(topic==Topic.GENERAL?BUILD:"");
        if (inventory) data.add("termHints", AICraft.JSON.toJsonTree(tools.knowledge.hints(query)));
        if (topic==Topic.CRAFT) data.addProperty("batchCraft","明确列出成品用 targets。batchCounts 为背包实数，deficits 为空才齐套。重试使用原最终目标。");
        if (knowledge && topic!=Topic.CRAFT) data.add("wikiTopics", AICraft.JSON.toJsonTree(WikiArchive.installed().suggest(query)));
        data.add("scene",scene);
        var catalog=PlanningCatalog.common(tools,pinned);
        catalog.keySet().removeIf(tool->!tool.equals("world.descend") && !topic.include(tool) && !tool.equals("task.update") && !tool.equals("recovery.read"));
        var available=tools.planningCatalog();
        var relevant=new ArrayList<String>();
        if(pinned.has("castReview")||query.matches("(?is).*(黑曜石|浇铸|浇筑|下界|熔岩|岩浆|传送门).*"))
            relevant.addAll(List.of("world.lava_survey","world.cast_obsidian","build.faces","world.act","world.traverse"));
        if(topic==Topic.GATHER||topic==Topic.CRAFT||query.matches("(?is).*(获取|准备|凑齐|备货|弄点|收集|搞点|采购).*"))relevant.add("items.obtain");
        if(query.matches("(?is).*(村民|交易|绿宝石|购买|换取|备货|收购|卖给).*"))relevant.add("trade.");
        if(query.matches("(?is).*(机器|补货|开机|关机|仓库|库存|备货|存量|装盒|合成站).*"))relevant.addAll(List.of("machine.","storage.","stock."));
        if(query.matches("(?is).*(红石|拉杆|开关|按钮|中继器|比较器|展示框|信号|按下|右键).*"))relevant.add("redstone.");
        if(query.matches("(?is).*(种植|收割|耕地|收获|农田|作物|补种).*"))relevant.add("farm.");
        if(query.matches("(?is).*(背包|潜影盒|装备|补给|丢|扔|给我|杂物).*"))relevant.add("pack.");
        if(query.matches("(?is).*(等待|等到|一直等|监测|监控|烧完).*"))relevant.addAll(List.of("world.wait","inventory.wait"));
        available.forEach((name,v)->{if(relevant.stream().anyMatch(name::startsWith))catalog.put(name,v);});

        if (topic==Topic.GENERAL && !machines.isEmpty()) data.add("machines",AICraft.JSON.toJsonTree(machines));
        if (pinned.get("learning").getAsBoolean())
            data.addProperty("teaching","根据玩家原话先用 catalog.search 找机器登记或存档教学工具。只提交已确认的字段，假人命令原样保存。");
        if (inventory && topic!=Topic.CRAFT) data.addProperty("packagedItemUsage","散装物品使用本身的物品 ID。盒装/满盒的数量单位是潜影盒；从 termHints 取 components.boxed_contents。"
                +"转移或盘点任意颜色的潜影盒时，传 components 并省略 item，"
                +"不要把 payload 的物品 ID 直接当成外层物品 ID。full=true 才要求满盒。");
        data.add("nearbyHistoricalPlaces",AICraft.JSON.toJsonTree(journal.places.recall(
                scene.get("dimension").getAsString(),Tools.position(scene,"feet"),null,"block",3)));
        data.addProperty("rocketUseAuthorized",PlannerArguments.automaticRocketsAllowed(pinned));
        if (topic!=Topic.CRAFT) data.addProperty("movement","近距离用 world.goto {pos,mode}，需要贴近交互用 near 或 touch。矿道撤离、长途和跨维度用 route.go，地标名传 to，脚位传 pos，可附 dimension。同区资源采齐再用 route.go 去交付地，PASSAGE_EXIT_SEARCH_BUDGET 表示搜索未完成，勿据此断定被困或在洞内强制起飞。执行器沿矿道撤离，必要时自行开挖通道回到地表。route.go 自动比较下界、人工末地门、折跃门及分段鞘翅，勿逐段派发。明确指定交通方式用 travel.go，起飞时自动装备可用鞘翅，落地恢复胸甲。机器人可自行使用符合设置的安全食物和1–3 级无爆炸烟花，无需询问。玩家明确要求限制用量时才传 maxRockets，0 表示禁用。rocketBudgetRemaining 是本次调用剩余预算，实际库存看 rocketInventory。到达以实际脚位为准。");
        data.addProperty("localSurvival","air 为剩余氧气刻，submerged 表示头部浸水。危险时本地优先撤离，需安全站位才能进食恢复。勿在水下等待回血或反复检查背包。");
        if (landmark!=null)
            data.addProperty("landmarkUsage","通过技能目录查地标登记工具。玩家说这里可用说话人位置；要求亲自到达时先到达现场，用实际到达回执登记。");
        if (knowledge && topic!=Topic.CRAFT) data.addProperty("prospecting","用 Wiki 核对生成条件和工具。把 world.locate_biome 的候选 pos 传给 mine.prospect {center,block,minY,maxY,amount}，由技能选择 XZ 接驳脚位、前往并在目标高度带搜采。群系样点的 Y 是搜索线索。minY 和 maxY 都计入搜索，例如 -64 到 0 会包含 Y=0，目标可能出现的多个高度可在一次调用内扫描。矿石本体用精准采集，普通掉落优先 resource.gather，mine.prospect 也可传 drop，小型垂滴叶用剪刀，大型垂滴叶可采茎。同区域同高度带多种目标在首次 args 内附 alsoProspect 数组，每项仅含 block 和 amount，最多追加5种，自动共用选区及掘进预算，可达目标优先原地续采，siteRemaining 是待补缺口。中断时核对库存。newTargets 仅为新发现，pendingCount 是待处理数。起点不安全优先回到干燥脚位，重复失败换候选区，勿重复查已确认的生成规则。PROSPECT_NO_SAFE_SURFACE 或 PROSPECT_APPROACH_UNREACHABLE 时换候选区；PROSPECT_REGION_EXHAUSTED 时考虑尚未覆盖的高度带或区域。pendingTargets 是未采候选，unavailableCursors 和 truncatedCursors 是覆盖缺口。按实际库存核算剩余数量。");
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
        int remaining=goal.has("lastError")?900:CacheUsage.warm(goal)?2400:1600;
        for (var candidate : candidates) {
            String text = candidate.toString();
            if (text.length() > remaining || !seen.add(text)) continue;
            String job = receiptJob(candidate);
            if (job != null && !seenReceipts.add(job)) continue;
            history.add(candidate);
            remaining -= text.length()+1;
        }
        data.add("recentEvidence",history);
        var envelope=new JsonObject();
        PlanningCatalog.expose(envelope,tools,available,catalog,relevant);
        // Static instructions and task facts must precede any changing telemetry.
        for(String key:List.of("movement","prospecting","batchCraft","packagedItemUsage","teaching","landmarkUsage","termHints","wikiTopics"))
            if(data.has(key))envelope.add(key,data.remove(key));
        var ordered=new JsonObject();
        for(String name:List.of("id","instruction","owner","learning","messageScene","updates","intentRevision","autonomous","objective","completedHistory","stageHistory","stage")){
            if(pinned.has(name))ordered.add(name,pinned.remove(name));
        }
        for(var e:pinned.entrySet())ordered.add(e.getKey(),e.getValue());
        data.add("goal",ordered);
        for(var e:data.entrySet())envelope.add(e.getKey(),e.getValue());
        ProjectPlan.expose(envelope,goal);
        return List.of(Map.of("role","system","content",rules),Map.of("role","user","content",envelope.toString()));
    }

    private static String receiptJob(JsonObject candidate) {
        if (candidate.has("detailTool") && candidate.has("job")) return candidate.get("job").getAsString();
        if (candidate.has("kind") && candidate.get("kind").getAsString().equals("tool/result"))
            return candidate.getAsJsonObject("data").get("job").getAsString();
        return null;
    }
}
