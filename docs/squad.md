# 军团查询与 RTS 指挥 (`mcp.squad`)

基于 Mindustry v160.9 原版 RTS 协议（`Call.commandUnits`、`Call.setUnitCommand`、`Call.setUnitStance`、`Call.commandBuilding`）提供零建筑成本、无抢兵冲突的造兵与编队指挥能力。

## 工具说明

### `list_units`（只读）

- 汇总本队全部单位（`by_type`：`total`、`commandable`、`player_controlled`、`logic_controlled`、`damaged`、`avg_hp_pct`）。
- 列出匹配单位的 ID、格坐标、血量、当前 `command`、`stances`、`target_pos` 与处理器 `@flag`。
- `include_factories: true`（默认）时同时列出本队可见的 `UnitFactory` 和 `Reconstructor` 当前产兵、进度、出厂命令与集结点 `rally`。

### `command_units`

- 默认自动排除玩家自身单位与 `LogicAI` 接管单位（需显式传 `include_logic_controlled: true` 才会触碰处理器控制的单位）。
- 支持 `dry_run: true` 仅预览选中数量与跳过数量。
- 五种动作：
  - `move`：向 `target_x, target_y` 移动（`queue: true` 排队路径点）。
  - `attack`：传 `target_unit_id` 集火可见敌方单位，或传 `target_x, target_y` 进攻敌方建筑/区域。
  - `set_command`：批量设置 `UnitCommand`（如 `poly`/`mega` 设为 `repair` 或 `rebuild`，`mono` 设为 `mine`）。
  - `set_stance`：开启或关闭 `UnitStance`（如 `patrol`、`pursuetarget`、`holdfire`、`boost`、`ram`、`stop`、`mineauto`，兼容下划线与驼峰写法）。
  - `set_rally`：为 `factory_x, factory_y` 处的兵厂或重构厂设置集结点 `target_x, target_y`。

## 推荐配合蓝图

- 先通过 `blueprint(action="list", category="unit")` 选址建造 `unit_mono_1` 或 `unit_poly_1`（均零钛）。
- 出厂后通过 `command_units` 一键切换 `mono` → `mine`、`poly` → `repair`/`rebuild`，并给兵厂设置集结点。
