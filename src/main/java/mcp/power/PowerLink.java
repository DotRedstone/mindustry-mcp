package mcp.power;

import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildConfig;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.power.PowerNode;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 主线程只读诊断。电网身份、实际通路和末端供电分开取证。 */
public final class PowerLink {
    private static final Set<String> COORDS = Set.of("from_x", "from_y", "x", "y");
    private static final int MAX_BUILDINGS = 4096, MAX_DETAILS = 64;

    private PowerLink() {}

    public static String plan(JsonValue args) {
        var result = newObject().put("ok", false).put("dry_run", true).put("queued", 0)
            .put("batch_ready", false).put("plans", newArray()).put("steps", newArray());
        try {
            if (!state.isGame() || player == null || player.team() == Team.derelict)
                throw new IllegalArgumentException("requires an active team");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            var missing = new HashSet<>(COORDS);
            for (var arg : args) {
                if (!missing.remove(arg.name) || !BuildConfig.integer(arg))
                    throw new IllegalArgumentException("unexpected, duplicate or non-integer argument " + arg.name);
            }
            if (!missing.isEmpty()) throw new IllegalArgumentException("requires from_x, from_y, x and y");
            Building source = endpoint(args, "from_"), target = endpoint(args, "");
            if (!source.block.outputsPower && !(source.block instanceof PowerNode))
                throw new IllegalArgumentException("expected a generator, battery or power node at source");
            diagnose(source, target, result);
            result.put("ok", true);
        } catch (IllegalArgumentException e) {
            result.put("error", e.getMessage());
        }
        return result.toString(Jformat.plain);
    }

    static boolean visible(Tile t) {
        return !state.rules.fog || fogControl != null && fogControl.isVisibleTile(player.team(), t.x, t.y);
    }

    private static Building endpoint(JsonValue args, String prefix) {
        Tile t = world.tile(args.getInt(prefix + "x"), args.getInt(prefix + "y"));
        Building b = t == null || !visible(t) ? null : t.build;
        if (b == null || b.team != player.team() || !visible(b.tile) || b instanceof ConstructBuild
            || b.power == null || b.power.graph == null || !b.block.connectedPower)
            throw new IllegalArgumentException("expected a visible friendly power building at " + prefix + "x," + prefix + "y");
        return b;
    }

    static Jval xy(Tile t) {
        return newObject().put("x", t.x).put("y", t.y);
    }

    static Jval port(Building b) {
        var p = xy(b.tile).put("block", b.block.name).put("links", b.power.links.size);
        if (b.block instanceof PowerNode node)
            p.put("max_links", node.maxNodes).put("range_tiles", node.laserRange);
        return p;
    }

    // 储能建筑的 status 表示充电比例，纯节点的 status 也不能代表负载满足率。
    private static Jval report(Building b) {
        var graph = b.power.graph;
        float production = graph.getPowerProduced(), demand = graph.getPowerNeeded(), stored = graph.getBatteryStored();
        boolean consumer = b.block.consPower != null && !b.block.consPower.buffered;
        String supply = production <= 0 ? (stored > 0 ? "battery_only" : "no_generation")
            : production < demand ? "deficit" : "generation_available";
        String delivery = !consumer ? "not_measured" : b.power.status <= 0 ? "unpowered"
            : b.power.status < 0.999f ? "low_supply" : "full";
        return port(b).put("graph_id", graph.getID()).put("members", graph.all.size)
            .put("enabled", b.enabled).put("status", b.power.status).put("delivery", delivery)
            .put("produced", production).put("needed", demand).put("stored", stored).put("supply", supply);
    }

