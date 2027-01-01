# 持续生产采样

`mcp.production.ProductionSampler` 只读观察己方原版 `DrillBuild` 和 `GenericCrafterBuild` 及其子类。所有调用都在游戏主线程执行。工具分派调用 `sample(JsonValue args)` 并返回 JSON 字符串，游戏逻辑更新后每帧调用 `tick()`，换图和断线时调用 `reset()`。采样独立于单位存活和建造状态。

## 观察一个区域

以下三次调用分别开始采样、读取进度和提前停止。窗口自动结束时无需调用 `stop`。

```jsonl
{"action":"start","x":12,"y":16,"radius":6,"window_ticks":1800,"limit":16}
{"action":"status"}
{"action":"stop"}
```

- `start` 必填地图内整数格坐标 `x,y`。可选整数参数 `radius` 为 0–48 格，默认 12。`window_ticks` 为 60–10800，默认 1800。`limit` 为 1–32 栋，默认 16。参数越界返回 `ok:false`。
- 启动时按锚格 y、x 升序扫描圆内建筑一次。`radius:0` 精确选定锚格。检查 `found` 和 `truncated`，超限时可缩小范围。没有目标返回 `no_targets`。运行中重复启动返回 `already_running`，保留当前窗口。
- `status` 是默认动作，查询不会增加样本。状态包括 `idle`、`running`、`completed`、`stopped` 和 `targets_lost`。仅保留最近一个窗口的累计量，成功启动下一窗口或重置时清除。建筑消失、换队或被替换时标记 `target_lost` 并冻结该栋的历史数据，其余建筑继续采样。全部丢失时提前结束。

## 如何读报告

使用 `state.tick` 计时，暂停不采样。自启动起每 15 tick 一个采样段，取段内首次观察，窗口右端点不计入。时间跳跃时跳过空段，`missed_slots` 记录漏采段数。窗口 `samples` 是至少观察到一栋建筑的次数，各栋另有自己的分母。窗口进度看 `elapsed_ticks`，首末样本跨度看 `covered_ticks` 和按每秒 60 tick 换算的 `covered_seconds`。跨度包含中间的漏采时间。少于 9 次或跨度不足 120 tick 时 `insufficient_samples:true`，零样本时占比为 `null`。

`buildings` 中的占比按该栋样本数计算，范围为 0–100。多个条件可同时成立，不能相加推算停工率。

| 字段 | 观察口径 |
| --- | --- |
| `active_pct`、`full_efficiency_pct` | 已启用且效率分别大于 0、至少 0.999，钻头另需有矿。效率不反映全部预热、加速和出货过程。 |
| `missing_input_pct` | 至少一种必需物品不足下一批，或必需液体已空。排除可选助推剂。动态或非标准消耗可能无法识别，`partial_inputs` 标记未解析的必需消耗器。 |
| `low_power_pct` | 用电建筑的 `power.status` 低于 0.999，部分供电时仍可能开工。 |
| `output_blocked_pct` | 成品空间放不下下一批，或液体达到原版停产阈值。钻头按总库存和单次出矿量判断。 |
| `disabled_pct`、`no_ore_pct` | 建筑停用、钻头无可采矿。 |
| `inputs`、`outputs` | 按资源名记录建筑本地库存首值 `first`、末值 `last` 和差值 `delta`。各输入另报 `missing_pct`。 |

例如，石墨压缩机启动时有 4 个煤，短窗可能显示 100% 满效率。若随后煤降至 0，查看 `inputs.coal.idle_missing_tail_ticks`。在启用、有矿、无欠电、无成品堵塞时，末尾连续缺该原料且停机至少 9 个样本、跨度至少 120 tick，才标记 `sustained_shortage:true`。同一段无漏采记录中更早还观察到原料充足、无欠电和堵塞的满效率样本，才标记 `full_then_starved:true`。这是排查补给的线索，多种原料短缺、缺热等原因仍可并存。

证据来自客户端离散快照，可能受同步延迟和采样间隔影响。库存差同时受消耗、补给和转运影响，`measured_output_per_sec` 始终为 `null`。采样不读取核心库存，也不把配方额定值换算为实测产量。

## 离线回归

在 `RegressionSuite` 初始化并重置空地图后调用 `ProductionSamplerTest.run()`，用 `./scripts/test.sh` 运行。用例手动推进游戏时间和原版石墨压缩机，覆盖缓存耗尽、堵塞、欠电、暂停、漏采、替换、重置及同尺寸换图。联机同步质量需另行验证。
