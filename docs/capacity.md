# 供需配比与瓶颈

`analyze_capacity` 根据 Mindustry v160.9 原版方块和给定的供给速率估算稳态产能上限。工具只读内容定义，不读取地图、库存、电网或建造队列。实际开工率和物流阻塞可结合 [物流排障指南](logistics.md) 核对。

## 输入

必填 `product` 和 `target_per_sec`，目标为每秒所需的成品数，必须大于零。下表为单台满载值，物品均以个/秒计。

| product | 方块 | 产量 | 原料 | 每秒耗电 |
| --- | --- | ---: | --- | ---: |
| `silicon` | `silicon-smelter` | 1.5 | 煤 1.5、沙 3 | 30 |
| `graphite` | `graphite-press` | 2/3 | 煤 4/3 | 0 |
| `metaglass` | `kiln` | 2 | 铅 2、沙 2 | 36 |
| `copper`、`lead` | `mechanical-drill` | 240/650 | 同种矿 4 格 | 0 |

- `factory_count` 指定参与计算的设备台数，省略时使用达到目标所需的最少整机数。两种台数均须在 1 至 2147483647 之间。
- `supply` 是供给整组设备的每秒原料数对象，只接受对应配方的原料键，如 `coal`、`sand`、`lead`。采矿不需要输入物品，可省略此项。
- `power_available_per_sec` 是分配给整组设备的每秒可用电量。原版 `ConsumePower.display` 用 `consPower.usage × 60` 将每 tick 用量转为 `StatUnit.powerSecond`。硅冶炼厂每 tick 用 0.5，每秒用 30。电池存量不能直接作为每秒供电。

供给和供电可以为零。所有数值须为有限 JSON 数字。参数错误时返回 `ok: false` 和 `error`。

## 读懂结果

```json
{"product":"silicon","target_per_sec":1.5,"supply":{"coal":1.2,"sand":3}}
```

单台硅冶炼厂受煤限制，持续产量上限为 1.2，满载效率为 80%，每秒少产 0.3。按此速率每秒消耗 2.4 沙，剩余 0.6 沙可能积压。此例未提供电量，`unknown_supply` 包含 `power`，达到上述产量还需每秒供电 24。

| 字段 | 口径 |
| --- | --- |
| `required_factory_count`、`factory_count` | 前者按目标除以单台产量向上取整，后者是本次估算采用的台数。 |
| `per_factory_per_sec`、`capacity_per_sec` | 单台和整组设备的满载产量。 |
| `inputs_per_sec`、`power_needed_per_sec` | 整组满载时的每秒需求。 |
| `target_inputs_per_sec`、`target_power_per_sec` | 刚好达到目标所需的平均供给，未取整。 |
| `sustainable_per_sec`、`efficiency_pct` | 将已知供给分别除以对应单台需求，与设备台数取最小值，再乘单台产量。效率是持续产量占整组满载产量的百分比。目标不限制产量。 |
| `used_per_sec`、`power_used_per_sec` | 按持续产量估算的平均消耗。 |
| `shortfall_per_sec`、`shortage_per_sec`、`power_shortage_per_sec` | 相对目标的成品、原料、供电缺口，负值按零计。 |
| `backlog_per_sec` | 各原料已知供给超过平均消耗的部分。实际积压量还取决于分流、仓储和上游停机。 |
| `bottlenecks`、`unknown_supply` | 前者列出达到最小值的所有限制项，包括台数 `factory_count`、原料名或 `power`。后者列出未提供的必要供给，这些项不参与取最小值，相应的缺口与积压为 `null`。 |

结果的 `model` 为 `steady_state_upper_bound`。默认标准速度、均匀供料、下游畅通，不计预热、液体加速、超速、传送带吞吐和电网动态。机械钻按四格同矿满铺估算，返回 `ore_tiles_per_drill` 和 `per_tile_per_sec`。覆盖不满时，用每格速率乘以实际主矿格数。

## 规划器复用

原版内容初始化后，在游戏主线程调用包内 `CapacityAnalysis.recipe(product)` 获取只读单台配方。可读取 `block()`、`inputsPerSec()`、`outputPerSec()`、`powerPerSec()`、`oreTiles()`，用 `factoriesFor(target)` 计算整机数。未知产品或无效目标抛出 `IllegalArgumentException`。

`CapacityAnalysis.drillPerTile(Drill, Item)` 返回无加速的每格速率 `60 / drill.getDrillTime(item)`，超出等级或受禁采限制时返回零。`drillPerTile(String item)` 默认使用机械钻。调用方负责检查矿格、主矿种和可放置性。
