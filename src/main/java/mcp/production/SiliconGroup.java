package mcp.production;

import mcp.mining.DrillOre;
import mcp.production.PlannerLanes.Cargo;
import mcp.production.PlannerLayout.Run;
import mcp.production.PlannerSites.Mine;
import mcp.production.ProductionPlanner.Feed;

import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;

import java.util.*;

import static mindustry.Vars.world;

/** 两片相对的矿带之间放四台满载硅厂。每侧一对，内侧两台共用穿过煤区的成品线。 */
final class SiliconGroup {
    private static final int MAX_EDGES = 512, MAX_GROUPS = 4;
    private final PlannerLayout layout;
    private final CapacityAnalysis.Recipe recipe;
    private final int x, y, radius;
    final List<Feed> feeds = new ArrayList<>();
    final List<BuildPlan> factories = new ArrayList<>();

    SiliconGroup(PlannerLayout layout, CapacityAnalysis.Recipe recipe, int x, int y, int radius) {
        this.layout = layout;
        this.recipe = recipe;
        this.x = x;
        this.y = y;
        this.radius = radius;
    }

    // u 沿矿带指向交货侧，v 从煤指向沙。偶数尺寸建筑旋转后重新取占地左下角。
    private record Frame(int x, int y, int ux, int uy, int vx, int vy) {
        Tile tile(int u, int v) {
            return world.tile(x + u * ux + v * vx, y + u * uy + v * vy);
        }

        int u(Tile t) { return (t.x - x) * ux + (t.y - y) * uy; }
        int v(Tile t) { return (t.x - x) * vx + (t.y - y) * vy; }

        Tile anchor(Block block, int u, int v) {
            int edge = block.size - 1;
            return tile(u + (ux + uy < 0 ? edge + block.sizeOffset : -block.sizeOffset),
                v + (vx + vy < 0 ? edge + block.sizeOffset : -block.sizeOffset));
        }
    }

    private boolean inside(Tile t) {
        return t != null && Math.abs(t.x - x) <= radius && Math.abs(t.y - y) <= radius;
    }

    private Mine mine(Frame f, int u, int v, Block block, Item item) {
        if (!inside(f.tile(u, v)) || !inside(f.tile(u + block.size - 1, v + block.size - 1))) return null;
        Tile anchor = f.anchor(block, u, v);
        Drill drill = (Drill) block;
        int count = DrillOre.count(drill, anchor, item);
        if (count * 2 < block.size * block.size) return null;
        return new Mine(drill, anchor, count, count * DrillOre.drillPerTile(drill, item));
    }

    private record Pair(Item item, Mine first, Mine second) {}

    private Pair pair(Frame f, Item item, Block a, int u, int v, Block b, int nextU, int nextV) {
        Mine first = mine(f, u, v, a, item), second = mine(f, nextU, nextV, b, item);
        // 首钻开线，补位钻只许贴带。沙区四路都按满钻预留，煤区允许气动钻补边。
        if (first == null || second == null || first.count() < a.size * a.size) return null;
        if (b != Blocks.pneumaticDrill && second.count() < b.size * b.size) return null;
        double rate = first.rate() + second.rate();
        if (rate < recipe.inputsPerSec().get(item.name) || rate > layout.lanes.budget) return null;
        return new Pair(item, first, second);
    }

    private record Bank(Pair left, Pair innerLeft, Pair innerRight, Pair right) {
        boolean complete() {
            return left != null && innerLeft != null && innerRight != null && right != null;
        }
    }

    // 煤区错开两侧的气动钻，为中央出口和远端回程带分别留出通道。
    private Bank coal(Frame f) {
        return new Bank(
            pair(f, Items.coal, Blocks.pneumaticDrill, 0, -8, Blocks.laserDrill, 0, -6),
            pair(f, Items.coal, Blocks.laserDrill, 1, -3, Blocks.pneumaticDrill, 2, 0),
            pair(f, Items.coal, Blocks.pneumaticDrill, 7, -4, Blocks.laserDrill, 7, -2),
            pair(f, Items.coal, Blocks.laserDrill, 7, -7, Blocks.pneumaticDrill, 9, -4));
    }

    // 沙区沿九格见方的外圈排八台激光钻，留空中心，避免前排切碎后排钻位。
    private Bank sand(Frame f, int s) {
        return new Bank(
            pair(f, Items.sand, Blocks.laserDrill, 0, s + 6, Blocks.laserDrill, 0, s + 3),
            pair(f, Items.sand, Blocks.laserDrill, 0, s, Blocks.laserDrill, 3, s),
            pair(f, Items.sand, Blocks.laserDrill, 6, s + 3, Blocks.laserDrill, 6, s),
            pair(f, Items.sand, Blocks.laserDrill, 3, s + 6, Blocks.laserDrill, 6, s + 6));
    }

