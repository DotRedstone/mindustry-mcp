package mcp.defense;

import mcp.combat.CombatTools;
import mcp.construction.BuildConfig;
import mcp.world.CoastSurvey;

import arc.math.geom.Geometry;
import arc.struct.IntSeq;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.ai.Pathfinder;
import mindustry.entities.EntityCollisions;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 波次队在当前地图上的静态路线。预测不创建单位，不改动原版寻路器和出生组。 */
public final class EnemyRoutes {
    private static final int LIMIT = 24, MAX_STEPS = 2048, MAX_POINTS = 96;
    private record Origin(String kind, Tile tile, Unit unit) {}
    record Route(List<Tile> tiles, String stop, Tile blocked, String source) {}
    final List<Route> routes = new ArrayList<>();
    private final List<Tile> targets = new ArrayList<>();
    private final Map<Tile, Origin> origins = new LinkedHashMap<>();
    private final boolean naval;
    private final boolean standard;
    private EnemyFlow field;
    private boolean truncated, fallback;
    private String unavailable;

    // 只借用原版的目标选择，含多核心与当前波的随机设施。该私有实例不注册到全局寻路线程。
    private static final class Goals extends Pathfinder.EnemyCoreField {
        List<Tile> resolve(Team attacker) {
            team = attacker;
            var indices = new IntSeq();
            getPositions(indices);
            var result = new LinkedHashSet<Tile>();
            for (int i = 0; i < indices.size; i++) {
                int pos = indices.get(i);
                if (pos >= 0 && pos < world.width() * world.height()) result.add(world.tiles.geti(pos));
            }
            return List.copyOf(result);
        }
    }

    public static String predict(JsonValue args) {
        try {
            if (!state.isGame()) throw new IllegalArgumentException("not in game");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            if (args.has("domain") && !args.get("domain").isString()) throw new IllegalArgumentException("expected naval or ground");
            String domain = args.getString("domain", "naval");
            if (!"naval".equals(domain) && !"ground".equals(domain)) throw new IllegalArgumentException("expected naval or ground");
            return new EnemyRoutes(domain.equals("naval"), point(args, "from"), point(args, "to"))
                .report(true).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return newObject().put("ok", false).put("error", e.getMessage()).put("routes", newArray()).toString(Jformat.plain);
        }
    }

    static Tile point(JsonValue args, String name) {
        var x = args.get(name + "_x");
        var y = args.get(name + "_y");
        if (x == null && y == null) return null;
        if (!BuildConfig.integer(x) || !BuildConfig.integer(y) || world.tile(x.asInt(), y.asInt()) == null) {
            throw new IllegalArgumentException("invalid " + name + " coordinates");
        }
        return world.tile(x.asInt(), y.asInt());
    }

    EnemyRoutes(boolean naval, Tile from, Tile to) {
        this.naval = naval;
        standard = to == null;
        Team team = state.rules.waveTeam;
        int type = naval ? Pathfinder.costNaval : Pathfinder.costGround;
        if ((long)world.width() * world.height() > EnemyFlow.MAX_CELLS) {
            unavailable = "map_too_large";
            return;
        }
        if (from != null) {
            if (blocked(from)) {
                unavailable = "invalid_start_terrain";
                return;
            }
            origins.put(from, new Origin("explicit", from, null));
        } else {
            for (Unit u : Groups.unit) {
                if (u.team != team || u.isFlying() || u.type.flowfieldPathType != type || !CombatTools.visible(u)) continue;
                Tile t = u.tileOn();
                if (t != null && !blocked(t)) origins.putIfAbsent(t, new Origin("visible", t, u));
                if (origins.size() >= LIMIT / 2) {
                    truncated = true;
                    break;
                }
            }
            // WaveSpawner 非飞行单位出生偏移长度为两格。四个方向分轮采样，避免只覆盖第一个出生区。
            outer: for (var d : Geometry.d4) {
                for (var marker : spawner.getSpawns()) {
                    Tile t = world.tile(marker.x + 2 * d.x, marker.y + 2 * d.y);
                    if (t == null || blocked(t) || !naval && t.isDeep()) continue;
                    if (origins.size() >= LIMIT) {
                        truncated = true;
                        break outer;
                    }
                    origins.putIfAbsent(t, new Origin("spawn_sample", t, null));
                }
            }
        }
        if (origins.isEmpty()) {
            unavailable = "no_matching_origins";
            return;
        }
        if (to != null) targets.add(to);
        else {
            if (state.rules.randomWaveAI && !state.rules.waves) {
                unavailable = "random_target_seed_unknown";
                return;
            }
            targets.addAll(new Goals().resolve(team));
            // 联机客户端或刚载入的地图上，索引可能尚未登记核心。
            if (targets.isEmpty() && team != player.team()) {
                for (var core : player.team().cores()) {
                    if (world.build(core.tileX(), core.tileY()) == core) targets.add(core.tile);
                }
                fallback = !targets.isEmpty();
            }
        }
        if (targets.isEmpty()) {
            unavailable = "no_targets";
            return;
        }
        field = new EnemyFlow(team, type, targets);
        for (var start : origins.values()) routes.add(trace(start, Set.of()));
    }

