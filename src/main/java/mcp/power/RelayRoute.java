package mcp.power;

import arc.math.geom.Circle;
import arc.math.geom.Intersector;
import arc.math.geom.Rect;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.core.World;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.power.PowerNode;

import java.util.*;

import static arc.util.serialization.Jval.*;
import mcp.core.GameGuards;
import mcp.core.Plans;
import static mindustry.Vars.*;

/** 用两个已核实连通的分量作为起终点，不靠推测的旧线跨越断口。 */
final class RelayRoute {
    private static final int MAX_PORTS = 256, MAX_EXPANDED = 16384, MAX_SITES = 32768;
    private final PowerNode relay = (PowerNode)Blocks.powerNode;
    private final Circle circle = new Circle();
    private final Rect rect = new Rect();
    private final Map<Tile, BuildPlan> reserved;
    private final Set<Tile> excluded;
    private final Set<Tile> virtualNodes;
    private final Map<Tile, Boolean> buildable = new HashMap<>();
    private final Jval result, rejected = newObject();
    private int minX = world.width(), minY = world.height(), maxX, maxY;

    RelayRoute(Map<Tile, BuildPlan> reserved, Jval result) {
        this(reserved, result, Set.of(), Set.of());
    }

    RelayRoute(Map<Tile, BuildPlan> reserved, Jval result, Set<Tile> excluded) {
        this(reserved, result, excluded, Set.of());
    }

    RelayRoute(Map<Tile, BuildPlan> reserved, Jval result, Set<Tile> excluded, Set<Tile> virtualNodes) {
        this.reserved = reserved;
        this.result = result;
        this.excluded = excluded == null ? Set.of() : excluded;
        this.virtualNodes = virtualNodes == null ? Set.of() : virtualNodes;
    }

    void plan(Set<Building> left, Set<Building> right, Building source, Building target) {
        var starts = nearest(left, target);
        var ends = nearest(right, source);
        result.put("ports_limited", left.size() > MAX_PORTS || right.size() > MAX_PORTS)
            .put("rejected_sites", rejected);
        Building a = source, b = target, manualFrom = null, manualTo = null;
        for (var u : starts) {
            for (var v : ends) {
                float d = u.dst2(v);
                if (d < a.dst2(b)) {
                    a = u;
                    b = v;
                }
                if ((manualFrom == null || d < manualFrom.dst2(manualTo)) && reason(u, v).equals("missing_link")) {
                    manualFrom = u;
                    manualTo = v;
                }
            }
        }
        result.put("gap", newObject().put("from", PowerLink.port(a)).put("to", PowerLink.port(b))
            .put("distance_tiles", a.dst(b) / tilesize).put("reason", reason(a, b)));
        if (manualFrom != null) {
            if (accepts(manualFrom, manualTo)) step(manualFrom.tile, manualTo.tile, "manual_link");
            else step(manualTo.tile, manualFrom.tile, "manual_link");
            result.put("repair", "manual_link");
            return;
        }
        // 已规划主干节点若可直接覆盖目标，复用该虚拟节点，不再重复拉新线。
        if (!virtualNodes.isEmpty()) {
            Tile bestVn = null;
            Building bestEnd = null;
            float bestD2 = Float.MAX_VALUE;
            for (Tile vn : virtualNodes) {
                if (excluded.contains(vn)) continue;
                for (Building v : ends) {
                    if (reaches(vn, v) && !blocked(vn, v.tile)) {
                        float d2 = v.dst2(vn);
                        if (d2 < bestD2) {
                            bestD2 = d2;
                            bestVn = vn;
                            bestEnd = v;
                        }
                    }
                }
            }
            if (bestVn != null) {
                step(bestVn, bestEnd.tile, "verify_after_build");
                result.put("repair", "build_then_verify");
                return;
            }
        }

        Map<Tile, Building> goals = sites(ends);
        if (goals == null) return;
        if (goals.isEmpty()) {
            result.put("repair", "no_target_site");
            return;
        }
        for (Tile t : goals.keySet()) {
            minX = Math.min(minX, t.x);
            maxX = Math.max(maxX, t.x);
            minY = Math.min(minY, t.y);
            maxY = Math.max(maxY, t.y);
        }
        Map<Tile, Building> realSeeds = sites(starts);
        if (realSeeds == null) return;
        Map<Tile, Tile> seedOrigin = new LinkedHashMap<>();
        Map<Tile, Boolean> seedManual = new HashMap<>();
        for (var e : realSeeds.entrySet()) {
            seedOrigin.put(e.getKey(), e.getValue().tile);
            seedManual.put(e.getKey(), !reaches(e.getKey(), e.getValue()));
        }
        if (!virtualNodes.isEmpty()) {
            int radius = (int) Math.ceil(relay.laserRange);
            for (Tile vn : virtualNodes) {
                if (excluded.contains(vn)) continue;
                for (int x = vn.x - radius; x <= vn.x + radius; x++) {
                    for (int y = vn.y - radius; y <= vn.y + radius; y++) {
                        Tile t = world.tile(x, y);
                        if (t == null || seedOrigin.containsKey(t) || !relay.overlaps(vn, t)) continue;
                        if (!buildable.computeIfAbsent(t, this::available) || blocked(vn, t)) continue;
                        seedOrigin.put(t, vn);
                        seedManual.put(t, false);
                    }
                }
            }
        }
        if (seedOrigin.isEmpty()) {
            result.put("repair", "no_source_site");
            return;
        }
        search(seedOrigin, seedManual, goals, target);
    }

