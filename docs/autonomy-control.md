# 自主任务调度

`mcp.autonomy.AutonomyControl` 在游戏主线程使用，每个驱动持有一个无参实例。它只接收候选标志并返回一个 `Mode`，不读取世界、操作队列或启用自主任务。

## 命令与状态

`command(JsonValue args)` 接受仅含可选字符串 `action` 的对象。Java 空引用和 `{}` 等同于 `{"action":"status"}`。非法参数返回 `ok: false` 和 `error`，所有状态保持不变。

| action | 效果 |
| --- | --- |
| `status` | 只读快照 |
| `pause` | 暂停自主任务，保留配置，仍允许建造和指定移动 |
| `resume` | 解除暂停，已停止的任务需重新启用 |
| `stop` | 请求主控清空全部自主任务，保留暂停开关与手动任务 |

成功响应示例

```json
{"ok":true,"autonomy":{"paused":true,"stop_pending":false,"mode":"BUILD","previous_mode":"MINE","switches":2}}
```

`status()` 返回其中的 `autonomy` 对象字符串。`paused()` 立即反映暂停开关。`mode` 是最近一次 `select` 的结果，只有选择发生变化时才更新 `previous_mode` 并递增 `switches`。初始两个模式均为 `IDLE`，计数为零。命令本身不计为模式切换。

## 主控接入顺序

1. 在主线程调用 `command`，随即调用 `consumeStop()`。若返回真，立即停止各自主模块并释放其持有的动作，仅撤销自主模块自己的计划，保留人工建造队列和移动目标。不要为此调用驱动的全局重置。连续未消费的停止请求合并为一次。命令快照中的 `stop_pending` 表示消费前的请求，不能据此确认任务已清空。
2. 每帧根据可执行任务调用一次 `select(building, moving, retreat, combat, duty, supply, salvage, mining)`。按下列顺序取首个满足条件的模式，暂停开关由实例读取。

   `BUILD → MOVE → PAUSED → RETREAT → COMBAT → DUTY → SUPPLY → SALVAGE → MINE → IDLE`

   启用[漏防回援](intercept.md)后，驱动器可在进入选择器前暂停施工，把机体让给撤退或拦截。施工计划与已经消耗的超时预算保留。

   `SUPPLY` 内优先执行定点运输，其次为[循环补弹](rearm.md)。补弹仅在有订单时占用机体，`driver_action` 为 `rearm`。

3. 根据返回值执行相应行为。判断候选时避免提前触发射击、采矿或入队。暂停时由主控释放持续的自主动作并保留配置。手动任务结束后重新选择，暂停仍生效。每帧选择仅比较布尔值与枚举，查询时才序列化状态。
4. 换图或断线时同时重置各模块并调用 `reset()`，清除暂停、待消费请求、模式历史和计数。

离线回归由 `RegressionSuite` 初始化原版环境后调用 `AutonomyControlTest.run()`，覆盖八个候选标志与暂停开关的 512 种组合、手动优先、命令校验和重置。
