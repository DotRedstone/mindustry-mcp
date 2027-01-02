# Mindustry-MCP

纯无头 Mindustry (`v160.9` / v8 Build 160.9) 客户端 + Streamable HTTP MCP 服务端，让 AI 作为工程队友直接通过原版联机协议加入任意标准多人服。

## 环境要求

- Linux / macOS（推荐常驻运行于 Linux 服务器）
- **OpenJDK 17**（`java -version` 为 17）
- `curl`

## 1. 一键拉取依赖并编译

```bash
chmod +x scripts/*.sh
./scripts/setup.sh
```

脚本会自动从 GitHub Releases 下载官方 `v160.9` `server-release.jar`（约 18 MB，包含完整 `core`、`mindustry.gen.*` 与官方 `version.properties`）并完成编译。

## 2. 启动 MCP 服务

```bash
export MCP_HOST=127.0.0.1
export MCP_PORT=8765
export MCP_TOKEN="换成一个强随机密钥"
export BOT_NAME="GeminiBot"

# 可选：启动时自动连入指定游戏服；留空则待命，等待 AI 调用 connect 工具进房
# export AUTO_CONNECT_HOST="127.0.0.1"
# export AUTO_CONNECT_PORT="6567"

./scripts/run.sh
```

健康检查：

```bash
curl http://127.0.0.1:8765/health
```

## 3. 公网 HTTPS 暴露（Caddy 示例）

将 `Caddyfile.example` 复制到你的 Caddy 配置并替换域名，Caddy 会自动申请 TLS 证书并把 `/mcp` 转发到本机 `127.0.0.1:8765`：

```caddy
mcp.yourdomain.com {
    reverse_proxy 127.0.0.1:8765
}
```

## 4. 在 Gemini CLI / MCP 客户端中接入

在你的 MCP 客户端配置文件（例如 `~/.gemini/settings.json`）中添加：

```json
{
  "mcpServers": {
    "mindustry": {
      "httpUrl": "https://mcp.yourdomain.com/mcp",
      "headers": {
        "Authorization": "Bearer 换成一个强随机密钥"
      }
    }
  }
}
```

## 整局指挥