    private List<Building> nearest(Set<Building> network, Building toward) {
        return network.stream().sorted(Comparator.comparingDouble(toward::dst2)).limit(MAX_PORTS).toList();
    }

    private boolean full(Building b) {
        return b.block instanceof PowerNode node && b.power.links.size >= node.maxNodes;
    }

    private boolean accepts(Building a, Building b) {
        return a.block instanceof PowerNode node && node.linkValid(a, b, false);
    }

    private String reason(Building a, Building b) {
        if (full(a) || full(b)) return "capacity";
        if (!(a.block instanceof PowerNode) && !(b.block instanceof PowerNode)) return "needs_node";
        if (!accepts(a, b) && !accepts(b, a)) {
            if (a.block != b.block && (a.block instanceof PowerNode n && n.sameBlockConnection
                || b.block instanceof PowerNode m && m.sameBlockConnection)) return "incompatible";
            return "out_of_range";
        }
        if (PowerNode.insulated(a, b) || PowerNode.insulated(b, a)) return "insulated";
        return unsafeRay(a.tile, b.tile) ? "reserved_insulator_or_unseen" : "missing_link";
    }

    // 两端配置方向可能不同，保守检查两个方向的射线和排队中的绝缘建筑。
    private boolean blocked(Tile a, Tile b) {
        return PowerNode.insulated(a, b) || PowerNode.insulated(b, a) || unsafeRay(a, b);
    }

    private boolean unsafeRay(Tile a, Tile b) {
        if (reserved.isEmpty() && !state.rules.fog) return false;
        return World.raycast(a.x, a.y, b.x, b.y, this::unsafe) || World.raycast(b.x, b.y, a.x, a.y, this::unsafe);
    }

    private boolean unsafe(int x, int y) {
        Tile t = world.tile(x, y);
        BuildPlan plan = reserved.get(t);
        return !GameGuards.visible(t) || plan != null && !plan.breaking && plan.block.insulated;
    }

    private boolean available(Tile t) {
        var r = state.rules;
        String reason = null;
        if (!GameGuards.visible(t) || !GameGuards.insideLimits(t)) reason = "outside";
        else if (t.block() != Blocks.air || t.build != null) reason = "occupied";
        else if (reserved.containsKey(t)) reason = "reserved";
        else if (excluded.contains(t)) reason = "excluded";
        else {
            for (Tile spawn : spawner.getSpawns()) {
                if (t.within(spawn, r.dropZoneRadius + tilesize)) {
                    reason = "drop_zone";
                    break;
                }
            }
            if (reason == null && !Build.validPlace(relay, player.team(), t.x, t.y, 0)) reason = "invalid_place";
        }
        if (reason == null) return true;
        rejected.put(reason, rejected.getInt(reason, 0) + 1);
        return false;
    }

