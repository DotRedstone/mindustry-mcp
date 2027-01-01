# 飞行单位低血撤退

## 配置

`set_auto_retreat` 对应 `AutoRetreat.configure(JsonValue)`。默认关闭，启用时须在游戏内控制存活的飞行单位。每次配置都必须显式传入布尔值 `enabled`。

| 目的 | 参数示例 |
| --- | --- |
| 自动选择维修设施或核心 | `{"enabled":true}` |
| 血量降到 25% 时撤至指定格，达到 75% 时恢复其他自主行为 | `{"enabled":true,"retreat_pct":25,"resume_pct":75,"x":12,"y":18}` |
| 关闭并清空配置 | `{"enabled":false}` |

阈值为百分数，要求 `0 < retreat_pct < resume_pct <= 100`，默认分别为 30 和 80。血量处于两者之间时沿用同一机体此前的撤退状态。省略阈值会恢复默认值，省略坐标会恢复自动选点。`x,y` 必须成对提供，且均为地图可用范围内的整数格坐标。配置成功返回 `ok: true` 和 `auto_retreat`，失败返回 `ok: false` 和 `error`，保留原配置与运行状态。

## 选点和等待

指定格优先于自动选点。自动模式从己方维修设施索引中选择最近的可用 `RepairTurret` 或 `RepairTower`，检查建筑身份、阵营、启用状态和潜在效率，跳过受抑制的维修塔。仅维修建筑的方块不参与。没有合适的维修设施时前往己方核心附近。**核心仅作为避难点，抵达和等待均不会触发恢复。** 维修设施也可能忙碌或中途失效，只有实际血量达到恢复阈值才会正常退出撤退。

撤退期间每 12 次有效更新重新选点，建筑失效或目标越界时立即重选。检查周围 32 格内客户端可见的对空单位与炮塔，按射程、机体半径和两格余量估算最近威胁。目标落在该威胁覆盖范围内时避开目标，机体已处于威胁范围时优先向地图内增大间距的方向短移。此判断不核实弹药、供电或完整航线，无法保证避开多处交叉火力或远程攻击。

`status()` 返回配置、`retreating`、`phase`、`reason`、指定格 `safe_tile`、当前目标 `target_tile` 和建筑标识 `building_id`。缺失的目标字段为 `null`。建筑中心按格表示，偶数尺寸建筑可能带半格。

| 阶段 | 接管 | 原因 |
| --- | --- | --- |
| `off` | 否 | `disabled` |
| `monitoring` | 否 | 已配置、等待有效机体或血量无需撤退 |
| `moving` | 是 | `configured_point`、`repair_facility`、`core_shelter`、`evading` 或 `return_to_map` |
| `waiting` | 是 | 到达目标一格内时保留目标原因。无安全设施或核心时为 `no_safe_site`，无撤离方向时为 `no_escape`，指定点受威胁或失效时为 `point_threatened` 或 `point_outside_map`。重新配置后等待下一次更新时为 `configured` |

## 主控接入顺序

1. 在游戏主线程维护一个无参 `AutoRetreat` 实例。断线、换图调用 `reset()`，同局死亡或重生调用 `respawn()`，后者只清除机体、接管状态和目标。
2. 手动建造、指定移动优先。无手动任务的每个活跃帧先调用 `Position goal = retreat.update(unit)`，再检查 `retreat.retreating()`。手动任务期间状态保留上次决策。
3. 接管期间由主控暂停其他自主行为。非空目标直接使用世界坐标，空目标表示等待。未接管时继续索敌、回收、采矿等流程。模块不控制武器、移动、队列或血量，不发出资源消费请求。原版维修设施按自身规则运行。
4. 在工具分派中调用 `configure`，将 `status()` 的 JSON 对象作为 `get_status.auto_retreat`。离线测试在 `ConveyorRouterTest` 的 `reset()` 后调用 `AutoRetreatTest.run()`。
