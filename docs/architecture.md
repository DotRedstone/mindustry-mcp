# 模块与工具导航

43 个 MCP 工具按主要职责分为十组。点击包名可进入源码目录。在线实例提供的工具和参数以该实例的 `tools/list` 为准。

[整局指挥 Skill](../skills/mindustry-commander/SKILL.md) 在会话中协调各分区的工具。陆防和岸防共用 `forward` 参数语义，默认在调用者选定的防区内优先提前接敌。选区中心、跨区复查和波间扩建由指挥会话决定。

| 分区与 Java 包 | 工具 | 职责与协作边界 |
| --- | --- | --- |
| 运行接入 [`mcp`](../src/main/java/mcp/) | `connect`、`disconnect`、`get_status`、`send_chat` | `MindustryMcpServer` 初始化客户端、提供 HTTP 接口并分派请求。`MatchOutcome` 区分终局快照、结算胜方和本队核心数。根包维护工具注册、无图形适配、JSON 输出和 `BotDriver`。 |
| 地图 [`mcp.world`](../src/main/java/mcp/world/) | `find_ores`、`inspect_region` | `WorldTools` 查询空地矿脉、地形、矿种图例和建筑。`CoastSurvey` 为防御模块提供岸线与水面样本。 |
| 采矿 [`mcp.mining`](../src/main/java/mcp/mining/) | `pack_drills`、`set_auto_mine` | [`DrillPacking`](drill-packing.md) 优先安排双排满钻并检查出口，`OreAudit` 识别扩采机会。两者与生产规划共用 `DrillOre` 判矿和计算钻速。[机体采矿](mining.md)由 `AutoMiner` 按库存缺口执行。 |
| 物流 [`mcp.logistics`](../src/main/java/mcp/logistics/) | `route_conveyor`、`analyze_logistics`、`trace_item_flow`、`supply_items`、`rearm_turrets` | 规划传送带和[桥](bridge-routing.md)，检查[物品流向](flow.md)与串线风险。占地校验复用施工模块。[定点运输](supply.md)和[区域补弹](rearm.md)由机体从核心取货。 |
| 生产 [`mcp.production`](../src/main/java/mcp/production/) | `get_recipes`、`analyze_capacity`、`audit_production`、`sample_production`、`plan_production`、`plan_factory_array` | 查询配方和基础造价、核对发电输入、[估算产能](capacity.md)、审计和[采样](sampling.md)。`ProductionPlanner` 生成[产线蓝图](planner.md)，`PlannerSites` 负责[矿厂分区](factory-layout.md)，[`SiliconGroup`](group-planning.md) 为四台满载硅厂预留进出料通道，`OreField` 负责整片直采。`FactoryArray` 单独规划[并联加工区](factory-array.md)。 |
| 施工 [`mcp.construction`](../src/main/java/mcp/construction/) | `queue_build`、`batch_build`、`queue_deconstruct`、`validate_plan`、`execute_plan`、`inspect_task`、`resume_task`、`cancel_task`、`salvage_ruins`、`plan_repairs` | `BuildTools` 校验[配置](build-config.md)、占地和队列。`ConstructionTask` 负责[分批执行、换机续建和验收](construction.md)。[战损抢修](repair.md)生成重建清单。`AutoSalvage` 单独复核[拆除目标](salvage.md)。 |
| 电力 [`mcp.power`](../src/main/java/mcp/power/) | `audit_power`、`plan_power_link` | `PowerAudit` 按网统计失电负载，与状态和补接工具共用 `PowerReading`。`PowerLink` 核实电网、通路和受电状态，`RelayRoute` 生成[中继补接预览](power-link.md)。 |
| 防御 [`mcp.defense`](../src/main/java/mcp/defense/) | `predict_enemy_routes`、`plan_coastal_defense`、`plan_ground_defense`、`plan_ground_funnel`、`plan_air_defense` | 基于当前地图[预测地面和海军路线](mechanics/enemy-pathing.md)，结合现有炮台就绪状态预览[陆路防线与断电补炮](ground-defense.md)与[岸防阵地](coastal-defense.md)，核对[侧路封堵](ground-funnel.md)和[防空线](air-defense.md)。施工和装弹分别交给施工、物流模块。 |
| 战斗 [`mcp.combat`](../src/main/java/mcp/combat/) | `get_enemies`、`set_auto_target` | 查询可见敌情，按同步规则[预估下一波](wave-forecast.md)，控制机体[瞄准、开火和追击](combat-tactics.md)。普通追击受驻守范围限制。[漏防回援](intercept.md)可跨守点保护核心或指定地点。 |
| 机体调度 [`mcp.autonomy`](../src/main/java/mcp/autonomy/) | `move_to`、`control_autonomy`、`set_guard`、`set_patrol`、`set_auto_retreat` | `AutonomyControl` 决定[任务优先级](autonomy-control.md)。[驻守巡逻](guard-patrol.md)和[撤退](retreat.md)提供目的地，`FlightControl` 统一执行飞行。 |

## 读写顺序

1. HTTP 接口将涉及游戏对象的调用交给游戏主线程。只读规划返回预览，施工前先校验 `plans` 和 `allow_merge`。单独调用传送带寻路时用 `dry_run: true` 预览。
2. 每帧在原版 `Logic` 前复核回收目标和施工批次。逻辑与网络更新后，`BotDriver` 采集生产状态、选择任务并驱动机体。换图或断线时清理任务与采样状态。
3. 入队后查询施工进度，完工后回读现场。核实产量要看收料端，核实防线要在装弹后复查射程。静态路线不预测实际命中。

## 能力边界与扩展

现有工具能读取电网概况、估算用电、跟踪物品和执行单次补给及区域炮台循环补弹。自动铺设电网、全基地物品调拨、液体管网规划、建筑自动维修和军团编队指挥尚未实现。

新增行为放入对应包。在 [ToolCatalog](../src/main/java/mcp/ToolCatalog.java) 或 [AutonomyTools](../src/main/java/mcp/AutonomyTools.java) 中一起登记工具名、参数和处理器。[ToolRegistry](../src/main/java/mcp/ToolRegistry.java) 在启动时检查重名并生成清单与分派表。跨模块施工沿用统一校验，自主动作接入驱动器并测试抢占与重置。同步更新本表和专题文档，按 [README](../README.md#本地开发和回归测试) 运行固定地图与 HTTP 回归。
