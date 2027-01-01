# Serpulo 物品运输的选型与受阻流向

[物流概览与排障](../logistics.md)介绍工具用法。下文按原版 v160.9、同队、启用、无人接管、正常速度分析。表中速率是面板标称值（件/秒），时间按每秒 60 tick 计。布局由源码推演，未做游戏实测。

## 先确定来向和允许的出口

从西侧送入时，东为直行，南北为两侧。换入口要重算方向。能接收只表示下一格此刻允许交付，沿途缓冲可能掩盖末端堵塞。

| 目标 | 元件与选择顺序 | 受阻时 |
| --- | --- | --- |
| 轮流分配 | [路由器 R、2×2 分配器 A][router] 按物品种类各自轮询周边建筑 | 跳过拒收者。全堵时占住唯一库存，下一件也进不来 |
| 保直行 / 保侧线 | [溢流门 O / 反向溢流门 U][gate] 分别先试直行 / 两侧 | 首选均不可用才试另一组，全部拒收则留在上游 |
| 按物品分线 | [分类器 S / 反向分类器 I][sort] 匹配物走直行 / 两侧，其余物走另一组 | 不跨组改道。未设物品时全部不匹配，S 全走侧面，I 全直行 |
| 交叉或隔开两扇门 | [交叉器 +][junction] 按四个行进方向分别排队，只出对面 | 对面有己方建筑且队列未满即可进入。队首出不去就等，本方向满后才拒收，其他方向独立 |

- O、U、S、I 选侧面时，只有一侧能收就选它。两侧都能收才按来向交替，实际交付才翻转选择位。逻辑禁用会反转它们的选择条件，不能当作关闸。
- 沿实际路径检查连续的 `instantTransfer`。中间元件发现来源与候选出口都是瞬传元件，就排除这一出口。转弯、混搭也计数。例如 `> O S U >` 不能直穿三格，O 可能改走侧线。可用 `> O S + U >` 隔开，但 S 仍须允许该物品直行。
- R 送往另一个路由器或瞬传元件时，自收货起要累计至少 8 tick。直供炮台没有这项等待。自动轮询仅特判跳过刚来料的 `Blocks.overflowGate`，未跳过反向门。若上游可接收，`R R` 和 `R U R` 都可能回送。

## 按瓶颈选带和桥

[方块参数][blocks]与各类的 `setStats` 决定标称值。用同一路径中最慢的一段估算预算，合流后共用出口，不能把多条入口的标称值直接相加。

| 元件 | 标称 | 布局限制 |
| --- | ---: | --- |
| [普通带 / 钛带][belt] | 5 / 10 | 每格最多 3 件。距入口最近的物品位置 `minitem` 达到 0.4 才能从后方进料，侧入须大于 0.7，正面拒收。满载主线可能长期挤掉侧流 |
| [装甲带][armor] | 10 | 同样受间距限制。侧入只允许 `Conveyor` 及其子类，能隔开贴边工厂，挡不住侧向指入的钛带 |
| [塑钢带][stack] | 40 | 装载端凑齐 10 件同种物品才发往空闲下一段，冷却期间受限。卸载端向可接收邻居分发，满载时单接一条钛带会积压，交替混料可能凑不满一组 |
| [交叉器][junction] | 13 | 每方向容量 6，常速等 26 tick 后尝试送出，每次更新每方向最多出一件。串联增加首件延迟 |
| [传送带桥][buffered] | 11 | 端点相距最多 4 格，无需供电。在途队列 14 件，队首至少等 74 tick，按 4 tick 间隔尝试交付，失败保留队首 |
| [相织布传送带桥][bridge] | 30 | 端点相距最多 12 格，发送端需电。每累计 2 个有效 tick 尝试一件，失败放回库存，供电不足会降低频率 |

两种桥每端的库存容量均为 10 件。按 [ItemBridge.linkValid 与桥端的 checkAccept、checkDump][ports] 区分两种状态。

- **发送或中继**。同种桥沿同一行或列单向连接，不可两端互指。除已链接的来桥外，拒绝来自发送方向的邻接输入，其他侧可能混入。只要出链有效，远端满时也不会自动从本地侧卸。
- **末端或断链**。没有有效出链时，只接指向自己的有效来桥，尝试向邻居卸货，避开已登记的来桥方向。断链后须复查本地邻居。普通桥的在途队列与本地库存分开。

## 供弹与工厂布局

图中每个符号占一格，`>`、`^` 是朝右、朝上的带。重复的同一数字表示同一建筑的占地，`.` 表示留空。

