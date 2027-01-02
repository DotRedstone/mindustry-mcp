# 模块与工具导航

50 个 MCP 工具按主要职责分为十二组，底层由 `mcp.core` 支撑。点击包名可进入源码目录。在线实例提供的工具和参数以该实例的 `tools/list` 为准。

[整局指挥 Skill](../skills/mindustry-commander/SKILL.md) 在会话中协调各分区的工具。陆防和岸防共用 `forward` 参数语义，默认在调用者选定的防区内优先提前接敌。选区中心、跨区复查和波间扩建由指挥会话决定。

| 分区与 Java 包 | 工具 | 职责与协作边界 |
| --- | --- | --- |
| 共享底座 [`mcp.core`](../src/main/java/mcp/core/) | 无直接工具 | Layer 0。提供 `Args` 严格参数校验、`GameGuards` 对局与载具守卫、`BaselineGhosts` 开局历史幽灵基线、`Plans` 占位与 `Jval` 工具、`DrillOre` 判矿钻速和 `JsonText` 转义。不依赖任何其他 `mcp.*` 包。 |
| 运行接入 [`mcp`](../src/main/java/mcp/) | `connect`、`disconnect`、`get_status`、`send_chat` | Layer 5。`MindustryMcpServer` 初始化客户端、提供 HTTP 接口（限 2 MiB 请求体、常量时间 Bearer 校验、JSON-RPC 参数与超时取消保护）并分派请求。`MatchOutcome` 区分终局快照、结算胜方和本队核心数。根包维护工具注册、无图形适配和 `BotDriver`。 |
| 地图 [`mcp.world`](../src/main/java/mcp/world/) | `find_ores`、`inspect_region` | `WorldTools` 查询空地矿脉、地形、矿种图例和建筑。`CoastSurvey` 为防御模块提供岸线与水面样本。 |
| 采矿 [`mcp.mining`](../src/main/java/mcp/mining/) | `pack_drills`、`set_auto_mine` | [`DrillPacking`](drill-packing.md) 优先安排双排满钻并检查出口，`OreAudit` 识别扩采机会。判矿与钻速复用 `mcp.core.DrillOre`。[机体采矿](mining.md)由 `AutoMiner` 按库存缺口执行。 |
| 物流 [`mcp.logistics`](../src/main/java/mcp/logistics/) | `route_conveyor`、`route_conduit`、`analyze_logistics`、`trace_item_flow`、`supply_items`、`rearm_turrets` | Layer 1。规划传送带、[液体导管](conduit-routing.md)和[桥](bridge-routing.md)，`PlanSafety` 与 `BeltIsolation` 统一执行占地、合流与串料检查，检查[物品流向](flow.md)。[定点运输](supply.md)和[区域补弹](rearm.md)通过强类型状态接口协作。 |
| 生产 [`mcp.production`](../src/main/java/mcp/production/) | `get_recipes`、`analyze_capacity`、`audit_production`、`sample_production`、`plan_production`、`plan_factory_array` | 查询配方和基础造价、核对发电输入、[估算产能](capacity.md)、审计和[采样](sampling.md)。`ProductionPlanner` 生成[产线蓝图](planner.md)，`PlannerSites` 负责[矿厂分区](factory-layout.md)，[`SiliconGroup`](group-planning.md) 为四台满载硅厂预留进出料通道，`OreField` 负责整片直采。`FactoryArray` 单独规划[并联加工区](factory-array.md)。 |
| 施工 [`mcp.construction`](../src/main/java/mcp/construction/) | `queue_build`、`batch_build`、`queue_deconstruct`、`configure_block`、`validate_plan`、`execute_plan`、`inspect_task`、`resume_task`、`cancel_task`、`salvage_ruins`、`plan_repairs` | `BuildSafety` 为薄门面，委托给 `Plans` 与 `PlanSafety`。`BuildTools.previewPlans/submitPlans` 和 `ConstructionTask.validatePlans` 提供强类型内部校验。`BlockConfigTools` 配置已建成建筑（含电杆手连、兵厂选兵、筛选、开关与受控处理器模板）。`LogicTemplateConfig` 提供两套仿真验证的参数化 `mlog` 模板。`ConstructionTask` 负责[分批执行、FIFO 队列续排、换机续建和验收](construction.md)；5 大算法规划工具（`plan_repairs`、`plan_production`、`plan_belted_defense`、`blueprint`、`plan_power_link`）均支持 `execute=true` 直连入队。 [战损抢修](repair.md)生成重建清单与 `hazards` 体检。`AutoSalvage` 单独复核[拆除目标](salvage.md)。 |
| 电力 [`mcp.power`](../src/main/java/mcp/power/) | `audit_power`、`plan_power_link` | `PowerAudit` 按网统计失电负载，与状态和补接工具共用 `PowerReading`。`PowerLink` 核实电网、通路和受电状态，支持冗余双链路割点旁路与多目标供电，`RelayRoute` 生成[中继补接预览](power-link.md)。 |
| 蓝图 [`mcp.blueprint`](../src/main/java/mcp/blueprint/) | `blueprint` | 内置 21 套仿真验证的赛普罗蓝图（产线/发电/造兵/实弹防线）与自定义 Base64 解码，支持[目录筛选、只读预览与自动旋转选址](blueprint.md)；`BlueprintFuelSupply` 为 `steam_coal_*` 自动挑选安全近煤浅水并附带隔离煤钻与跨障煤带。施工交给 `mcp.construction`。 |
| 军团 [`mcp.squad`](../src/main/java/mcp/squad/) | `list_units`、`command_units` | 基于原版 v8 RTS 协议查询单位与兵厂状态，执行编队移动/集火、切换单位命令/姿态与兵厂集结点（[squad](squad.md)）。 |
| 防御 [`mcp.defense`](../src/main/java/mcp/defense/) | `survey_map`、`plan_belted_defense`、`predict_enemy_routes`、`plan_coastal_defense`、`plan_ground_defense`、`plan_ground_funnel`、`plan_air_defense` | `MapSurvey` 配合 `ForwardMinCut`（8 邻接防穿岩 Dinic 单位容量最小点割）导出全图情报包（含 `recommended_fronts`、`wing_seals`、`recommended_seals`、`recommended_coastal_fronts`、`recommended_air_fronts`、`forward_seals_verified`、`recommended_power_sites` 与矿簇 `safe_zone`）并执行 `verify_seals`（最多 24 段）BFS 漏口复核。`BeltedDefense` 配合 `BeltedAmmoSupply` 生成一体式自给前线拉链炮阵（含就地矿钻/石墨机与跨障桥接供弹带，无供弹线时拒建空炮，低铅时跳过 `mender`）、自动选线铅带顺挂防空与贴山封墙（`seal_wall`，最多 24 段）。其余工具负责[路线预测](mechanics/enemy-pathing.md)、陆空审计与应急兜底及[侧路封堵](ground-funnel.md)。 |
| 战斗 [`mcp.combat`](../src/main/java/mcp/combat/) | `get_enemies`、`set_auto_target` | 查询可见敌情，按同步规则[预估下一波](wave-forecast.md)，支持 `attack_recon` 侦察敌方核心八方位火力缺口、发电节点与兵厂，控制机体[瞄准、开火和追击](combat-tactics.md)。普通追击受驻守范围限制。[漏防回援](intercept.md)可跨守点保护核心或指定地点。 |
| 机体调度 [`mcp.autonomy`](../src/main/java/mcp/autonomy/) | `move_to`、`control_autonomy`、`set_guard`、`set_patrol`、`set_auto_retreat` | Layer 1。`AutonomyControl` 决定[任务优先级](autonomy-control.md)。[驻守巡逻](guard-patrol.md)和[撤退](retreat.md)提供目的地，`FlightControl` 统一执行飞行。 |

