# 连续防空线与后方补盲

`plan_air_defense` 在游戏主线程调用 `mcp.defense.AirDefense.plan(JsonValue)`。工具只读当前地图、炮塔和核心库存，始终返回 `dry_run: true`、`queued: 0`。不会施工、扣料或启动运输。

## 选择截线和保护点

先在海陆边界选一条横跨来袭方向的线段。以下示例审计一条斜线，同时检查核心附近设施和一个指定点。

```json
{
  "action": "audit",
  "from_x": 9, "from_y": 18,
  "to_x": 151, "to_y": 38,
  "inner_radius": 40,
  "inner_points": [[148, 119]]
}
```

- 必填 `from_x,from_y,to_x,to_y` 为地图内的整数格坐标，起止点须不同。水面、陆地、建筑和山脊上空都参与计算。截线不依赖敌军出生点和寻路结果。
- `inner_x,inner_y` 成对指定后方圆心，默认取己方 `player.bestCore()` 锚点。`inner_radius` 为 1–80 的整数，默认 40 格。按建筑中心选取圆内己方核心、发电机（`PowerGenerator`）和加工建筑（`Category.crafting`）。预算核心即使在圆外也保留。自动目标超过 128 个时需缩小范围。
- `inner_points` 可额外指定最多 32 个地图内整数坐标对，允许空地和圆外点，完全重合的坐标只计一次。没有核心时仍可审计截线和指定点，自动搜索设施需显式给出圆心。截线方向不决定内侧，范围应由调用方按基地位置选定。
- 将 `action` 改为 `plan`（默认）预览炮位。`max_turrets` 为 1–12 的整数，默认 6。传入布尔值 `dry_run: false` 也只预览。未知字段、重复字段和类型不符的参数会被拒绝。

## 判断断档

`current` 统计现有就绪火力，`potential` 按现有炮台可用弹种的最大理论射程统计。两者都扣除最小射程内圈。先查看 `turrets` 的 `ready_air`、`reason`、`ammo`、`power_pct` 等字段。若只有理论覆盖，优先排查缺弹、缺电、禁用、缺液和热量不足。重新供给后再审计。新炮预览以当前就绪火力为基础，`after_loading` 只叠加计划中炮台按指定弹种装填后的射程。

| 字段 | 含义 |
| --- | --- |
| `samples`、`covered`、`overlap` | 按线段长度向上取整等分，步长至多一格，含两端。依次为样本总数、至少一炮和至少两炮覆盖的样本数。 |
| `from_covering`、`to_covering` | 起点、终点各自的覆盖炮数。 |
| `gaps`、`uncovered_tiles`、`continuous` | 沿起点到终点排列的缺口、缺口总长和截线是否连续覆盖。 |
| `overlap_segments`、`overlap_tiles` | 至少两炮共同覆盖的连续区段及总长。三重覆盖只计一次。 |
| `inner`、`inner_uncovered` | 保护点的中心格坐标、类别和 `covering` 炮数，以及没有火力的点数。 |

区段用 `from`、`to` 和 `length_tiles` 表示。坐标可含小数，表示射程边界或截线端点。按射程圆环与线段的交点计算，忽略不超过 1e-9 格的数值误差。即使 `covered == samples`，格间仍可能存在缺口。验收时应同时检查 `continuous` 和 `inner_uncovered`。保护点只代表其中心，截线之外的绕飞、射程外攻击、敌军无敌期、火力强度和实际命中仍需现场观察。

## 选址、施工和供弹

1. 当前只增设铅弹 `scatter`。每轮比较可补齐的缺口总长，能接上缺口边界的候选额外加一格分值。同分优先保护更多空白目标。没有可改善截线的炮位时才单独补后方。贪心选址可能只完成部分覆盖。
2. 整座炮限于地图规则允许的空旱地，通过原版 `Build.validPlace`。避开出生冲击半径外加一格、本批占地、当前单位队列和既有出料口。按 [地面来路](mechanics/enemy-pathing.md) 留出预测通道及正交邻格。查看 `ground_routes` 的来源截断与停止原因。没有地面来源时继续规划，其他预测错误返回 `ground_routes_unavailable`，包括地图超过 262144 格。预测只反映当前可见路线，建成后应复查地面引导。
3. `budget_with_ammo` 合并建材和首批弹药，按当前建造倍率核算。原版默认每炮需 85 铜、45 铅及首装 7 铅。无限建材仍需首装库存。`stock_limited` 可与部分成功并存。没有库存锁，其他施工和运输可能消耗预算。
4. 只在 `ok` 和 `batch_ready` 均为真时使用蓝图。查看整单校验 `construction`，取 `plans` 和 `allow_merge` 调用 [validate_plan 和 execute_plan](construction.md)。完工后按 `stations` 核对，再把 `supply_items` 数组逐项交给[定点运输](supply.md)预览，确认后逐单改为 `action: "start"`。只预查空载飞行建造单位、允许卸货和共享库存的取货核心，实际收货量须完工后核实。工具不铺供弹线，不持续补弹。
5. 用相同端点和后方参数再次 `audit`。若计划返回 `already_covered`，当前截线和指定目标已覆盖。`insufficient_materials_or_ammo` 表示无法承担一炮和首装，`no_safe_site_with_gain` 表示没有可增加覆盖的合法炮位。施工校验失败时检查 `construction`，调整条件后重新规划。

## 离线回归

在 `RegressionSuite` 重置后运行 `mcp.defense.AirDefenseTest.run()`。164×136 固定图的示例截线穿过深水和石墙。实放 5 座原版炮台时，空仓覆盖为 0，逐炮装铅后为 145/145，其中 3 个样本有交叉火力。后方空白由 4 处降到 0，另以 4097 个位置独立核对实放射程。测试还覆盖两端、反向窄缝、最小射程、三重重叠、缺电、断弹、预算、禁建、冲击区和队列不变性。结果仅对应合成地图的静态射程。
