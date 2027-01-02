package mcp.production;

import mcp.core.Args;
import mcp.core.DrillOre;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;

import java.util.*;

import static mcp.core.JsonText.quote;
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

    OreField(PlannerLayout layout, Item product, JsonValue args, int x, int y, int radius, boolean autoSelected) {
        this.x = x;
        this.y = y;
        this.radius = radius;
        this.layout = layout;
        this.product = product;
        if (args.has("max_drills") && !Args.isInt(args.get("max_drills"))) {
            throw new PlannerLayout.NoPlan("expected integer max_drills");
        }
        limit = args.getInt("max_drills", 24);
        if (limit < 1 || limit > 24) throw new PlannerLayout.NoPlan("max_drills must be 1..24");
        if (args.has("drill") && !args.get("drill").isString()) throw new PlannerLayout.NoPlan("invalid drill");
        String defaultDrill = switch (product.name) {
            case "titanium" -> "pneumatic-drill";
            case "thorium" -> "laser-drill";
            case "copper", "lead", "coal" -> autoSelected
                && !state.rules.bannedBlocks.contains(Blocks.pneumaticDrill)
                && (state.rules.infiniteResources
                    || (player.bestCore() != null && player.bestCore().items.get(Items.graphite) >= 120))
                ? "pneumatic-drill" : "mechanical-drill";
            default -> "mechanical-drill";
        };
        String name = args.getString("drill", defaultDrill);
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
        Set<Drill.DrillBuild> existingSet = new LinkedHashSet<>();
        double rate = DrillOre.drillPerTile(drill, product);
        for (int i = left; i <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j <= top; j++) {
                Tile tile = world.tile(i, j);
                if (tile != null && tile.build instanceof Drill.DrillBuild db
                    && db.dominantItem == product && PlannerLayout.isUnconnectedDrill(db)) {
                    existingSet.add(db);
                }
                if (!layout.free(tile)) continue;
                if (tile.drop() == product) available++;
                if (i + drill.size - 1 > right || j + drill.size - 1 > top) continue;
                Tile anchor = world.tile(i - drill.sizeOffset, j - drill.sizeOffset);
                int n = DrillOre.count(drill, anchor, product);
                if (n * 2 >= drill.size * drill.size) candidates.add(new PlannerSites.Mine(drill, anchor, n, rate * n));
            }
        }
        List<Drill.DrillBuild> existingUnconnected = new ArrayList<>(existingSet);
        existingUnconnected.sort(Comparator.comparingInt(
            db -> Math.abs(db.tileX() - layout.destination.x) + Math.abs(db.tileY() - layout.destination.y)));
        // 成排接入后补齐零散钻位，同排优先尝试靠近收料端的满钻。
        boolean horizontal = Math.abs(layout.destination.x - x) >= Math.abs(layout.destination.y - y);
        candidates.sort(Comparator.comparingInt(PlannerSites.Mine::count).reversed()
            .thenComparingInt(m -> horizontal ? m.tile().y : m.tile().x)
            .thenComparingInt(m -> Math.abs(m.tile().x - layout.destination.x) + Math.abs(m.tile().y - layout.destination.y)));
        if (candidates.isEmpty() && existingUnconnected.isEmpty()) {
            throw new PlannerLayout.NoPlan("no drill site with at least half coverage for " + product.name);
        }
        int mark = 0;
        try {
            for (Drill.DrillBuild db : existingUnconnected) {
                mark = layout.plans.size();
                double dbRate = PlannerLayout.drillRate(db);
                if (dbRate <= 0 || dbRate > layout.lanes.budget) continue;
                layout.connectExistingDrill(db, new PlannerLanes.Cargo(product, layout.destination, dbRate));
            }
            if (!candidates.isEmpty() && limit >= 3) {
                int tries = 0;
                for (Row row : selectRows(candidates, horizontal)) {
                    mark = layout.plans.size();
                    if (limit - chosen.size() < 3 || tries >= 16) break;
                    layout.checkTime();
                    if (row.mines.stream().anyMatch(m -> !free(m))) continue;
                    tries++;
                    placeRow(row, mark);
                }
            }
            // 零散满钻仍可分线。半覆盖以上的边角钻只贴带或直接交付，最多补两台。
            int routeFails = 0;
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
                boolean canPlace = free(m);
                if (place(m, partial ? PlannerLayout.Run.DIRECT : null)) {
                    chosen.add(m);
                    if (!partial) full++;
                    routeFails = 0;
                } else if (canPlace && !partial && !chosen.isEmpty() && ++routeFails >= 6) {
                    stop = "route_saturated";
                    break;
                }
            }
        } catch (PlannerLayout.NoPlan exhausted) {
            layout.undo(mark);
            if (chosen.isEmpty() && layout.existingLinks.isEmpty()) throw exhausted;
            stop = exhausted.getMessage();
        }
        if (chosen.isEmpty() && layout.existingLinks.isEmpty()) {
            throw new PlannerLayout.NoPlan("no isolated route for full drills or adjacent delivery for partial drills of " + product.name);
        }
        if (chosen.isEmpty() && !layout.existingLinks.isEmpty()) stop = "connected_existing";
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

    private record Row(PlannerLayout.Run run, List<PlannerSites.Mine> mines, int priority) {}

    // 旧线或预留建筑会使相邻钻位无法接入。这里只为整排估分，零散候选仍由实际放置规则复核。
    private boolean clearSides(Tile anchor) {
        int size = drill.size, left = anchor.x + drill.sizeOffset, bottom = anchor.y + drill.sizeOffset;
        for (int i = 0; i < size; i++) {
            if (!layout.free(world.tile(left + i, bottom - 1)) || !layout.free(world.tile(left + i, bottom + size))
                || !layout.free(world.tile(left - 1, bottom + i)) || !layout.free(world.tile(left + size, bottom + i))) return false;
        }
        return true;
    }

    private List<Row> selectRows(List<PlannerSites.Mine> candidates, boolean horizontal) {
        Map<Tile, PlannerSites.Mine> index = new LinkedHashMap<>();
        boolean constrained = false;
        for (var m : candidates) {
            layout.checkTime();
            if (m.count() != drill.size * drill.size) break;
            if (!free(m)) continue;
            if (clearSides(m.tile())) index.put(m.tile(), m);
            else constrained = true;
        }
        var primary = rows(index, horizontal, constrained, false);
        if (!constrained) return primary;
        if (primary.isEmpty()) return rows(index, !horizontal, true, true);
        Row first = primary.get(0);
        double rate = first.mines.get(0).rate();
        if (first.mines.size() >= limit) return primary;
        if (first.run.reserve() + rate > layout.lanes.budget) {
            // 前端还有满钻但干线已满时，尝试前移一列，以便后排两侧从另一条线出货。
            Tile a = first.mines.get(0).tile(), b = first.mines.get(1).tile();
            if (horizontal ? a.x != b.x : a.y != b.y) return primary;
            Tile start = first.run.start();
            for (int i = 0; i < drill.size; i++) start = start.nearby(first.run.direction());
            for (int i = 1; i < primary.size(); i++) {
                layout.checkTime();
                var next = primary.get(i);
                if (next.run.start() == start && next.run.length() == first.run.length()
                    && next.mines.size() == first.mines.size() - 1) {
                    primary.add(0, primary.remove(i));
                    break;
                }
            }
        } else {
            // 改用垂直于出货方向的干线需要多一次转弯，仅在能多接满钻时采用。优先在出口附近补位。
            var cross = rows(index, !horizontal, true, true);
            if (!cross.isEmpty() && cross.get(0).mines.size() > first.mines.size()) {
                int sign = cross.get(0).run.direction() < 2 ? 1 : -1;
                int toward = first.run.direction() < 2 ? 1 : -1;
                candidates.sort(Comparator.comparingInt(PlannerSites.Mine::count).reversed()
                    .thenComparingInt(m -> -sign * (horizontal ? m.tile().y : m.tile().x))
                    .thenComparingInt(m -> toward * (horizontal ? m.tile().x : m.tile().y)));
                return cross;
            }
        }
        return primary;
    }

    // 先从远端满钻沿出货轴铺一条直线，两侧钻位共用。整排预留带宽，实际只扣接通的钻头。
    private List<Row> rows(Map<Tile, PlannerSites.Mine> index, boolean horizontal, boolean constrained, boolean cross) {
        int size = drill.size;
        int direction = horizontal ? (layout.destination.x >= x ? 0 : 2) : (layout.destination.y >= y ? 1 : 3);
        int step = direction < 2 ? size : -size;
        List<Row> rows = new ArrayList<>();
        for (var m : index.values()) {
            layout.checkTime();
            int a = horizontal ? m.tile().x : m.tile().y;
            int b = horizontal ? m.tile().y : m.tile().x;
            for (int side : new int[]{-1, 1}) {
                int line = b + drill.sizeOffset + (side > 0 ? size : -1);
                int start = a + drill.sizeOffset + (step > 0 ? size - 1 : 0);
                List<PlannerSites.Mine> group = new ArrayList<>();
                int columns = 0;
                for (int i = 0; i < 6; i++) {
                    if (!layout.free(tile(horizontal, start + i * step, line))) break;
                    int before = group.size();
                    for (int j = 0; j < 2; j++) {
                        var next = index.get(tile(horizontal, a + i * step, b + j * side * (size + 1)));
                        if (next == null || group.size() >= limit || (group.size() + 1) * m.rate() > layout.lanes.budget) continue;
                        group.add(next);
                    }
                    if (group.size() == before) break;
                    columns++;
                }
                if (group.size() < 3) continue;
                Tile startTile = tile(horizontal, start, line);
                // 横排在最后一台钻外再留一格转向，避免回程贴住相邻钻位。
                int length = (columns - 1) * size + 2 + (cross ? 1 : 0);
                var run = new PlannerLayout.Run(startTile, direction, length, group.size() * m.rate());
                int axial = Math.abs(start - (horizontal ? layout.destination.x : layout.destination.y));
                int lateral = Math.abs(line - (horizontal ? layout.destination.y : layout.destination.x));
                // 受阻矿区的单侧行优先近端空地。双侧行优先从后排伸出，避免堵住出口。
                boolean single = group.size() == columns;
                int priority = constrained && single ? lateral + axial + (startTile.drop() == product ? size : 0) : lateral - axial;
                rows.add(new Row(run, group, priority));
            }
        }
        rows.sort(Comparator.comparingInt((Row r) -> -r.mines.size()).thenComparingInt(Row::priority));
        layout.checkTime();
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
        var existing = new StringJoiner(",", "[", "]");
        for (var link : layout.existingLinks) {
            var db = link.drill();
            existing.add("{\"block\":" + quote(db.block.name) + ",\"x\":" + db.tileX() + ",\"y\":" + db.tileY()
                + ",\"item\":" + quote(link.item().name) + ",\"ore_tiles\":" + db.dominantItems
                + ",\"items_per_sec\":" + link.rate() + ",\"lane\":" + layout.lanes.lane(db.tile) + "}");
        }
        double pct = available == 0 ? 100d : (Math.round(10000d * covered / available) / 100d);
        return ",\"mode\":\"ore_field\",\"lanes\":" + lines + ",\"lane_budget_per_sec\":" + layout.lanes.budget
            + ",\"connected_existing_drills\":" + layout.existingLinks.size()
            + ",\"existing_drills\":" + existing
            + ",\"patch_ore_tiles\":" + available + ",\"covered_ore_tiles\":" + covered
            + ",\"uncovered_ore_tiles\":" + (available - covered) + ",\"coverage_pct\":" + pct
            + ",\"full_drills\":" + full + ",\"partial_drills\":" + (chosen.size() - full)
            + ",\"max_drills\":" + limit + ",\"stop_reason\":" + quote(covered == available ? "covered" : stop);
    }
}
