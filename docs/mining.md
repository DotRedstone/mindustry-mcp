# 单位采矿与核心补给

`set_auto_mine` 默认关闭，启用时需要游戏中的飞行采矿单位。下列参数各自构成一次完整调用。

| 参数 | 行为 |
| --- | --- |
| `{"enabled":true}` | 从单位默认矿种中选择可采且核心库存最低的物品。 |
| `{"enabled":true,"item":"copper"}` | 持续采铜，仓满后等待。 |
| `{"enabled":true,"targets":{"copper":800,"lead":400}}` | 按核心目标库存补给，库存下降后自动恢复。 |
| `{"enabled":false}` | 关闭并释放本模块设置的采矿格，保留单位货物。 |

`item` 与 `targets` 互斥。目标表至少一项，键为物品内部名，忽略大小写后不能重复。值为 1 至 2147483647 的整数。启用时，指定矿种必须符合当前单位的采矿等级和采矿类型，且地图索引中有该矿种。参数错误返回 `ok: false`，保留原配置、采矿格和建造队列。

## 选择与交货

空载时按目标值减去最近己方核心库存计算缺口，优先填补可采且有仓位的最大正缺口。初选并列按目标表顺序。每 1.5 秒重新比较，只有其他物品的缺口比当前缺口多出超过半载量时才切换，最小切换阈值为 1。当前矿点失效、仓满或目标达标时立即重选。目标超过核心容量时保留原目标，仓满后等待消耗或扩容。

已有货物时，仅在当前矿点仍可就地采集同种物品、货物尚未覆盖缺口且仓位足够时继续采集。其他情况先尝试整批交货。仅向当前地图中仍有效的己方核心请求卸货，并核对交互权限、距离、实际容量、非建材焚毁规则和整批接收量。请求间隔至少 1 秒，且至少为规则冷却加 200 毫秒。重生和重新配置保留冷却。模块不清空货物，也不直接写核心库存。

原版玩家单位靠近核心时还可能直接交付新采物品。库存、单位货物和矿格均依据客户端快照判断，无法预留仓位或保证请求到达时仍有空间。其他玩家并发入库或同步延迟可能造成超额补给或溢出，最终结果需回读服务端同步的库存。

## 观察状态

`get_status.auto_mine` 与配置成功响应中的 `auto_mine` 使用相同结构。`enabled` 表示配置是否开启，`requested` 为单矿种配置，`targets` 为目标表，`deficits` 为各目标当前非负缺口，无法读取己方核心时为 `null`。缺口不扣除在途货物。`item` 和 `ore_tile` 为当前选中矿种和格坐标，未选中时为 `null`。`deposit_cooldown_ms` 表示下次允许请求卸货前的剩余毫秒数。

| `phase` | 判断依据 |
| --- | --- |
| `off`、`searching`、`approaching_ore`、`mining` | 关闭、等待首次选择、接近矿点、已指定采矿格。 |
| `manual`、`combat`、`salvage`、`respawning` | 暂停期间保留配置。 |
| `targets_met` | 所有目标已达标，等待库存变化。 |
| `waiting_for_core_or_miner` | `reason` 区分 `no_friendly_core`、`unsupported_unit` 和 `not_playing`。 |
| `waiting_for_ore_or_demand` | `no_usable_ore` 表示没有可用候选。接近矿点时连续 5 秒未缩短超过一格的距离，标记 `ore_unreachable` 并暂避该格 15 秒。 |
| `waiting_for_storage` | 空载时缺少可用仓位。载货时 `reason` 区分 `insufficient_space`、`would_incinerate` 和 `deposit_disabled`。 |
| `returning`、`depositing` | 返航或已进入交货范围。`deposit_requested` 仅表示已请求，`deposit_cooldown` 等待冷却，`waiting_for_player_position` 等待玩家位置同步。 |

选矿使用原版分区索引，候选失效时最多补查周边 9×9 格。此范围外的其他矿点可能漏选。仅支持飞行单位，不规划绕障路径。

## 主线程接入与回归

1. `set_auto_mine` 声明必填布尔值 `enabled`、可选字符串 `item` 和可选整数映射 `targets`。沿用 `configure(JsonValue)` 和 `status()` 返回的 JSON 字符串。
2. 换图、断线调用 `reset()`。同局重生调用 `respawn()` 释放旧单位，保留配置。恢复后 `update(Unit)` 也会识别单位更换。用 `enabled()` 判断是否启用。
3. 手动建造、移动、战斗或回收占用单位时调用 `pause(reason)`，本帧跳过采矿。空闲时调用 `update(Unit)`，非空 `Position` 已是世界坐标，无需再次乘格宽。
4. 在 `ConveyorRouterTest` 初始化原版环境并执行 `reset()` 后调用 `MiningTest.run()`。测试用可控时钟和卸货请求记录器验证选择、交货保护和恢复，不连接游戏服。
