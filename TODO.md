# Mindustry-MCP 研发待办清单 (TODO)

## 当前基线与演进红线

- **基线**：`main @ 370c308`，共 **44 个 MCP 工具**，6 层无环 DAG（`ArchitectureTest` 静态守护），`RegressionSuite` **51/51** 通过。
- **演进红线**：
  - 坚持 `action` 聚合模式，总工具数控制在 **50 以内**。
  - 严格遵守 6 层无环 DAG：`mcp.core` 零 `mcp.*` 依赖，子包禁止反向引用根包 `mcp`，`ArchitectureTest` 必须保持 0 循环。
  - 内部模块间只使用强类型 Java 方法、record 或 `Jval`；`JsonReader` 仅限 `MindustryMcpServer` 协议入口，业务源码禁止调用 `Jval.read`。
  - 所有预制蓝图与 `mlog` 模板必须经 Mindustry v160.9 无头仿真验证，禁止开放 LLM 自由编写 `mlog`。

---

## 第一阶段：关键闭环与止血修复（44 → 45 工具）

**目标**：打通“建完能配置、断电可手连、撤退不卡死、减少无效查询轮次”。

- [x] 新增统一配置工具 `configure_block`（封装 `Call.tileConfig`）
  - 支持 `power-node` / `power-node-large` 按坐标连接或断开（直接落地 `plan_power_link` 的 `manual_link` 步骤）。
  - 支持兵厂选择生产兵种（`mono` / `poly` / `flare` / `dagger` / `mace` / `nova` 等），并同步在 `BuildConfig` 补充 `config_unit`。
  - 支持 `sorter` / `inverted-sorter` / `unloader` / `liquid-source` 等修改筛选物品，以及建筑启停开关（`enabled`）。
- [x] 修复 `AutoRetreat` 无修理点时滞留 `core_shelter` 永久卡死问题（无可用 `RepairTurret`/`RepairTower` 且脱离威胁一段时间后自动恢复或放行非战斗施工）。
- [x] 在 `get_status` 附带精简 `construction_task` 简报（`task_id` / `state` / `completed/total`）与严重欠电网摘要，减少每波 `get_status + inspect_task + audit_power` 三连查开销。
- [x] 补齐 `ConfigureBlockTest`、`AutoRetreatTest` 无修理点用例与 `scripts/test-mcp.py` 校验。

**验收标准**：
- `./scripts/test.sh` 全量通过（含 `ArchitectureTest`、`ConfigureBlockTest`、`AutoRetreatTest`）。
- `./scripts/test-mcp.py` 返回 `tools/list OK (45)`。
- `git diff --check` 无异常。
- 联机实测：手连电杆恢复供电、配置已有兵厂成功切换产兵。

---

## 第二阶段：原版 v8 军团指挥与造兵闭环（45 → 47 工具）

**目标**：从“单机塔防工程兵”升级为“能造 Poly 自动修重建、能编队作战和打进攻图”。

- [x] 新增 Layer 3 包 `mcp.squad` 与 2 个聚合工具：`list_units`、`command_units`
  - `list_units`：按兵种/区域汇总己方单位（数量、血量分布、当前 `UnitCommand`/`UnitStance`、是否被处理器 `@flag` 占用）以及兵厂/重构厂状态与集结点。
  - `command_units`：封装 v160.9 原版协议：
    - `action: "move" | "attack"` → `Call.commandUnits`（支持按兵种/半径/ID 编队、集火敌兵或敌建筑、路径点排队 `queue`）。
    - `action: "set_command"` → `Call.setUnitCommand`（支持一键切换 Mono `mine`、Poly/Mega `repair`/`rebuild` 等）。
    - `action: "set_stance"` → `Call.setUnitStance`（`patrol` / `pursuetarget` / `holdfire` / `boost` / `ram` / `stop` / `mineauto`，兼容下划线/驼峰）。
    - `action: "set_rally"` → `Call.commandBuilding`（设置兵厂/重构厂集结点）。
- [x] 在 `BlueprintCatalog` 补充 3–5 套经无头仿真验证的造兵蓝图（如 `mono` / `poly` / `flare` 兵厂）与模块化实弹防线微蓝图。
- [x] 补齐 `SquadTest` 与 `scripts/test-mcp.py` 校验，并同步 `BlueprintTest` 全四向与仿真检查。

**验收标准**：
- `./scripts/test.sh` 全量通过（含 `ArchitectureTest`、`SquadTest`、`BlueprintTest`）。
- `./scripts/test-mcp.py` 返回 `tools/list OK (47)`。
- `git diff --check` 无异常。
- 联机实测：造出 Poly 后自动修墙与重建战损建筑、编队移动与集火敌目标、兵厂集结点生效。

---

## 第三阶段：液体管网与前线基建自动化（47 → 48 工具）

**目标**：解放水冷钻头、冷冻液、塑料、石油发电与炮塔水冷的铺管和拉电轮次。

- [ ] 新增液体管网路由（`route_conduit` 或扩展路由能力），支持 `conduit` / `pulse-conduit` / `liquid-junction` / `bridge-conduit` 自动寻路、异种液体（水/油/冷冻液/矿渣）隔离，并直接对接 `blueprint` 的 `kind: "liquid"` 端口。
- [ ] 增强 `PowerLink` / `RelayRoute` 支持多目标冗余双链路供电规划，减少单节点被毁导致防线和维修器同时瘫痪的风险。
- [ ] 增强战损综合体检输出（汇总关键残血未毁建筑、失电/空弹炮塔与断煤电厂），方便波间一次定位全部隐患。

**验收标准**：
- `./scripts/test.sh` 全量通过（含液体混管拦截、跨带架液桥、`cryofluid_3`/`plastanium_3` 接管仿真与多目标供电用例）。
- `./scripts/test-mcp.py` 返回 `tools/list OK (48)`。
- `git diff --check` 无异常。
- 联机实测：水冷导管自动跨传送带布通，双链路节点断单点后前线维持供电。

---

## 第四阶段：受控预制 `mlog` 处理器模板与进攻图支持（保持 48 工具，复用 `blueprint`）

**目标**：补足原版 RTS 做不到的 60 FPS 高频后勤调度与进攻图拆核侦察。

- [ ] 在 `mcp.blueprint` 增加受控参数化 `LogicBlock` 模板能力（复用 `blueprint` 工具，不新增顶层工具，通过 `LogicBlock.compress` 写入，严格禁止自由写 `mlog`）
  - 空运补弹处理器模板：绑定少量 `flare` 从核心抓取指定弹药投喂远端炮塔/仓库，带固定 `@flag` 隔离与超时释放。
  - 残血回修调度处理器模板：仅接管血量 `< 40%` 的指定兵种拉至 `repair-point`，`> 90%` 后清除 `@flag` 交还原版 `CommandAI`。
- [ ] 扩展敌情查询支持进攻图侦察（敌方核心坐标、关键发电节点、敌防空/对地火力圈缺口）。

**验收标准**：
- `./scripts/test.sh` 全量通过（含 60 FPS 离线仿真压测：不抢队友兵、断电或单位阵亡不死锁、空运补弹与残血回修实际生效）。
- `./scripts/test-mcp.py` 维持 `tools/list OK (48)`。
- `git diff --check` 无异常。
- 联机实测：完成“侦察敌核缺口 → 造兵 → 编队绕后拆核”闭环。
