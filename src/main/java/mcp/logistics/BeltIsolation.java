package mcp.logistics;

import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.StorageBlock;

import java.util.*;

import static mcp.logistics.FlowLayout.*;

/** 检查本次施工涉及的单向带网。只追踪确定的直通关系，分流器和桥留给流向分析。 */
public final class BeltIsolation {
    private final FlowLayout layout;
    private final Set<Cell> seen = new HashSet<>();
    private final ArrayDeque<Cell> starts = new ArrayDeque<>();
    private final Set<Cell> drills = new HashSet<>();
    private final Map<Cell, Cell> deliveries = new HashMap<>();
    private int budget = 32768;

    private BeltIsolation(FlowLayout layout) {
        this.layout = layout;
    }

    public static String check(List<BuildPlan> plans, Map<Tile, BuildPlan> footprint) {
        if (plans.stream().noneMatch(p -> p.block instanceof Conveyor || p.block instanceof Junction
            || p.block instanceof Drill || p.block instanceof GenericCrafter)) return null;
        var guard = new BeltIsolation(FlowLayout.planned(footprint));
        for (var p : plans) {
            var c = guard.layout.at(p.x, p.y);
            if (c == null) continue;
            if (c.block() instanceof Conveyor) guard.starts.add(c);
            else if (c.block() instanceof Drill || c.block() instanceof Junction || c.block() instanceof GenericCrafter) {
                for (var edge : guard.layout.perimeter(c)) {
                    var n = edge.cell();
                    if (n.block() instanceof Conveyor) guard.starts.add(n);
                    if (n.block() instanceof Drill) guard.outlets(n);
                }
            }
        }
        while (!guard.starts.isEmpty()) {
            String error = guard.line(guard.starts.remove());
            if (error != null) return error;
        }
        return null;
    }

    // 增建一条带也可能分走原有供料。把同一钻头的旧出口一起检查，包括直接贴厂的情况。
    private void outlets(Cell drill) {
        if (!drills.add(drill)) return;
        var items = drill.items();
        if (items.size() != 1) return;
        for (var edge : layout.perimeter(drill)) {
            var c = edge.cell();
            if (c.block() instanceof Conveyor && beltRejection(drill, c, edge.dir()) == null) starts.add(c);
            if (c.block() instanceof GenericCrafter && c.block().consumesItem(items.iterator().next()))
                deliveries.putIfAbsent(drill, c);
        }
    }

    private record Feed(Cell source, Cell belt, Item item) {
        String describe() {
            return item.name + " from " + at(source) + " via " + at(belt);
        }
    }

    private static String at(Cell c) {
        return c.block().name + "(" + c.x() + "," + c.y() + ")";
    }

    // 每条带只有一个下游。反向收集同段的所有来源，交叉器只沿进入的轴穿过。
    private String line(Cell start) {
        if (!seen.add(start)) return null;
        var pending = new ArrayDeque<Cell>();
        pending.add(start);
        var feeds = new LinkedHashMap<Cell, Feed>();
        Cell sink = null;
        while (!pending.isEmpty()) {
            var belt = pending.remove();
            for (int d = 0; d < 4; d++) {
                var other = layout.adjacent(belt, d);
                Cell last = belt;
                while (other != null && other.block() instanceof Junction && budget > 0) {
                    last = other;
                    other = layout.adjacent(other, d);
                    budget--;
                }
                if (--budget < 0) return "belt isolation check limit near " + at(belt);
                if (other == null) continue;
                if (d == belt.rotation()) {
                    if (other.block() instanceof Conveyor) {
                        if (beltRejection(last, other, d) == null && seen.add(other)) pending.add(other);
                    } else sink = other;
                } else {
                    int inward = (d + 2) % 4;
                    if (beltRejection(last == belt ? other : last, belt, inward) != null) continue;
                    if (other.block() instanceof Conveyor) {
                        if (other.rotation() == inward && seen.add(other)) pending.add(other);
                    } else if (other.block() instanceof Drill || other.block() instanceof GenericCrafter) {
                        var items = other.items();
                        if (items.size() == 1) feeds.putIfAbsent(other, new Feed(other, belt, items.iterator().next()));
                    }
                }
            }
        }
        if (feeds.containsKey(sink)) return "factory feedback: " + feeds.get(sink).describe() + " returns to its own input";
        Feed first = null;
        for (var f : feeds.values()) {
            if (sink != null && sink.block() instanceof GenericCrafter && !sink.block().consumesItem(f.item))
                return "wrong factory input: " + f.describe() + " reaches " + at(sink);
            if (first != null && first.item != f.item)
                return "mixed producer outputs: " + first.describe() + " and " + f.describe();
            first = f;
            if (sink != null && f.source.block() instanceof Drill
                && (sink.block() instanceof StorageBlock || sink.block() instanceof GenericCrafter)) {
                outlets(f.source);
                var previous = deliveries.putIfAbsent(f.source, sink);
                if (previous != null && (previous.block() instanceof StorageBlock) != (sink.block() instanceof StorageBlock))
                    return "split drill output: " + f.describe() + " feeds both " + at(previous) + " and " + at(sink);
            }
        }
        return null;
    }
}
