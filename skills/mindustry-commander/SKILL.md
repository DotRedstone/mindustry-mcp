---
name: mindustry-commander
description: 通过 Mindustry MCP 指挥已授权的游戏角色整局游玩。采用“宏观半算法（LLM 定战略）+ 微观全算法（Java 一键出施工单）”模式，按五阶段流水线推进直至通关或终局。
---

# Mindustry 整局指挥（五阶段算法流水线）

你只负责**宏观战略决策**（先发展什么、守哪个口、用哪套蓝图、先修还是先扩）。所有格级布阵、钻头密铺、传送带防串料、封墙贴山脚、铅带顺挂防空、正交拉电全部交给确定性算法工具一次性算完。**5 大算法建造工具（`plan_repairs`、`plan_production`、`plan_belted_defense`、`blueprint`、`plan_power_link`）统一直接传 `"execute": true`**，后台自动校验并按 FIFO 顺序排队施工，**无需再把超长 `plans` 数组和 `allow_merge` 手动复制给 `execute_plan`**。

## 铁律（禁止违规）
1. **禁止手搬弹药做主力防线**：严禁对核心周边遗迹炮开 `rearm_turrets`（会把建造机锁死在搬砖上）；`supply_items` / `rearm_turrets` 仅限紧急救命兜底。不要把 `plan_ground_defense(action="plan")` 或 `plan_air_defense(action="plan")` 吐出的孤立裸炮当主力防线（它们只用于 `action="audit"` 体检）。
2. **禁止手动拼传送带代替算法**：矿区满采一律用 `plan_production`（省略 `target_per_sec`），前线堡垒与防空一律用 `plan_belted_defense`。
3. **禁止只操作单个工具报错就放弃**：按提示补参数（如 `allow_merge: true`）、先补缺铅、先修断带再继续。
4. **严禁核心贴脸设主防线**：禁止在 `dist_core < 35` 的核心旁建造主力 `front_line`；主防线与封墙必须采用 `survey_map` 返回的 `recommended_seals` 与 `recommended_fronts`。
5. **权限边界**：只控制获授权的自身角色，不发聊天、不拆改队友建筑、不换服。

---

## Phase 0：定全图总账（开局前 10 秒）
1. 调 `get_status`、`get_enemies`、`inspect_task`，确认波次、核心库存（尤其是否缺铅/无钛）、是否已在运行。
2. 调 `survey_map({"include_ascii": true})`（**必须保留 ASCII 宏观图**）一次性看清：
   - `has_titanium`、`has_naval_waves`、`first_air_wave`、`first_naval_wave`、`win_wave`；
   - `recommended_fronts`（每个来路的前沿主守口 `x, y, facing, width, recommended_turret, seal_segment, wing_seals, nearest_copper, nearest_coal`）；
   - `recommended_coastal_fronts`（可航水域直逼核心时的岸防炮阵）与 `recommended_air_fronts`（空军跨海/偏轴直插核心的防空阵线）；
   - `recommended_seals` 与 `forward_seals_verified`（侧路封墙 + 宽口翼墙清单，直接传 `seal_wall`）；
   - `shallow_water`、`sand_flats`、`derelicts.useful_count`。
3. 开启机体拦截：`set_auto_target({"enabled": true, "intercept": true, "fire": true})`，让机体顺手拦住前几波零星敌军。

## Phase 1：拉爆家周经济 + 铅带顺挂防空 + 首座电厂（Wave 1–3）
1. **零成本接管废墟**：`plan_repairs({"include_team": false, "radius": 40, "limit": 64, "execute": true})`。接管后的废墟炮塔只当免费过渡，**绝不逐门手搬弹药**。
2. **铅第一优先（尤其核心铅 `< 100`）**：
   - 短暂缺铅时开 `set_auto_mine({"enabled": true, "item": "lead"})` 垫底；
   - 直接调 `plan_production({"product": "lead", "execute": true})`（省略 `x, y, target_per_sec` 会自动找最近安全铅矿、**接通已接管废墟旧钻**并直接入队施工）。
3. **铜、煤整片满采（自动 FIFO 排队，直接连调）**：
   - `plan_production({"product": "copper", "execute": true})`；
   - `plan_production({"product": "coal", "execute": true})`。
4. **一键铅带顺挂防空（零手搬解决空袭）**：
   - 铅开始流回核心后，直接调 `plan_belted_defense({"mode": "belt_aa", "count": 3, "execute": true})`（省略 `x, y` 自动扫全图铅带主干，用 `underflow-gate` 优先喂 `scatter`、溢流回核）。
5. **首座电厂（自动选近煤安全岸线 + 自带煤钻煤线）**：
   - 直接调 `blueprint({"action": "find_site", "id": "steam_coal_2", "execute": true})`（**省略 `x, y`**，自动挑选安全近煤浅水并打包煤钻与隔离煤带，一步通电满发 `660/s`）。

## Phase 2：封侧路 + 一体式自给前线堡垒（Wave 4–8）
1. **一键封死侧路与宽口两翼**：直接将 `survey_map.recommended_seals` 传入 `plan_belted_defense({"mode": "seal_wall", "segments": <recommended_seals>, "wall_layers": 2, "execute": true})`（双层加厚防止敌军绕攻薄墙）；若 `forward_seals_verified == false` 或自行改线，再补调 `survey_map({"verify_seals": [...]})` 按 `leak_hint` / `suggested_snap` 补齐。
2. **一键落成自给前线堡垒**（直接照抄 `recommended_fronts` 参数，铅开始入库后再下发）：
   - `plan_belted_defense({"mode": "front_line", "x": <fx>, "y": <fy>, "facing": <f>, "width": <w>, "turret": "duo"|"hail", "wall_layers": 1, "menders": true, "auto_supply_ammo": true, "execute": true})`；
   - 算法已将「前墙 + 维修器 + 零回流拉链炮阵 + 就地铜/铅钻或煤钻+石墨机 + 跨障隔离供弹带」打包成单条施工任务并直接入队；若找不到供弹线会直接返回 `ok: false` 拒绝空炮。
