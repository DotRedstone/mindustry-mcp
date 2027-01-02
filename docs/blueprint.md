# 精选蓝图库 (`blueprint`)

`blueprint` 工具内置 **21 套经 Mindustry v160.9 无头仿真和全四向施工校验**的赛普罗（Serpulo）蓝图，并支持导入任意原生 Mindustry Base64 蓝图串（`bXNja...`）。所有操作均为只读（`dry_run: true`、`queued: 0`）。

## 工作流

1. **查询目录**：调用 `blueprint` 传 `action: "list"`（待命态也可用），可按 `category`（`production` / `power` / `unit` / `defense`）、`product`、`no_titanium` 筛选。局内会实时返回 `cost`、`banned_blocks`、`affordable`。
2. **选址或预览**：
   - 已知锚点时调用 `action: "preview"`，指定 `id` 或 `schematic`（二选一）、左下角 `x, y` 和可选 `rotation`（`0..3`）。
   - 自动选址时调用 `action: "find_site"`，可选 `x, y`（默认核心或机体）、`radius`（`1..40`，默认 `24`）和 `rotation`（省略时搜全部 4 个方向）。工具会避开障碍、已排队占位、刷怪冲击区与不可建地块，并对含泵蓝图强制要求泵格位于浅水。
3. **施工与接线**：取返回的 `plans` 和 `allow_merge` 依次交给 `validate_plan` 和 `execute_plan`（`dry_run: false`）。施工完成后按返回的 `ports` 世界坐标接通输入/输出传送带或管道，并复核外部电网与末端收料。

## 端口语义

每个端口记录在 0 旋转下紧邻蓝图外缘的相对坐标，`preview` / `find_site` 返回世界坐标：

- `role`: `"input"` 或 `"output"`
- `kind`: `"item"` 或 `"liquid"`
- `dir`: `0=东, 1=北, 2=西, 3=南`（`input` 指向蓝图内部，`output` 指向蓝图外部）
- `input` 端口在世界坐标下额外返回 `target_x`、`target_y`，表示其指向的蓝图内第一格。

## 内置蓝图清单

| ID | 分类 | 产品 | 需钛 | 需浅水 | 净电/s | 仿真估算产出 |
| --- | --- | --- | --- | --- | --- | --- |
| `silicon_2` | production | silicon | 否 | 否 | -60 | 3.0 silicon/s (100% sim) |
| `silicon_4` | production | silicon | 否 | 否 | -120 | 5.5 silicon/s (92% sim) |
| `silicon_6` | production | silicon | 否 | 否 | -180 | 9.0 silicon/s (100% sim) |
| `silicon_8` | production | silicon | 是 | 否 | -240 | 11.0 silicon/s (92% sim) |
| `graphite_4` | production | graphite | 否 | 否 | 0 | 2.7 graphite/s (100% sim) |
| `metaglass_4` | production | metaglass | 否 | 否 | -144 | 4.0 metaglass/s (100% sim) |
| `metaglass_6` | production | metaglass | 是 | 否 | -216 | 5.2 metaglass/s (87% sim) |
| `steam_coal_2` | power | power | 否 | 是 | +660 | +660 power/s (100% sim) |
| `steam_coal_4` | power | power | 否 | 是 | +1320 | +1320 power/s (100% sim) |
| `steam_water_1` | power | power | 否 | 是 | +261 | +261 net power/s (self-sustained sim) |
| `cryofluid_3` | production | cryofluid | 是 | 否 | -180 | 36.0 cryofluid/s (100% sim) |
| `plastanium_3` | production | plastanium | 是 | 否 | -540 | 3.0 plastanium/s (100% sim) |
| `pyratite_3` | production | pyratite | 是 | 否 | -36 | 2.25 pyratite/s (100% sim) |
| `blast_3` | production | blast-compound | 是 | 否 | -72 | 2.25 blast-compound/s (100% sim) |
| `coal_centrifuge_6` | production | coal | 是 | 否 | -252 | 12.0 coal/s (100% sim) |
| `scrap_sand_8` | production | sand | 否 | 否 | -240 | 11.5 sand/s (96% sim) |
| `unit_mono_1` | unit | mono | 否 | 否 | -72 | 1 mono / 35s (sim verified) |
| `unit_flare_1` | unit | flare | 否 | 否 | -72 | 1 flare / 15s (sim verified) |
| `unit_poly_1` | unit | poly | 否 | 否 | -252 | 1 poly / 35s (sim verified) |
| `defense_hail_4` | defense | defense | 否 | 否 | -36 | 4 graphite hail + 3 large walls + 2 menders (4/4 loaded sim) |
| `defense_duo_4` | defense | defense | 否 | 否 | -36 | 4 copper/graphite duo + 3 large walls + 2 menders (4/4 loaded sim) |

> **提示**：`steam_water_1` 零煤自循环，但所有泵必须位于浅水，建成后需短暂接通任意电源启动培育机。

## 受控预制 `mlog` 处理器模板

`blueprint` 的 `action: "logic_template"` 提供两套经 60 FPS 无头仿真压测的参数化处理器模板（仅支持 `micro-processor` 与 `logic-processor`，严禁自由传入 `code` 字符串）：

- **`air_supply`**：以独立 `@flag` 锁定 1 台空闲飞行载货单位（默认 `flare`），从核心取指定 `item` 投喂 `target_x, target_y`；自动清空错料；目标被毁或易主后清除 `@flag` 交还 `CommandAI`。
- **`retreat_repair`**：仅接管血量低于 `retreat_pct`（默认 40）且未被玩家/队友 `@flag` 占用的指定 `unit`，飞至 `repair-point`（或指定 `repair_x, repair_y`）回血至 `resume_pct`（默认 90）后清除 `@flag` 归队。

生成的 `plans` 携带结构化 `config_logic` 对象，可直接交给 `validate_plan`/`execute_plan`/`batch_build`，或用 `configure_block` 的 `action: "set_logic_template"` 写入已有处理器。

## 自定义 Base64 导入规则

传入 `schematic` 参数时自动执行以下清洗与安全限制：

- Base64 最大长度 `65536`，归一化后尺寸上限 `64×64`，最多 `512` 个方块。
- 自动剥离 `MessageBlock` 留言板与不支持的块配置（记录在 `warnings`）。
- 拒绝 `sandboxOnly`、`editorOnly`、`hidden` 或不可放置方块。
- 仅保留指向蓝图内同名桥且满足 `positionsValid` 的 `ItemBridge` 链接；未连接的接收桥偏移与 `PowerNode` 旧链接自动清空，并按“接收端先于发送端”进行拓扑排序。
- 矩形蓝图旋转后会按实际占地包围盒归一化到 `(0, 0)`，确保 `plans` 与 `bounds` 一致。