    boolean place() {
        int edges = 0, attempts = 0;
        for (int i = x - radius; i <= x + radius; i++) {
            layout.checkTime();
            for (int j = y - radius; j <= y + radius; j++) {
                Tile t = world.tile(i, j);
                if (!layout.free(t) || t.drop() != Items.coal) continue;
                for (int d = 0; d < 4; d++) {
                    Tile edge = t.nearby(d);
                    if (edge == null || edge.drop() == Items.coal) continue;
                    if (++edges > MAX_EDGES) return false;
                    int vx = edge.x - i, vy = edge.y - j;
                    int sign = (layout.destination.x - i) * vy - (layout.destination.y - j) * vx >= 0 ? 1 : -1;
                    Frame f = new Frame(i, j, sign * vy, -sign * vx, vx, vy);
                    if (f.u(layout.destination.tile()) < 5 || !inside(f.tile(-1, 0)) || !inside(f.tile(11, 0))) continue;
                    Bank coal = coal(f);
                    if (!coal.complete()) continue;
                    // s 是沙区前沿到煤区前沿的距离。中间容纳两格厂房和两侧进料转弯。
                    for (int s = 7; s <= 2 * radius - 8 && inside(f.tile(0, s + 8)); s++) {
                        layout.checkTime();
                        Bank sand = sand(f, s);
                        if (!sand.complete()) continue;
                        if (tryGroup(f, s, coal, sand)) return true;
                        if (++attempts >= MAX_GROUPS) return false;
                    }
                }
            }
        }
        return false;
    }

    private boolean tryGroup(Frame f, int s, Bank coal, Bank sand) {
        int mark = layout.plans.size();
        boolean complete = false;
        try {
            complete = wire(f, s, coal, sand);
            return complete;
        } finally {
            // 搜索超限也要回滚。寻路次数、展开节点和时间仍计入本次请求。
            if (!complete) {
                layout.undo(mark);
                feeds.clear();
                factories.clear();
            }
        }
    }

    private Run outlet(Frame f, int row, int port, int end) {
        Tile start = f.tile(port, row);
        if (start == null) return null;
        return new Run(start, start.relativeTo(f.tile(port, row - 1)), row - end + 1,
            layout.lanes.budget, t -> f.u(t) == port || f.u(t) >= 12 || f.v(t) <= -9);
    }

    private BuildPlan output(Frame f, int u, int row, Run run) {
        if (run == null) return null;
        Tile anchor = f.anchor(Blocks.siliconSmelter, u, row);
        var factory = new BuildPlan(anchor.x, anchor.y, 0, Blocks.siliconSmelter);
        var cargo = new Cargo(Items.silicon, layout.destination, recipe.outputPerSec());
        if (!layout.connect(factory, cargo, run)) return null;
        factories.add(factory);
        return factory;
    }

    // 拐点之间只开放本对钻头的通道，实际接入仍由 PlannerLayout 检查侧向来料和末端指向。
    private boolean input(Frame f, Pair pair, BuildPlan factory, int... points) {
        Set<Tile> path = new HashSet<>();
        int u = points[0], v = points[1];
        Tile start = f.tile(u, v);
        path.add(start);
        for (int i = 2; i < points.length; i += 2) {
            while (u != points[i] || v != points[i + 1]) {
                u += Integer.compare(points[i], u);
                v += Integer.compare(points[i + 1], v);
                path.add(f.tile(u, v));
            }
        }
        if (path.contains(null)) return false;
        Run run = new Run(start, 0, 1, pair.first.rate() + pair.second.rate(), path::contains);
        for (Mine m : List.of(pair.first, pair.second)) {
            var p = new BuildPlan(m.tile().x, m.tile().y, 0, m.drill());
            if (!layout.connect(p, new Cargo(pair.item, factory, m.rate()), run)) return false;
            feeds.add(new Feed(pair.item, m, factory));
            run = Run.DIRECT;
        }
        return true;
    }

    private boolean wire(Frame f, int s, Bank coal, Bank sand) {
        int row = (s - 1) / 2;
        // 从交货侧向外铺设，中央两台在同一格出货，最远一条从煤区背后绕行。
        var right = output(f, 10, row, outlet(f, row, 12, row));
        if (right == null) return false;
        var innerLeft = output(f, 3, row, outlet(f, row, 5, -9));
        if (innerLeft == null) return false;
        var innerRight = output(f, 6, row, Run.DIRECT);
        if (innerRight == null) return false;
        var left = output(f, -1, row, outlet(f, row, -2, -10));
        if (left == null) return false;
        return input(f, coal.left, left, -1, -7, -1, row - 1)
            && input(f, coal.innerLeft, innerLeft, 4, -1, 4, row - 1)
            && input(f, coal.innerRight, innerRight, 6, -3, 6, row - 1)
            && input(f, coal.right, right, 10, -5, 11, -5, 11, row - 1)
            && input(f, sand.left, left, -1, s + 6, -1, s + 4, -2, s + 4,
                -2, row + 3, -1, row + 3, -1, row + 2)
            && input(f, sand.innerLeft, innerLeft, 2, s - 1, 3, s - 1, 3, row + 2)
            && input(f, sand.innerRight, innerRight, 9, s + 3, 9, s - 1, 7, s - 1, 7, row + 2)
            && input(f, sand.right, right, 5, s + 9, 10, s + 9, 10, row + 2);
    }
}
