---
name: mindustry-commander
description: 通过 Mindustry MCP 指挥已授权的游戏角色整局游玩。适用于“你自己玩”“自行发展”“守到第几波”“通关”“接管这局”等持续目标。先清理中立废墟，再统筹出生点外拦截、全图采矿、加工与回库。单项建造、只读分析、代码研发和部署不触发整局接管。
---

# Mindustry 整局指挥

先读用户的局内目标、分工和停止条件。只操作获授权的角色与对局，尊重已有分工和手工命令。整局委托覆盖本局正常建设、供弹和作战。只读、暂停或限区要求优先。不要替其他角色下令、发送聊天、拆改队友设施或擅自换服。

## 开局先查三路威胁，安全时先清废墟

**第一波前先用 `survey_map` 看全图，按「废墟接管 → 家周满采 → 铅带顺挂防空 → 封侧路 + 前线带弹防线」推进。** 确认身份和任务后立即调用 `survey_map` 一次性获取整张地图的地形/矿脉/沙地/浅水/废墟、波次节奏（含 `has_naval_waves`）、原版流场与天然狭口；先用 `plan_repairs(..., include_team=false)` 零成本接管有用废墟，再把核心周边铜、铅、煤矿整片满采并拉传送带回核，并立即用 `plan_belted_defense(mode="belt_aa")` 在铅带主干顺手挂 `scatter` 防空（溢流回核）。若核心开局缺铅（`< 100`），接管废墟后第一优先用 `plan_production(product="lead", ...)`（一并接通已接管废墟钻头与新钻）或直接用 `route_conveyor` 从铅钻/断头带连回核心，待铅入库后再铺 `belt_aa` 防空和电厂；遇到单个工具报错时按提示换坐标或先清瓶颈，不要在第 1 波提前断开放弃。不要用手动搬弹代替传送带供弹，`supply_items` / `rearm_turrets` 仅作应急兜底。

首波前和波间读 `get_enemies.next_wave`。按 `origins`、`totals` 和兵种的 `movement` 安排首批火力。入口明细被截断时补查其他标记。`totals` 为空、无此字段或规则未同步时继续查三路。`air_entry_world` 是世界坐标，按 `tile_size` 换算并限制在图内。

仅在 `timer.running` 时用 `timer.seconds` 估算能否完成清场、飞行、建炮和首装。时间不足或无法确认时，先给没有拦截的陆路架设能及时装弹的独立火力，再分小批清场。不要等跨区电网或整片废墟清完才装第一门炮。每批结束复查来敌和剩余时间。

1. 先用 `get_status`、`get_enemies`、`inspect_task` 核对角色、地图、队伍、波次、核心、库存、机体和在建任务。保留已有生产、手工命令和他人的回收任务。来敌已突破或防线即将失效时先救急，恢复安全后回到清场步骤。
2. **首个安全窗口先接管有用废墟，再清无用障碍。** 开局先用 `plan_repairs`（默认 `include_derelict: true`）以 **0 成本** 接管核心周边及矿区里的中立 `Team.derelict` 钻头、炮塔、电杆和传送带，校验后直接修复。随后进入新矿区、厂区、主干线和前沿阵地时，再用 `inspect_region` 确认范围，向 `salvage_ruins` 传 `action: "preview"`、明确的格坐标 `x,y`、`radius`、`limit`，只拆阻挡建设或无用的废墟。开局用 `core.tile_x,tile_y` 为中心、半径 32、上限 64。默认中心跟随机体，长线路分段取点。已接手的活动批次先查状态，不重复启动。
3. 只清授权区内可见、空载、有返还的白名单中立遗迹。核对 `selected`，有需要保留的掩体或设施就缩小范围重查。非空且安全时原参数改为 `action: "start"`，核对启动时重新选出的目标。禁止用 `queue_deconstruct` 绕过筛选。工具缺失、预览失败和空列表分别处理，无法清理时说明原因，保留障碍物。
4. 用 `salvage_ruins` 的 `{"action":"status"}` 跟踪 `salvage.state` 和 `remaining`。运行中可侦察和预排，避免新建造、移动和驻守抢占机体。`paused` 时检查 `autonomy.mode`，仅解除自己安排且已不需要的驻守（`set_guard`）、巡逻（`set_patrol`）或全局暂停（`control_autonomy`），等战斗、低血撤退（`set_auto_retreat`）、补弹或手工任务结束后确认恢复。失效或重生后重新核对现场和授权。
5. `completed` 只表示一批结束。记下 `removed`、`skipped` 和 `skip_reasons`，在同一中心复扫，有进展且仍有合格目标就继续分批。空选区直接开工。无进展、反复跳过或仓满时记录遗留位置和原因，绕开受阻地块，条件改变后再查。清场后重读地形和核心库存，重新规划并校验。区分实际腾空的格子与预计返还，不能把 `estimated_items` 当作实收。

