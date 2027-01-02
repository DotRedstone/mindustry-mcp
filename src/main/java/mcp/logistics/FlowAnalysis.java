package mcp.logistics;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.sandbox.*;
import mindustry.world.blocks.storage.*;

import java.util.*;

import static mcp.logistics.FlowLayout.*;
import static mcp.logistics.FlowReport.pos;
import static mcp.core.JsonText.*;
import static mindustry.Vars.world;

/** 只分析单次调用可见的己方物流拓扑，不调用可能改变轮转或缓存的接收方法。 */
public final class FlowAnalysis {
    // 路由器仅避开刚向它供料的正向溢流门。分配器一侧可能紧邻多个门。
    private record State(Cell cell, int in, Item item, Cell excluded) {
        State(Cell cell, int in, Item item) { this(cell, in, item, null); }
    }
    private final FlowLayout layout;
    private final FlowReport report;
    private final int x, y, radius, maxNodes;
    private final boolean trace;
    private final Set<State> seen = new HashSet<>(), active = new HashSet<>();
    private final Set<Cell> reached = new LinkedHashSet<>();
    private final Map<Cell, Set<Cell>> inputs = new LinkedHashMap<>();
    private final Map<Cell, Set<Item>> materials = new HashMap<>();

    public static String analyze(JsonValue args) { return run(args, false); }
    public static String trace(JsonValue args) { return run(args, true); }

    private static String run(JsonValue args, boolean trace) {
        try {
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            FlowAnalysis flow = new FlowAnalysis(args, trace);
            if (trace) flow.start(item(args.get("item")));
            else flow.scan();
            flow.summarize();
            return flow.report.json(flow.seen.size(), trace, args.has("plans"));
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"error\":" + quote(e.getMessage()) + "}";
        }
    }

    private static int option(JsonValue args, String key, int fallback, int min, int max) {
        int value = args.has(key) ? number(args.get(key)) : fallback;
        if (value < min || value > max) throw new IllegalArgumentException("invalid " + key);
        return value;
    }

    private FlowAnalysis(JsonValue args, boolean trace) {
        this.trace = trace;
        x = number(args.get("x"));
        y = number(args.get("y"));
        if (world.tile(x, y) == null) throw new IllegalArgumentException("outside map");
        radius = trace ? 0 : option(args, "radius", 10, 0, 32);
        maxNodes = option(args, "max_nodes", 256, 1, 256);
        report = new FlowReport(option(args, "limit", 96, 1, 128));
        layout = new FlowLayout(args.get("plans"));
    }

    private boolean inside(Cell c) {
        int lo = -(c.block().size - 1) / 2, hi = c.block().size / 2;
        return trace || c.x() + lo <= x + radius && c.x() + hi >= x - radius
            && c.y() + lo <= y + radius && c.y() + hi >= y - radius;
    }

    private void start(Item requested) {
        Cell c = layout.at(x, y);
        if (c == null) throw new IllegalArgumentException("no friendly building at start");
        if (c.directed()) {
            // 没有上一步时只从相邻可供料方向尝试，不用元件内部 rotation 猜方向。
            inferInputs(c, requested, false);
            if (!reached.contains(c)) report.event("issues", c, "unknown_input", "unknown", requested, "");
        } else if (requested != null && c.producer() && !c.items().isEmpty() && !c.items().contains(requested)) {
            report.event("issues", c, "wrong_output", "known", requested, "");
        } else {
            seed(c, requested, "start");
        }
    }

