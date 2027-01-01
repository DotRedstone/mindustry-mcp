package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildConfig;
import mcp.construction.BuildSafety;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mcp.defense.EnemyRoutes.xy;
import static mindustry.Vars.*;

/** 在同一组地面来路和目标上比较侧路封墙组合。只返回整单校验通过的新增铜墙。 */
public final class GroundFunnel {
    private static final Set<String> FIELDS = Set.of("gate_x", "gate_y", "axis", "width", "segments",
        "max_walls", "from_x", "from_y", "to_x", "to_y", "dry_run", "other_gates");
    private static final Set<String> GATE = Set.of("gate_x", "gate_y", "axis", "width");
    private static final Set<String> ENDS = Set.of("x1", "y1", "x2", "y2");
    private static final int MAX_WALLS = 64, MAX_FLOW_CELLS = 1_048_576;

    private GroundFunnel() {}

    public static String plan(JsonValue args) {
        var out = newObject().put("ok", false).put("dry_run", true).put("queued", 0).put("batch_ready", false)
            .put("allow_merge", false).put("plans", newArray());
        try {
            if (!state.isGame() || player == null) throw new IllegalArgumentException("not in game");
            fields(args, FIELDS);
            if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("invalid dry_run");
            Tile from = EnemyRoutes.point(args, "from"), to = EnemyRoutes.point(args, "to");
            int limit = number(args, "max_walls", MAX_WALLS, MAX_WALLS);
            var segments = parse(args.get("segments"));
            var gates = gates(args);
            var reports = newArray();
            for (var gate : gates) reports.add(gate.report());
            out.put("gate", reports.asArray().get(0)).put("gates", reports).put("max_walls", limit)
                .put("crossfire_ready", gates.stream().allMatch(FunnelGate::ready));
            var before = new EnemyRoutes(false, from, to);
            var base = assess(before, before, gates, Set.of());
            out.put("before", base);
            if (!base.getBool("ok", false)) throw new IllegalArgumentException(base.getString("error"));
            if (base.getBool("origins_truncated", false) || base.getInt("prediction_missing", 0) > 0) {
                throw new IllegalArgumentException("incomplete_baseline");
            }
            if (base.getInt("bypass_routes", 0) == 0) throw new IllegalArgumentException("no_confirmed_bypass");
            var core = player.bestCore();
            if (!state.rules.infiniteResources && (core == null || core.items == null || !core.isValid()
                || core.team != player.team() || world.build(core.tileX(), core.tileY()) != core)) {
                throw new IllegalArgumentException("no_core");
            }
            search(out, before, gates, segments, limit);
        } catch (IllegalArgumentException e) {
            out.put("error", e.getMessage());
        }
        return out.toString(Jformat.plain);
    }

    private static List<FunnelGate> gates(JsonValue args) {
        var inputs = new ArrayList<JsonValue>();
        inputs.add(args);
        var others = args.get("other_gates");
        if (others != null) {
            if (!others.isArray() || others.size > 3) throw new IllegalArgumentException("expected up to 3 other_gates");
            for (var other : others) {
                fields(other, GATE);
                inputs.add(other);
            }
        }
        var gates = new ArrayList<FunnelGate>();
        var reserved = BuildSafety.reservations(player.unit()).keySet();
        var clear = new HashSet<Tile>();
        for (var input : inputs) {
            Tile center = EnemyRoutes.point(input, "gate");
            if (center == null || !input.has("axis") || !input.get("axis").isString()
                || !Set.of("x", "y").contains(input.getString("axis")))
                throw new IllegalArgumentException("expected gate_x, gate_y and axis x or y");
            var gate = new FunnelGate(center, input.getString("axis"), number(input, "width", 3, 15), reserved);
            if (!Collections.disjoint(clear, gate.clearance())) throw new IllegalArgumentException("overlapping gates");
            clear.addAll(gate.clearance());
            gates.add(gate);
        }
        return gates;
    }

    private static void fields(JsonValue args, Set<String> allowed) {
        if (args == null || !args.isObject()) throw new IllegalArgumentException("expected object");
        var seen = new HashSet<String>();
        for (var field : args) {
            if (field.name == null || !allowed.contains(field.name) || !seen.add(field.name)) {
                throw new IllegalArgumentException("unexpected or duplicate field");
            }
        }
    }

    private static int number(JsonValue args, String key, int fallback, int max) {
        if (!args.has(key)) return fallback;
        if (!BuildConfig.integer(args.get(key)) || args.getInt(key) < 1 || args.getInt(key) > max) {
            throw new IllegalArgumentException(key + " must be 1.." + max);
        }
        return args.getInt(key);
    }

