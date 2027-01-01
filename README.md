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

## 已内置 MCP 工具（34 个）

| 分类 | 工具名 | 作用 |
| :--- | :--- | :--- |
| 联机管理 | `connect` / `disconnect` | 动态连入或退出任意 Mindustry `v160.9` 服务器 |
| 态势感知 | `get_status` / `find_ores` / `inspect_region` | 读取波次、库存、电网、矿脉聚簇与区域 ASCII 地图 |
| 量化工程 | `get_recipes` / `analyze_capacity` / `audit_production` / `pack_drills` | 配方速率、[供需配比与瓶颈](docs/capacity.md)、实时开工率与漏料、钻头布局 |
| 物流诊断 | `analyze_logistics` / `trace_item_flow` | [检查区域物流、预览计划并追踪物品](docs/flow.md) |
| 规划与验收 | `plan_production` / `sample_production` | [从矿区规划产线](docs/planner.md)、[持续观察工厂与钻头](docs/sampling.md) |
| 建造与移动 | `queue_build` / `batch_build` / `queue_deconstruct` / `route_conveyor` / `move_to` | 单格/批量原子校验建造、拆除、自动寻路拉传送带、平滑飞行 |
| 分段施工 | `validate_plan` / `execute_plan` / `inspect_task` / `cancel_task` | [预览、分批建造、现场复核与续建](docs/construction.md) |
| 寻路与海岸防线 | `predict_enemy_routes` / `plan_coastal_defense` | [审计对舰和对空覆盖、预览阵地与首批补给](docs/coastal-defense.md) |
| 自主调度与防守 | `control_autonomy` / `get_enemies` / `set_guard` / `set_patrol` / `set_auto_target` / `set_auto_retreat` | 暂停、恢复、停止、敌情、驻守、巡逻、追击与撤退 |
| 自主后勤 | `set_auto_mine` / `supply_items` / `salvage_ruins` | 单位采矿、定点运输与中立遗迹回收 |
| 互动 | `send_chat` | 游戏内公屏发言 |

## 本地开发和回归测试

使用 JDK 17 和 v160.9 的 `server-release.jar`。执行过 `./scripts/setup.sh` 后可直接运行以下命令，也可通过 `MINDUSTRY_JAR` 指定已有依赖。

```bash
./scripts/test.sh
./scripts/test-mcp.py
DEV_BOT_NAME=DevBot ./scripts/dev.py run
```

`test.sh` 在临时目录编译并生成固定测试地图，覆盖物流、产能、产线规划、分批施工、采样和自主行为。`test-mcp.py` 使用 Python 3 标准库启动独立的回环 HTTP 实例，检查工具声明和调用。两者都不连接游戏服。

`dev.py` 需要 Python 3，每次启动重新编译并连接本机游戏服。默认游戏端口 6567，MCP 仅监听回环地址，默认端口 8767。可用 `DEV_GAME_PORT`、`DEV_MCP_PORT` 和 `DEV_MODS` 覆盖端口与模组声明。开发实例使用 `build/dev/` 内的独立配置和随机令牌。停止时退出前台进程，重新运行即可加载源码变更。开发实例与其他玩家共享同一局的建筑和库存。

另开终端调用开发实例，使用自定义 MCP 端口时同步设置 `DEV_MCP_PORT`。

```bash
./scripts/dev.py call get_status
./scripts/dev.py call route_conveyor '{"from_x":10,"from_y":10,"to_x":20,"to_y":10,"dry_run":true}'
```

## 建造与物流约定

参阅[物流布局与排障](docs/logistics.md)和[运输机制与受阻流向](docs/mechanics/transport.md)，了解分流、桥接、供弹与配方平衡。

### 从目标产量到现场验收

