package mcp.defense;

import arc.math.geom.Geometry;
import mindustry.ai.Pathfinder;
import mindustry.game.Team;
import mindustry.gen.PathTile;
import mindustry.world.Tile;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static mindustry.Vars.world;

/** 按客户端当前快照求已刷新、收敛后的原版流场。独立数组，不读取或启动服务端寻路线程。 */
final class EnemyFlow {
    // 限制主线程工作量，同时保证原版海军代价的最长简单路径不会溢出 int。
    static final int MAX_CELLS = 262144;
    private final int[] costs, weights;
    private final int type;
    private final int width = world.width(), height = world.height();

    EnemyFlow(Team team, int costType, List<Tile> targets) {
        if ((long)width * height > MAX_CELLS) throw new IllegalArgumentException("flow map exceeds 262144 tiles");
        type = costType;
        var cost = Pathfinder.costTypes.get(type);
        costs = new int[width * height];
        weights = new int[costs.length];
        for (int i = 0; i < costs.length; i++) {
            costs[i] = cost.getCost(team.id, PathSnapshot.pack(world.tiles.geti(i)));
        }
        propagate(targets);
    }

    /** 复用未受影响的格代价，所有权重从相同目标重新传播。铜墙仍参与传播和斜步判定。 */
    EnemyFlow(EnemyFlow ground, Team attacker, List<Tile> targets, Set<Tile> walls, Team owner) {
        if (ground.type != Pathfinder.costGround) throw new IllegalArgumentException("expected ground field");
        type = Pathfinder.costGround;
        var cost = Pathfinder.costTypes.get(type);
        costs = ground.costs.clone();
        weights = new int[costs.length];
        for (Tile tile : walls) {
            int packed = PathSnapshot.copperWall(tile, owner);
            for (int d = 0; d < 4; d++) {
                Tile n = tile.nearby(d);
                if (n == null) continue;
                if (walls.contains(n)) packed = PathTile.nearSolid(packed, true);
                else costs[n.array()] = cost.getCost(attacker.id, PathTile.nearSolid(PathSnapshot.pack(n), true));
            }
            costs[tile.array()] = cost.getCost(attacker.id, packed);
        }
        propagate(targets);
    }

    private void propagate(List<Tile> targets) {
        Arrays.fill(weights, -1);
        var frontier = new Frontier();
        for (var t : targets) if (weights[t.array()] < 0) frontier.push(t.array(), 0);
        while (frontier.size > 0) {
            int pos = frontier.pop();
            for (var d : Geometry.d4) {
                int x = pos % width + d.x, y = pos / width + d.y;
                if (x < 0 || x >= width || y < 0 || y >= height) continue;
                int n = x + y * width;
                // 每条入边代价都只取决于落点。按最小权重出队，首次访问即为最优。
                if (weights[n] < 0 && costs[n] >= 0) frontier.push(n, weights[pos] + costs[n]);
            }
        }
    }

    int weight(Tile t) {
        return weights[t.array()];
    }

    private boolean passable(int pos) {
        return costs[pos] >= 0 && (type != Pathfinder.costNaval || costs[pos] < 6000);
    }

    // 保留 Geometry.d8 的同权顺序。传播时允许高价陆地引导水路，移动时禁止舰艇上岸。
    Tile next(Tile from) {
        Tile best = from;
        int lowest = weight(from);
        for (var d : Geometry.d8) {
            Tile n = from.nearby(d);
            if (n == null || weight(n) >= lowest || !passable(n.array())) continue;
            if (d.x != 0 && d.y != 0 && (!passable(from.array() + d.x) || !passable(from.array() + d.y * width))) continue;
            best = n;
            lowest = weight(n);
        }
        if (lowest < 0 || type == Pathfinder.costGround && best.dangerous() && !from.dangerous()) return from;
        return best;
    }

    /** 用格索引堆避免在游戏主线程为每格分配队列节点。 */
    private final class Frontier {
        final int[] heap = new int[costs.length];
        int size;

        void push(int pos, int weight) {
            weights[pos] = weight;
            int i = size++;
            while (i > 0) {
                int parent = (i - 1) / 2;
                if (weights[heap[parent]] <= weight) break;
                heap[i] = heap[parent];
                i = parent;
            }
            heap[i] = pos;
        }

        int pop() {
            int first = heap[0], last = heap[--size], i = 0;
            while (2 * i + 1 < size) {
                int child = 2 * i + 1;
                if (child + 1 < size && weights[heap[child + 1]] < weights[heap[child]]) child++;
                if (weights[last] <= weights[heap[child]]) break;
                heap[i] = heap[child];
                i = child;
            }
            heap[i] = last;
            return first;
        }
    }
}
