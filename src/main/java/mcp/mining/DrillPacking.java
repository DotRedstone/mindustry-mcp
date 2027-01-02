package mcp.mining;

import mcp.core.Args;
import mcp.core.DrillOre;
import mcp.core.Plans;
import mcp.logistics.PlanSafety;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mcp.core.JsonText.*;
import static mindustry.Vars.*;

/** 按双排通道布置满钻，再检查连续出口和边角补位。 */
public final class DrillPacking {
    private record Site(Tile anchor, int base, int inside, int total, int distance) {}
    private static final int MARGIN = 4;

    private final Drill drill;
    private final Item target;
    private final boolean requireExit;
    private final int limit, stride, cx, cy;
    private final int[] steps, flood;
    private final boolean[] outward, border;
    private final List<Site> sites = new ArrayList<>();
    private final int[] footprint, perimeter;
    private final Tile[] grid;
    private final boolean[] belt;
    private int patch;

    public static String pack(JsonValue args) {
        if (!state.isGame()) return error("not in game");
        if (args == null || !args.isObject()) return error("expected arguments object");
        for (String key : List.of("x", "y", "radius", "max_drills")) {
            if (args.has(key) && !Args.isInt(args.get(key))) return error("invalid " + key);
        }
        for (String key : List.of("auto_build", "require_exit", "avoid_core", "dry_run")) {
            if (args.has(key) && !args.get(key).isBoolean()) return error("invalid " + key);
        }
        for (String key : List.of("item", "drill")) {
            if (args.has(key) && !args.get(key).isString()) return error("invalid " + key);
        }
        String itemName = args.getString("item", "copper");
        String drillName = args.getString("drill", "mechanical-drill");
        Item item = content.items().find(i -> i.name.equalsIgnoreCase(itemName));
        var block = content.blocks().find(b -> b.name.equalsIgnoreCase(drillName));
        if (item == null || !(block instanceof Drill drill)) return error("invalid item or drill block");

        var core = player.bestCore();
        int x = args.getInt("x", core == null ? world.width() / 2 : core.tileX());
        int y = args.getInt("y", core == null ? world.height() / 2 : core.tileY());
        int radius = Math.min(35, args.getInt("radius", 18));
        int limit = args.getInt("max_drills", 12);
        if (world.tile(x, y) == null || radius < 0 || limit < 0) return error("invalid center, radius or max_drills");
        boolean avoidCore = args.getBoolean("avoid_core", item.name.equals("coal") || item.name.equals("sand"));
        boolean autoBuild = args.getBoolean("auto_build", false) && !args.getBoolean("dry_run", false);
        var packing = new DrillPacking(drill, item, limit, args.getBoolean("require_exit", true), x, y, radius, avoidCore);
        return packing.report(packing.solve(), autoBuild);
    }

