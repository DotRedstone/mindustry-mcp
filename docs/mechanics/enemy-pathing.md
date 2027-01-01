# 波次敌人的来路与交战位置

以下按 Mindustry v160.9 原版源码和同版服务端字节码分析。适用于普通波次 AI。玩家接管、RTS 指令、特殊控制器及模组可能改变行为。布防时分别标记出生区、可通行路线和最早能被攻击的位置，三者通常不同。

## 波次与出生区

[Logic.runWave][logic] 先生成敌人，再递增 `state.wave`。[生成组][group] 在生成时以 `state.wave - 1` 计算数量，受起止波、间隔、增长和上限约束。间隔为零时原版会写回 1，只读预估应在副本中处理。每个匹配 `group.spawn` 的出生点各生成一份，`-1` 匹配所有点。战役还按难度调整数量。随机选敌规则 `randomWaveAI` 与生成组数量分别计算。

- **地面与舰艇**走[非飞行生成分支][spawn]。普通单体从出生点向随机方向偏移 **2 格**，`Vec2.rnd` 取固定长度。这个步骤没有按舰艇水域重新筛点。[多节单位][segments] 另有沿朝向的偏移。普通地面出生点会在出波前触发半径为 `dropZoneRadius` 的冲击，不能据此推断单位的分散范围。
- **空军**在 `airUseSpawns` 启用时使用标记位置。关闭时，从地图中心沿标记方向延伸至最大边长的 √2 倍，再分别把两轴限制在地图边界内，可能落在角点。该版本 `margin = 0`，空军不额外散布。[攻击模式][origins] 满足 `wavesSpawnAtCores` 等条件时还要查波次方核心。飞行单位从核心出发，非飞行单位优先用核心指令点，否则向第一个玩家核心方向试找空地，可能找不到。
- [出生效果][effect] 包含 30 tick 禁止移动、60 tick 无敌。首次观测位置还受同步时点和碰撞影响。

## 陆军与舰艇如何选路

[默认控制器][controllers] 下，普通舰艇和地面单位都由 [GroundAI][ground] 推进。行进方向来自流场，武器另外索敌。舰艇由水上移动组件标记，水面上的悬浮、跨步或飞行单位可能使用[不同的代价表][types]。

1. [EnemyCoreField][targets] 将所有敌方核心锚点列为目标。启用 `randomWaveAI` 时，波次方在重新取目标时最多抽取五次建筑类别，首个有效类别的全部合格建筑也加入目标集。建筑须可被锁定，且有物品或状态不为 `noInput`。启用波次时使用当时的 `state.wave` 作种子。刷怪标记作为目标加入的是默认玩家方流场。不要把它们同时加到波次方。
2. [权重传播][weights] 从多个零权重目标沿四邻扩展，累加进入邻格的代价。低代价目标可能比几何最近的核心更有吸引力。[实际步进][step] 在八邻中选严格降权的可走格，斜移需两侧正交格都可走。卡住时会尝试避让，普通地面单位还可能拒绝从安全格进入危险格。[移动前][move] 再检查 `unit.canPass`，遇到墙体可能先停下攻击。
3. [地形代价][cost] 取自[打包后的格子][packed]。普通地面单位倾向于避开深水、障碍周边和伤害地面，实心非核心建筑的血量按每 40 点折算，封顶 80，再乘以 5 计入适用格代价。步足和悬浮各有规则。舰艇偏好开阔深水，近岸或近固体加 14，非深水加 1，伤害地面加 35。非液格等高代价格的基础值为 **7000**，仍参与权重传播，使内陆目标能影响海上航向。但[舰艇步进][pass] 拒绝当地代价 ≥ 6000 的格子，不能据权重推断舰艇能穿陆。海湾尽头可能停船，内陆核心仍在射程外。

## 空军与交火判断

[FlyingAI][flight] 优先选射程内的敌方核心。否则，常规模式依次检查机型的目标标记，`null` 触发范围内的常规索敌。例如 [Flare 优先发电设施，Horizon 优先工厂][airtypes]。随机模式在波次开启时以机型 ID 加当时的波数为种子，最多尝试五次，从抽中的类别选最近的有效建筑，再尝试范围内目标，最后回退到核心。空军不沿地面流场行动。部分机型绕飞，其余按 `0.8 × type.range` [调节接近速度][approach]。

[默认射程][range] 由参与计算的武器射程扣除 4 世界单位后分别取最小值和最大值，机型可覆盖默认值。普通单位的 `unit.range()` 取 `type.maxRange`。在 GroundAI 中，距最近敌核心约 `unit.range() / 1.3 + 核心半宽` 以内会把主目标和可控对地挂载的目标改为核心，进入 `0.5 × type.range` 以内才停止向核心寻路。[各武器挂载][weapons] 还会按挂载位置、弹种、目标碰撞半径和射程判定。进入最大射程、停止移动和停止射击可能发生在不同位置。

[联机客户端][client] 不启动原版寻路线程。服务端在地块变动后[异步刷新][refresh]，选步时会优先沿用上一份完整权重。按本地地图重算只能估计候选路线。布置[海岸防线](../coastal-defense.md)时，应覆盖两侧可能的靠岸点和舰艇尚未靠岸就能开火的水面，再用连续可见坐标与实际交火位置修正。

[logic]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/core/Logic.java#L319-L325
[group]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/game/SpawnGroup.java#L67-L73
[spawn]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/WaveSpawner.java#L62-L119
[segments]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/type/UnitType.java#L574-L606
[origins]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/WaveSpawner.java#L125-L199
[effect]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/WaveSpawner.java#L228-L236
[controllers]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/type/UnitType.java#L281-L283
[ground]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/types/GroundAI.java#L21-L84
[types]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/type/UnitType.java#L891-L936
[targets]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L550-L589
[weights]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L486-L547
[step]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L405-L438
[move]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/entities/units/AIController.java#L149-L161
[cost]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L54-L92
[packed]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L220-L277
[pass]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L701-L705
[flight]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/types/FlyingAI.java#L11-L73
[airtypes]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/content/UnitTypes.java#L1047-L1109
[approach]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/entities/units/AIController.java#L371-L432
[range]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/type/UnitType.java#L965-L997
[weapons]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/entities/units/AIController.java#L172-L255
[client]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L283-L320
[refresh]: https://github.com/Anuken/Mindustry/blob/v160.9/core/src/mindustry/ai/Pathfinder.java#L187-L211