    private void scan() {
        Set<Cell> cells = new LinkedHashSet<>();
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                Cell c = layout.at(x + dx, y + dy);
                if (c != null && (c.transport() || c.producer() || unsupported(c.block()))) cells.add(c);
            }
        }
        // 先追生产端。若先从已经堵在入口的成品起步，状态去重会掩盖它来自同一工厂的路径。
        for (Cell c : cells) {
            if (c.producer()) seed(c, null, "producer");
        }
        for (Cell c : cells) {
            if (seen.size() == maxNodes && !reached.contains(c)) {
                report.truncated = true;
                return;
            }
            if (!c.producer() && !c.items().isEmpty()) seed(c, null, "inventory");
            if (c.transport()) inferInputs(c, null, true);
            if (c.bridge()) {
                for (Cell from : layout.incoming(c)) {
                    if (!inside(from)) input(from, c, direction(from, c), null, "boundary");
                }
            }
        }
        for (Cell c : cells) {
            if (!reached.contains(c) && !c.directed()) visit(new State(c, -1, null), false);
        }
        for (Cell c : cells) {
            if (c.directed() && !reached.contains(c) && seen.size() < maxNodes)
                report.event("issues", c, "unknown_input", "unknown", null, "");
        }
    }

    private void inferInputs(Cell c, Item requested, boolean boundaryOnly) {
        for (Neighbor neighbor : layout.perimeter(c)) {
            Cell from = neighbor.cell();
            int dir = (neighbor.dir() + 2) % 4;
            if (boundaryOnly && inside(from)) continue;
            if (from.block() instanceof Conveyor ? from.rotation() != dir : !from.transport() && !from.producer()) continue;
            if (from.bridge() && (layout.target(from) != null || layout.incoming(from).stream()
                .anyMatch(src -> direction(from, src) == dir))) continue;
            if (reject(from, c, dir, requested) == null)
                input(from, c, dir, requested, boundaryOnly ? "boundary" : "input");
        }
    }

    private void input(Cell from, Cell to, int dir, Item requested, String type) {
        Set<Item> items = requested == null ? from.items() : Set.of(requested);
        if (items.isEmpty()) items = Collections.singleton(null);
        for (Item item : items) {
            report.event("sources", from, type, "possible", item, ",\"to\":" + pos(to));
            remember(from, to, item);
            visit(next(from, to, dir, item), true);
        }
    }

    private void seed(Cell c, Item requested, String type) {
        Set<Item> items = requested != null ? Set.of(requested) : c.items();
        if (items.isEmpty()) items = Collections.singleton(null);
        for (Item item : items) {
            report.event("sources", c, type, item == null ? "unknown" : "known", item, "");
            visit(new State(c, -1, item), false);
        }
    }

    private State next(Cell from, Cell c, int dir, Item item) {
        boolean router = c.block() instanceof Router;
        return new State(c, c.directed() || router ? dir : -1, item,
            router && from.block() == Blocks.overflowGate ? from : null);
    }

    private void visit(State s, boolean uncertain) {
        Cell c = s.cell;
        if (seen.contains(s)) {
            if (active.contains(s)) issue(s, "loop", uncertain ? "possible" : "known", "");
            return;
        }
        if (seen.size() >= maxNodes) {
            report.truncated = true;
            return;
        }
        seen.add(s);
        active.add(s);
        reached.add(c);
        report.node(c, s.in, s.item);
        if (c.live() instanceof Conveyor.ConveyorBuild belt && (belt.clogHeat > 0.5f || belt.len >= 3))
            issue(s, "bottleneck", "possible", ",\"reason\":\"congested\"");
        if (c.block() instanceof Conveyor) {
            send(s, c.rotation(), "belt", "known", uncertain);
        } else if (c.block() instanceof Junction) {
            send(s, s.in, "straight", "known", uncertain);
        } else if (c.block() instanceof Sorter sorter) {
            boolean unknown = s.item == null && c.config() != null;
            boolean straight = ((s.item != null && s.item == c.config()) != sorter.invert) == c.enabled();
            boolean found = false;
            if (unknown || straight) found = send(s, s.in, "sort_straight", unknown ? "possible" : "known", uncertain);
            if (unknown || !straight) found |= sides(s, "sort_side", uncertain);
            if (!found && (unknown || !straight)) issue(s, "dead_end", "known", "");
        } else if (c.block() instanceof OverflowGate gate) {
            boolean sideFirst = gate.invert == c.enabled();
            boolean found = send(s, s.in, sideFirst ? "fallback" : "preferred", "possible", uncertain);
            found |= sides(s, sideFirst ? "preferred" : "fallback", uncertain);
            if (!found) issue(s, "dead_end", "known", "");
        } else if (c.bridge()) {
            Cell to = layout.target(c);
            if (to != null) {
                connect(s, to, direction(c, to), "bridge", "known", uncertain);
            } else {
                List<Cell> incoming = layout.incoming(c);
                if (c.link() != -1 || incoming.isEmpty()) issue(s, "invalid_bridge", "known", "");
                int blocked = 0;
                for (Cell from : incoming) blocked |= 1 << direction(c, from);
                dump(s, blocked);
            }
        } else if (c.block() instanceof Router || c.producer()) {
            dump(s, 0);
        } else {
            report.event("exits", c, "unsupported", "unknown", s.item, "");
        }
        active.remove(s);
    }

    private boolean sides(State s, String type, boolean uncertain) {
        return send(s, (s.in + 1) % 4, type, "possible", uncertain)
             | send(s, (s.in + 3) % 4, type, "possible", uncertain);
    }

    private void dump(State s, int blocked) {
        Cell c = s.cell;
        boolean found = false;
        for (Neighbor neighbor : layout.perimeter(c)) {
            int dir = neighbor.dir();
            Cell to = neighbor.cell();
            if ((blocked & 1 << dir) != 0 || to == s.excluded || reject(c, to, dir, s.item) != null) continue;
            connect(s, to, dir, "dump", "possible", true);
            found = true;
        }
        if (!found) issue(s, "dead_end", c.producer() ? "possible" : "known", "");
    }

    private boolean send(State s, int dir, String type, String confidence, boolean uncertain) {
        Cell from = s.cell, to = layout.adjacent(from, dir);
        String reason = reject(from, to, dir, s.item);
        if (reason == null && from.block().instantTransfer && to.block().instantTransfer) {
            Cell previous = layout.adjacent(from, (s.in + 2) % 4);
            if (previous != null && previous.block().instantTransfer) reason = "instant_chain";
        }
        if (reason != null) {
            if (reason.equals("wrong_item") && to.block() instanceof GenericCrafter
                && active.contains(new State(to, -1, s.item))) {
                issue(s, "factory_feedback", "possible", ",\"factory\":" + pos(to));
            }
            if (confidence.equals("known") || reason.equals("instant_chain")) {
                issue(s, reason.equals("head_on") ? "head_on" : reason.equals("instant_chain") ? reason : "dead_end",
                    confidence, ",\"dir\":" + dir + ",\"reason\":" + quote(reason));
            }
            return false;
        }
        connect(s, to, dir, type, confidence, uncertain);
        return true;
    }

    private static boolean unsupported(Block b) {
        return b instanceof StackConveyor || b instanceof Duct || b instanceof DuctBridge
            || b instanceof DuctRouter || b instanceof MassDriver;
    }

    private String reject(Cell from, Cell to, int dir, Item item) {
        if (to == null) return "no_receiver";
        Block b = to.block();
        if (b instanceof Conveyor) {
            return beltRejection(from, to, dir);
        } else if (to.bridge()) {
            Cell target = layout.target(to);
            if (target == null || direction(to, target) == (dir + 2) % 4) return "bridge_input";
        } else if (b instanceof ItemTurret turret) {
            if (item != null && !turret.ammoTypes.containsKey(item)) return "wrong_ammo";
        } else if (b instanceof GenericCrafter || b instanceof Drill || b instanceof Separator) {
            if (item == null ? !b.acceptsItems : !b.consumesItem(item)) return "wrong_item";
        } else if (b instanceof ItemSource || b instanceof Unloader ||
            !(to.transport() || b instanceof StorageBlock || b instanceof ItemVoid || unsupported(b) || b.acceptsItems)) {
            return "not_item_input";
        }
        return null;
    }

    private void connect(State s, Cell to, int dir, String type, String confidence, boolean uncertain) {
        Cell from = s.cell;
        boolean outside = !inside(to);
        boolean unknown = !to.transport() && !(to.block() instanceof StorageBlock || to.block() instanceof ItemVoid
            || s.item != null && (to.block() instanceof ItemTurret || to.block().consumesItem(s.item)));
        if (unknown) confidence = "unknown";
        else if (trace && uncertain) confidence = "possible";
        report.edge(from, to, s.in, dir, s.item, type, confidence);
        if (outside || !to.transport()) {
            report.event("exits", to, outside ? "boundary" : unknown ? "unknown_receiver" : "receiver", confidence,
                s.item, ",\"from\":" + pos(from));
            return;
        }
        if (from.block() instanceof Conveyor a && to.block() instanceof Conveyor b && a.displayedSpeed > b.displayedSpeed)
            issue(s, "bottleneck", "possible", ",\"reason\":\"slower_belt\",\"to\":" + pos(to));
        remember(from, to, s.item);
        visit(next(from, to, dir, s.item), uncertain || !confidence.equals("known"));
    }

    private void remember(Cell from, Cell to, Item item) {
        if (!to.directed()) {
            inputs.computeIfAbsent(to, k -> new LinkedHashSet<>()).add(from);
            if (item != null) materials.computeIfAbsent(to, k -> new LinkedHashSet<>()).add(item);
        }
    }

    private void summarize() {
        for (Cell c : reached) {
            if (c.block() instanceof Conveyor && trace) {
                // 跟踪不向旁路递归，仍检查直接指向当前带的其他带子。
                for (int dir = 0; dir < 4; dir++) {
                    Cell from = layout.adjacent(c, (dir + 2) % 4);
                    if (from != null && from.block() instanceof Conveyor && from.rotation() == dir
                        && reject(from, c, dir, null) == null) {
                        remember(from, c, null);
                        for (Item item : from.items()) remember(from, c, item);
                    }
                }
            }
            Set<Cell> feeds = inputs.getOrDefault(c, Set.of());
            if (!trace && c.block() instanceof Conveyor && feeds.isEmpty() && !report.truncated)
                report.event("sources", c, "open_input", "unknown", null, "");
            Set<Item> inventory = c.transport() ? c.items() : Set.of();
            boolean mixed = inventory.size() > 1;
            if (mixed || feeds.size() > 1) {
                Set<Item> items = mixed ? inventory : materials.getOrDefault(c, Set.of());
                String detail = ",\"reason\":" + quote(mixed ? "inventory" : "merge")
                    + ",\"from\":" + feeds.stream().map(FlowReport::pos).toList()
                    + ",\"items\":" + strArray(items.stream().map(i -> i.name).toList());
                report.event("issues", c, "mixing", mixed ? "known" : "possible", null, detail);
            }
            if (feeds.size() > 1)
                report.event("issues", c, "bottleneck", "possible", null, ",\"reason\":\"merge\"");
        }
    }

    private void issue(State s, String type, String confidence, String detail) {
        report.event("issues", s.cell, type, confidence, s.item, ",\"in\":" + s.in + detail);
    }
}
