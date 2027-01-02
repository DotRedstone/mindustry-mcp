# Mindustry-MCP 维护指南

先运行 `git status --short`，阅读 [README](README.md)。依赖固定为 Mindustry v160.9 和 JDK 17。Java 源码位于 `src/main/java/mcp/`，按[模块导航](docs/architecture.md)选择业务包。编译时递归收集源码。

用户委托角色自主发展、守到指定波次或通关时，先读[整局指挥 Skill](skills/mindustry-commander/SKILL.md)，按用户授权和在线工具能力执行。单项命令、只读观察和研发任务不启动整局指挥。

- `mcp.core` 为 Layer 0 共享底座（`Args`、`GameGuards`、`Plans`、`DrillOre`、`JsonText`），不得依赖其他 `mcp.*` 包。全仓遵循 6 层无环 DAG，由 `ArchitectureTest` 静态校验：任何子包禁止反向引用根包 `mcp`，`mcp.logistics` 不得依赖 `mcp.construction` 或 `mcp.mining`，`mcp.mining` 不得依赖 `mcp.construction`。
- 模块间互调使用强类型 Java 方法、record 或 `Jval`，禁止在业务源码内使用 `JsonReader` 或 `Jval.read` 做 JSON 字符串往返。`JsonReader` 仅用于 `MindustryMcpServer` 协议入口解析请求。
- `MindustryMcpServer` 负责客户端初始化、连接、HTTP 与工具分派。所有读写游戏对象的调用均在游戏主线程执行。在 `ToolCatalog` 或 `AutonomyTools` 中一并注册参数和处理器，由 `ToolRegistry` 生成工具清单与分派表。工具变化同步更新模块导航、README 和回归用例。
- `WorldTools` 负责地图查询，`ProductionTools` 负责配方查询和生产审计。`BuildTools` 处理手工建造与拆除，`ConveyorRouter` 规划线路，统一复用 `PlanSafety`（`BuildSafety` 为薄门面）的占地和物流检查。内部校验优先调用 `BuildTools.previewPlans` / `submitPlans` 与 `ConstructionTask.validatePlans`。预览与失败路径不得改变队列。
- `BotDriver` 负责移动、施工跟随及每帧生命周期入口。`HeadlessStubs` 适配原版无图形运行环境，升级上游时需验证入服和实际建造。
- 测试按业务包放在 `src/test/java/mcp/` 下，统一在 `RegressionSuite` 注册。验证使用 `./scripts/test.sh`（支持按测试名过滤：`./scripts/test.sh ArchitectureTest CoreFoundationTest`）和 `git diff --check`。联机测试使用[独立开发实例](README.md#本地开发和回归测试)，先核对自身角色和地图。不要用生产实例执行开发测试。实建前记录区域，结束后只清理本次测试建筑并复查。开发目录、令牌与个人部署值不得提交。
- `BotDriver` 按 [AutonomyControl 优先级](docs/autonomy-control.md)协调各模式，移动只经 [FlightControl](docs/flight.md) 执行。自动拆除在原版逻辑消费计划前复核，取消时仅撤下本模块持有的对象。单模块变化补充对应测试，任务切换补充 `DriverIntegrationTest`。物流策略及证据边界见[物流指南](docs/logistics.md)。
- `CapacityAnalysis` 提供配方和供需估算，`ProductionPlanner` 生成只读计划，`PlannerSites` 逐台选择矿厂位置，`SiliconGroup` 处理[四台硅厂整组规划](docs/group-planning.md)，`FactoryArray` 单独生成并联加工区，`OreField` 负责整片直采和分线，`DrillPacking` 仅排钻，`OreAudit` 检查已开发矿脉。判矿与钻速由 `mcp.core.DrillOre` 统一提供。`FlowAnalysis` 追踪静态流向。传送带桥寻路与配置校验分别由 `BridgeRoute`、`BuildConfig` 负责。修改规划格式时同步验证批量建造和分段施工。
- `BotDriver.beforeLogic()` 在原版逻辑之前统一复核回收目标并调用 `ConstructionTask.tick()`，`ProductionSampler.tick()` 在逻辑之后采样。换图或断线时由 `BotDriver.reset()` 清空两者。检查工具注册和 HTTP 调用时执行 `./scripts/test-mcp.py`，测试只使用独立的本地实例。
- `CoastSurvey` 提供水域样本，`TurretCoverage` 只读统计炮塔就绪与理论射程。`EnemyRoutes` 预测来路，`RouteDefense` 评估路线覆盖，`GroundDefense` 规划陆路拦截，`CoastalDefense` 通过 `CoastalBattery` 规划岸防。修改寻路时用 `EnemyFlowTest` 对照原版流场。修改射程、供弹或放置逻辑时复核空弹与装弹后的覆盖，避免在查询中改变弹仓顺序。
- `WaveForecast` 只读推算[下一波](docs/wave-forecast.md)，缺少规则时保留未知状态。`GroundFunnel` 在假设墙体上复算[地面路线](docs/ground-funnel.md)，`AirDefense` 检查[连续防空覆盖](docs/air-defense.md)。`MapSurvey` 导出全图情报包并执行 `verify_seals` 封墙 BFS 漏口复核，`BeltedDefense` 生成前线零回流拉链供弹防线与铅带顺挂防空。`PowerLink` 与 `RelayRoute` 负责[电网诊断和补接预览](docs/power-link.md)，实建回归要核实受电端同网且带载供电。
- `mcp.blueprint`（Layer 3）提供 21 套仿真验证的内置蓝图与自定义 Base64 解码、只读预览与自动旋转选址（[blueprint](docs/blueprint.md)）。新增或调整内置蓝图时须同步 `BlueprintTest` 全四向校验与无头仿真。
- `mcp.squad`（Layer 3）封装原版 v8 RTS 单位查询与编队指挥（[squad](docs/squad.md)），修改筛选或协议分派时同步 `SquadTest`。
