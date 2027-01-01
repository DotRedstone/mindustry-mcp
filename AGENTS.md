# Mindustry-MCP 维护指南

先运行 `git status --short`，阅读 [README](README.md)。依赖固定为 Mindustry v160.9 和 JDK 17。Java 源码位于 `src/main/java/mcp/`。

- `MindustryMcpServer` 负责客户端初始化、连接、HTTP 与工具分派。所有读写游戏对象的调用均在游戏主线程执行。工具行为变化时同步更新 `tools/list`、README 和回归用例。
- `WorldTools` 负责地图查询，`ProductionTools` 负责配方、生产审计和钻头布局。`BuildTools` 处理手工建造与拆除，`ConveyorRouter` 规划线路，二者复用 `BuildSafety` 的占地和物流检查。预览与失败路径不得改变队列。
- `BotDriver` 负责移动和施工跟随。`HeadlessStubs` 适配原版无图形运行环境，升级上游时需验证入服和实际建造。
- 验证使用 `./scripts/test.sh` 和 `git diff --check`。联机测试使用[独立开发实例](README.md#本地开发和回归测试)，先核对自身角色和地图。不要用生产实例执行开发测试。实建前记录区域，结束后只清理本次测试建筑并复查。开发目录、令牌与个人部署值不得提交。
- 自主命令参数在 `AutonomyTools` 注册。`BotDriver` 按 [AutonomyControl 优先级](docs/autonomy-control.md)协调各模式，移动只经 [FlightControl](docs/flight.md) 执行。自动拆除在原版逻辑消费计划前复核，取消时仅撤下本模块持有的对象。单模块变化补充对应测试，任务切换补充 `DriverIntegrationTest`。物流策略及证据边界见[物流指南](docs/logistics.md)。
- `CapacityAnalysis` 提供配方和钻速，`ProductionPlanner` 生成只读计划，`OreField` 负责整片直采和分线，`DrillPacking` 仅排钻，`OreAudit` 检查已开发矿脉。三者共用 `DrillOre` 判断主矿种。`FlowAnalysis` 追踪静态流向。传送带桥寻路与配置校验分别由 `BridgeRoute`、`BuildConfig` 负责。修改规划格式时同步验证批量建造和分段施工。
- `ConstructionTask.tick()` 在原版逻辑之前校验任务，`ProductionSampler.tick()` 在逻辑之后采样。换图或断线时由 `BotDriver.reset()` 清空两者。检查工具注册和 HTTP 调用时执行 `./scripts/test-mcp.py`，测试只使用独立的本地实例。
- `CoastSurvey` 提供水域样本，`TurretCoverage` 只读统计炮塔就绪与理论射程。`CoastalDefense` 通过 `CoastalBattery` 规划岸防。修改射程、供弹或放置逻辑时复核空弹与装弹后的覆盖，避免在查询中改变弹仓顺序。
