# 陆路拦截与核心防线

`plan_ground_defense` 在游戏主线程调用 `mcp.defense.GroundDefense.plan(JsonValue)`。它只读当前地图，始终返回 `dry_run: true`、`queued: 0`。不会下达施工、飞行或装弹命令。

## 审计和预览

先用 `{"action":"audit","radius":40}` 检查核心周边，再选择涵盖受威胁运输线的防区。例如：

```json
{"action":"plan","x":40,"y":40,"radius":32,"max_turrets":3}
```

- `action` 默认 `plan`。可选整数 `x,y` 必须同时给出，默认取 `player.bestCore()` 的锚点。防区是以此为中心、向四边各延伸 `radius` 格的正方形，半径 6–40，默认 32。移动防区仅改变取样与选址范围，`core` 始终标明用于测距和预算的己方核心。
- `max_turrets` 为 1–12 的整数，默认 6。即使额外传入 `dry_run: false` 也只预览。重复字段、未知字段和非布尔的 `dry_run` 会被拒绝。
- `ground_routes` 复用[波次地面流场](mechanics/enemy-pathing.md)，保留各条路线的来源、起止、停止原因和采样截断标志。可见普通陆军和每个出生标记周围的假设起点共同参与，最多 24 条。多核心和随机设施会分流来敌。不可达或未经过防区的路线标为 `zone_visits: 0`，不计入漏防统计。
- `current` 只计现有就绪炮台，`turrets` 列出缺弹、缺电等原因。空仓炮台的理论射程不产生覆盖。`after_loading` 把新炮按指定弹种装弹后叠加到原路径。两阶段均对地统计。
- `routes` 是有效路线数，`uncovered_routes` 是区内全程没有进入任何就绪炮台射程的路线数。`covered / visits` 按途经格次计，重合路线分别累计。`core_covered / core_visits` 统计距核心锚点 12 格内的区段，`transport_covered / transport_visits` 统计距己方物品运输建筑（`Category.distribution`）任一占地格 8 格内的区段。两者可重叠，半径只用于优先级和统计。
- `ground_routes.routes[]` 的各阶段给出区内首次进入射程的格坐标 `first_in_range`、从该路线起点沿路径走过的 `first_distance_tiles`（含区外路程，斜步按 √2）和此格到核心的直线距离 `first_core_distance_tiles`。漏防时三者为 `null`。距离 0 表示起点就在射程内。出生无敌、索敌、视野、射速、弹道、火力和敌方攻击距离都会影响实际交火。

## 施工与首批供弹

1. 规划依次考虑铜弹 `duo`、石墨弹 `hail` 和 `ripple`，按弹种计算最大射程和内圈盲区。整块炮位需在防区和地图限制内的空旱地，避开已排队占地、旧出料口、预测路径及相邻正交格。每格距出生标记须大于冲击半径加一格。每种可负担炮型最多均匀抽取 512 个候选锚点，调用原版 `Build.validPlace`，`sites_sampled` 表示是否抽样。贪心选择先减少完全漏防的路线，再奖励提前入射和覆盖新格次，核心附近额外加 4，运输线附近额外加 3。
2. 查看 `ok` 和 `batch_ready`。成功时 `construction` 是整单施工校验结果，`budget_with_ammo` 合计实际需预留的建材及首批弹药。无限建材仍要求有首批弹药。每炮最多送 8 件，按弹仓容量和倍率下调。`stock_limited` 表示至少一种候选因库存受限，可与部分成功并存。
3. 用 `plans` 和 `allow_merge` 重新调用 [`validate_plan` 和 `execute_plan`](construction.md)。直接转发完整响应会保留预览标志。完工后按 `stations` 核对炮位和弹种，再将顶层 `supply_items` 数组中的对象逐个交给[定点运输](supply.md)，先预览，通过后逐单改为 `action: "start"`，等上一单完成再启动下一单。
4. 再次 `audit`。实心炮台可能改变路线，已有库存也可能被其他任务消耗。供弹只预查可施工的空载飞行载货单位、允许卸货、最近核心可交互且与预算核心共享库存、取送点在地图限制内。联机状态、完工后的实际收货量、飞行途中威胁和超时仍需执行时核实。工具不锁库存，不铺供弹带，不持续补弹，不维修受损线路。

## 无解与验证

无己方核心返回 `no_core`。没有来源、地图过大等沿用来路预测错误。全部不可达或绕开选区时返回 `no_ground_route_in_zone`，应检查起点、阻挡和防区位置。全区已有覆盖时 `plan` 返回 `already_covered`。检查 `cargo_not_empty`、`only_deposit_core`、`no_shared_supply_core` 等运输条件后再试。`insufficient_materials_or_ammo` 表示连一座炮及首批弹药也无法负担。`no_safe_site_with_gain` 仅表示当前预算和抽样范围内未找到安全增益。`construction_validation_failed` 时查看 `construction`，勿提交该蓝图。

固定图回归在 `RegressionSuite` 重置后调用 `mcp.defense.GroundDefenseTest.run()`。在 104×104 石地上，西南出生标记 (16,16) 和核心 (52,52) 之间有阶梯形传送带。仅核心旁旧炮装弹时，四条样本平均走 31.11 格才进入射程。实放一座新双管炮并装铜后重算，平均降至 0 格，运输线附近覆盖由 56/142 提至 142/142，核心附近覆盖 32/32。再加入东北标记并单独布置三座炮，空仓至装弹后完全漏防从 8 条降到 0 条。测试用原版建筑和物品堆叠核对射程，另覆盖无路、空库存、禁建、占地、重炮盲区和整单预览。数据仅描述合成地图上的静态射程。
