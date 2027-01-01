# 单位移动与瞄准

`mcp.autonomy.FlightControl` 只在游戏主线程执行本帧移动，不选目标、不保存策略、不改施工队列。它没有独立的 MCP 工具。上层工具负责 JSON、格坐标校验和世界坐标转换。

## 接入顺序

1. `BotDriver` 先按现有优先级决定移动目的地和停靠半径。指定格坐标乘以 `Vars.tilesize`，施工计划的 `drawx()/drawy()` 和 `Position` 的坐标已是世界单位。
2. 战斗模块先设置鼠标、瞄准、朝向和开火状态。需要边打边退时调用 `FlightControl.move(unit, destX, destY, stopDist, true)`，移动只控制速度。手动移动和施工跟随传 `false`，行进时沿用 `lookAt` 和 `aim`。没有移动目标时调用 `FlightControl.idle(unit)`，速度按原逻辑每次乘 0.8。
3. `move` 只在当前距离不超过 `max(stopDist, 0.01)` 世界单位时清零速度并返回 `true`。只有手动航点到达后由调用方清除目标、更新动作。施工和自动任务仍由各自模块判断完成。目标或距离非有限、半径为负等非法输入返回 `false` 并保留现状。范围外零速单位清零残余速度并返回 `false`。

## 原版步进与验证

用 `javap -classpath "$MINDUSTRY_JAR" -c -p` 核对 v160.9 的 `mindustry.gen.UnitEntity`、`mindustry.gen.MechUnit` 和 `arc.util.Time`。

- `moveAt` 按加速度、目标速度大小和 `Time.delta` 限制速度增量。沿用先写速度、再以同速调用 `moveAt` 的顺序，保留机甲步态。速度上限为 `unit.speed()` 的 90%，玩家飞行换向后再按侧移惩罚限速。
- 本地单位在 `update()` 中按 `vel × Time.delta` 移动，随后处理阻力。驱动在原版逻辑之后运行，当前时标不能预测下一帧。Arc 默认时标上限为 3，因此速度还受 `距离 / max(3, Time.delta)` 限制。此约束针对无外力的原版步进，无法保证碰撞、服务端纠偏或自定义时标下的实际落点。
- 在 `RegressionSuite` 的 `reset()` 后调用 `FlightControlTest.run()`，下一组测试前再次重置。用例覆盖 Alpha 的原版更新、短帧切换长帧、零半径收敛、退射和停靠，以及 Dagger 的地面移动、手工建造队列与非法输入。离线用例不验证联机同步或服务端判定。
