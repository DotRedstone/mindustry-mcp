package mcp.production;

import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.ArrayDeque;

/** 在选区和外围四格估计绕行代价。共线和放置规则仍由 PlannerLayout 最终判断。 */
final class FeedDistance {
    private static final int UNKNOWN = 1000;
    private final int x, y;
    private final int[][] distance;

    FeedDistance(PlannerLayout layout, BuildPlan sink, int left, int bottom, int right, int top) {
        x = left - 4;
        y = bottom - 4;
        distance = new int[right - x + 5][top - y + 5];
        for (var p : layout.plans) {
            if (p == sink || p.block instanceof Conveyor) continue;
            p.tile().getLinkedTilesAs(p.block, t -> {
                for (int d = 0; d < 4; d++) {
                    Tile n = t.nearby(d);
                    if (inside(n)) distance[n.x - x][n.y - y] = UNKNOWN;
                }
            });
        }
        var queue = new ArrayDeque<Tile>();
        sink.tile().getLinkedTilesAs(sink.block, t -> {
            if (inside(t)) {
                distance[t.x - x][t.y - y] = 1;
                queue.add(t);
            }
        });
        while (!queue.isEmpty()) {
            Tile t = queue.remove();
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (!inside(n) || distance[n.x - x][n.y - y] != 0 || !layout.free(n)) continue;
                distance[n.x - x][n.y - y] = distance[t.x - x][t.y - y] + 1;
                queue.add(n);
            }
        }
    }

    private boolean inside(Tile t) {
        return t != null && t.x >= x && t.y >= y && t.x - x < distance.length && t.y - y < distance[0].length;
    }

    int get(int i, int j) {
        int value = distance[i - x][j - y];
        return value == 0 ? UNKNOWN : value;
    }
}
