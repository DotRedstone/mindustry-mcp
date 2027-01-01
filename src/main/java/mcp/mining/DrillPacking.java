package mcp.mining;

import mcp.construction.BuildConfig;
import mcp.construction.BuildSafety;
import mcp.production.CapacityAnalysis;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mcp.JsonText.*;
import static mindustry.Vars.*;

/** 在指定锚点范围内按可采矿格覆盖率排钻。出口仅保证留有可建带格，不代表已接通。 */
public final class DrillPacking {
    private record Site(Tile anchor, int base, int inside, int total, int distance, int phase) {}

    private final Drill drill;
    private final Item target;
    private final boolean requireExit;
    private final int limit;
    private final List<Site> sites = new ArrayList<>();
    private final int[] footprint, perimeter;
    private final Tile[] grid;
    private final boolean[] belt;
    private int patch;

    public static String pack(JsonValue args) {
        if (!state.isGame()) return error("not in game");
        if (args == null || !args.isObject()) return error("expected arguments object");
        for (String key : List.of("x", "y", "radius", "max_drills")) {
            if (args.has(key) && !BuildConfig.integer(args.get(key))) return error("invalid " + key);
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
        this.requireExit = requireExit;

        int left = Math.max(0, cx - radius), right = Math.min(world.width() - 1, cx + radius);
        int bottom = Math.max(0, cy - radius), top = Math.min(world.height() - 1, cy + radius);
        int s = drill.size;
        // 局部网格含跨界占地，外围额外一圈用于查出口。每个格子的可建性只查一次。
        int stride = right - left + s + 2;
        grid = new Tile[stride * (top - bottom + s + 2)];
        belt = new boolean[grid.length];
        boolean[] ore = new boolean[grid.length];
        boolean[] core = new boolean[grid.length];
        Set<Tile> reserved = BuildSafety.reservations(player.unit()).keySet();
        for (int i = 0; i < grid.length; i++) {
            int x = left + drill.sizeOffset + i % stride - 1;
            int y = bottom + drill.sizeOffset + i / stride - 1;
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
                int base = (y - bottom + 1) * stride + x - left + 1;
                int inside = 0;
                for (int delta : footprint) {
                    if (grid[base + delta] == null) continue outer;
                    if (ore[base + delta]) inside++;
                }
                if (inside == 0) continue;
                if (avoidCore) for (int delta : perimeter) if (core[base + delta]) continue outer;
                Tile anchor = world.tile(x, y);
                int total = DrillOre.count(drill, anchor, target);
                if (total == 0 || !Build.validPlace(drill, player.team(), x, y, 0)) continue;
                int distance = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                sites.add(new Site(anchor, base, inside, total, distance, x % s * s + y % s));
                for (int delta : perimeter) belt[base + delta] = true;
            }
        }
        for (int i = 0; i < grid.length; i++) {
            Tile t = grid[i];
            belt[i] = belt[i] && t != null && Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0);
        }
        sites.sort(Comparator.<Site>comparingInt(p -> -p.inside).thenComparingInt(p -> -p.total)
            .thenComparingInt(Site::distance));
    }

    private final class Layout {
        final Site[] used = new Site[grid.length];
        final List<Site> chosen = new ArrayList<>();
        int covered, total;
        boolean limited;

        boolean hasExit(Site p) {
            for (int delta : perimeter) {
                int i = p.base + delta;
                if (belt[i] && used[i] == null) return true;
            }
            return false;
        }

        boolean exitsRemain(Site p) {
            if (!hasExit(p)) return false;
            // 新占地只可能堵住紧邻它的钻头，避免每次试放重扫所有已选钻。
            for (int delta : perimeter) {
                Site neighbor = used[p.base + delta];
                if (neighbor != null && !hasExit(neighbor)) return false;
            }
            return true;
        }

        void tryAdd(Site p) {
            for (int delta : footprint) if (used[p.base + delta] != null) return;
            for (int delta : footprint) used[p.base + delta] = p;
            boolean valid = !requireExit || exitsRemain(p);
            if (!valid || chosen.size() >= limit) {
                for (int delta : footprint) used[p.base + delta] = null;
                limited = valid;
                return;
            }
            chosen.add(p);
            covered += p.inside;
            total += p.total;
        }
    }

    private Layout solve() {
        Layout best = null;
        // 分别尝试纯贪心与各网格相位。边角单格最后补，不挤占高覆盖钻位的额度。
        for (int phase = -1; phase < footprint.length; phase++) {
            Layout layout = new Layout();
            if (phase >= 0) {
                for (Site p : sites) {
                    if (layout.limited || p.inside < 2) break;
                    if (p.phase == phase) layout.tryAdd(p);
                }
            }
            for (Site p : sites) {
                if (layout.limited) break;
                layout.tryAdd(p);
            }
            if (best == null || layout.covered > best.covered
                || layout.covered == best.covered && (layout.chosen.size() < best.chosen.size()
                || layout.chosen.size() == best.chosen.size() && layout.total > best.total)) best = layout;
        }
        return best;
    }

    private String report(Layout best, boolean autoBuild) {
        double rate = CapacityAnalysis.drillPerTile(drill, target);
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
                if (!belt[i] || best.used[i] != null) continue;
                exits.add("[" + grid[i].x + "," + grid[i].y + "]");
                if (++count == 4) break;
            }
            placements.add("{" + xy + ",\"ore_tiles\":" + p.total + ",\"patch_ore_tiles\":" + p.inside
                + ",\"est_items_per_sec\":" + round2(p.total * rate) + ",\"exit_tiles\":" + exits + "}");
            if (autoBuild) queue.add(new BuildPlan(x, y, 0, drill));
        }
        if (autoBuild) {
            if (player.dead() || !player.unit().canBuild()) return error("no active builder");
            var errors = BuildSafety.check(queue, false);
            if (!errors.isEmpty()) return "{\"ok\":false,\"queued\":0,\"errors\":" + strArray(errors) + "}";
            for (BuildPlan plan : queue) player.unit().addBuild(plan);
        }
        return "{\"ok\":true,\"item\":" + quote(target.name) + ",\"drill\":" + quote(drill.name)
            + ",\"count\":" + best.chosen.size() + ",\"max_drills\":" + limit + ",\"limit_reached\":" + best.limited
            + ",\"patch_ore_tiles\":" + patch + ",\"covered_ore_tiles\":" + best.covered
            + ",\"uncovered_ore_tiles\":" + (patch - best.covered)
            + ",\"coverage_pct\":" + (patch == 0 ? 0 : round2(100d * best.covered / patch))
            + ",\"total_est_items_per_sec\":" + round2(best.total * rate)
            + ",\"auto_built\":" + !queue.isEmpty() + ",\"queued\":" + queue.size() + ",\"dry_run\":" + !autoBuild
            + ",\"placements\":" + placements + ",\"plans\":" + plans + "}";
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"queued\":0,\"error\":" + quote(reason) + "}";
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