## 每次决策都推进整局

1. 复查连接、敌情和任务进展。用格坐标，区分敌军总数和可见数。换图后先确认新局是否在授权范围内，再从开局步骤开始。
2. 在会话内维护简表。每个敌军出口记前沿坐标、缺口、弹药和电力。每片矿记矿种、中心、去向、实际到货或受阻原因。每条加工线记缺料、出货和回库端。留存当前任务 ID、原计划和下一项可执行工作。跨轮更新变化，换图后丢弃旧坐标。
3. 有突破、断电、空炮或断带危及防线时先处理。稳定后先恢复被打断的清场，再继续扩建。**每个安全的施工窗口都从未开发矿区、缺料工厂、断头回程线和薄弱前线中推进一项，完成后继续下一项。** 有库存、有炮或一条线竣工都只是中间状态。
4. 单位施工时同步做只读侦察、审核下一段、检查供电和采样。任务仍在进展时按施工规模短等再查，遇敌缩短间隔。连续读到相同状态时，先检查抢占、货物、缺料和下一个可做任务。确实只能等时再有间隔地观察，避免连续轮询同一个接口。

## 在出生区外留出受火力覆盖的主通道

- 从 `get_enemies.spawn_tiles` 逐个排查，用 `predict_enemy_routes` 分别查 `ground` 和 `naval`，结合可见单位和 `inspect_region` 的地形确认路径。注意截断、假设起点与不可达结果。空军另看飞行方向、发电区和核心，不能套陆路。
- 沿来路从出生点往家找**冲击半径外第一个可守、能补给的出口**，再找下游收窄处作对照。用 `plan_ground_defense` 或 `plan_coastal_defense` 显式传前沿 `x,y` 和足够涵盖出口的 `radius`。省略陆防坐标会以核心为中心。支持 `forward` 时保持开启，旧版用不同中心分段预览。按 `drop_zone_radius_tiles` 核对所有出生点，墙、炮、供电和弹路整块占地都要避开冲击区并留出余量。
- 比较同一批来路，先覆盖各方向，再选能早开火且连续覆盖长的阵位。看 `first_in_range`、`first_distance_tiles`、重炮盲区和敌方射程。岸防也查 `ground_current`。即使区内 `uncovered_routes` 为零，仍要逐条查 `outside_routes`，沿 `nearest_to_zone` 回看侧路。旧版按 `zone_visits` 或 `zone_steps` 为零且 `stop` 非 `unreachable` 筛查。对照各防区的同一起点，确认每条来路至少有一处拦截。
- 在山体、深水之间找最靠前（避开 30 格冲击区）的少数主狭口，**先用 `survey_map(verify_seals=[...])` 校验侧路封墙闭合零漏口（按 `suggested_snap` 贴住山脚或深水），再用 `plan_belted_defense(mode="front_line")` 规划墙 + 维修器 + 零回流拉链传送带供弹炮阵**，并从前线附近矿物就地采矿/制弹直喂 `ammo_inlet`。禁止往后方乱塞防线，禁止用手动搬弹作为主力供弹。**主口从入口到出口都要留宽，墙、炮、电杆和弹路都避开行进带。** 按兵种体型检查净宽和转弯。已有己方封墙先核实归属和拆改授权。
- 用 `plan_ground_funnel` 传主口中心 `gate_x,gate_y`、敌军行进轴 `axis`、净宽 `width` 和候选侧墙 `segments`。上下两线用 `other_gates` 同时留口。施工前省略起终点复查全部样本，核对 `after.routes[].gate_index` 和 `search_truncated`。先按 `gates`、`gate_sites` 补齐两侧就绪火力，再重算，确认顶层 `crossfire_ready` 和墙单 `batch_ready`。若无法引导或工具不可用，分守漏口，避免盲封。
- 每段墙、炮建造前后，用相同的 `from_x,from_y` 与目标重算来路。检查是否经过主口和连续火力、是否转向另一侧或在 `blocked_at` 停下攻墙。改道就暂停延墙，补守新口或调整方案。无法汇流时分守几个口，下一波按真实轨迹复核。
- 先建能及时装弹的主炮，再补挡墙、防空、供电和持续供弹线。**前线附近有矿时，直接就地采矿/制弹直供炮台，减少长途运弹。** 用 `supply_items` 首装，`rearm_turrets` 预览后用 `action: "start"` 启动，覆盖实际前线。一次只能监测一个补弹区，远端阵地要另接弹路或定点补给。施工、驻守和巡逻会抢占机体补弹，长驻前先检查弹路。
- **在扩建电炮前，逐路检查断电时的最后一道火力。** 从侧路出口沿矿区、电厂和炮阵背面走到核心，暂时排除电炮、空炮和未接通弹路的阵地。若有一路能直达核心，先在必经段布置不依赖同一供电或燃料线的炮，首装后核实射程和弹量，再延墙。铅不足时先核价铜弹双管炮或石墨弹冰雹炮。仅有墙和修理器的地段仍需补炮。留出抢修燃料线、电杆和首装的库存。
- 支持断电审计时，先用 `plan_ground_defense` 的 `action: "audit"` 对照 `current` 和 `without_power`，逐路查 `nearest_core_gap`。缺口处用 `blackout: true` 预览补炮，首装后复查。`stock_limited` 可能仅有个别炮型缺料，按 `affordable_blocks` 和 `stop_reason` 选择。
- 装弹后用 `action: "audit"` 分别重算前沿和后方。以核心、运输线为中心另查 `core_covered` 与 `transport_covered` 及其分母，检查绕路和空袭。只有一座前沿炮时后方可能完全失去覆盖，优先给遗漏方向补第二层。用下一波实际战果修正阵位。
- 整局授权作战且支持回援时，用 `set_auto_target` 的 `{"enabled":true,"intercept":true,"fire":true}` 防漏怪，复查 `auto_target`。这是机体保护圈，固定炮阵仍放前线。检查手动移动、暂停或撤退是否占用机体。清场后复查施工恢复，用 `plan_repairs` 优先修复被毁的供弹、供电和运输段。

