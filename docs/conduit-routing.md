# 液体管网路由 (`route_conduit`)

`route_conduit` 为水、油、冷冻液、矿渣等液体规划隔离导管路线（`conduit` 或 `pulse-conduit`），默认只读（`dry_run: true`）。

## 参数

- `from_x, from_y, to_x, to_y`（必填整数）：起点可为导管、液体产出建筑（如泵、加工厂、液桥、储液器）或空取液格；终点可为液体需求建筑或空地。
- `conduit`：`"conduit"`（默认）或 `"pulse-conduit"`。
- `liquid`：可选液体名；省略时自动从起点或相邻唯一产液建筑推断，存在多种液体时报错要求显式指定。
- `allow_junctions`：默认 `true`，允许用 `liquid-junction` 垂直跨越同队直线导管。
- `allow_bridges`：默认 `false`，允许最多一对 `bridge-conduit` 跨越传送带、墙体或其他管线。
- `dry_run`：默认 `true`；设为 `false` 时按“交叉器 → 液桥接收端 → 导管与发送端”顺序入队。

## 隔离与校验

- 拒绝向含异种液体或不消费该液体的加工厂接入。
- 避免路径贴近非起终点的产液建筑或异种液体导管，防止混液。
- 液桥发送端输出 `bridge_to` 绝对坐标，按接收端先于发送端排序，可直接交由 `validate_plan`/`execute_plan` 施工。