1. 用 `analyze_capacity` 估算目标需求。已知供料时传入每秒速率。未知供给不参与限速。
2. 用 `plan_production` 指定选区中心和产品。开发矿区时省略 `target_per_sec`，按[整片直采](docs/planner.md#整片直采)规划钻位和多条出货线。按需生产铜、铅、石墨、硅和钢化玻璃时传入每秒目标。它只在空地规划，不改旧线或铺电网。检查 `batch_ready`、`executable` 及外部供电和收料条件。
3. 用 `analyze_logistics` 或 `trace_item_flow` 叠加预览最多 512 项计划，注意截断和未知出口。静态连通不能保证实际吞吐。
4. 取规划结果的 `plans` 和 `allow_merge`，先用 `validate_plan` 检查整单，再用 `execute_plan` 提交。直接转发整个规划结果会保留 `dry_run: true`。用返回的 `task_id` 查询或取消。取消会保留已建成的建筑，续建需重新提交原计划。
5. 用 `audit_production` 检查 `ore_patches` 中仍可扩建的矿脉。用 `sample_production` 的 `start` 和 `status` 区分短期缓存、持续缺料、欠电和成品积压。实际交货另查收料端。

### 手工建造

- `route_conveyor` 的起点是空取料格或已有己方传送带。已有起点保留原朝向。向核心或工厂供料时，终点应指定建筑占地内的坐标。空终点沿到达方向出料，不自动向核心转向。
- `dry_run: true` 只预览，返回的 `plans` 按起点至终点排列。默认允许在一至两条直线上放交叉器，`allow_junctions: false` 禁止替换旧带。无法避开侧向来料时可能无解。
- `route_conveyor` 可用 `allow_bridges: true` 启用[自动架桥](docs/bridge-routing.md)，限一对新桥。要保留所有旧带，同时关闭 `allow_junctions`。
- 单格与批量计划每项可选 `bridge_to` 或 `config_item` 之一。无效配置会被拒绝，接收端须存在或有有效计划。参见[施工配置校验](docs/build-config.md)。
- `queue_build` 和 `batch_build` 接受 `rotation` 或 `rot`，0、1、2、3 分别表示东、北、西、南。两字段同时出现时必须一致。多条带向同一条带输入默认拒绝，有意合流时在工具参数顶层传 `allow_merge: true`。对顶和当前单位队列占地冲突始终拒绝。批量建造在核心库存不足时返回 `missing_cost`，整批不入队。
- 校验使用调用时的地图与当前单位队列。手工铺带只检查直接相邻的带子，无法推断桥接网络中传送的物品，也不能锁定其他玩家的计划。`queued` 表示已入队，施工完成后用 `inspect_region` 回读。

## 海岸防线

用 `predict_enemy_routes` 预览舰艇或普通陆军的[静态来路](docs/coastal-defense.md#预测敌军来路)。用 `inspect_region` 的 `terrain` 查看深浅水，结合 `get_enemies` 的可见舰艇与刷怪标记选择防区。先用 `plan_coastal_defense` 的 `action: "audit"` 查当前射程和缺弹缺电，再用 `action: "plan"` 预览岸炮、挡墙和补给口。建成后仍需装弹并复核，见[海岸防线规划与验收](docs/coastal-defense.md)。

## 自主行为

所有模式默认关闭。用 `get_status` 查看 `autonomy` 的当前模式和上次切换、`driver_action` 以及各模块的详细状态。只需下达一次命令，客户端在主线程持续执行。换图、断线或换队时清空自主设置。同局重生会保留驻守、巡逻、索敌、撤退和采矿配置，原单位的运输和回收任务终止。

[调度优先级](docs/autonomy-control.md)依次为施工、指定移动、暂停、低血撤退、战斗、驻守或巡逻、定点运输、遗迹回收、采矿。高优先级任务占用机体时，低优先级任务等待。持续驻守会阻止后勤任务接管。已经提交的施工计划用 `cancel_task` 单独取消。

| 工具 | 用法 |
| --- | --- |
| `control_autonomy` | `action` 默认为 `status`。`pause` 暂停并保留设置，`resume` 解除暂停，`stop` 清空自主任务并保留暂停开关、手动移动和建造队列。 |
| `get_enemies` | 按距离返回客户端可见的敌人格坐标、世界坐标、阵营、血量与目标类型。`domain` 区分舰艇、空军和地面单位，并给出武器射程和可攻击目标。`visible_naval` 与 `visible_units` 均为区域过滤前计数。可选中心格 `x,y`、半径 `radius`、`limit`（1–100）、`include_buildings`。`spawn_tiles` 为刷怪标记，服务端 `wave_enemies` 和本机 `visible_units` 的统计范围不同。 |
| `set_guard` / `set_patrol` | [驻守与巡逻](docs/guard-patrol.md)共用一条路线。指定守点或 2–16 个巡逻点，切换时替换上一条路线。单独配置索敌和开火。 |
| `set_auto_target` | [索敌与追击](docs/combat-tactics.md)默认只瞄准。`fire` 和 `chase` 分别授权开火和飞行追击，`standoff` 调整期望射距。 |
| `set_auto_retreat` | [低血撤退](docs/retreat.md)默认在血量降至 30% 时撤离，达到 80% 后恢复。没有合适维修设施时在核心附近等待，核心本身不提供治疗。 |
| `set_auto_mine` | [自动采矿](docs/mining.md)可指定矿种 `item` 或核心库存目标 `targets`，省略时优先补充默认可采矿种中库存较低的物品。 |
| `supply_items` | [定点运输](docs/supply.md)从己方核心向指定工厂或炮台运送限定数量的物品，支持保留核心库存。 |
| `salvage_ruins` | [回收中立遗迹](docs/salvage.md)按白名单和收益选定一批目标，拆除前再次核对。拆除后无法复原。 |

`set_*` 工具使用 `enabled` 开关。运输与回收默认 `preview`，以 `action: "start"` 启动，`status` 查询，`stop` 结束。已发出的物品请求无法撤销。

例如先在地图内指定守点，再单独开启射程内开火。需要飞行追击时再显式加入 `"chase":true`。

```bash
./scripts/dev.py call set_guard '{"enabled":true,"x":12,"y":16,"radius":10}'
./scripts/dev.py call set_auto_target '{"enabled":true,"fire":true}'
./scripts/dev.py call control_autonomy '{"action":"pause"}'
```