## 分层依赖与架构守护

全仓保持 6 层无环 DAG，由 `ArchitectureTest` 在 `./scripts/test.sh` 中静态校验：

- **Layer 0**：`mcp.core`（零 `mcp.*` 依赖）
- **Layer 1**：`mcp.autonomy`、`mcp.logistics`（仅依赖 `mcp.core`）
- **Layer 2**：`mcp.world`、`mcp.construction`、`mcp.mining`（依赖 Layer 0–1）
- **Layer 3**：`mcp.blueprint`、`mcp.combat`、`mcp.power`、`mcp.production`、`mcp.squad`（依赖 Layer 0–2）
- **Layer 4**：`mcp.defense`（依赖 Layer 0–3）
- **Layer 5**：`mcp` 根包（禁止任何子包反向引用）

内部模块间必须通过 Java 方法、record 或 `Jval` 交互。`JsonReader` 仅允许在 `MindustryMcpServer` 协议入口解析外部请求，业务源码禁止调用 `Jval.read`。

## 读写顺序

1. HTTP 接口将涉及游戏对象的调用交给游戏主线程。只读规划返回预览，施工前先校验 `plans` 和 `allow_merge`。单独调用传送带寻路时用 `dry_run: true` 预览。
2. 每帧在原版 `Logic` 前由 `BotDriver.beforeLogic()` 统一复核回收目标并推进 `ConstructionTask.tick()`。逻辑与网络更新后，`BotDriver` 采集生产状态、选择任务并驱动机体。换图或断线时由 `BotDriver.reset()` 清空任务与采样状态。
3. 入队后查询施工进度，完工后回读现场。核实产量要看收料端，核实防线要在装弹后复查射程。静态路线不预测实际命中。

## 能力边界与扩展

现有 50 个工具已覆盖全图情报导出与封口漏口验证、全传送带供弹防线与铅带顺挂防空、电网诊断与冗余中继预览、传送带与液体导管自动寻路、战损重建预览与 `hazards` 体检、21 套预制蓝图、2 套受控处理器模板以及原版 v8 军团指挥。全基地自动物品调拨、自定义自由 `mlog` 脚本编写、双进程联机自动回归和批量导管混液静态校验（手工 `batch_build`）仍不在当前边界内。

新增行为放入对应包。在 [ToolCatalog](../src/main/java/mcp/ToolCatalog.java) 或 [AutonomyTools](../src/main/java/mcp/AutonomyTools.java) 中一起登记工具名、参数和处理器。[ToolRegistry](../src/main/java/mcp/ToolRegistry.java) 在启动时检查重名并生成清单与分派表。跨模块施工沿用统一校验，自主动作接入驱动器并测试抢占与重置。同步更新本表和专题文档，按 [README](../README.md#本地开发和回归测试) 运行固定地图与 HTTP 回归。