    private static void diagnose(Building source, Building target, Jval result) {
        var from = report(source);
        var to = report(target);
        boolean same = source.power.graph == target.power.graph;
        var audit = new Audit();
        var left = audit.walk(source);
        boolean connected = same && left.contains(target);
        var right = connected ? left : audit.walk(target);
        result.put("source", from).put("target", to).put("same_graph", same).put("connected", connected)
            .put("source_isolated", left.size() == 1).put("target_isolated", right.size() == 1)
            .put("audit", audit.summary()).put("repair", "none");
        if (same) {
            String delivery = to.getString("delivery"), supply = to.getString("supply");
            String reason = !connected ? "unverified_path" : supply.equals("no_generation") ? supply
                : delivery.equals("low_supply") || delivery.equals("unpowered") ? delivery
                : supply.equals("deficit") || supply.equals("battery_only") ? supply : "same_graph";
            result.put("diagnosis", reason);
            return;
        }
        result.put("diagnosis", right.size() == 1 ? "isolated_target" : "disconnected");
        var reserved = BuildSafety.reservations(player.unit());
        if (audit.inconsistent || audit.limited || left.stream().anyMatch(b -> reserved.containsKey(b.tile))
            || right.stream().anyMatch(b -> reserved.containsKey(b.tile))) {
            result.put("repair", audit.inconsistent || audit.limited ? "verify_network" : "reserved_network");
            return;
        }
        new RelayRoute(reserved, result).plan(left, right, source, target);
        if (!result.get("plans").asArray().isEmpty()) {
            var batch = new JsonReader().parse(newObject().put("plans", result.get("plans")).toString(Jformat.plain));
            var check = Jval.read(BuildTools.previewLayout(batch));
            result.put("validation", check).put("batch_ready", check.getBool("ok", false)
                && !player.dead() && player.unit().canBuild() && (state.rules.infiniteResources || player.bestCore() != null));
        }
    }

    private static final class Audit {
        final Jval links = newArray(), issues = newArray();
        int edges, anomalies, buildings;
        boolean inconsistent, limited;

        // 原版连接表还含正交导电邻居；显式 links 须另查失效坐标和反向记录。
        Set<Building> walk(Building start) {
            var reached = new LinkedHashSet<Building>();
            var queue = new ArrayDeque<Building>();
            var neighbors = new Seq<Building>();
            reached.add(start);
            queue.add(start);
            while (!queue.isEmpty()) {
                Building b = queue.remove();
                if (++buildings > MAX_BUILDINGS) {
                    limited = true;
                    break;
                }
                for (int i = 0; i < b.power.links.size; i++) {
                    int pos = b.power.links.get(i);
                    Building other = world.build(pos);
                    if (other == null || other == b || other.pos() != pos || other.power == null || other.team != b.team)
                        issue(b, pos, "invalid_link");
                    else if (!other.power.links.contains(b.pos())) issue(b, pos, "one_way_link");
                    else if (other.power.graph != b.power.graph) issue(b, pos, "graph_mismatch");
                    else if (b.pos() < pos && PowerNode.insulated(b, other)) issue(b, pos, "insulated_existing");
                }
                for (Building other : b.getPowerConnections(neighbors)) {
                    if (other == b || other.power.graph != b.power.graph || !visible(other.tile)) continue;
                    boolean explicit = b.power.links.contains(other.pos());
                    if (explicit != other.power.links.contains(b.pos())) continue;
                    if (!explicit && !b.proximity.contains(other)) continue;
                    if (b.pos() < other.pos() && ++edges <= MAX_DETAILS)
                        links.add(newObject().put("from", xy(b.tile)).put("to", xy(other.tile))
                            .put("kind", explicit ? "link" : "adjacent"));
                    if (reached.add(other)) queue.add(other);
                }
            }
            return reached;
        }

        void issue(Building b, int pos, String reason) {
            if (!reason.equals("insulated_existing")) inconsistent = true;
            if (++anomalies <= MAX_DETAILS)
                issues.add(newObject().put("from", xy(b.tile)).put("to", newObject()
                    .put("x", Point2.x(pos)).put("y", Point2.y(pos))).put("reason", reason));
        }

        Jval summary() {
            return newObject().put("edges", edges).put("links", links).put("issues", issues)
                .put("limited", limited).put("truncated", edges > MAX_DETAILS || anomalies > MAX_DETAILS);
        }
    }
}