    // linkValid 的圆与建筑占地相交规则；空格将建成 1×1 节点，不能借用现有建筑模拟放置。
    private boolean reaches(Tile t, Building b) {
        return Intersector.overlaps(circle.set(t.worldx(), t.worldy(), relay.laserRange * tilesize), b.tile.getHitbox(rect));
    }

    private Map<Tile, Building> sites(List<Building> ports) {
        var sites = new LinkedHashMap<Tile, Building>();
        for (Building b : ports) {
            if (full(b) || !b.block.connectedPower || b.isInsulated()) continue;
            float range = b.block instanceof PowerNode n ? n.laserRange : 0;
            int radius = (int)Math.ceil(Math.max(relay.laserRange, range) + b.block.size / 2f);
            for (int x = b.tileX() - radius; x <= b.tileX() + radius; x++) {
                if (buildable.size() >= MAX_SITES) {
                    result.put("repair", "search_limit");
                    return null;
                }
                for (int y = b.tileY() - radius; y <= b.tileY() + radius; y++) {
                    Tile t = world.tile(x, y);
                    if (t == null || !buildable.computeIfAbsent(t, this::available)) continue;
                    boolean auto = reaches(t, b);
                    if (!auto && (range == 0 || !Intersector.overlaps(
                        circle.set(b.x, b.y, range * tilesize), t.getHitbox(rect)))) continue;
                    Building prior = sites.get(t);
                    if (prior != null) {
                        boolean priorAuto = reaches(t, prior);
                        if (priorAuto && !auto) continue;
                        if (auto == priorAuto && endpointPenalty(t, b.tile) >= endpointPenalty(t, prior.tile)) continue;
                    }
                    if (!blocked(t, b.tile)) sites.put(t, b);
                }
            }
        }
        return sites;
    }

    private record Hop(Tile tile, Hop previous, int cost, int estimate, int turns, int axis, float tie) {}

    private static int stepAxis(Tile from, Tile to) {
        int dx = Math.abs(to.x - from.x), dy = Math.abs(to.y - from.y);
        if (dx == 0 && dy == 0) return 0;
        return dy == 0 ? 1 : dx == 0 ? 2 : 3;
    }

    // 首跳与末跳只施加轻度斜角惩罚，避免单节点跨障/贴端用例多塞无用中继。
    private static int endpointPenalty(Tile a, Tile b) {
        int dx = Math.abs(b.x - a.x), dy = Math.abs(b.y - a.y);
        return Math.min(40, Math.min(dx, dy) * 8);
    }

    // 中继间跳跃强偏好满 6 格等距正交主干与单次 90° L 弯，斜跳仅在正交受阻时退化使用。
    private static int relayStepCost(Tile from, Tile to, int prevAxis) {
        int dx = Math.abs(to.x - from.x), dy = Math.abs(to.y - from.y);
        int curAxis = stepAxis(from, to);
        if (dx == 0 || dy == 0) {
            int len = dx + dy;
            int base = 100 + Math.max(0, 6 - len);
            boolean turned = (prevAxis == 1 && curAxis == 2) || (prevAxis == 2 && curAxis == 1);
            return base + (turned ? 25 : 0);
        }
        return 100 + 80 + 30 * Math.min(dx, dy);
    }

    // 以目标包围盒的 L1 下界除以最大正交跨度 6 构造可采纳启发值（所有跳跃单位 L1 代价均 >= 100/6）。
    private Hop hop(Tile t, Hop previous, Tile origin, Building goalTarget, Building target) {
        int curAxis, cost, turns;
        if (previous == null) {
            curAxis = stepAxis(origin, t);
            cost = 100 + endpointPenalty(origin, t);
            turns = 0;
        } else {
            curAxis = stepAxis(previous.tile, t);
            cost = previous.cost + relayStepCost(previous.tile, t, previous.axis);
            boolean turned = (previous.axis == 1 && curAxis == 2) || (previous.axis == 2 && curAxis == 1);
            turns = previous.turns + (turned ? 1 : 0);
        }
        if (goalTarget != null) cost += endpointPenalty(t, goalTarget.tile);
        int dx = Math.max(0, Math.max(minX - t.x, t.x - maxX));
        int dy = Math.max(0, Math.max(minY - t.y, t.y - maxY));
        int l1 = dx + dy;
        int heuristic = ((l1 + 5) / 6) * 100;
        return new Hop(t, previous, cost, cost + heuristic, turns, curAxis, target.dst2(t));
    }