    private DrillPacking(Drill drill, Item target, int limit, boolean requireExit, int cx, int cy, int radius, boolean avoidCore) {
        this.drill = drill;
        this.target = target;
        this.limit = limit;
        this.cx = cx;
        this.cy = cy;
        this.requireExit = requireExit;

        int left = Math.max(0, cx - radius), right = Math.min(world.width() - 1, cx + radius);
        int bottom = Math.max(0, cy - radius), top = Math.min(world.height() - 1, cy + radius);
        int s = drill.size;
        // 占地外预留出口、相邻主排出口及两步延伸，保证检查时不会跨越网格。
        stride = right - left + s + 2 * MARGIN;
        grid = new Tile[stride * (top - bottom + s + 2 * MARGIN)];
        steps = new int[]{1, stride, -1, -stride};
        flood = new int[grid.length];
        outward = new boolean[grid.length];
        border = new boolean[grid.length];
        belt = new boolean[grid.length];
        boolean[] ore = new boolean[grid.length];
        boolean[] core = new boolean[grid.length];
        Set<Tile> reserved = Plans.reservations(player.unit()).keySet();
        for (int i = 0; i < grid.length; i++) {
            int x = left + drill.sizeOffset + i % stride - MARGIN;
            int y = bottom + drill.sizeOffset + i / stride - MARGIN;
            Tile t = world.tile(x, y);
            if (t == null) continue;
            core[i] = t.build instanceof CoreBuild;
            if (t.block() != Blocks.air) continue;
            if (x >= left && x <= right && y >= bottom && y <= top && t.drop() == target) {
                ore[i] = true;
                patch++;
            }
            if (reserved.contains(t)) continue;
            grid[i] = t;
            // v160.9 最外一圈不能铺带，选区跨越地图时从内一圈检查。
            border[i] = i < stride || i >= grid.length - stride || i % stride == 0 || i % stride == stride - 1
                || x == 1 || x == world.width() - 2 || y == 1 || y == world.height() - 2;
            // 仅以己方传送带后方的空格作方向提示，旧带自身不参与通道搜索。
            for (int dir = 0; dir < 4; dir++) {
                Tile next = t.nearby(dir);
                if (next != null && next.block() instanceof Conveyor && next.team() == player.team()
                    && next.build.rotation == dir && !reserved.contains(next)) outward[i] = true;
            }
        }
        footprint = new int[s * s];
        perimeter = new int[4 * s];
        for (int i = 0; i < s; i++) {
            for (int j = 0; j < s; j++) footprint[i * s + j] = i * stride + j;
            perimeter[4 * i] = i - stride;
            perimeter[4 * i + 1] = i + s * stride;
            perimeter[4 * i + 2] = i * stride - 1;
            perimeter[4 * i + 3] = i * stride + s;
        }
        if (patch == 0) return;
        for (int x = left; x <= right; x++) {
            outer: for (int y = bottom; y <= top; y++) {
                int base = (y - bottom + MARGIN) * stride + x - left + MARGIN;
                int inside = 0;
                for (int delta : footprint) {
                    if (grid[base + delta] == null) continue outer;
                    if (ore[base + delta]) inside++;
                }
                if (inside == 0) continue;
                if (avoidCore) for (int delta : perimeter) if (core[base + delta]) continue outer;
                Tile anchor = world.tile(x, y);
                int total = DrillOre.count(drill, anchor, target);
                if (total * 2 < footprint.length || total == 1 || !Build.validPlace(drill, player.team(), x, y, 0)) continue;
                int distance = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                sites.add(new Site(anchor, base, inside, total, distance));
            }
        }
        for (int i = 0; i < grid.length; i++) {
            Tile t = grid[i];
            belt[i] = t != null && Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0);
        }
        sites.sort(Comparator.<Site>comparingInt(p -> p.total == footprint.length ? 0 : 1)
            .thenComparingInt(p -> -p.inside).thenComparingInt(p -> -p.total)
            .thenComparingInt(Site::distance));
    }

    private final class Layout {
        final Site[] used = new Site[grid.length];
        final boolean[] reachable = new boolean[grid.length];
        final List<Site> chosen = new ArrayList<>();
        int covered, total, full, links, distance;
        boolean limited;

        boolean fits(Site p) {
            for (int delta : footprint) if (used[p.base + delta] != null) return false;
            return true;
        }

        void mark(Site p, boolean place) {
            for (int delta : footprint) used[p.base + delta] = place ? p : null;
        }

        void account(Site p) {
            covered += p.inside;
            total += p.total;
            distance += p.distance;
            if (p.total == footprint.length) full++;
        }

        // 从局部网格外圈反向搜索，空地需能连续铺带。地图外、旧建筑和队列占地都不可穿越。
        void trace() {
            Arrays.fill(reachable, false);
            int end = 0;
            for (int i = 0; i < grid.length; i++) {
                if (border[i] && belt[i] && used[i] == null) {
                    reachable[i] = true;
                    flood[end++] = i;
                }
            }
            for (int head = 0; head < end; head++) {
                int i = flood[head];
                for (int step : steps) {
                    int j = i + step;
                    if (j < 0 || j >= grid.length || !belt[j] || used[j] != null || reachable[j]) continue;
                    if (Math.abs(i % stride - j % stride) > 1) continue;
                    reachable[j] = true;
                    flood[end++] = j;
                }
            }
        }

        boolean besideFull(int i) {
            for (int step : steps) {
                Site q = used[i + step];
                if (q != null && q.total == footprint.length) return true;
            }
            return false;
        }

        // 贴近地图边缘时，能到外圈仍可能是仅一两格的死角。
        boolean continues(int i) {
            for (int step : steps) {
                int j = i + step;
                if (!reachable[j]) continue;
                for (int next : steps) if (j + next != i && reachable[j + next]) return true;
            }
            return false;
        }

        boolean exit(Site p, int i) {
            if (!reachable[i] || !continues(i)) return false;
            if (p.total == footprint.length || outward[i] || besideFull(i)) return true;
            // 允许接在主排通道末端一格，不能借另一台补位钻继续向外延伸。
            for (int step : steps) {
                int j = i + step;
                if (reachable[j] && besideFull(j) && continues(j)) return true;
            }
            return false;
        }

        boolean hasExit(Site p) {
            for (int delta : perimeter) if (exit(p, p.base + delta)) return true;
            return false;
        }

        boolean valid(Site p) {
            return (!requireExit && p.total == footprint.length) || hasExit(p);
        }

        void rows(List<Site> ordered, boolean vertical, int along, int across) {
            int s = drill.size;
            int pitch = requireExit ? 2 * s + 1 : s;
            for (Site p : ordered) {
                if (chosen.size() >= limit) break;
                int x = vertical ? p.anchor.y : p.anchor.x;
                int y = vertical ? p.anchor.x : p.anchor.y;
                int row = Math.floorMod(y - across, pitch);
                if (x % s != along || row != 0 && row != s) continue;
                mark(p, true);
                chosen.add(p);
            }
            trace();
            // 先整体试排，移除被地形或旧线封闭的钻位。后续补位会重新检查连通性。
            for (var it = chosen.iterator(); it.hasNext();) {
                Site p = it.next();
                if (!valid(p)) {
                    mark(p, false);
                    it.remove();
                }
            }
            for (Site p : chosen) {
                if (used[p.base - (vertical ? stride : 1)] != null) links++;
                account(p);
            }
        }

        boolean better(Layout other) {
            if (full != other.full) return full > other.full;
            if (links != other.links) return links > other.links;
            if (covered != other.covered) return covered > other.covered;
            return distance < other.distance;
        }

        void finish() {
            trace();
            for (Site p : sites) {
                boolean partial = p.total < footprint.length;
                // 小片最多补一台，满八台后可补第二台。单独的边角位仍须有旧带方向提示。
                if (partial && chosen.size() - full >= (full >= 8 ? 2 : 1)) break;
                if (!fits(p) || !valid(p)) continue;
                mark(p, true);
                trace();
                if (!valid(p) || !chosen.stream().allMatch(this::valid)) {
                    mark(p, false);
                    trace();
                    continue;
                }
                if (chosen.size() >= limit) {
                    mark(p, false);
                    limited = true;
                    break;
                }
                chosen.add(p);
                account(p);
            }
            trace();
        }
    }

    private Layout solve() {
        Layout best = new Layout();
        int s = drill.size;
        // 横、竖各枚举所有起点。每两排间留一格通道，限量时先排完靠近中心的一行。
        for (boolean vertical : new boolean[]{false, true}) {
            var ordered = sites.stream().filter(p -> p.total == footprint.length)
                .sorted(Comparator.<Site>comparingInt(p -> Math.abs(vertical ? p.anchor.x - cx : p.anchor.y - cy))
                    .thenComparingInt(p -> vertical ? p.anchor.x : p.anchor.y))
                .toList();
            if (ordered.isEmpty() || limit == 0) break;
            for (int along = 0; along < s; along++) {
                for (int across = 0; across < (requireExit ? 2 * s + 1 : s); across++) {
                    Layout layout = new Layout();
                    layout.rows(ordered, vertical, along, across);
                    if (layout.better(best)) best = layout;
                }
            }
        }
        best.finish();
        return best;
    }

    private String report(Layout best, boolean autoBuild) {
        double rate = DrillOre.drillPerTile(drill, target);
        StringJoiner plans = new StringJoiner(",", "[", "]"), placements = new StringJoiner(",", "[", "]");
        List<BuildPlan> queue = new ArrayList<>();
        for (Site p : best.chosen) {
            int x = p.anchor.x, y = p.anchor.y;
            String xy = "\"x\":" + x + ",\"y\":" + y;
            plans.add("{" + xy + ",\"block\":" + quote(drill.name) + ",\"rotation\":0}");
            StringJoiner exits = new StringJoiner(",", "[", "]");
            int count = 0;
            for (int delta : perimeter) {
                int i = p.base + delta;
                if (!best.exit(p, i)) continue;
                exits.add("[" + grid[i].x + "," + grid[i].y + "]");
                if (++count == 4) break;
            }
            placements.add("{" + xy + ",\"ore_tiles\":" + p.total + ",\"patch_ore_tiles\":" + p.inside
                + ",\"est_items_per_sec\":" + round2(p.total * rate) + ",\"exit_tiles\":" + exits + "}");
            queue.add(new BuildPlan(x, y, 0, drill));
        }
        var errors = PlanSafety.check(queue, false);
        if (!errors.isEmpty()) return "{\"ok\":false,\"queued\":0,\"errors\":" + strArray(errors) + "}";
        if (autoBuild) {
            if (player.dead() || !player.unit().canBuild()) return error("no active builder");
            for (BuildPlan plan : queue) player.unit().addBuild(plan);
        }
        int area = footprint.length * best.chosen.size();
        String reason = best.limited ? "max_drills" : patch == 0 ? "no_ore"
            : rate == 0 ? "unmineable" : sites.isEmpty() ? "no_suitable_site"
            : best.chosen.isEmpty() ? "no_suitable_exit" : best.covered == patch ? "covered" : "layout_exhausted";
        return "{\"ok\":true,\"item\":" + quote(target.name) + ",\"drill\":" + quote(drill.name)
            + ",\"count\":" + best.chosen.size() + ",\"max_drills\":" + limit + ",\"limit_reached\":" + best.limited
            + ",\"full_drills\":" + best.full + ",\"partial_drills\":" + (best.chosen.size() - best.full)
            + ",\"efficiency_pct\":" + (area == 0 ? 0 : round2(100d * best.total / area))
            + ",\"stop_reason\":" + quote(reason)
            + ",\"patch_ore_tiles\":" + patch + ",\"covered_ore_tiles\":" + best.covered
            + ",\"uncovered_ore_tiles\":" + (patch - best.covered)
            + ",\"coverage_pct\":" + (patch == 0 ? 0 : round2(100d * best.covered / patch))
            + ",\"total_est_items_per_sec\":" + round2(best.total * rate)
            + ",\"auto_built\":" + (autoBuild && !queue.isEmpty()) + ",\"queued\":" + (autoBuild ? queue.size() : 0) + ",\"dry_run\":" + !autoBuild
            + ",\"placements\":" + placements + ",\"plans\":" + plans + "}";
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"queued\":0,\"error\":" + quote(reason) + "}";
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