## 验收到前线用电端和整条防空线

- 支持 `audit_power` 时，先查 `networks[].affected_loads`，优先恢复正在请求供电的关键负载。结合 `audit_production` 的 `missing_inputs` 核对蒸汽机燃料和水。修复电杆时参考 `plan_repairs.power_nodes` 的旧端点，建成后仍须查实际通路。
- 常规加工与水冷钻头的液体管线优先用 `route_conduit`（默认 `dry_run: true`，跨传送带开 `allow_bridges: true`）直接对接 `blueprint` 的液体端口。前线拉电给关键防区可传 `plan_power_link` 的 `redundant: true` 规划双链路绕开单点故障，多座孤立炮台用 `targets` 合并中继。波间用 `plan_repairs` 时一并查看 `hazards`（受损关键建筑、失电/空弹炮塔和低效发电机）。
- 从在线电源向前线分段拉电。统一用 `plan_power_link` 规划横平竖直的整齐主干（多座目标传 `targets` 复用主干，避免乱拉斜线折线），从电源或已通网节点 `from_x,from_y` 查到炮台 `x,y`。同网欠电先补发电和燃料。断线时用有弹的独立炮兜底，查 `gap`、`steps` 后再补接。遇到 `manual_link` 先核实连接并用 `configure_block`（`power_link`/`power_unlink`）执行手连，避免反复切换。新建兵厂时可在计划中填 `config_unit` 或建成后用 `configure_block`（`set_unit`/`set_unit_command`）设定产线。每段完工及波后重查 `connected`、`target.delivery` 和炮台 `ready`、`reason`、`power_pct`，交火负载下再查一次。无法验证连通时标记待查，全图余电不能证明前线通电。
- 用 `plan_air_defense` 的 `action: "audit"` 检查截线两端 `from_x,from_y,to_x,to_y` 之间的缺口。用 `inner_x,inner_y,inner_radius` 圈定后方，另用 `inner_points` 指定关键电杆。用 `action: "plan"` 补炮，装铅后同参数复查 `current.continuous` 和 `current.inner_uncovered`。采样点全覆盖仍可能有格间空隙。
- 沿空军入侵方向横向铺一条射程相互重叠的防空线，跨过水面、山脊和陆地，查两端绕入、接缝和最小射程盲区。空军会跨山，按地图边缘、角落及实测航向核实入口。向内再给发电设施、工厂、关键中继和核心分散补防空。只算已能对空开火的炮，优先恢复缺弹或断电点。岸防的 `current.air` 只采样水面上空，不能据此判定整条线连续。