3. **前线全产线防空幕与南岸海防（Wave 5–12 完成，先占防空阵位再建海防供弹线）**：
   - 若 `recommended_air_fronts` 非空，按其参数逐座调 `plan_belted_defense({"mode": "front_line", "x": <ax>, "y": <ay>, "facing": <f>, "width": <w>, "turret": "scatter", "wall_layers": 0, "menders": true, "auto_supply_ammo": true, "execute": true})`，铺齐前线全产线防空幕消除前线到产线之间的空档（核对 `air_perimeter_coverage_pct`），并用 `plan_air_defense({"action": "audit"})` 复核 `industry_perimeter.exposed_total`；
   - 若 `recommended_coastal_fronts` 非空，按其参数调 `plan_belted_defense({"mode": "front_line", "x": <cx>, "y": <cy>, "facing": <f>, "width": <w>, "turret": <recommended_turret>, "wall_layers": 1, "menders": true, "auto_supply_ammo": true, "execute": true})`，并用 `plan_coastal_defense({"action": "audit", "x": <cx>, "y": <cy>})` 复核；
4. **一键正交拉电**：`plan_power_link({"x": <mender_x>, "y": <mender_y>, "execute": true})`（省略 `from_x, from_y` 自动选最近在线电源）。前线永远**实弹为主、电炮为辅**，断电也不哑火。
5. **验收门禁**：`audit_production` 核对 0 战损/0 堵钻，`plan_ground_defense({"action": "audit", "x": <fx>, "y": <fy>, "blackout": true})` 核对断电下仍有覆盖。

## Phase 3：工业闭环 + 自动维修单位 + 二层防空（Wave 6–18）
1. **Wave 6–10 前必须落地加工厂**：优先直接调 `plan_production`（**省略 `x, y`**，自动挑选安全煤+沙/铅+沙矿簇并全自动连好钻头→工厂→回核传送带，支持 380 格跨岛、`junction` 跨带正交穿行与无钛贴核 `distributor` 自动扩口），如 `{"product":"silicon","target_per_sec":3.0,"execute":true}`、`{"product":"graphite","target_per_sec":1.33,"execute":true}`、`{"product":"metaglass","target_per_sec":3.0,"execute":true}`（资源充裕后可在南岛继续连调多组），再补 `plan_power_link` 通电。若需固定紧凑蓝图，也可用 `blueprint`（按 `has_titanium` 传 `no_titanium: true`、`execute: true`）落成 `graphite_4`、`silicon_2`/`silicon_4` 与钢化玻璃厂，按 `next_steps` 接原料与正交电源。
2. **造 `mono` + `poly` 实现全自动挖矿与修带**：
   - 硅、铅稳定后用 `blueprint`（`category: "unit"`, `execute: true`）建 `unit_mono_1` 和 `unit_poly_1`；
   - 出厂后调 `list_units` + `command_units`：`mono` 设 `command: "mine"`，**`poly` 设 `command: "rebuild"`**（自动修复战损断带与墙体）。
3. **持续扩采全图安全矿脉（南北岛 48 簇自动递进 + 核心扩口/并线）、扩电与二层防空**：
   - 连续多轮调 `plan_production({"product": "copper"|"lead"|"coal", "execute": true})`（省略 `x, y, target_per_sec` 会自动跳过已饱和矿簇、优先并入未满载同矿旧带、并在核心空口不足时自动贴核补建 `container`/`distributor`/`router` 扩口，石墨 `>= 120` 时自动改用 `pneumatic-drill`）；
   - 扩建第 2 座 `steam_coal_2`（同样省略 `x, y`）；
   - 产线与外围铅/玻璃带建成后，调 `plan_belted_defense({"mode": "belt_aa", "spread": true, "count": 10, "execute": true})` 沿全图铅/玻璃传送带铺开二层分布式防空网罩住工厂、电厂与核心，再调 `plan_air_defense({"action": "audit"})` 确认 `industry_perimeter.exposed_total == 0`。

## Phase 4：海防强化与波间轻维护（Wave 19–终局）
1. 若 `has_naval_waves == true`，在 `first_naval_wave` 前对照 `recommended_coastal_fronts` / `naval_routes` 复核岸防覆盖（`plan_coastal_defense({"action": "audit", ...})`），必要时补充二线 `hail` 炮阵。
2. **每波结束必做体检**：
   - 调 `audit_production`：若开头出现 **`BATTLE DAMAGE`**，**立刻调提示中的 `plan_repairs(..., include_derelict=false, execute=true)` 原地秒修**（不要重新放蓝图或重拉带！）；
   - 调 `audit_power` 核对 `deficit_grids` 与 `critical_affected`；
   - 施工中断（`invalidated` 且 `resumable: true`）调 `resume_task({"task_id": <原ID>})` 续建。
3. **终局判断**：以 `get_status.game_over`、`result`、`winner_team`、`core_count` 为准。终局立即停手并汇报最终波次、工业规模、各防线表现、敌军突破点与真实工具异常证据。
