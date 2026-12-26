# AICraft 维护与修补指南

适用 5.3.3+26.3 工作区，2026-12-22 核对。先按 [开发手册](PROJECT.md) 还原故障，再查下表对应分支。早期技术选型及重建方案保存在 [1.2.0 架构归档](ARCHITECTURE-1.2.md)。

## 运行边界

Fabric 内置服务端持有世界和机器人身体。模型在游戏线程外提出计划，服务端在游戏刻内验证和执行动作，并依据实际结果结算。模型请求暂停、指定任务暂停、队列暂停和身体保命各有自己的条件。定位故障时先判断哪一层仍在运行。

## 按症状查源码

以下类均位于 [dev/aicraft/v1](src/main/java/dev/aicraft/v1)。

| 症状 | 首先检查 | 判定依据 |
|---|---|---|
| 提优后仍执行其他任务 | Partner.promoteTask、GoalLedger.promote / activate / nextTask | 当前任务是否已有优先权，是否在执行动作、防御或持货，目标是否可选 |
| 暂停后切回旧任务 | Partner.pause / resume、GoalLedger.activate | 按 task 分开观察。普通自动选择会跳过 paused，指定 ID 时另走匹配分支 |
| 补充后沿用旧意图 | GoalLedger.supplement、ProjectPlan、PlanningContext | 比较修订、旧检查点、实际模型输入和下一条工具调用，保留已发生的交付证据 |
| 无进展循环 | PlanningWatch.resume / progress、TaskActivity、GoalScheduler | 分清付费请求、重复提案、动作效果和阶段推进。恢复保留近期落点。已知区域的局部成果只获得有限延期，检查 planningWatch 的 bonus、supportAt、supportTool 和 recoveryUsed。阶段推进时清除延期 |
| 已到水面却反复下沉 | LocalSurvival.rescueTick、WaterWork.danger、Partner.survivalEvent | 对照氧气、眼部浸水、dry、脚位和 swimFailures 清零时机。一次启动可能附带一次上岸重试 |
| 重生后下不来 | RespawnDescent.candidates / walk、Navigation、ControlledDescent | 分开核对自动步行和受控下降。候选多但搜索节点极少时检查起点与邻接过滤 |
| 钓鱼失败 | FishingTrip.scan / tick、Adventure.Use | 检查岸边可站立性、干燥、视线、水域和风险。区分候选耗尽、累计失误、实际抛竿和收获入包 |
| 挖掘缓慢或无产出 | BreakWork、SafeExcavation、MiningFeedback、RobotBody | 区分开路与目标采掘，记录工具是否适合掉落、耐久、耗时和库存增量 |

## 改动边界

- **调度**　优先级影响可运行任务的选择。改变“高优先级任务暂停后其他任务能否继续”会改变整个队列的行为。仅修复提示或恢复入口时，保留显式暂停、等待答复、取消及在途动作的保护。
- **生存**　身体处于危险中时保留本地救援。分别验证氧气恢复、稳定浅水站立、到达干地。退避期间仍需处理再次缺氧。
- **导航**　路径搜索、站位安全和操作可达性分开核查。保持保护区、破坏授权、伤害预算和世界加载边界。先定位拒绝原因，再调整对应条件。
- **结算**　模型提案、工具执行和验收分别记录。恢复和重试沿用已有回执，避免重复交付或重复计入里程碑。保留未确认写入及持货任务的现场信息。

## 建议回归场景

下表是验收设计，未声称已在游戏中通过。

| 场景 | 检查点 |
|---|---|
| A 执行时提优 B，补充 B 后触发 NO_PROGRESS | 补充只归 B，A 接手时 B 仍保存暂停原因。分别测试默认恢复和指定 B，核对请求归属 |
| B 持货或有待复核动作时请求切换 | 不丢失持货信息，不绕过动作结算，不重复写入 |
| 深水竖井反复换气，另设有出口的浅水对照 | 记录每次救援及失败累计，验证无出口时仍能呼吸、有出口时可稳定停留 |
| 树冠和普通石台分别设置可达和不可达落点 | 记录支撑、候选数、搜索节点、首步与位移，检查零伤害和禁止破坏两种约束 |
| 有效河岸、遮挡岸边、无干燥岸边各测一次 | 比较候选淘汰、导航、抛竿和背包增量，避免把选点失败误归为钓鱼超时 |