    private static List<Set<Tile>> parse(JsonValue array) {
        if (array == null || !array.isArray() || array.size < 1 || array.size > 6) {
            throw new IllegalArgumentException("expected 1..6 segments");
        }
        var segments = new ArrayList<Set<Tile>>();
        for (var s : array) {
            fields(s, ENDS);
            for (String key : ENDS) if (!BuildConfig.integer(s.get(key))) throw new IllegalArgumentException("invalid segment");
            int x = s.getInt("x1"), y = s.getInt("y1"), x2 = s.getInt("x2"), y2 = s.getInt("y2");
            if (world.tile(x, y) == null || world.tile(x2, y2) == null
                || Math.abs(x2 - x) + Math.abs(y2 - y) >= MAX_WALLS) throw new IllegalArgumentException("segment outside map or too long");
            // 沿线段依次跨越最近的网格边，在顶点也补一个正交格，避免只用角相接。
            int dx = Math.abs(x2 - x), dy = Math.abs(y2 - y);
            var tiles = new LinkedHashSet<Tile>();
            tiles.add(world.tile(x, y));
            for (int i = 0, j = 0; i < dx || j < dy;) {
                int order = (2 * i + 1) * dy - (2 * j + 1) * dx;
                if (order < 0 || order == 0 && x < x2) {
                    x += Integer.signum(x2 - x);
                    i++;
                } else {
                    y += Integer.signum(y2 - y);
                    j++;
                }
                tiles.add(world.tile(x, y));
            }
            segments.add(tiles);
        }
        return segments;
    }

    static boolean buildable(Tile t, Block block) {
        if (t.block() != Blocks.air || t.build != null || t.floor().isLiquid || !t.floor().hasSurface()
            || t.dangerous() || !GroundBattery.insideLimits(t) || state.rules.isBanned(block)) return false;
        for (Tile spawn : spawner.getSpawns()) {
            if (t.within(spawn, state.rules.dropZoneRadius + tilesize)) return false;
        }
        return Build.validPlace(block, player.team(), t.x, t.y, 0);
    }

    private record Candidate(int mask, Set<Tile> walls) {}

    private static List<Candidate> candidates(Jval out, EnemyRoutes before, List<FunnelGate> gates,
                                               List<Set<Tile>> segments, int limit) {
        int invalid = 0;
        var rejected = newArray();
        for (int i = 0; i < segments.size(); i++) {
            var segment = segments.get(i);
            for (Tile tile : segment) {
                String issue = gates.stream().anyMatch(g -> g.reserved(tile)) ? "gate_or_reserved" : before.endpoint(tile) ? "route_endpoint"
                    : tile.solid() || buildable(tile, Blocks.copperWall) ? null : "unsafe_wall";
                if (issue == null) continue;
                invalid |= 1 << i;
                rejected.add(newObject().put("index", i).put("at", xy(tile)).put("reason", issue));
                break;
            }
            segment.removeIf(Tile::solid);
        }
        var result = new ArrayList<Candidate>();
        var seen = new HashSet<Set<Tile>>();
        int over = 0;
        for (int mask = 1; mask < 1 << segments.size(); mask++) {
            if ((mask & invalid) != 0) continue;
            var walls = new LinkedHashSet<Tile>();
            for (int i = 0; i < segments.size(); i++) if ((mask & 1 << i) != 0) walls.addAll(segments.get(i));
            if (walls.isEmpty() || !seen.add(walls)) continue;
            if (walls.size() > limit) over++;
            else result.add(new Candidate(mask, walls));
        }
        out.put("rejected_segments", rejected).put("over_budget", over).put("candidates", result.size());
        result.sort(Comparator.comparingInt(c -> c.walls.size()));
        return result;
    }