    // 比较期间只解析一次出生样本和随机目标，不能因新墙挡住某个样本就将它从分母中删掉。
    EnemyRoutes(EnemyRoutes before, Set<Tile> walls) {
        naval = false;
        standard = before.standard;
        truncated = before.truncated;
        fallback = before.fallback;
        origins.putAll(before.origins);
        targets.addAll(before.targets);
        field = new EnemyFlow(before.field, state.rules.waveTeam, targets, walls, player.team());
        for (var start : origins.values()) routes.add(trace(start, walls));
    }

    boolean endpoint(Tile tile) {
        return origins.containsKey(tile) || targets.contains(tile);
    }

    /** 保留原始 stop。核心锚点在实心占地内，只有接触选定核心本身才认定抵达其边缘。 */
    Tile destination(Route route) {
        Tile end = route.tiles.get(route.tiles.size() - 1);
        if (route.stop.equals("target")) return end;
        if (route.stop.equals("core_range")) {
            var core = origins.get(route.tiles.get(0)).unit.closestEnemyCore();
            return core != null && targets.contains(core.tile) ? core.tile : null;
        }
        if (route.blocked != null && route.blocked.build instanceof CoreBuild) {
            for (Tile target : targets) if (target.build == route.blocked.build) return target;
        }
        return null;
    }

    private boolean blocked(Tile t) {
        return naval ? EntityCollisions.waterSolid(t.x, t.y) : EntityCollisions.solid(t.x, t.y);
    }

    private Route trace(Origin start, Set<Tile> walls) {
        List<Tile> path = new ArrayList<>();
        Tile t = start.tile;
        Unit unit = start.unit;
        var core = unit == null || !standard ? null : unit.closestEnemyCore();
        while (true) {
            path.add(t);
            if (field.weight(t) < 0) return new Route(path, "unreachable", null, start.kind);
            if (field.weight(t) == 0) return new Route(path, "target", null, start.kind);
            if (core != null && t.within(core, unit.type.range * 0.5f)) return new Route(path, "core_range", null, start.kind);
            if (path.size() > MAX_STEPS) return new Route(path, "step_limit", null, start.kind);
            Tile next = field.next(t);
            if (next == t) return new Route(path, "no_lower_step", null, start.kind);
            if (walls.contains(next) || (unit == null ? blocked(next) : !unit.canPass(next.x, next.y))) {
                return new Route(path, "collision", next, start.kind);
            }
            t = next;
        }
    }

    static Jval xy(Tile t) {
        return newArray().add(t.x).add(t.y);
    }

    // 不把绕过整个选区的路线和流场不可达混为一类。碰墙前的路线仍可能威胁其他阵地。
    Jval zoneReport(int x, int y, int radius) {
        return zoneReport(x, y, radius, false);
    }

    Jval zoneReport(int x, int y, int radius, boolean detail) {
        var out = report(detail);
        int outside = 0, unreachable = 0;
        for (int i = 0; i < routes.size(); i++) {
            var route = routes.get(i);
            var row = out.get("routes").asArray().get(i);
            if ("unreachable".equals(route.stop)) {
                unreachable++;
                row.put("zone_relation", "unreachable").put("zone_visits", 0);
                continue;
            }
            Tile nearest = null;
            int distance = Integer.MAX_VALUE, visits = 0;
            for (var tile : route.tiles) {
                if (naval && !CoastSurvey.water(tile)) continue;
                int d = Math.max(Math.abs(tile.x - x), Math.abs(tile.y - y));
                if (d <= radius) visits++;
                if (d < distance) {
                    nearest = tile;
                    distance = d;
                }
            }
            row.put("zone_visits", visits).put("zone_relation", visits == 0 ? "outside" : "crosses");
            if (visits == 0) {
                outside++;
                if (nearest != null) row.put("nearest_to_zone", xy(nearest));
            }
        }
        return out.put("outside_routes", outside).put("unreachable_routes", unreachable);
    }

    Jval report(boolean detail) {
        var ends = newArray();
        for (int i = 0; i < Math.min(targets.size(), 32); i++) ends.add(xy(targets.get(i)));
        var rows = newArray();
        for (Route route : routes) {
            var path = route.tiles;
            int last = path.size() - 1;
            var row = newObject().put("source", route.source).put("start", xy(path.get(0)))
                .put("end", xy(path.get(last))).put("steps", last).put("stop", route.stop);
            if (route.blocked != null) row.put("blocked_at", xy(route.blocked));
            if (detail) {
                var points = newArray().add(xy(path.get(0)));
                boolean cut = false;
                for (int i = 1; i < last; i++) {
                    Tile a = path.get(i - 1), b = path.get(i), c = path.get(i + 1);
                    if (a.x + c.x == 2 * b.x && a.y + c.y == 2 * b.y) continue;
                    if (points.asArray().size >= MAX_POINTS - 1) {
                        cut = true;
                        break;
                    }
                    points.add(xy(b));
                }
                if (last > 0 && !cut) points.add(xy(path.get(last)));
                row.put("waypoints", points).put("waypoints_truncated", cut);
            }
            rows.add(row);
        }
        var out = newObject().put("ok", unavailable == null).put("domain", naval ? "naval" : "ground")
            .put("model", "refreshed_static_flow_no_avoidance").put("wave", state.wave)
            .put("random_wave_ai", state.rules.randomWaveAI).put("core_fallback", fallback)
            .put("targets", ends).put("target_count", targets.size()).put("origins_truncated", truncated)
            .put("routes", rows);
        if (unavailable != null) out.put("error", unavailable);
        return out;
    }
}
