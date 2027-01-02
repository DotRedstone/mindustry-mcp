package mcp.power;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.power.PowerGraph;
import mindustry.world.blocks.power.PowerNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 游戏主线程按原版分网取快照，不执行配电或重连。 */
public final class PowerAudit {
    private PowerAudit() {}

    private static boolean active() {
        return GameGuards.activeTeam();
    }

    /** 保留 get_status.power 的整数口径，按全队合计后取整。 */
    public static String status() {
        var grids = active() ? scan(false) : List.<Grid>of();
        return totals(grids).toString(Jformat.plain);
    }

    public static String alertSummary() {
        if (!active()) return "{\"deficit_grids\":0,\"unpowered_loads\":0,\"critical_affected\":0}";
        var grids = scan(true);
        int deficit = 0, unpowered = 0, critical = 0;
        for (var g : grids) {
            if (g.reading.needed > g.reading.produced) deficit++;
            unpowered += g.unpowered;
            critical += g.critical;
        }
        return newObject()
            .put("deficit_grids", deficit)
            .put("unpowered_loads", unpowered)
            .put("critical_affected", critical)
            .toString(Jformat.plain);
    }

    public static String audit(JsonValue args) {
        if (!active()) return error("requires an active team");
        int limit = 12, loadLimit = 4;
        if (args != null) {
            if (!args.isObject()) return error("expected arguments");
            for (var arg : args) {
                if (arg != args.get(arg.name) || !Args.isInt(arg) || arg.asInt() < 1)
                    return error("expected unique positive integer limits");
                if (arg.name.equals("limit") && arg.asInt() <= 32) limit = arg.asInt();
                else if (arg.name.equals("load_limit") && arg.asInt() <= 8) loadLimit = arg.asInt();
                else return error("expected limit (1-32) or load_limit (1-8)");
            }
        }
        var grids = scan(true);
        grids.sort(Comparator.comparingInt(Grid::priority).thenComparingInt(g -> g.anchor.pos()));
        var details = newArray();
        boolean truncated = grids.size() > limit;
        for (int i = 0; i < Math.min(grids.size(), limit); i++) {
            var grid = grids.get(i);
            details.add(grid.report(loadLimit));
            truncated |= grid.faults.size() > loadLimit;
        }
        return totals(grids).put("ok", true)
            .put("deficit_grids", grids.stream().filter(g -> g.reading.needed > g.reading.produced).count())
            .put("critical_affected", grids.stream().mapToInt(g -> g.critical).sum())
            .put("networks", details)
            .put("truncated", truncated).toString(Jformat.plain);
    }

    private static String error(String message) {
        return newObject().put("ok", false).put("error", message).toString(Jformat.plain);
    }

    private static List<Grid> scan(boolean details) {
        // Groups.build 只含参与更新的建筑，会漏掉独立的纯节点、电池和沙盒电源。
        var byGraph = new IdentityHashMap<PowerGraph, Grid>();
        var team = player.team();
        var data = state.teams.getOrNull(team);
        if (data == null) return new ArrayList<>();
        for (var b : data.buildings) {
            if (b.team != team || b.power == null || b.power.graph == null || !b.block.connectedPower
                || b instanceof ConstructBuild || !b.isValid() || world.build(b.pos()) != b
                || !PowerLink.visible(b.tile)) continue;
            var grid = byGraph.computeIfAbsent(b.power.graph, ignored -> new Grid());
            double request = grid.reading.add(b);
            if (details) grid.inspect(b, request);
        }
        return new ArrayList<>(byGraph.values());
    }

    private static Jval totals(List<Grid> grids) {
        double produced = 0, needed = 0;
        for (var grid : grids) {
            produced += grid.reading.produced;
            needed += grid.reading.needed;
        }
        return newObject().put("grids", grids.size()).put("produced_per_sec", Math.round(produced))
            .put("needed_per_sec", Math.round(needed));
    }

    private static Jval site(Building b) {
        return PowerLink.xy(b.tile).put("block", b.block.name);
    }

    private record Fault(Building build, double request) {
        boolean critical() {
            return switch (build.block.category) {
                case turret, defense, effect -> true;
                default -> false;
            };
        }

        Jval report() {
            return site(build).put("status", build.power.status).put("delivery", PowerReading.delivery(build))
                .put("critical", critical()).put("needed_per_sec", request).put("requesting", request > 0);
        }
    }

    private static final class Grid {
        final PowerReading reading = new PowerReading();
        final List<Fault> faults = new ArrayList<>();
        Building anchor;
        int members, unpowered, lowSupply, critical, requestingAffected;

        // 优先提供可直接作为 plan_power_link 起点的建筑。
        private static int rank(Building b) {
            if (b.block.outputsPower && (b.block.consPower == null || !b.block.consPower.buffered)) return 0;
            if (b.block instanceof PowerNode) return 1;
            return b.block.outputsPower ? 2 : 3;
        }

        void inspect(Building b, double request) {
            members++;
            if (anchor == null || rank(b) < rank(anchor) || rank(b) == rank(anchor) && b.pos() < anchor.pos())
                anchor = b;
            if (!b.enabled) return;
            switch (PowerReading.delivery(b)) {
                case "unpowered" -> unpowered++;
                case "low_supply" -> lowSupply++;
                default -> { return; }
            }
            var fault = new Fault(b, request);
            faults.add(fault);
            if (fault.critical()) critical++;
            if (request > 0) requestingAffected++;
        }

        int priority() {
            if (critical > 0) return unpowered > 0 ? 0 : 1;
            if (unpowered > 0) return 2;
            if (lowSupply > 0) return 3;
            if (reading.needed > reading.produced) return 4;
            return reading.consumers > 0 || reading.generators > 0 ? 5 : 6;
        }

        Jval report(int limit) {
            faults.sort(Comparator.comparing(Fault::critical).reversed()
                .thenComparingDouble(f -> f.build.power.status).thenComparing(f -> f.request == 0)
                .thenComparingInt(f -> f.build.pos()));
            var loads = newArray();
            for (int i = 0; i < Math.min(limit, faults.size()); i++) loads.add(faults.get(i).report());
            return reading.appendTo(newObject().put("graph_id", anchor.power.graph.getID())
                .put("anchor", site(anchor)).put("members", members).put("isolated", members == 1)
                .put("nodes_only", reading.generators + reading.batteries + reading.consumers == 0)
                .put("generators", reading.generators).put("batteries", reading.batteries)
                .put("consumers", reading.consumers).put("unpowered", unpowered)
                .put("low_supply", lowSupply).put("critical_affected", critical)
                .put("requesting_affected", requestingAffected)
                .put("affected_loads", loads).put("loads_truncated", faults.size() > limit));
        }
    }
}
