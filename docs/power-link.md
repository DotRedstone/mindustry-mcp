# 前线电网断点与补接

## 按分网查失电

`audit_power` 在对局中只读检查可见、已建成的己方联网建筑。参数均可省略。`limit` 限制返回的分网数（1–32，默认 12），`load_limit` 限制每网的异常负载明细数（1–8，默认 4）。

```json
{"limit":8,"load_limit":3}
```

先看全队的 `grids`、`deficit_grids`（当前需求超过发电的分网数）和 `critical_affected`（供电不足的关键负载数）。各网不能互相抵扣缺口。即使全队发电有余，独立电炮也可能失电。`networks` 优先列出关键负载异常的分网，其次是其他断供、低供电和发电不足的分网。`truncated` 表示有分网或负载明细未显示，计数和全队速率仍覆盖全部受查建筑。

| 分网字段 | 含义 |
| --- | --- |
| `graph_id`、`anchor`、`members` | 按当前原版电网对象分组。代表坐标优先选发电端、节点、电池，其次选其他建筑。重连后编号可能变化，复查用坐标。 |
| `isolated`、`nodes_only` | 前者表示仅一座受查建筑，后者表示无发电端、电池和普通用电端。分网审计不逐段验证物理通路。 |
| `generators`、`batteries`、`consumers` | 各类建筑数量，包含停机建筑。冲击反应堆兼具发电和用电角色。 |
| `produced_per_sec`、`needed_per_sec`、`deficit_per_sec` | 当前发电、当前请求和储能补偿前的正缺口。全队速率按合计取整。 |
| `stored`、`capacity` | 已启用电池的存量和总容量，单位为电量。电池可能补足发电缺口，需另查末端。 |
| `unpowered`、`low_supply`、`requesting_affected` | 启用的普通用电端中，供电比例为零、介于零和 0.999 之间的数量，以及这两类中当前请求大于零的数量。节点和储能比例不作负载判断。 |
| `critical_affected`、`affected_loads`、`loads_truncated` | 关键负载异常数、异常建筑坐标及明细截断标志。以原版 `turret`、`defense`、`effect` 分类作为关键负载，优先展示。待机端也可能显示失电，`requesting: false` 表示当前没有带载请求。 |

每游戏秒按 60 tick 换算。v160.9 的 `PowerGraph.getPowerProduced()` 和 `getPowerNeeded()` 已乘各建筑的 `Building.delta()`，即 `Time.delta × timeScale()`。速率直接累加 `getPowerProduction()` 和受 `shouldConsumePower` 控制的 `requestedPower(b)`，各乘 `60 × timeScale()`。零帧长也可读取当前状态对应的速率。它们不表示装机上限、实时时钟秒内累计交付量或持续供电保证。查询不会主动刷新配电，刚断线时末端 `status` 可能滞后。

## 选择补接端点

`plan_power_link` 只读检查两座己方建筑。四个整数坐标必填，可指定建筑占地内任一格。起点选发电机、储能建筑或电力节点，终点建议直接选失电的电炮。结果使用建筑锚点坐标。

```json
{"from_x":2,"from_y":5,"x":20,"y":28}
```

## 先查供电

- `ok` 表示完成查询。`same_graph` 比较原版 `power.graph` 对象，`connected` 还要求沿双向 `power.links` 或原版导电邻接找到通路。`source_isolated`、`target_isolated` 表示仅查到端点自身。`audit.links` 列出现有连接，`audit.issues` 提示悬空坐标、单向记录、异网连线或既有线路穿过绝缘体。绝缘检查用于限制新连线，旧线按当前图和连接记录判定。
- `source`、`target` 分别给出电网编号、节点已用连接数与上限、建筑开关、原始 `status` 和分网供需。`produced`、`needed` 保留原版当前时间步的电量。每秒速率和储能字段与[分网审计](#按分网查失电)同义。`supply` 按速率和存量区分无发电且无储能、仅有储能可用、发电低于需求和当前发电可覆盖需求。
- 对普通用电端，`delivery` 按 `power.status` 给出 `unpowered`、`low_supply` 或 `full`。纯节点和缓冲储能建筑为 `not_measured`。同网时优先按 `diagnosis` 排查发电、储能和负载，不增加中继。`unverified_path` 表示图相同但通路未核实，应复查同步状态和异常连接。

## 异网时补接

`disconnected` 或 `isolated_target` 时，`gap` 给出两侧候选建筑中中心距离最近的一对、距离（格）及直接连接的障碍。它是当前可疑断口，无法据此还原被毁建筑的位置。实际补接端点以 `steps` 为准。已有电网可能还有更合适的接入点。

| `repair` | 处理 |
| --- | --- |
| `manual_link` | 现有节点可手连，核实仍未接通后按 `steps` 操作。重复切换已连接的节点会断线。 |
| `build_then_verify` | 将非空 `plans` 交给 `validate_plan`，核实库存、施工能力与区域后再用 `execute_plan`。 |
| `verify_network`、`reserved_network` | 连接记录异常、遍历受限或参与电网的建筑有排队计划。状态稳定后重查。 |
| `no_source_site`、`no_target_site`、`no_route`、`search_limit` | 检查节点容量、绝缘阻挡和 `rejected_sites` 的选址排除计数，必要时改用较近的接入点。 |

`dry_run` 恒为 true，`queued` 恒为 0。`validation` 为现有批量建造预检，`batch_ready` 只表示当前蓝图、施工单位和库存满足预检。蓝图仅包含 `power-node`，不含电网配置。逐段检查 `verify_after_build` 的自动连接；仅靠远端大节点射程覆盖的段标为 `manual_link`。自动选点、其他电网占用连接槽和施工顺序都可能改变实际连线。完工后用原参数复查 `connected`、末端 `delivery`、`enabled` 和带载供需，另查炮台射程、弹药或冷却条件。

## 冗余双链路与多目标

`plan_power_link` 可选传入两个扩展字段（省略时保持原行为）：

- `redundant: true`：
  - 未连通时先规划主中继路径，再排除主路径及其邻格（无解时退化为仅排除主路径本身）规划点不相交备份路径，合并输出 `plans`、`primary_nodes`、`backup_nodes`、`backup_found` 和 `redundant_ok`。
  - 已连通时对连通分量做割点检测，输出 `single_points_of_failure`；发现单点故障时尝试规划绕过首个割点的冗余旁路（`repair: "build_redundant_bypass"` 或 `"manual_link"`）。
- `targets: [{x, y}, ...]`（1–8 项）：与主终点合并去重后依次规划，复用已规划节点避免重复占位，返回 `target_results` 与合并预检结果。

## 范围和限制

按原版激光圆与建筑占地判距。两侧先尝试直接连接，否则用 A* 按新增节点数搜索。规划跳过满载节点，避开两向绝缘射线、不可见格、已占地、当前单位队列预留和出生冲击区（另留一格），用 `Build.validPlace` 校验。不会拆旧线、调度其他单位或锁定其他玩家的计划。

审计最多遍历 4096 座建筑，连接与异常明细各显示前 64 条，分别用 `audit.limited` 和 `audit.truncated` 提示遍历和显示限制。每侧选距另一端最近的 128 座建筑，截取时 `ports_limited` 为 true。搜索预算为 8192 次展开和约 32768 个候选格。只复用端点所在的两个分量，不搜索借道第三个电网的方案。
