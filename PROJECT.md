# AICraft 开发手册

适用于 5.3.12+26.3。当前重点是单人存档中长期任务的可靠执行、故障恢复和局部回归。接手修补时，从一条可复现的失败开始，沿调用路径定位，保留其他已工作的行为。

[操作与配置](README.md) · [源码定位与修补边界](ARCHITECTURE.md) · [版本与验收记录](DEVLOG.md) · [无模型回归](regression/README.md) · [1.2.0 历史手册](PROJECT-1.2.md)

## 先确认正在查哪个版本

- 运行环境为 Minecraft Java 26.3、Fabric Loader 0.20.1、Fabric API 0.167.0，构建使用 JDK 25。源码版本看 [fabric.mod.json](src/main/resources/fabric.mod.json)。启动日志确定实际加载版本，正在运行时替换 jar 不能证明该次会话已使用新代码。
- 在 aicraft 根目录运行 `git status --short`，区分已有修改、本轮修改和已部署产物。旧设计稿用于追溯背景，现有行为以对应版本的实现和回执为准。

## 用事件还原一次故障

1. 在目标存档的 `aicraft/events.jsonl` 找到第一条异常回执，记录 seq、task、作业 ID、维度、脚位和版本。时间戳含 Z 时按 UTC 读取。跨任务按 seq 看交接，同一任务按 task 看前因后果。
2. 对照 `active-goal-v3.json` 的顶层 id 和 backlog 中每项的 id、state、priority、pauseCode、updates。文件只代表读取时刻，不能重建所有历史状态。
3. 从 `model/request` 经 decision、rejected 或 tool/call 追到 tool/result。比较参数、回执、实际位移、库存和方块变化。只读查询可以成功且没有世界变化。缺少某个事件时先核对采样区间和在途动作。
4. 从 5.3.5 起，查 `task/paused.data.watch` 的 stalled、bonus、supportAt、resumes 和 pauseScene，区分局部成果延期、阶段推进和人工恢复。`local/progress_cooldown` 是任务仍活跃时的一次冷却，不能计作暂停。`task/threat_cleared` 按实际解除威胁暂停的任务分别记录。
5. 将能直接观察的事实、源码允许的解释和待复现的猜测分开。统计暂停期间请求时按任务过滤，并在恢复或切换处切段。单独统计本地防御与水中救援。

## 优先、补充与恢复

| 操作或事件 | 实际含义 | 核查方法 |
|---|---|---|
| goal/promoted | 提高排队任务优先级，切换受动作和防御状态约束 | 查后续 request 和 call 的 task |
| goal/supplemented | 更新指定任务，废止旧规划并保存修订信息 | 对照 updates、intentRevision 和后续调用 |
| task/paused | 当前任务暂停，其他可运行任务仍可能接手 | 查下一条请求和后台条目的 pauseCode |
| /aicraft resume | 有未结束的当前任务时默认针对它，等待答复时会提示问题 | 对照 goal/resumed 的 task |
| /aicraft resume <任务ID> | 指定目标，受在途动作、货物及等待答复等条件限制 | 从任务列表确认 ID，检查恢复后首个请求 |

### 多任务排查示例

长期任务 A 执行期间，玩家提优任务 B 并补充了指令。如果 B 暂停后 A 接手，按任务 ID 核对 B 的修订号、暂停原因及后续恢复事件。A 的检查点不能证明 B 已经恢复。恢复事件没有记录调用参数时，无法仅据该事件判断是否指定了任务 ID。

## 修补与验收

- 先写明失败现场、预期结果和一个应保持原样的相邻场景。优先改负责错误判定的分支。跨模块改动需要能解释其对现场的影响。
- 在项目根目录执行 `./build.ps1` 生成主包和源码归档。需要无模型夹具时执行 `./build.ps1 -Regression`，另行生成回归模组。编译打包和游戏内运行分别记录。
- 在独立存档副本复现。检查首次失败是否消失、重试是否有界、恢复后任务归属是否正确、未决写入是否仍受保护。仅在必要时扩大到长时间自主测试。
- 交接写明版本、场景、关键 seq、变更点、实测结果及未测项。对用户可见的操作变化同步到 README，版本记录写入 DEVLOG。
