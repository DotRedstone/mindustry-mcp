package mcp.production;

import mcp.construction.BuildConfig;
import mcp.mining.DrillOre;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;

import java.util.*;

import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 整片直采。只向本次新建、矿种已知且仍有余量的出料带合流。 */
final class OreField {
    private static final class Lane {
        final int id;
        final BuildPlan end;
        double rate;
        int drills;

        Lane(int id, BuildPlan end) {
            this.id = id;
            this.end = end;
        }
    }

    private final PlannerLayout layout;
    private final int x, y, radius;
    private final Drill drill;
    private final Item product;
    private final int limit;
    private final double budget;
    private final List<Lane> lanes = new ArrayList<>();
    private final Map<BuildPlan, Lane> belts = new IdentityHashMap<>();
    private final Map<Tile, Lane> sources = new HashMap<>();
    private final Set<Tile> beltInputs = new HashSet<>();
    private boolean merge;
    private int available, covered;
    private double adding;
    private String stop = "candidates_exhausted";

    OreField(PlannerLayout layout, Item product, JsonValue args, double beltRate, int x, int y, int radius) {
        this.x = x;
        this.y = y;
        this.radius = radius;
        this.layout = layout;
        this.product = product;
        if (args.has("max_drills") && !BuildConfig.integer(args.get("max_drills"))) {
            throw new PlannerLayout.NoPlan("expected integer max_drills");
        }
        limit = args.getInt("max_drills", 24);
        if (limit < 1 || limit > 24) throw new PlannerLayout.NoPlan("max_drills must be 1..24");
        if (args.has("drill") && !args.get("drill").isString()) throw new PlannerLayout.NoPlan("invalid drill");
        String name = args.getString("drill", switch (product.name) {
            case "titanium" -> "pneumatic-drill";
            case "thorium" -> "laser-drill";
            default -> "mechanical-drill";
        });
        drill = (Drill)switch (name) {
            case "mechanical-drill" -> Blocks.mechanicalDrill;
            case "pneumatic-drill" -> Blocks.pneumaticDrill;
            case "laser-drill" -> Blocks.laserDrill;
            default -> throw new PlannerLayout.NoPlan("unsupported field drill");
        };
        if (CapacityAnalysis.drillPerTile(drill, product) <= 0) throw new PlannerLayout.NoPlan("drill cannot mine " + product.name);
        // 普通带的侧向进料和转弯可能降低吞吐，按标称速度预留一成余量。
        budget = beltRate * 0.9;
    }

    List<PlannerSites.Mine> solve() {
        int left = Math.max(0, x - radius), right = Math.min(world.width() - 1, x + radius);
        int bottom = Math.max(0, y - radius), top = Math.min(world.height() - 1, y + radius);
        List<PlannerSites.Mine> candidates = new ArrayList<>();
        double rate = CapacityAnalysis.drillPerTile(drill, product);
        for (int i = left; i <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j <= top; j++) {
                Tile tile = world.tile(i, j);
                if (!layout.free(tile)) continue;
                if (tile.drop() == product) available++;
                if (i + drill.size - 1 > right || j + drill.size - 1 > top) continue;
                Tile anchor = world.tile(i - drill.sizeOffset, j - drill.sizeOffset);
                int n = DrillOre.count(drill, anchor, product);
                if (n > 0) candidates.add(new PlannerSites.Mine(drill, anchor, n, rate * n));
            }
        }
        // 沿送货方向逐排铺设，同排从离收料端最近的一侧接入，减少长带穿过未开发矿格。
        boolean horizontal = Math.abs(layout.destination.x - x) >= Math.abs(layout.destination.y - y);
        candidates.sort(Comparator.comparingInt(PlannerSites.Mine::count).reversed()
            .thenComparingInt(m -> horizontal ? m.tile().y : m.tile().x)
            .thenComparingInt(m -> Math.abs(m.tile().x - layout.destination.x) + Math.abs(m.tile().y - layout.destination.y)));
        List<PlannerSites.Mine> chosen = new ArrayList<>();
        for (var m : candidates) {
            if (chosen.size() >= limit) {
                stop = "max_drills";
                break;
            }
            int mark = layout.plans.size();
            adding = m.rate();
            if (adding > budget) continue;
            try {
                if (layout.connect(new BuildPlan(m.tile().x, m.tile().y, 0, drill), layout.destination, this)) {
                    chosen.add(m);
                    covered += m.count();
                }
            } catch (PlannerLayout.NoPlan exhausted) {
                // 搜索预算只截断本次试探，已完整接通的钻位仍可整批校验。
                layout.undo(mark);
                if (chosen.isEmpty()) throw exhausted;
                stop = exhausted.getMessage();
                break;
            }
        }
        if (chosen.isEmpty()) throw new PlannerLayout.NoPlan("no isolated, deliverable drill sites for " + product.name);
        return chosen;
    }

    boolean accepts(BuildPlan belt) {
        Lane lane = belts.get(belt);
        return lane != null && lane.rate + adding <= budget;
    }

    boolean sameLane(BuildPlan a, BuildPlan b) {
        return belts.get(a) == belts.get(b);
    }

    void attach(BuildPlan receiver, int mark) {
        Lane lane = belts.get(receiver);
        // PlannerLayout 从收料端向钻头回填路径。无带时为直接交货。
        if (lane == null) {
            BuildPlan end = layout.plans.size() > mark + 1 ? layout.plans.get(mark + 1) : layout.plans.get(mark);
            lane = new Lane(lanes.size() + 1, end);
            lanes.add(lane);
        }
        lane.rate += adding;
        lane.drills++;
        sources.put(layout.plans.get(mark).tile(), lane);
        for (int i = mark + 1; i < layout.plans.size(); i++) {
            BuildPlan belt = layout.plans.get(i);
            belts.put(belt, lane);
            // 只在本批两条带确实合入同一带格时放开合流校验。
            if (belt != lane.end && !beltInputs.add(belt.tile().nearby(belt.rotation))) merge = true;
        }
    }

    boolean requiresMerge() {
        return merge;
    }

    int lane(Tile source) {
        return sources.get(source).id;
    }

    String report() {
        var lines = new StringJoiner(",", "[", "]");
        for (Lane lane : lanes) {
            lines.add("{\"id\":" + lane.id + ",\"end_x\":" + lane.end.x + ",\"end_y\":" + lane.end.y
                + ",\"drills\":" + lane.drills + ",\"estimated_per_sec\":" + lane.rate + "}");
        }
        return ",\"mode\":\"ore_field\",\"lanes\":" + lines + ",\"lane_budget_per_sec\":" + budget
            + ",\"patch_ore_tiles\":" + available + ",\"covered_ore_tiles\":" + covered
            + ",\"uncovered_ore_tiles\":" + (available - covered) + ",\"coverage_pct\":" + (Math.round(10000d * covered / available) / 100d)
            + ",\"max_drills\":" + limit + ",\"stop_reason\":" + quote(covered == available ? "covered" : stop);
    }
}
