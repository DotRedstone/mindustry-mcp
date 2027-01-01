# 下一波预警

在首波前调用 `get_enemies {}`。先查 `next_wave.status` 和 `next_wave.totals`，再按 `origins` 确认各入口。海图上的水域标记也可能生成陆军。若 `ground` 有兵力，需核对陆路和核心后方。没有完整预测时保留陆海空三向排查。出波后用可见敌军和实际交火位置复核。

## 观测与推算

- 顶层 `enemies` 是本机可见且符合筛选的目标，`visible_units` 是区域过滤前的可见敌军数，`wave_enemies` 是服务端同步的波次敌军数。
- `next_wave.source` 为 `synced_rules_estimate`。沿用原参数，`x,y,radius,limit,include_buildings` 只影响观测列表。预警覆盖全图，独立限制明细长度。
- `next_wave.wave` 与顶层 `wave` 同为下一次出波编号。原版先出兵再递增编号，首波编号为 1，生成组下标为 0。

| `next_wave.status` | 含义 |
| --- | --- |
| `estimated` | `totals` 按 `ground`、`naval`、`air` 汇总本波敌对生成数量。间隔内可能三项均为零。 |
| `partial` | 仅列可推算的部分，参阅 `reason`。 |
| `unknown` | 缺少生成组、入口、兵种或难度数据，指定点无法匹配，或输入超过预算。 |
| `inactive` | 波次关闭、对局结束或已达结算门槛。 |

后三种状态的 `totals` 为 `null`，不能按零威胁处理。即使推算完整，服务端插件、跳波、动态改规则和同步延迟也可能改变结果。战役使用本机星球的 `local_campaign_multiplier`，普通组四舍五入，首领组截断，非零组至少一名。客户端无法保证难度与服务端一致。

## 倒计时

`next_wave.timer` 取当前客户端波次时钟。仅在 `running=true` 时用 `ticks` 和 `seconds` 估算准备窗口，每 60 游戏 tick 折算一秒。游戏速度、暂停和网络同步会影响实际等待时间。

- `counting_down` 表示计时中，`due` 表示时钟已归零，仍需等待服务端确认。原版另行判断是否归零，`at_zero` 可与停表原因并存。
- `paused` 和 `waiting_for_clear` 表示暂停或等待清场。有效的时钟读数为冻结余量。等待条件沿用 `Logic.isWaitingWave()`，要求 `wave_enemies > 0` 且启用 `waitEnemies` 或达到正数 `win_wave`。
- `timer_disabled` 表示关闭自动计时，仍可预览兵种。`waves_disabled`、`game_over` 和 `win_wave_pending` 分别表示关闭波次、对局结束和待结算。上述状态或时钟无效时没有可用倒计时。缺少规则时整个 `timer` 为 `null`。
- `enabled`、`paused`、`waiting_for_clear` 和 `win_wave_reached` 可同时核对。允许结算的普通生存或战役达到过关波数时，预警先停止外推，清场期间仍显示等待。客户端无法确认服务端生成流程是否结束，最终以服务端结算为准。

## 入口和兵种

`origins[]` 只列有预测敌军的入口。每项的 `kind` 为标记 `marker` 或攻击模式核心 `core`，`tile` 是匹配生成组用的格坐标。每个匹配点各生成一份。相同入口、`team_id` 和 `type` 合并为一条 `units[]` 明细，`count` 统计生成次数，不展开载荷和分节。排除本队和中立队伍。

- `domain` 按兵种的飞行与舰艇属性划分。非飞行、非舰艇归入 `ground`。`movement` 细分普通地面、步足 `legs`、悬浮 `hover` 等移动方式，另按需标记 `can_boost`、`segments` 和 `segment_units`。步足、悬浮等特殊移动不能直接套用普通陆军路线。
- `surface_origin_world` 为陆军和舰艇的出生基准世界坐标。普通单体还会随机偏移两格。查询不抽取随机数，不按水深删除生效的组。
- `air_entry_world` 为空军入口世界坐标。`air_use_spawns=false` 时按原版逐轴裁剪至地图边缘，可能到达角点或恰好位于宽、高上界，不可直接作为格索引。
- 攻击模式启用核心出兵时，空军从波次方核心出发，地面分支须有玩家方核心，优先按指令点，否则向首个玩家方核心试探空地。启用迷雾时跳过核心推算。详见[波次敌人的来路与交战位置](mechanics/enemy-pathing.md)。

最多计算 512 组、128 个标记及 16 个核心。顶层 `spawn_tiles` 最多返回前 128 个标记，超出时 `spawn_tiles_truncated=true`。预警最多列出 64 条兵种明细，`next_wave.truncated=true` 表示明细省略，已给出的 `totals` 仍含省略部分。顶层 `truncated` 只描述观测列表。
