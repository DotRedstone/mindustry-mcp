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
    private final PlannerLayout layout;
    private final int x, y, radius;
    private final Drill drill;
    private final Item product;
    private final int limit;
    private int available, covered, full;
    private final List<PlannerSites.Mine> chosen = new ArrayList<>();
    private String stop = "candidates_exhausted";

    OreField(PlannerLayout layout, Item product, JsonValue args, int x, int y, int radius) {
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
        if (DrillOre.drillPerTile(drill, product) <= 0) throw new PlannerLayout.NoPlan("drill cannot mine " + product.name);
    }

    List<PlannerSites.Mine> solve() {
        int left = Math.max(0, x - radius), right = Math.min(world.width() - 1, x + radius);
        int bottom = Math.max(0, y - radius), top = Math.min(world.height() - 1, y + radius);
        List<PlannerSites.Mine> candidates = new ArrayList<>();
        double rate = DrillOre.drillPerTile(drill, product);
        for (int i = left; i <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j <= top; j++) {
                Tile tile = world.tile(i, j);
                if (!layout.free(tile)) continue;
                if (tile.drop() == product) available++;
                if (i + drill.size - 1 > right || j + drill.size - 1 > top) continue;
                Tile anchor = world.tile(i - drill.sizeOffset, j - drill.sizeOffset);
                int n = DrillOre.count(drill, anchor, product);
                if (n * 2 >= drill.size * drill.size) candidates.add(new PlannerSites.Mine(drill, anchor, n, rate * n));
            }
        }
        // 成排接入后补齐零散钻位，同排优先尝试靠近收料端的满钻。
        boolean horizontal = Math.abs(layout.destination.x - x) >= Math.abs(layout.destination.y - y);
        candidates.sort(Comparator.comparingInt(PlannerSites.Mine::count).reversed()
            .thenComparingInt(m -> horizontal ? m.tile().y : m.tile().x)
            .thenComparingInt(m -> Math.abs(m.tile().x - layout.destination.x) + Math.abs(m.tile().y - layout.destination.y)));
        if (candidates.isEmpty()) throw new PlannerLayout.NoPlan("no drill site with at least half coverage for " + product.name);
        int mark = 0;
        try {
            if (limit >= 3) {
                int tries = 0;
                for (Row row : rows(candidates, horizontal)) {
                    mark = layout.plans.size();
                    if (limit - chosen.size() < 3 || tries >= 16) break;
                    layout.checkTime();
                    if (row.mines.stream().anyMatch(m -> !free(m))) continue;
                    tries++;
                    placeRow(row, mark);
                }
            }
            // 零散满钻仍可分线。半覆盖以上的边角钻只贴带或直接交付，最多补两台。
            for (var m : candidates) {
                if (chosen.size() >= limit) {
                    stop = "max_drills";
                    break;
                }
                boolean partial = m.count() < drill.size * drill.size;
                if (partial && chosen.size() - full >= 2) {
                    stop = "partial_drill_limit";
                    break;
                }
                mark = layout.plans.size();
                if (place(m, partial ? PlannerLayout.Run.DIRECT : null)) {
                    chosen.add(m);
                    if (!partial) full++;
                }
            }
        } catch (PlannerLayout.NoPlan exhausted) {
            layout.undo(mark);
            if (chosen.isEmpty()) throw exhausted;
            stop = exhausted.getMessage();
        }
        if (chosen.isEmpty()) {
            throw new PlannerLayout.NoPlan("no isolated route for full drills or adjacent delivery for partial drills of " + product.name);
        }
        covered = chosen.stream().mapToInt(PlannerSites.Mine::count).sum();
        return chosen;
    }

    private boolean place(PlannerSites.Mine m, PlannerLayout.Run run) {
        if (m.rate() > layout.lanes.budget) return false;
        return layout.connect(new BuildPlan(m.tile().x, m.tile().y, 0, drill),
            new PlannerLanes.Cargo(product, layout.destination, m.rate()), run);
    }

    private boolean free(PlannerSites.Mine mine) {
        int left = mine.tile().x + drill.sizeOffset, bottom = mine.tile().y + drill.sizeOffset;
        for (int i = 0; i < drill.size; i++) {
            for (int j = 0; j < drill.size; j++) {
                if (!layout.free(world.tile(left + i, bottom + j))) return false;
            }
        }
        return true;
    }

    private record Row(PlannerLayout.Run run, List<PlannerSites.Mine> mines) {}

    // 先从远端满钻沿出货轴铺一条直线，两侧钻位共用。整排预留带宽，实际只扣接通的钻头。
    private List<Row> rows(List<PlannerSites.Mine> candidates, boolean horizontal) {
        int size = drill.size;
        int direction = horizontal ? (layout.destination.x >= x ? 0 : 2) : (layout.destination.y >= y ? 1 : 3);
        int step = direction < 2 ? size : -size;
        Map<Tile, PlannerSites.Mine> index = new LinkedHashMap<>();
        for (var m : candidates) {
            if (m.count() == size * size && free(m)) index.put(m.tile(), m);
        }
        List<Row> rows = new ArrayList<>();
        for (var m : index.values()) {
            layout.checkTime();
            int a = horizontal ? m.tile().x : m.tile().y;
            int b = horizontal ? m.tile().y : m.tile().x;
            for (int side : new int[]{-1, 1}) {
                int line = b + drill.sizeOffset + (side > 0 ? size : -1);
                int start = a + drill.sizeOffset + (step > 0 ? size - 1 : 0);
                List<PlannerSites.Mine> group = new ArrayList<>();
                int length = 0;
                for (int i = 0; i < 6; i++) {
                    if (!layout.free(tile(horizontal, start + i * step, line))) break;
                    int before = group.size();
                    for (int j = 0; j < 2; j++) {
                        var next = index.get(tile(horizontal, a + i * step, b + j * side * (size + 1)));
                        if (next == null || group.size() >= limit || (group.size() + 1) * m.rate() > layout.lanes.budget) continue;
                        group.add(next);
                    }
                    if (group.size() == before) break;
                    length = i * size + 2;
                }
                if (group.size() < 3) continue;
                var run = new PlannerLayout.Run(tile(horizontal, start, line), direction, length, group.size() * m.rate());
                rows.add(new Row(run, group));
            }
        }
        // 同样多的满钻优先从后排向交货点延伸，减少前排干线封住后排出口的机会。
        rows.sort(Comparator.comparingInt((Row r) -> -r.mines.size())
            .thenComparingInt(r -> {
                Tile t = r.run.start();
                int axial = horizontal ? t.x - layout.destination.x : t.y - layout.destination.y;
                int lateral = horizontal ? t.y - layout.destination.y : t.x - layout.destination.x;
                return Math.abs(lateral) - Math.abs(axial);
            }));
        return rows;
    }

    private void placeRow(Row row, int mark) {
        List<PlannerSites.Mine> connected = new ArrayList<>();
        for (var m : row.mines) {
            if (chosen.size() + connected.size() == limit) break;
            if (place(m, connected.isEmpty() ? row.run : PlannerLayout.Run.DIRECT)) connected.add(m);
            else if (connected.isEmpty()) break;
        }
        if (connected.size() < 3) {
            layout.undo(mark);
            return;
        }
        chosen.addAll(connected);
        full += connected.size();
    }

    private static Tile tile(boolean horizontal, int a, int b) {
        return horizontal ? world.tile(a, b) : world.tile(b, a);
    }

    String report() {
        var lines = new StringJoiner(",", "[", "]");
        for (var lane : layout.lanes.lines) {
            lines.add("{\"id\":" + lane.id + ",\"end_x\":" + lane.end.x + ",\"end_y\":" + lane.end.y
                + ",\"drills\":" + lane.sources + ",\"estimated_per_sec\":" + lane.rate + "}");
        }
        return ",\"mode\":\"ore_field\",\"lanes\":" + lines + ",\"lane_budget_per_sec\":" + layout.lanes.budget
            + ",\"patch_ore_tiles\":" + available + ",\"covered_ore_tiles\":" + covered
            + ",\"uncovered_ore_tiles\":" + (available - covered) + ",\"coverage_pct\":" + (Math.round(10000d * covered / available) / 100d)
            + ",\"full_drills\":" + full + ",\"partial_drills\":" + (chosen.size() - full)
            + ",\"max_drills\":" + limit + ",\"stop_reason\":" + quote(covered == available ? "covered" : stop);
    }
}
