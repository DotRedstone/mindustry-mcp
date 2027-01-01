# 物流诊断与物品追踪

两个接口在游戏主线程读取客户端当前可见的己方建筑。分析只使用本次快照和显式传入的计划，不写世界、单位队列或建筑配置。物流布局示例见[物流指南](logistics.md)。

| 工具 | 必填 | 选填 |
| --- | --- | --- |
| `analyze_logistics` | 中心格 `x,y` | `radius` 为正方形格半径，默认 10，范围 0–32。覆盖到任一占地格就纳入整座建筑。 |
| `trace_item_flow` | 出料起点格 `x,y` | `item` 为物品内部名，如 `copper`。沿出料方向追踪，不受区域半径限制。 |

两者均接受 `plans`、`max_nodes`（1–256，默认 256）和 `limit`（1–128，默认 96）。坐标、半径和数量均为整数。无效参数或追踪起点没有己方建筑时返回 `ok:false` 与 `error`。

以下参数可用于预览一处十字交叉。两条线的传送带应沿各自的来料方向直通。

```json
{
  "x": 9, "y": 10, "item": "copper",
  "plans": [
    {"x": 9, "y": 10, "block": "conveyor", "rotation": 0},
    {"x": 10, "y": 10, "block": "junction"},
    {"x": 11, "y": 10, "block": "conveyor", "rotation": 0},
    {"x": 10, "y": 9, "block": "conveyor", "rotation": 1},
    {"x": 10, "y": 11, "block": "conveyor", "rotation": 1}
  ]
}
```

将相同的 `plans` 传给以 `(10,10)` 为中心、`radius:1` 的区域诊断可检查两条线。也可使用 `route_conveyor` 预览结果中的 `plans`。上限 512 项，支持 `rotation` 或 `rot`、绝对坐标 `bridge_to:[x,y]` 和 `config_item`。计划按新建筑处理，默认启用，未指定配置时为空。拒绝越界、计划间重叠、覆盖其他阵营建筑和局部替换多格建筑。预览不合并现有施工队列，不检查资源、地形、可替换性或可建造性。

## 读取结果

- `mode` 为 `area` 或 `trace`，`preview` 表示传入了计划。先看 `truncated`。达到状态数或任一结果数组上限而省略内容时为真。此时不能从缺失项推断安全，宜缩小区域或从末段继续追踪。
- `visited` 统计访问状态数。`nodes` 描述建筑中心、计划标记、物品和必要的来料方向。`edges` 用 `from/to` 坐标及 `in/dir` 标明从来料到出料的转向。0、1、2、3 依次为东、北、西、南，`in:-1` 表示无需或缺少来料方向。仅重复进入当前路径上的同一状态才判为 `loop`。
- `sources` 包括起点、生产端、物流库存线索和跨界来料。空带无已识别输入时可见 `open_input`。显式指定物品表示假设从该点发送，未指定时优先使用库存、生产配方、钻头主矿或筛选配置。无法推断时 `item:null`。从交叉器或门起步仅尝试相邻可能的来料，无法确定时报告 `unknown_input`。
- `exits` 标出接收端、区域边界和无法继续推断的建筑。进入工厂即结束该物品的路径，区域诊断会另起路径分析产物。物品与已知生产端输出不符时报告 `wrong_output`。
- `confidence` 的 `known` 仅确认局部拓扑、配置或快照事实，`possible` 依赖来料、轮转或拥堵，`unknown` 表示证据不足。追踪中的可选分支会把后续边和出口也标为可能。区域分析逐段判断，不能把多段局部结果当作持续到货证明。

## 判定边界

| `issues` 类型 | 判据与限制 |
| --- | --- |
| `dead_end`、`head_on` | 找不到可接收的后继、输入方向或已知物品不符，或两条带相向。空终点也可能是预留接口。装甲带允许侧向输送带输入，其他来源需从背面进入。 |
| `factory_feedback` | 工厂产物沿路径回到原厂且被拒收。问题坐标为被阻的末端，`factory` 是来源工厂坐标。回查横向贴厂的带格，参见[侧卸检查](logistics.md#避免钻头分料与工厂回灌)。 |
| `mixing` | 同一物流库存可见多种物品为已知混料。多个不同上游进入共用通道只提示风险，即使当前物品相同也保留。追踪额外检查相邻指入带，不递归追溯旁路。无法判断合流是否符合设计意图。 |
| `bottleneck` | 汇流、传送带标称速度下降、带上已有三件物品或堵塞热度超过 0.5。仅提示潜在瓶颈，不计算净吞吐。 |
| `invalid_bridge` | 链接越界、非同轴、反向互连、类型不兼容或孤立桥。按叠加后的链接重算来桥方向。有效发端不接目标方向的本地来料，末端避开所有来桥方向，链式桥继续沿链接传输。 |
| `instant_chain`、`loop` | 连续第三个瞬时元件被阻断。分流形成的循环只提示可能回流，分支汇合本身不构成循环。 |

交叉器沿来料方向直通，分方向处理。分类器根据物品、反向属性及启用状态选直行或两侧，缺少物品时保留可能分支。溢流门区分 `preferred` 和 `fallback`。路由器及分配器枚举周边候选，允许相邻路由器回流。堆叠传送带、管道式运输、质量驱动器等未完整建模的运输在未知出口停止。分析不模拟供电、时序、玩家控制、动态库存容量和下游反压。未发现问题不能保证实际可通行或满速运行。

原版机制依据 v160.9 的 [Conveyor](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Conveyor.java)、[Junction](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Junction.java)、[ItemBridge](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/ItemBridge.java)、[Router](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Router.java)、[Sorter](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Sorter.java) 和 [OverflowGate](https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/OverflowGate.java)。