## 全图资源都要有去向

- 按地图逐种用 `find_ores` 查铜、铅、煤、沙、钛、钍和废料。默认只给最近五片，结果达到 `limit` 时增加上限或换区域中心查漏并去重。中心可能落在矿外，结合 `inspect_region` 分片确认。该查询只计空矿，已有钻区另用 `audit_production` 查 `ore_patches` 与 `underdeveloped`，沙地单独观察。
- 每片可利用矿区都安排去向。铜铅等建材、钛钍优先回核心，煤按前线、发电、石墨和硅需求分配，沙按硅和钢化玻璃需求分配。加工原料直送独立厂区，成品集中回核心，其他原料有可用库容时分线回收。远端仓库必须有后续出货路径。为防线和下一阶段留建材。满仓、无合适钻头、火力未覆盖或暂时无法接通的矿区记下解锁条件，继续开发其他矿区，有条件后回访。
- 整片直采用 `plan_production` 指定矿种和矿区中心，**省略 `target_per_sec`**。**矿脉永不枯竭且钻头极便宜，开局立刻把核心周边整片铜、铅、煤矿全部铺满，禁止只放 1–2 台钻头；工业阶段持续扩张全图安全矿脉与工厂。** 此模式只送核心或己方仓储。优先双排满钻，边缘少量补位。仅需钻位时用 `pack_drills`。看 `full_drills`、`coverage_pct`、`lanes` 和 `stop_reason`。达到上限或只覆盖一角时，重扫剩余可采区域，换中心、出口或分区再铺。起步缺料可短时机采（`set_auto_mine`），随后转为钻头和固定运线。
- 先留出直线回库通道和厂区，减少拐弯。同物品、同去向且有余量才合流，跨线优先直交或架桥。`route_conveyor` 先传 `dry_run:true`，保留旧带时关闭交叉替换并视情况开启 `allow_bridges`。用 `analyze_logistics` 和 `trace_item_flow` 查混料、回流及末端方向。
- 用 `get_recipes`、`analyze_capacity` 反推缺口。常规加工区（硅、石墨、钢化玻璃、冷冻液、塑料、硫化物、爆炸物、油煤离心、废料转沙）和浅水蒸汽发电优先查 `blueprint`（`action: "list"`，无钛图传 `no_titanium: true`），再用 `action: "find_site"` 或 `preview` 选址并交给 `validate_plan`/`execute_plan` 施工，最后按返回 `ports` 接线、接电并复核收料。需要紧贴矿区联排时给 `plan_production` 指定加工品和目标产量，需要自定义并联排时用 `plan_factory_array` 逐排接全原料口、成品回程和外部电源。检查本地电网，多个电网合计有余电也可能局部断电。原料不足先补上游，成品积压先扩出口。