```text
                   1 1 2 2
  D D D D          1 1 2 2
> R U R U >      > + U + U >
```

左图每个 D 是一座[双管][duo]，右图是两座[齐射][salvo]，均可用铜。紧贴 1×1 炮台时，R 和 U 都能侧送。宽两格时让每座至少贴一扇 U，另一格用 + 直通，也可改成向右的带。若把左图的 R 全换成 +，正上方的 D 得不到水平来料。

[炮台接收判定][ammo]要求弹种匹配且剩余容量装得下整件弹药。近端持续接收时，U 可能让远端断供。若改 O 且末尾接一条畅通的回收带，沿线炮台又可能全部缺弹。需要保障两段时可拆成独立供线，分别核算持续耗弹。

**玩家经验。** 同一作者的[直线测速（2023-12-01）][test]中，纯路由器与间隔一两扇反向门的链路速度接近。[爆炸混合物供蜂群对照（2023-12-31）][turrets]中，按能维持满效输出的炮台数，`+ U` 优于 `R U`，后者优于纯 R。两次指标和负载不同，原帖未给出可套用到 v160.9 的固定倍率。

```text
  1 1 2 2
  1 1 2 2
  ^ ^ ^ ^
> U + U + >
> + U + U >
  . . . .
```

两座[窑炉][kiln]上方另接成品带。上排送铅，下排送沙。铅由上排 U 直接上送，沙由下排 U 穿过上排 + 再上送。下排背面留空，使下排 U 没有向下出口，也使下排 + 无法接走上排 U 向下送的铅。若在下排 + 下方加一条向下的带，铅就可能被分走。

满电、无加速且钢化玻璃及时运走时，每炉每 30 tick 各耗铅、沙 1 件，两炉合计每秒需铅 4 件、沙 4 件。两条普通带的标称预算够用。第一炉的上送带暂时拒收就能让铅继续右行，沙还要等上送方向的交叉器队列填满才会右行。原料入口保留指向窑炉的短带，换成贴炉 R 可能接走[工厂排出的成品][craft]，继而堵住原料线。

## 路由规划约束

[现有寻路器][planner]铺普通带并可替换直线交叉点。以上组合是布局依据，未增加工具参数。扩展搜索时建议把来向、物品、连续瞬传数纳入状态。交叉器同时验证新旧两条流路的对面出口及物品兼容性，桥按有向链接展开，检查额外进出边。侧口争用、回流、缓冲填充和供电变化只能标记风险，单次库存或几何连通不能证明持续吞吐。

### 源码定位

- [RouterBuild.updateTile / getTileTarget][router]、[OverflowGateBuild.getTileTarget][gate]、[SorterBuild.getTileTarget][sort]、[JunctionBuild.acceptItem / updateTile][junction]。
- [ConveyorBuild.acceptItem][belt]、[ArmoredConveyorBuild.acceptItem][armor]、[StackConveyorBuild.updateTile / acceptItem][stack]。
- [BufferedItemBridgeBuild.updateTransport][buffered]、[ItemBuffer.poll][poll]、[ItemBridgeBuild.updateTile / updateTransport][bridge]、[BuildingComp.offload / dump][dump]。

[blocks]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/content/Blocks.java#L2070-L2160
[router]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Router.java#L13-L133
[gate]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/OverflowGate.java#L35-L81
[sort]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Sorter.java#L95-L143
[junction]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Junction.java#L12-L93
[belt]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/Conveyor.java#L353-L359
[armor]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/ArmoredConveyor.java#L29-L34
[stack]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/StackConveyor.java#L268-L386
[buffered]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/BufferedItemBridge.java#L9-L52
[bridge]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/ItemBridge.java#L332-L381
[ports]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/distribution/ItemBridge.java#L148-L510
[poll]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/ItemBuffer.java#L32-L42
[dump]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/entities/comp/BuildingComp.java#L1006-L1102
[duo]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/content/Blocks.java#L3276-L3288
[salvo]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/content/Blocks.java#L3753-L3846
[ammo]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/defense/turrets/ItemTurret.java#L187-L189
[kiln]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/content/Blocks.java#L1105-L1118
[craft]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/world/blocks/production/GenericCrafter.java#L308-L344
[planner]: ../../src/main/java/mcp/logistics/ConveyorRouter.java
[test]: https://www.taptap.cn/moment/479769061878665112
[turrets]: https://www.taptap.cn/moment/490593050259623734
