# 单格与批量施工配置

`queue_build` 在顶层接收一项施工计划，`batch_build` 在 `plans` 数组中接收多项。每项可省略配置，或在 `bridge_to`、`config_item`、`config_unit` 中选一个。显式写入 `null` 也会触发校验。两种工具都只在顶层接受布尔值 `dry_run`。

## 示例

用 `queue_build` 预览按铜筛选的分类器。

```json
{"block":"sorter","x":16,"y":10,"config_item":"copper","dry_run":true}
```

用 `batch_build` 预览一对传送带桥和一个卸载器。发送端指向接收端的**绝对格坐标**。两端可以交换数组顺序，实际入队仍按输入顺序。

```json
{
  "dry_run": true,
  "plans": [
    {"block":"bridge-conveyor","x":8,"y":10,"bridge_to":[12,10]},
    {"block":"bridge-conveyor","x":12,"y":10},
    {"block":"unloader","x":18,"y":10,"config_item":"lead"}
  ]
}
```

## 校验规则

- `block` 为方块名。`x`、`y`、`rotation`、`rot` 和桥目标坐标使用 JSON 整数，拒绝字符串、布尔值、小数和超出 32 位有符号整数范围的数值。朝向、占地、物流和批量造价规则见 [README](../README.md#建造与物流约定)。
- `bridge_to` 必须恰有两个坐标。原版 v160.9 的 `ItemBridge` 包含物品桥与液体桥。普通桥最远 4 格，相位桥最远 12 格，必须同排或同列、位于地图内且两端不同格。质量驱动器和按朝向自动连接的管道桥不接受该字段。
- 接收端须为同型号的己方现有桥、本批计划或当前单位队列中仍可放置的桥。待拆除、换成其他方块、直接回指发送端的目标均拒绝。允许接收端继续指向第三座桥。入队时将绝对坐标转换为原版 `Point2` 相对偏移。
- `config_item` 只适用于注册了 `Item` 配置的方块，例如分类器、反向分类器和卸载器。使用非空内部物品名，忽略首尾空白和大小写。按原版 `ItemSelection` 排除未解锁、当前星球不可用或隐藏的物品。物品配置不要求库存中已有该物品。
- `config_unit` 适用于 `UnitFactory` 兵厂（例如 `ground-factory`、`air-factory`、`naval-factory`），使用工厂配方内的兵种名并拒绝被规则禁用的兵种。

## 配置已建成的建筑 (`configure_block`)

`configure_block` 通过原版 `Call.tileConfig` 查看或修改已建成的友方建筑（支持传入多格建筑任一占位格，自动定位锚点；`dry_run: true` 仅预览）：

- `inspect`（默认只读）：输出当前物品/液体筛选、兵厂当前兵种与可选兵种、电杆链接、桥目标或开关状态。
- `set_item` / `set_liquid`：修改分类器、卸载器、源等筛选。
- `set_unit` / `set_unit_command`：切换兵厂产线兵种与默认出厂指令。
- `power_link` / `power_unlink`：手动连接或断开电杆与目标供电建筑（检查超距、`max_links`、绝缘阻断，重复操作幂等）。
- `bridge_link` / `set_switch` / `clear`：连接或清空物品/液体桥、切换逻辑开关、清空配置。

## 返回值与限制

单格配置错误返回 `ok: false` 和 `error`。批量计划错误保留从零开始的 `plan[i]` 下标，返回 `errors` 和 `queued: 0`。批量的 `valid_count` 和 `total_cost` 仅统计通过单项与接收端校验的计划，仍须检查整批 `ok`。预览和实际提交使用相同校验，预览与校验失败都保留原队列。

旧调用中被静默忽略的无效配置现在会导致拒绝。不要把 `inspect_region` 的空配置直接复制到计划中。仅在发送端填写桥目标，省略接收端的空字段。

校验采用调用时的地图、规则和当前单位队列。它不锁定其他玩家的操作，也不保证建造完成、供电、桥网吞吐或特定建筑的运行时配置权限。入队后按[物流指南](logistics.md)回读支持的建筑，确认实际配置。
