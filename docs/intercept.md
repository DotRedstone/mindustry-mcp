# 机体漏防拦截

入局并取得存活机体后，调用一次 `set_auto_target` 即可持续保护己方所有核心。默认保护半径为 32 格。客户端每帧调度，无需按波次重新下令。

```json
{"enabled":true,"intercept":true,"fire":true}
```

若只需守护后方物流区，可改用一个固定格坐标。以下命令会替换核心保护设置。

```json
{"enabled":true,"intercept":true,"fire":true,"x":24,"y":16,"protect_radius":18}
```

- `intercept:true` 授权飞行回援和临时中断施工，只有 `fire:true` 才授权开火。省略开火许可仍会接敌，敌人留在圈内时可能长期占用机体。
- `protect_radius` 允许 1–128 格。固定点的 `x,y` 必须成对提供，且为可玩区域内的整数。省略坐标时随己方核心增减更新保护圈。没有核心时等待。
- `standoff` 为期望射距占武器射程的比例，默认 0.8，范围 0.25–0.95。拦截期间忽略 `chase`、`chase_radius` 和驻守、巡逻边界，只对保护圈内的单位接敌。
- 每次成功调用替换整组配置。传 `{"enabled":true,"fire":true}` 改回[普通索敌](combat-tactics.md)，传 `{"enabled":false}` 关闭。配置错误保留原设置。

## 选敌与任务切换

每 8 次有效更新扫描保护圈，只考虑客户端可见、可命中且机体有适用可控武器的敌方单位。优先选择已可向圈心发动对地攻击的单位，其次为其他对地攻击单位、仅能对空的单位、无攻击能力的单位。同档比较当前距离及未来 12 刻内的预计最近距离。机体附近的圈外敌军和敌方建筑不会触发回援。

飞行机体可从圈外接近，建议落点受保护圈限制。地面机体只在原地射程内响应。按目标空地类型选取适用武器，以其射程判断能否开火，并按武器设置进行弹道预判。每帧复核敌我关系、视野、射程与保护边界。目标死亡、消失或越界时立即重扫，清场后停火并恢复当前可执行的任务。

[常规调度](autonomy-control.md)中，指定移动、暂停均阻止拦截。开启拦截后，已配置的[低血撤退](retreat.md)优先于拦截和施工，恢复后重新选敌。暂停自主行为会释放机体并允许施工，`control_autonomy` 的 `stop` 清空自主设置。同局重生保留保护圈设置，旧机体的施工任务不会转移。换图、换队、断线清空配置。

## 施工与状态

v160.9 的 `InputHandler.canShoot()` 在 `activelyBuilding()` 时拒绝开火。回援时同时关闭本机的 `Unit.updateBuilding` 和 `NetClient` 快照使用的 `control.input.isBuilding`，退出时恢复原值。保留手工队列和分批计划对象，原版仍会校验并移除已完成的计划。暂停期间换过建筑的手工拆除计划在恢复前撤下。自动回收沿用原有的暂停与复核机制。

`inspect_task` 的 `state` 保持 `running`，`construction_paused:true` 表示施工暂停。进度超时、重试和配置同步计时扣除暂停时长，恢复前仍需通过原有校验。可用 `cancel_task` 单独取消分批任务。

`get_status` 可选查看以下状态。

| 字段 | 说明 |
| --- | --- |
| `autonomy.mode`、`driver_action` | 拦截期间为 `COMBAT`，动作是 `intercepting` 或 `intercept_firing` |
| `auto_target.intercept`、`fire` | 回援与开火授权 |
| `auto_target.protect`、`protect_tile`、`protect_radius` | `cores` 或 `point`，固定格及半径 |
| `auto_target.engaged_center_tile`、`target` | 当前交战的圈心和可见敌人 |
| `auto_target.engagement_range_tiles`、`in_range`、`shooting` | 适用武器射程、是否进入射程、是否请求开火 |
| `auto_target.construction_paused` | 机体施工开关是否由回援或撤退临时关闭，即使当前队列为空也可为真 |

## 验证边界

`./scripts/test.sh` 中的 `InterceptTest` 使用固定地图和脚本控制的敌军，推进原版单位、武器、弹丸、碰撞及施工逻辑，记录从敌军出现到发现、首发、首次伤害、首次击毁和清场的刻数，并核对核心存活和续建结果。`shooting` 只表示请求。联机同步延迟、实际波次、障碍物、单位特殊武器及来不及返航的情况仍会影响结果。
