package mcp.logistics;

import mcp.construction.BuildSafety;
import mcp.mining.DrillOre;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.sandbox.ItemSource;
import mindustry.world.blocks.storage.Unloader;

import java.util.*;

import static arc.math.geom.Geometry.*;
import static mindustry.Vars.*;

/** 单次查询的只读视图。按建筑中心去重，多格方块的每一格都指回同一对象。 */
final class FlowLayout {
    record Cell(int x, int y, Block block, int rotation, Building live, Item config, int link) {
        int pos() { return Point2.pack(x, y); }
        boolean enabled() { return live == null || live.enabled; }
        boolean bridge() { return block instanceof ItemBridge && block.hasItems; }
        boolean directed() { return block instanceof Junction || block instanceof Sorter || block instanceof OverflowGate; }
        boolean transport() { return directed() || block instanceof Conveyor || block instanceof Router || bridge(); }
        boolean producer() {
            return block instanceof Drill || block instanceof GenericCrafter c && c.outputItems != null
                || block instanceof Separator || block instanceof ItemSource || block instanceof Unloader;
        }

        // 工厂库存也有原料，不能当成产物。交叉器的缓存不能跨方向合并。
        Set<Item> items() {
            Set<Item> items = new LinkedHashSet<>();
            if (block instanceof GenericCrafter c && c.outputItems != null) {
                for (var stack : c.outputItems) items.add(stack.item);
            } else if (block instanceof Separator s) {
                for (var stack : s.results) items.add(stack.item);
            } else if (block instanceof Drill drill) {
                if (live instanceof Drill.DrillBuild d && d.dominantItem != null) items.add(d.dominantItem);
                else {
                    var ore = DrillOre.scan(drill, world.tile(x, y));
                    if (ore != null) items.add(ore.item());
                }
            } else if (block instanceof ItemSource || block instanceof Unloader) {
                if (config != null) items.add(config);
            } else if (transport() && !directed() && live != null && live.items != null) {
                live.items.each((item, count) -> items.add(item));
            }
            return items;
        }
    }

    private final Map<Integer, Cell> overlay = new HashMap<>();
    private final Map<Building, Cell> existing = new IdentityHashMap<>();

    // 施工预检已经按占地展开了队列和新计划；一个多格建筑只构造一个料源。
    static FlowLayout planned(Map<Tile, BuildPlan> footprint) {
        var result = new FlowLayout(null);
        var cells = new IdentityHashMap<BuildPlan, Cell>();
        footprint.forEach((tile, plan) -> result.overlay.put(tile.pos(), plan.breaking ? null :
            cells.computeIfAbsent(plan, p -> new Cell(p.x, p.y, p.block, p.rotation, null,
                p.config instanceof Item item ? item : null, -1))));
        return result;
    }

    // dir 是物品从来源进入带子的方向。这里只判几何关系，忽略瞬时满带状态。
    static String beltRejection(Cell from, Cell to, int dir) {
        if ((to.rotation + 2) % 4 == dir) return from.block instanceof Conveyor ? "head_on" : "reverse";
        if (to.block instanceof ArmoredConveyor && !(from.block instanceof Conveyor) && to.rotation != dir)
            return "armored_side";
        return null;
    }

    FlowLayout(JsonValue plans) {
        if (plans == null) return;
        if (!plans.isArray() || plans.size > 512) throw new IllegalArgumentException("expected at most 512 plans");
        for (JsonValue p : plans) {
            if (!p.isObject()) throw new IllegalArgumentException("invalid plan");
            int x = number(p.get("x")), y = number(p.get("y"));
            if (p.has("rotation")) number(p.get("rotation"));
            if (p.has("rot")) number(p.get("rot"));
            int rotation = BuildSafety.rotation(p);
            String name = string(p.get("block"));
            Block b = content.blocks().find(block -> block.name.equalsIgnoreCase(name));
            if (rotation < 0 || b == null || !b.hasBuilding()) throw new IllegalArgumentException("invalid block or rotation");
            Item config = item(p.get("config_item"));
            int link = -1;
            if (p.has("bridge_to")) {
                var to = p.get("bridge_to");
                if (!(b instanceof ItemBridge) || !b.hasItems || !to.isArray() || to.size != 2)
                    throw new IllegalArgumentException("expected bridge_to [x,y] on item bridge");
                var tile = world.tile(number(to.get(0)), number(to.get(1)));
                if (tile == null) throw new IllegalArgumentException("bridge_to outside map");
                link = tile.pos();
            }
            Cell c = new Cell(x, y, b, rotation, null, config, link);
            int lo = -(b.size - 1) / 2;
            for (int dx = lo; dx < lo + b.size; dx++) {
                for (int dy = lo; dy < lo + b.size; dy++) {
                    var t = world.tile(x + dx, y + dy);
                    if (t == null || overlay.putIfAbsent(t.pos(), c) != null)
                        throw new IllegalArgumentException("plans outside map or overlapping");
                    if (t.build != null && (t.team() != player.team() || t.build.block.size > 1
                        && (t.build.tileX() != x || t.build.tileY() != y || t.build.block.size != b.size)))
                        throw new IllegalArgumentException("foreign or partial building overlap");
                }
            }
        }
    }