    // 允许在主口截面处收尾。孤墙、悬空端和仅斜角相接的断口需要补段。
    private static Tile openEnd(Set<Tile> walls, List<FunnelGate> gates) {
        for (Tile t : walls) {
            int supported = 0;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (walls.contains(n) || gates.stream().anyMatch(g -> g.support(n))) supported++;
            }
            if (supported < 2) return t;
        }
        return null;
    }

    private static Jval assess(EnemyRoutes flow, EnemyRoutes before, List<FunnelGate> gates, Set<Tile> walls) {
        var gate = gates.get(0);
        var report = flow.zoneReport(gate.center.x, gate.center.y, Math.max(1, gate.width / 2), true);
        int bypass = 0, stopped = 0, missing = 0, redirected = 0, changed = 0, through = 0;
        for (int i = 0; i < flow.routes.size(); i++) {
            var route = flow.routes.get(i);
            var old = before.routes.get(i);
            var row = report.get("routes").asArray().get(i);
            Tile dest = flow.destination(route);
            // 一条来路即使经过多道防线也只计一次，记录最早穿过的口。
            int first = route.tiles().size();
            for (int index = 0; index < gates.size(); index++) {
                Tile crossing = gates.get(index).crossing(route.tiles());
                if (crossing == null) continue;
                int step = route.tiles().indexOf(crossing);
                if (step < first) {
                    first = step;
                    row.put("gate_at", xy(crossing)).put("gate_index", index);
                }
            }
            if (dest != null) row.put("destination", xy(dest));
            if (dest != null && route.blocked() != null) row.put("stop", "core_contact").put("flow_stop", route.stop());
            String result;
            if (dest == null && route.blocked() != null) {
                result = walls.contains(route.blocked()) ? "stopped_at_new_wall" : "stopped_at_obstacle";
                row.put("may_attack_obstacle", true);
                stopped++;
            } else if (dest == null) {
                result = "prediction_missing";
                missing++;
            } else if (dest != before.destination(old)) {
                result = "changed_target";
                changed++;
            } else if (first == route.tiles().size()) {
                result = "bypass";
                bypass++;
            } else {
                through++;
                if (gates.stream().noneMatch(g -> g.crossing(old.tiles()) != null)) {
                    result = "redirected";
                    redirected++;
                } else result = "through_gate";
            }
            row.put("outcome", result);
        }
        return report.put("prediction_complete", report.getBool("ok", false)
                && !report.getBool("origins_truncated", false) && missing == 0)
            .put("through_gate", through).put("redirected", redirected).put("bypass_routes", bypass)
            .put("stopped_routes", stopped).put("prediction_missing", missing).put("changed_target", changed);
    }

    private static void search(Jval out, EnemyRoutes before, List<FunnelGate> gates, List<Set<Tile>> segments, int limit) {
        var choices = candidates(out, before, gates, segments, limit);
        int budget = MAX_FLOW_CELLS / (world.width() * world.height());
        var trials = newArray();
        out.put("trials", trials).put("search_truncated", false);
        int best = -1;
        for (int i = 0; i < choices.size(); i++) {
            // 大图为最完整的组合保留一次重算，截断时不承诺最短。
            if (i == budget - 1 && choices.size() > budget) {
                i = choices.size() - 1;
                out.put("search_truncated", true);
            }
            var choice = choices.get(i);
            var walls = choice.walls;
            var after = new EnemyRoutes(before, walls);
            var report = assess(after, before, gates, walls);
            var indices = newArray();
            for (int bit = 0; bit < segments.size(); bit++) if ((choice.mask & 1 << bit) != 0) indices.add(bit);
            var trial = newObject().put("segments", indices).put("walls", walls.size());
            trials.add(trial);
            for (String key : List.of("redirected", "through_gate", "bypass_routes", "stopped_routes", "prediction_missing", "changed_target")) {
                trial.put(key, report.get(key));
            }
            Tile open = openEnd(walls, gates);
            if (open != null) trial.put("open_end", xy(open));
            int through = report.getInt("through_gate", 0);
            if (through > best) {
                best = through;
                out.put("after", report).put("evaluated_segments", indices);
            }
            if (through != before.routes.size() || report.getInt("redirected", 0) == 0 || open != null) continue;
            var sites = newArray();
            var unavailable = new HashSet<>(walls);
            for (var gate : gates) unavailable.addAll(gate.clearance());
            for (var gate : gates) {
                var pair = newObject();
                if (!gate.flanks(after, unavailable, pair)) break;
                sites.add(pair);
            }
            if (sites.asArray().size != gates.size()) {
                trial.put("error", "no_crossfire_site");
                continue;
            }
            var plans = newArray();
            for (Tile t : walls) {
                plans.add(newObject().put("block", Blocks.copperWall.name).put("x", t.x).put("y", t.y).put("rotation", 0));
            }
            var input = newObject().put("plans", plans);
            var validation = read(ConstructionTask.validate(new JsonReader().parse(input.toString(Jformat.plain))));
            out.put("after", report).put("evaluated_segments", indices).put("construction", validation)
                .put("duo_sites", sites.asArray().get(0)).put("gate_sites", sites);
            if (!validation.getBool("ok", false)) {
                out.put("error", "construction_validation_failed");
                return;
            }
            out.put("plans", plans).put("ok", true).put("batch_ready", true);
            return;
        }
        out.put("error", choices.isEmpty() ? "no_eligible_walls" : "no_confirmed_funnel");
    }
}