在有游戏操作权限的 Codex 指挥会话中使用 [`mindustry-commander`](skills/mindustry-commander/SKILL.md)。例如「用 `$mindustry-commander` 接管本局，守到第 30 波清场」。首波前先查陆路、航道和空袭方向，保证首炮能及时装弹。首个安全窗口先[分批清理核心周围的中立遗迹](docs/salvage.md#先清场再施工)。新工区也先清理用地。会话在出生冲击区外留出交叉火力覆盖的主口，复查侧路、末端供电和跨海陆的防空线，在波间持续扩采、加工和核验回库。只读观察、单项任务和用户指定的范围优先。

在仓库根目录执行以下命令可供本机 Codex 发现该 Skill。已安装时无需重复执行。

```bash
skill_dir="${CODEX_HOME:-$HOME/.codex}/skills"
mkdir -p "$skill_dir"
ln -s "$PWD/skills/mindustry-commander" "$skill_dir/"
```

已打开的会话若未刷新技能列表，可直接指定读取 `skills/mindustry-commander/SKILL.md`。整局规划由指挥会话推进，结束会话后仅客户端已启用的自主行为可继续运行。

## 模块与工具

[模块导航](docs/architecture.md)按职责列出 50 个工具、源码目录及使用指南。根包 `mcp` 负责运行接入，十一个业务包分别处理地图、采矿、物流、生产、施工、电力、蓝图、军团、防御、战斗和机体调度。

`get_status` 单独返回 `game_over`、`result`、`winner_team` 和己方有效 `core_count`。未进入对局时核心数为 `null`，结果为 `unknown`。局中未结算为 `ongoing`，暂停或零核心不能单独判负。收到终局标志但尚无胜方包时结果仍为 `unknown`，有胜方后按当前队伍显示 `victory` 或 `defeat`。

`inspect_region` 用 `r` 表示废料、`h` 表示钍。空矿点搜索只统计空地，不能据空列表断言全图没有该资源。`get_recipes` 支持方块名子串、`logistics` 和 `crafters`。精确匹配未建模的方块会给出 `kind: "cost_only"` 和基础造价，实际造价以本局校验为准。`audit_production` 的发电机 `missing_inputs` 列出空的必需单液体输入和缺失的筛选燃料，不能据一次快照推算持续供料。

入口类仍为 `mcp.MindustryMcpServer`。外部打包脚本需像 [setup.sh](scripts/setup.sh) 一样递归编译 `src/main/java` 下的 Java 文件，仅匹配 `src/main/java/mcp/*.java` 会漏掉业务包。

## 本地开发和回归测试

使用 JDK 17 和 v160.9 的 `server-release.jar`。执行过 `./scripts/setup.sh` 后可直接运行以下命令，也可通过 `MINDUSTRY_JAR` 指定已有依赖。

```bash
./scripts/test.sh
./scripts/test-mcp.py
DEV_BOT_NAME=DevBot ./scripts/dev.py run
```

`test.sh` 在临时目录编译并生成固定测试地图，由 [RegressionSuite](src/test/java/mcp/RegressionSuite.java) 统一运行各模块测试，覆盖物流、采矿、产线规划、分批施工、采样、敌军寻路、岸防和自主行为。`test-mcp.py` 使用 Python 3 标准库启动独立的回环 HTTP 实例，检查工具声明和调用。两者都不连接游戏服。

`dev.py` 需要 Python 3，每次启动重新编译并连接本机游戏服。默认游戏端口 6567，MCP 仅监听回环地址，默认端口 8767。可用 `DEV_GAME_PORT`、`DEV_MCP_PORT` 和 `DEV_MODS` 覆盖端口与模组声明。开发实例使用 `build/dev/` 内的独立配置和随机令牌。停止时退出前台进程，重新运行即可加载源码变更。开发实例与其他玩家共享同一局的建筑和库存。

另开终端调用开发实例，使用自定义 MCP 端口时同步设置 `DEV_MCP_PORT`。

```bash
./scripts/dev.py call get_status
./scripts/dev.py call route_conveyor '{"from_x":10,"from_y":10,"to_x":20,"to_y":10,"dry_run":true}'
```

## 建造与物流约定

参阅[物流布局与排障](docs/logistics.md)和[运输机制与受阻流向](docs/mechanics/transport.md)，了解分流、桥接、供弹与配方平衡。施工预检会拦截[钻头分料、异种产物串带和工厂回灌](docs/logistics.md#避免钻头分料与工厂回灌)，`allow_merge` 不能跳过这些检查。

### 选择规划方式

| 目标 | 工具与输入 | 需要另行处理 |
| --- | --- | --- |
| 从采矿到交货 | [`plan_production`](docs/factory-layout.md) 指定选区、产品和每秒产量，优先把加工区放在矿区与交付点之间 | 接电，核实原料与成品的实际吞吐 |
| 只排工厂 | [`plan_factory_array`](docs/factory-array.md) 指定首排外侧原料入口、产品、台数和带型 | 逐排接通原料、成品和所需电力，保留门背面的空格 |
| 整片矿区出货 | [`plan_production`](docs/planner.md#整片直采) 指定原矿并省略每秒产量（`x,y` 可省略，自动选最近安全矿脉并接通未接线旧钻） | 复核分线和剩余矿格 |
| 精选蓝图与自定义 Base64 | [`blueprint`](docs/blueprint.md) 先 `list` 再 `find_site` 或 `preview` | 交 `validate_plan`/`execute_plan` 施工，按 `ports` 接线与供电 |
| 军团与兵厂指挥 | [`list_units` / `command_units`](docs/squad.md) | 排兵移动/集火、`mono` 自动采矿、`poly` 自动修重建与兵厂集结点 |

要从矿区供应四台满载硅厂，可用 `plan_production` 预览 `{"x":14,"y":16,"radius":14,"product":"silicon","target_per_sec":6}`。将中心和半径调到能覆盖相对的煤区、沙区和中间空地。规划器先尝试[整组预留进出料通道](docs/group-planning.md)，建成后需要外接电力。

只预览三台共线硅厂时，向 `plan_factory_array` 传入 `{"x":8,"y":8,"product":"silicon","count":3,"belt":"titanium-conveyor"}`。沿 `groups` 中每排端口的 `extension` 延伸。满载每秒需 9 沙和 4.5 煤。缺沙时先检查末台，前两台运转正常也可能掩盖末台停工。

### 从目标产量到现场验收

1. 用 `analyze_capacity` 估算目标需求。已知供料时传入每秒速率。未知供给不参与限速。
2. 用 `plan_production` 指定选区中心和产品。开发矿区时省略 `target_per_sec`，按[整片直采](docs/planner.md#整片直采)规划钻位和多条出货线。按需生产铜、铅、石墨、硅和钢化玻璃时传入每秒目标。它只在空地规划，不改旧线或铺电网。检查 `batch_ready`、`executable` 及外部供电和收料条件。
3. 用 `analyze_logistics` 或 `trace_item_flow` 叠加预览最多 512 项计划，注意截断和未知出口。静态连通不能保证实际吞吐。
4. 取规划结果的 `plans` 和 `allow_merge`，先用 `validate_plan` 检查整单，再用 `execute_plan` 提交。直接转发整个规划结果会保留 `dry_run: true`。用 `inspect_task` 查进度。同机回援结束后施工自动继续。换机中断且 `resumable: true` 时，将原 `task_id` 交给 `resume_task` 重新校验并续建，或用 `cancel_task` 结束任务。详见[分段施工](docs/construction.md)。
5. 用 `audit_production` 检查 `ore_patches` 中仍可扩建的矿脉。用 `sample_production` 的 `start` 和 `status` 区分短期缓存、持续缺料、欠电和成品积压。实际交货另查收料端。

只选钻位时用 [`pack_drills`](docs/drill-packing.md)。先排两行满钻，再沿出口补少量边角钻。用 `efficiency_pct` 看钻头占地中有多少格产出目标矿，用 `coverage_pct` 看选区内矿格开采比例。两者都不表示实际入库率。需要同时规划运回核心的传送带时用 `plan_production`。

### 手工建造

- `route_conduit` 为水、油、冷冻液等规划隔离导管路线，默认 `dry_run: true`，支持 `liquid-junction` 交叉和一对 `bridge-conduit` 液桥，见[液体管网路由](docs/conduit-routing.md)。
- `route_conveyor` 的起点是空取料格或已有己方传送带。已有起点保留原朝向。向核心或工厂供料时，终点应指定建筑占地内的坐标。空终点沿到达方向出料，不自动向核心转向。
- `dry_run: true` 只预览，返回的 `plans` 按起点至终点排列。默认允许在一至两条直线上放交叉器，`allow_junctions: false` 禁止替换旧带。无法避开侧向来料时可能无解。
- `route_conveyor` 可用 `allow_bridges: true` 启用[自动架桥](docs/bridge-routing.md)，限一对新桥。要保留所有旧带，同时关闭 `allow_junctions`。
- `get_status` 额外返回精简 `construction_task`（在建任务状态、进度与阻塞原因）和 `power_alert`（欠电网数、失电负载与关键受影响数），减少重复查询。
- 单格与批量计划每项可选 `bridge_to`、`config_item`、`config_unit` 或 `config_logic` 之一。无效配置会被拒绝，接收端须存在或有有效计划。已建成的友方建筑可用 `configure_block` 手动配置物品/液体筛选、兵厂产线、电杆连线、受控逻辑模板（`set_logic_template`）与开关。参见[施工配置校验](docs/build-config.md)。
- `queue_build` 和 `batch_build` 接受 `rotation` 或 `rot`，0、1、2、3 分别表示东、北、西、南。两字段同时出现时必须一致。多条带向同一条带输入默认拒绝，有意合流时在工具参数顶层传 `allow_merge: true`。对顶和当前单位队列占地冲突始终拒绝。批量建造在核心库存不足时返回 `missing_cost`，整批不入队。
- 校验使用调用时的地图与当前单位队列。铺带检查相邻输入、钻头分料和工厂回灌，不能锁定其他玩家的计划。`batch_build` 只向当前机体追加，核对 `unit_id`、`queue_before`、`queue_after` 和 `queued`。换机后该批次不能用 `resume_task` 恢复，要比对现场再补缺口。

## 波次预警与前线供电

首波前和波间调用 `get_enemies`，用 [`next_wave`](docs/wave-forecast.md) 核对倒计时、各入口的陆海空兵力和特殊移动类型。预测不全时 `totals` 为 `null`，仍需检查陆路和空袭。

用 [`audit_power`](docs/power-link.md#按分网查失电) 按电网核对发电、当前需求、储能和失电负载。与 `get_status.power` 一样，每秒速率按 60 个游戏刻换算，保留建筑加速和减速。分网之间不能抵扣缺口。

用 [`plan_power_link`](docs/power-link.md) 从己方电源或电力节点 `from_x,from_y`（可省略，自动选最近在线电源）查到前线电炮 `x,y`。先分清同网欠电和异网断线，再预览中继。完工后复查 `connected` 和 `target.delivery`，逐段核对需手连的节点。

## 陆路防线与战损抢修

用 [`plan_ground_funnel`](docs/ground-funnel.md) 指定一至四个保留的通道和候选侧墙，对比建墙前后同一批来路。确认主口两侧火力就绪，避开绕行、换目标或停墙攻击的方案。

用 `plan_ground_defense` 的 `action: "audit"` 检查核心和交通线。用 `action: "plan"` 并指定出生冲击区外的可守出口为防区中心 `x,y`，取得[陆防蓝图与首批弹药清单](docs/ground-defense.md)。陆防和岸防默认 `forward: true`，在选区内优先争取较早的连续火力覆盖，设为 `false` 可对照原评分。该开关不会移动选区，省略陆防中心仍以核心为中心。建成装弹后分别复查前沿与后方，核对漏防和实际战果。

比较 `current` 与 `without_power`，沿每条路线检查 `nearest_core_gap`。用 `blackout: true` 按断电覆盖预览补炮。结合 `affordable_blocks`、`stock_limited_blocks` 和 `stop_reason` 判断能否补防。

战后用 `plan_repairs` 预览[战损重建清单](docs/repair.md)。有必要时传入本局已建成并验收的旧 `plans` 辅助定位断带。查 `skipped[].detail` 的冲突原因，只将返回的缺口及 `allow_merge` 交给施工工具复核，完工后检查收料端。`power_nodes` 中的历史端点供核对，重建后需另查实际通电情况。

## 防空线

用 [`plan_air_defense`](docs/air-defense.md) 指定横跨来袭方向的起止点，检查海陆上空的连续覆盖和后方设施。预览铅弹分裂炮方案，实建、装弹后复查 `current.continuous` 和 `current.inner_uncovered`。

## 海岸防线

用 `predict_enemy_routes` 预览舰艇或普通陆军的[静态来路](docs/coastal-defense.md#预测敌军来路)。用 `inspect_region` 的 `terrain` 查看深浅水，结合 `get_enemies` 的可见舰艇与刷怪标记选择防区。先用 `plan_coastal_defense` 的 `action: "audit"` 查当前射程和缺弹缺电，再用 `action: "plan"` 预览岸炮、挡墙和补给口。建成后仍需装弹并复核，见[海岸防线规划与验收](docs/coastal-defense.md)。

## 自主行为

所有模式默认关闭。用 `get_status` 查看 `autonomy` 的当前模式和上次切换、`driver_action` 以及各模块的详细状态。只需下达一次命令，客户端在主线程持续执行。换图、断线或换队时清空自主设置。同局重生会保留驻守、巡逻、索敌、撤退和采矿配置，原单位的运输和回收任务终止。

[常规调度优先级](docs/autonomy-control.md)依次为施工、指定移动、暂停、低血撤退、战斗、驻守或巡逻、定点运输、循环补弹、遗迹回收、采矿。高优先级任务占用机体时，低优先级任务等待。持续驻守会阻止后勤任务接管。已经提交的施工计划用 `cancel_task` 单独取消。

开启[漏防回援](docs/intercept.md)时，调用一次 `set_auto_target` 并传入 `{"enabled":true,"intercept":true,"fire":true}`，保护己方所有核心周围 32 格。机体可临时中断施工和补弹，越过守点边界迎击，清场后恢复可执行的任务。指定移动、自主暂停和低血撤退优先于回援。传入 `x,y` 改为只守一个指定点。重新调用会完整替换配置。

| 工具 | 用法 |
| --- | --- |
| `control_autonomy` | `action` 默认为 `status`。`pause` 暂停并保留设置，`resume` 解除暂停，`stop` 清空自主任务并保留暂停开关、手动移动和建造队列。 |
| `get_enemies` | 按距离返回客户端可见的敌人格坐标、世界坐标、阵营、血量与目标类型。`domain` 区分舰艇、空军和地面单位，并给出武器射程和可攻击目标。`visible_naval` 与 `visible_units` 均为区域过滤前计数。可选中心格 `x,y`、半径 `radius`、`limit`（1–100）、`include_buildings`。`spawn_tiles` 为刷怪标记，服务端 `wave_enemies` 和本机 `visible_units` 的统计范围不同。`next_wave` 按同步规则估计下一波，不受区域过滤限制。进攻图传 `attack_recon: true` 可额外分析敌核心八方位火力缺口、关键发电节点与敌方兵厂。 |
| `set_guard` / `set_patrol` | [驻守与巡逻](docs/guard-patrol.md)共用一条路线。指定守点或 2–16 个巡逻点，切换时替换上一条路线。单独配置索敌和开火。 |
| `set_auto_target` | [索敌与追击](docs/combat-tactics.md)默认只瞄准。`fire` 和 `chase` 分别授权开火和飞行追击，`standoff` 调整期望射距。 |
| `set_auto_retreat` | [低血撤退](docs/retreat.md)默认在血量降至 30% 时撤离，达到 80% 后恢复。没有可用维修设施时先回核心附近避险，核心本身不提供治疗，脱离威胁且无新伤害或新修理点后自动释锁恢复施工。 |
| `set_auto_mine` | [自动采矿](docs/mining.md)可指定矿种 `item` 或核心库存目标 `targets`，省略时优先补充默认可采矿种中库存较低的物品。 |
| `supply_items` | [定点运输](docs/supply.md)从己方核心向指定工厂或炮台运送限定数量的物品，支持保留核心库存。 |
| `rearm_turrets` | [区域循环补弹](docs/rearm.md)优先空炮。指定 `x,y` 和 `item` 或 `items`，先预览再用 `action: "start"` 启动。 |
| `salvage_ruins` | [回收中立遗迹](docs/salvage.md)按白名单和收益选定一批目标，拆除前再次核对。拆除后无法复原。 |

`set_*` 工具使用 `enabled` 开关。运输与回收默认 `preview`，以 `action: "start"` 启动，`status` 查询，`stop` 结束。已发出的物品请求无法撤销。

例如先在地图内指定守点，再单独开启射程内开火。需要飞行追击时再显式加入 `"chase":true`。

```bash
./scripts/dev.py call set_guard '{"enabled":true,"x":12,"y":16,"radius":10}'
./scripts/dev.py call set_auto_target '{"enabled":true,"fire":true}'
./scripts/dev.py call control_autonomy '{"action":"pause"}'
```
