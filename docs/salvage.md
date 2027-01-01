# 中立遗迹回收

`salvage_ruins` 默认关闭自动拆除。调用示例按预览、启动、查询和取消排列。

```json
{"x":14,"y":10,"radius":8,"limit":4}
{"action":"start","x":14,"y":10,"radius":8,"limit":4}
{"action":"status"}
{"action":"stop"}
```

## 授权范围

- 省略 `action` 等同于 `preview`。预览只读，`start` 按调用时的地图重新选择一次。两者均要求存活且能建造的飞行单位。运行或暂停期间拒绝再次启动。
- `x,y` 是成对的地图格坐标，默认取单位所在格。`radius` 为格半径，范围 0–128，默认 32。`limit` 范围 1–64，默认 20。数值必须为整数字段。`status` 和 `stop` 只接受 `action`。未知、重复或无效字段返回 `ok:false`，保留当前批次和队列。
- 只选择圆内以中心格定位、可见、可拆、无物品和液体且预计有返还的中立建筑。原版白名单包括铜墙、钛墙、废墙及其大型版本，传送带、钛传送带、交叉器、路由器、机械钻头、气动钻头和石墨压缩机。没有核心或启用无限资源时不选取目标。
- `found` 统计单独评估时符合条件的建筑。按距单位由近到远分配同批共享的核心余量，跳过预计已无收益的目标，直至达到上限。`selected` 列出最终选中的方块和中心格。启动后锁定原建筑对象、ID、方块和坐标，后续失效不补选，同格同种替换也会跳过。

## 收益和状态

`estimated_by_item` 按物品内部名列出预计数量，`estimated_items` 为总件数。每种已解锁材料按原版完工公式对需求量、建造成本倍率和拆除返还倍率的乘积取整，再受该物品的核心剩余容量限制。每个选中目标和整批均提供估算。预览的顶层估算独立于 `salvage` 中保留的启动快照。

查询返回 `ok` 和 `salvage`。暂停、跳过或取消均不改写启动估算。拆除过程中可能分次返还，其他单位也可能同时出入库。`actual_items` 固定为 `null`，实际入库需单独观察核心。

| `salvage` 字段 | 含义 |
| --- | --- |
| `state`、`reason` | 初始 `idle`、运行 `running`、暂停 `paused`、结束 `completed`、手工停止 `stopped` 或失效 `invalidated`。结束原因包括 `no_targets`、`with_skips`、`cancelled`、`unit_dead`、`unit_changed`、`team_changed`、`cannot_build`、`not_playing`。 |
| `active`、`paused`、`pending` | 分别表示有剩余目标、等待恢复、持有本任务的拆除计划。暂停时有剩余目标则仍为活动状态。 |
| `target`、`remaining` | 队首格坐标 `[x,y]` 或 `null`，以及包含队首的剩余数。 |
| `removed`、`skipped`、`cancelled` | 持有计划时观察到目标格建筑消失的数量、跳过数量、停止或失效时放弃的数量。目标消失无法证明由本单位完成。 |
| `skip_reasons`、`last_skipped` | 按原因累计次数和最后跳过的格坐标与原因。常见原因有 `replaced`、`team_changed`、`items_present`、`liquids_present`、`no_refund`、`plan_lost`、`plan_changed`、`timeout`、`partial` 和 `unverified_transition`。 |

## 主线程调度

1. 每帧在原版 `Logic` 消费队列前调用 `validate()`，核对单位、阵营和已入队计划。单个计划超时为 30 秒。连续拆除时要求原版 `ConstructBuild.prevBuild` 仍可追溯到授权对象，来源无法确认时撤回计划。
2. `owns(plan)` 按对象身份区分本任务和手工计划。高优先级操作需要让出队列时调用 `pause()`，只撤下本任务的计划。已半拆的目标记为 `partial` 并跳过。手工计划与已发生的地图变化均保留。
3. 让出期间不调用 `approach(unit)`。恢复时若 `active()` 且单位队列为空，调用 `approach(unit)` 复核队首。距目标较远时返回原建筑，使用其世界坐标移动。足够接近后只入队一个拆除计划。每次调用最多处理一个目标。
4. `stop()` 取消剩余目标并保留统计。原单位死亡或切换后不会跨单位恢复。断线、换图时调用 `reset()` 清空授权、计划引用和统计。取消无法复原建筑或撤销已发往服务端的操作。