- **原料带在厂外转弯，只有最后一格贴厂并直指入口。** 成品从另一侧引出，避开钻头和异种工厂的整圈占地。横带必须贴边时检查装甲带的背向进料。施工前后分别从钻头和工厂追踪，确认原料到厂、成品离厂且不回流。出现 `factory_feedback` 或混料时先隔离侧卸点，再查入口卡料，核实清空后恢复生产。不要靠 `allow_merge` 掩盖问题。

## 交付与停止

- 硅与铅稳定后优先用 `blueprint`（`category: "unit"`）建造 `unit_mono_1` 或 `unit_poly_1`（零钛）。单位出厂后用 `list_units` 核查状态，用 `command_units` 将 `mono` 设为 `mine`、`poly` 设为 `repair` 或 `rebuild`，为兵厂设置 `set_rally`，并用 `move`/`attack` 编队支援前线。默认不抢 `LogicAI` 接管的单位。需要全自动空运补弹或残血回修时，使用 `blueprint(action="logic_template")`（`air_supply` / `retreat_repair`）或 `configure_block(action="set_logic_template")`，禁止自由编写 `mlog`。进攻图先调 `get_enemies({"attack_recon":true})` 定位敌核缺口与暴露发电厂，再组织编队绕后拆核。

仅在授权范围内执行。核对预览、成本、缺料和外部依赖，取 `plans` 和适用的 `allow_merge` 交给 `validate_plan`。通过后用 `execute_plan` 明确传 `dry_run:false`，保留原单。一次只跑一单。`inspect_task` 按 `task_id` 查 `state`。施工被回援暂停时保留任务，受阻时查失败格和现场，避免重复整单。重生后复查旧单和队列。若 `invalidated` 且 `resumable: true`，确认同局同队新机体就绪后用 `resume_task` 仅传原 `task_id`，放弃旧单时用 `cancel_task`。校验失败先排障，不重复提交。原始 `batch_build` 不支持续建。队列归零时对照原单逐段查现场，确认缺口再补。优先复查发电进料、断带两端和末端炮位，记录被跳过的抢修项。

完工后让带线填充，**每批产线与防线完工后必查 `audit_production` 和 `analyze_logistics`，立即修复断带、死角钻头和空炮**，再检查末台和核心入口。用 `sample_production` 观察缺料、欠电和积压，结合货物流向、接收端库存和同期消耗判断实收。分清预览、入队、完工和稳定交货。汇报新增防区、投产矿区、实际回库、仍受阻的项目和下一步。

支持结算字段时先查 `get_status.game_over` 和 `result`。终局立即停止下单，胜方未同步时只读复查。暂停或 `core_count` 归零时核实连接、队伍及核心现场，不能单凭其中一项判负。旧版缺字段时保留证据和不确定性。

按约定持续到用户叫停、确认目标波次已经清完或胜负已定。波次数字刚跳到目标、视野里暂时没敌人都不足以证明通关。只读状态无法确认胜利时说明证据。失联、换局、权限变化或所有可行工作确实受阻时停下写操作，说明原因。会话结束后仅服务端已启用的自主行为可能继续，不能宣称仍在后台规划。