    private static long stateKey(Tile t, int axis) {
        return (((long) t.pos() & 0xFFFFFFFFL) << 2) | (axis & 3);
    }

    private void search(Map<Tile, Tile> seedOrigin, Map<Tile, Boolean> seedManual, Map<Tile, Building> goals, Building target) {
        var open = new PriorityQueue<>(Comparator.comparingInt(Hop::estimate)
            .thenComparingInt(Hop::turns)
            .thenComparingInt(h -> -h.cost)
            .thenComparingDouble(Hop::tie)
            .thenComparingInt(h -> h.tile.pos()));
        Map<Long, Hop> best = new HashMap<>();
        for (Tile t : seedOrigin.keySet()) {
            Hop first = hop(t, null, seedOrigin.get(t), goals.get(t), target);
            best.put(stateKey(t, first.axis), first);
            open.add(first);
        }
        int radius = (int)Math.ceil(relay.laserRange);
        int expanded = 0;
        while (!open.isEmpty()) {
            Hop h = open.remove();
            Tile t = h.tile;
            if (best.get(stateKey(t, h.axis)) != h) continue;
            if (goals.containsKey(t)) {
                describe(h, seedOrigin, seedManual, goals.get(t));
                return;
            }
            if (++expanded > MAX_EXPANDED || buildable.size() >= MAX_SITES) {
                result.put("repair", "search_limit");
                return;
            }
            for (int x = t.x - radius; x <= t.x + radius; x++) {
                for (int y = t.y - radius; y <= t.y + radius; y++) {
                    Tile next = world.tile(x, y);
                    if (next == null || !relay.overlaps(t, next)
                        || !buildable.computeIfAbsent(next, this::available) || blocked(t, next)) continue;
                    Hop updated = hop(next, h, null, goals.get(next), target);
                    long key = stateKey(next, updated.axis);
                    Hop old = best.get(key);
                    if (old == null || updated.cost < old.cost
                        || (updated.cost == old.cost && updated.turns < old.turns)) {
                        best.put(key, updated);
                        open.add(updated);
                    }
                }
            }
        }
        result.put("repair", "no_route");
    }

    private final List<BuildPlan> plans = new ArrayList<>();
    private final List<Tile> plannedTiles = new ArrayList<>();

    List<BuildPlan> plans() { return plans; }

    List<Tile> plannedTiles() { return plannedTiles; }

    private void describe(Hop end, Map<Tile, Tile> seedOrigin, Map<Tile, Boolean> seedManual, Building target) {
        var path = new ArrayDeque<Tile>();
        for (Hop h = end; h != null; h = h.previous) path.addFirst(h.tile);
        Tile first = path.getFirst();
        Tile previous = seedOrigin.get(first);
        boolean firstManual = seedManual.getOrDefault(first, false);
        for (Tile t : path) {
            plans.add(new BuildPlan(t.x, t.y, 0, relay));
            plannedTiles.add(t);
            result.get("plans").add(Plans.xy(t).put("block", relay.name).put("rotation", 0));
            step(previous, t, t == first && firstManual ? "manual_link" : "verify_after_build");
            previous = t;
        }
        step(previous, target.tile, reaches(previous, target) ? "verify_after_build" : "manual_link");
        result.put("repair", "build_then_verify");
    }

    private void step(Tile a, Tile b, String action) {
        result.get("steps").add(newObject().put("from", Plans.xy(a)).put("to", Plans.xy(b)).put("action", action));
    }
}
