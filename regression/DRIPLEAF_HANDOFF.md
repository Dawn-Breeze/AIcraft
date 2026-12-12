# 垂滴叶交付测试交接

从新建的原版生存世界出发，采集小型垂滴叶和大型垂滴叶各 1 个，放进主世界出生点旁的同一个箱子。默认复跑种子 `5788344346391385474`，保持自然怪物生成规则，发放[生存装备 Kit](kits/netherite-survival.json)，给观察者夜视。测试创建独立存档，无需 `wtest`。需要保留同种子和怪物设置，才能对照上一轮的掘进与防御行为。

## 完整任务提示词

```text
从出生点出发，在自然地形分别采集 1 个小型垂滴叶（minecraft:small_dripleaf）和 1 个大型垂滴叶（minecraft:big_dripleaf），带回主世界出生点，放进坐标 {{delivery}} 的同一个箱子。按需查阅内置 Wiki，定位群系并用 mine.prospect 搜采。你可自行选择鞘翅、随身烟花、末影珍珠和补给，无需询问。采齐两种再返程，箱子里每种只放 1 个。其他多捡的物品留在背包里。完成前核对箱内两种的实际数量。
```

原文来自[场景的 `request-one-of-each-dripleaf` 步骤](scenes/live-dripleaf-delivery.json)。回归模组在机器人出生点附近放置空箱，将 `{{delivery}}` 替换为实际 `[x, y, z]`，然后走游戏内 `/aicraft queue` 的真实入口。坐标由每轮现场决定，从归档 `result.json` 的 `spawn-chest-starts-empty` 步骤读取。[坐标替换](java/dev/aicraft/v1/RegressionMod.java#L391) · [任务提交](java/dev/aicraft/v1/LiveFixture.java#L43)

模型每轮的系统规则和用户上下文由 [PlanningContext.java](../src/main/java/dev/aicraft/v1/PlanningContext.java) 生成，常用技能目录由 [PlanningCatalog.java](../src/main/java/dev/aicraft/v1/PlanningCatalog.java) 提供。运行时会随现场、任务进度、回执和 Wiki 提示更新。归档的 `scene.json` 保存任务原文及本轮完整 `starterKit`。`events.jsonl` 保存上下文哈希、模型决策及工具事件，完整的逐轮请求正文由上述代码和当时的运行状态生成。

## 完整 Kit 与发放

运行器使用 [netherite-survival.json](kits/netherite-survival.json) 的全部内容，原文件逐格列出了物品 ID、数量、附魔等级、盒内槽位和常驻绑定。以下槽号从 0 开始。

| 槽位 | 发放内容 |
| --- | --- |
| 背包 `0` | 空，启动时主手留空。 |
| 背包 `1–4` | 下界合金时运镐、精准采集镐、精准采集斧和精准采集铲。四件均有效率 V、耐久 III、经验修补。时运镐为时运 III，另三件为精准采集 I。 |
| 背包 `5–8` | 金胡萝卜 64、烟花 64、末影珍珠 16、工作台 1。 |
| 背包 `9` | 下界合金剑，锋利 V、横扫之刃 III、抢夺 III、耐久 III、经验修补。 |
| 背包 `10–13` | 下界合金头盔、胸甲、护腿、靴子，各有保护 IV、耐久 III、经验修补。头盔额外有水下呼吸 III、水下速掘 I，靴子额外有摔落缓冲 IV、深海探索者 III。 |
| 背包 `14–17` | 鞘翅 1（耐久 III、经验修补），不死图腾 2（各占一格），经验瓶 64。 |
| 背包 `18–20` | 常驻潜影盒 1（内有金胡萝卜 64、烟花 64、末影珍珠 16）、常驻末影箱 1、剪刀 1（效率 V、耐久 III、经验修补）。 |
| 背包 `21–28` | 空潜影盒 8 个。 |
| 末影库存 `0` | 潜影盒 1 个，装烟花 64 和经验瓶 64。 |

总计 10 个潜影盒、192 枚烟花、128 根金胡萝卜、32 颗末影珍珠、128 瓶经验瓶。`run_dripleaf_delivery.ps1` 把 Kit 文件传给 `run_client.py --kit`，启动器把原配置写入本轮场景的 `starterKit`。服务端在任务提交前发放并逐格核对，绑定槽 `18` 和 `19`，启用随身扩容。回归世界启用 `keep_inventory`。四件盔甲与鞘翅按配置先放背包，由机器人的生存逻辑处理穿戴，同时自动补一枚图腾至副手。[配置注入](run_client.py#L74) · [Kit 服务端发放](java/dev/aicraft/v1/RegressionMod.java#L990)

如需单独核验 Kit，用同一份配置跑[无模型 Kit 脚本](run_survival_kit.ps1)。它检查穿戴、图腾、扩容取放、胸甲与鞘翅切换和死亡后的装备保留。已有配套测试包时执行下列命令，需要重新构建时去掉 `-SkipBuild`。

```powershell
.\regression\run_survival_kit.ps1 -Seed 5788344346391385474 -SkipBuild
```

## 运行一次

在 `aicraft` 目录执行。脚本默认使用 `build/libs` 内与源码清单版本匹配的主模组和回归模组。要从当前源码重新打包，加 `-Build`。`-Plan` 会从真实场景和 Kit 文件打印完整任务原文、完整 Kit JSON、版本、模型和种子，预览阶段不启动客户端，也不读取密钥。

```powershell
.\regression\run_dripleaf_delivery.ps1 -Plan
$log = Join-Path $PWD ("build/dripleaf-delivery-{0:yyyyMMdd-HHmmss}.log" -f (Get-Date))
pwsh -NoProfile -File .\regression\run_dripleaf_delivery.ps1 *> $log
$LASTEXITCODE
```

默认使用 OpenCode Go 的 `deepseek-v4.1-flash`、自动思考和 JSON 模式。运行器从仓库父目录的 `key.txt` 读取密钥并传给客户端子进程，密钥值不出现在命令行。密钥文件其余位置用 `-KeyFile` 指定。只提交一次目标，等待脚本退出后读归档，无需轮询日志。一次任务会产生多次模型请求，启动前客户端崩溃可能触发同种子启动重试。任务正式开始后若暂停、请求玩家输入或失败，保留现场并报告。

## 验收与回报

- `result.json` 必须通过 `verify-small-dripleaf` 和 `verify-big-dripleaf`。两项来自同一出生点箱，实际各 1 个，箱内合计 2 件。机器人仍存活且在箱子附近。
- `live-model.json` 应确认原任务终点为 `goal/completed`，且有成功的 `mine.prospect` 和 `inventory.put` 回执。报告模型请求次数，以及提供商返回的输入、输出 token 统计。
- 出现暂停时，按 `events.jsonl` 报告首个阻塞与最后一次中断，注明采到多少、有没有返程和写入箱子。优先对照掘进起点、航段是否落在目标附近、是否因防御打断及能否继续原作业。

正常归档在 `build/regression-results/live-dripleaf-delivery-<运行编号>/`。可从外层日志里的归档路径或本轮时间定位。如果脚本没有生成结果，读它报出的隔离客户端目录 `build/test-client-*` 内的 `logs/latest.log` 和 `client-console-*.log`，确认失败是在启动还是任务执行阶段。保留归档与测试存档，便于复盘地形。

上一轮 3.5.0 同种子实测在第一矿区发现 4 处大型垂滴叶，却因 `EXCAVATION_NEEDS_SAFE_START` 未能开挖。换区飞行落点偏离约 74 格，步行补完后继续。第二矿区已挖 328 个方块，随后因骷髅防御返回 `THREAT_PERSISTS` 暂停，两种叶子均未交付。本轮应记录这些问题是否重现，并以箱内实物和任务完成事件为准。[测试场景](scenes/live-dripleaf-delivery.json)