    static int number(JsonValue v) {
        if (v == null || !v.isNumber() || v.asDouble() != v.asInt()) throw new IllegalArgumentException("expected integer");
        return v.asInt();
    }

    private static String string(JsonValue v) {
        if (v == null || !v.isString()) throw new IllegalArgumentException("expected name");
        return v.asString();
    }

    static Item item(JsonValue v) {
        if (v == null || v.isNull()) return null;
        String name = string(v);
        Item item = content.items().find(i -> i.name.equalsIgnoreCase(name));
        if (item == null) throw new IllegalArgumentException("unknown item");
        return item;
    }

    Cell at(int x, int y) {
        var tile = world.tile(x, y);
        if (tile == null) return null;
        Cell plan = overlay.get(tile.pos());
        if (plan != null || overlay.containsKey(tile.pos())) return plan;
        if (tile.build == null || tile.team() != player.team()) return null;
        return existing.computeIfAbsent(tile.build, b -> new Cell(b.tileX(), b.tileY(), b.block, b.rotation, b,
            b instanceof Sorter.SorterBuild s ? s.sortItem : b instanceof Unloader.UnloaderBuild u ? u.sortItem
            : b instanceof ItemSource.ItemSourceBuild source ? source.outputItem : null,
            b instanceof ItemBridge.ItemBridgeBuild bridge ? bridge.link : -1));
    }

    Cell adjacent(Cell c, int dir) {
        return at(c.x + d4x(dir), c.y + d4y(dir));
    }

    record Neighbor(Cell cell, int dir) {}

    List<Neighbor> perimeter(Cell c) {
        List<Neighbor> edges = new ArrayList<>();
        Set<Cell> seen = new HashSet<>();
        int lo = -(c.block.size - 1) / 2, hi = c.block.size / 2;
        for (int dir = 0; dir < 4; dir++) {
            int offset = dir < 2 ? hi + 1 : lo - 1;
            for (int i = lo; i <= hi; i++) {
                Cell other = at(c.x + (dir % 2 == 0 ? offset : i), c.y + (dir % 2 == 1 ? offset : i));
                if (other != null && seen.add(other)) edges.add(new Neighbor(other, dir));
            }
        }
        return edges;
    }

    Cell target(Cell c) {
        if (!c.bridge() || c.link == -1) return null;
        Cell to = at(Point2.x(c.link), Point2.y(c.link));
        if (to == null || !to.bridge() || to.link == c.pos() || to == c) return null;
        ItemBridge bridge = (ItemBridge)c.block;
        if (bridge.linkSameType && c.block != to.block) return null;
        int range = bridge.linkSameType ? bridge.range : Math.max(bridge.range, ((ItemBridge)to.block).range);
        return bridge.positionsValid(c.x, c.y, to.x, to.y, range) ? to : null;
    }

    // 根据叠加后的链接重新确定禁出方向，不能直接用上一帧的 incoming。
    List<Cell> incoming(Cell c) {
        List<Cell> sources = new ArrayList<>();
        int range = Math.max(((ItemBridge)Blocks.itemBridge).range, ((ItemBridge)Blocks.phaseConveyor).range);
        for (int dir = 0; dir < 4; dir++) {
            for (int i = 1; i <= range; i++) {
                Cell from = at(c.x + d4x(dir) * i, c.y + d4y(dir) * i);
                if (from != null && from.link == c.pos() && target(from) == c) sources.add(from);
            }
        }
        return sources;
    }

    static int direction(Cell from, Cell to) {
        if (from.x != to.x) return from.x < to.x ? 0 : 2;
        return from.y < to.y ? 1 : 3;
    }
}
