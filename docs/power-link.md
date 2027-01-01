# 前线电网断点与补接

`plan_power_link` 只读检查两座己方建筑。四个整数坐标必填，可指定建筑占地内任一格。起点选发电机、储能建筑或电力节点，终点建议直接选失电的电炮。结果使用建筑锚点坐标。

```json
{"from_x":2,"from_y":5,"x":20,"y":28}
```

## 先查供电

- `ok` 表示完成查询。`same_graph` 比较原版 `power.graph` 对象，`connected` 还要求沿双向 `power.links` 或原版导电邻接找到通路。`source_isolated`、`target_isolated` 表示仅查到端点自身。`audit.links` 列出现有连接，`audit.issues` 提示悬空坐标、单向记录、异网连线或既有线路穿过绝缘体。绝缘检查用于限制新连线，旧线按当前图和连接记录判定。
- `source`、`target` 分别给出电网编号、节点已用连接数与上限、建筑开关、原始 `status`、电网发电量 `produced`、需求 `needed` 和储电量 `stored`。发电与需求使用原版当前时间步的读数。`supply` 区分无发电且无储能、仅靠储能、发电低于需求和当前发电可覆盖需求。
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

## 范围和限制

按原版激光圆与建筑占地判距。两侧先尝试直接连接，否则用 A* 按新增节点数搜索。规划跳过满载节点，避开两向绝缘射线、不可见格、已占地、当前单位队列预留和出生冲击区（另留一格），用 `Build.validPlace` 校验。不会拆旧线、调度其他单位或锁定其他玩家的计划。

审计最多遍历 4096 座建筑，连接与异常明细各显示前 64 条，分别用 `audit.limited` 和 `audit.truncated` 提示遍历和显示限制。每侧选距另一端最近的 128 座建筑，截取时 `ports_limited` 为 true。搜索预算为 8192 次展开和约 32768 个候选格。只复用端点所在的两个分量，不搜索借道第三个电网的方案。
