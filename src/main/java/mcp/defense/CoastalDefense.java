package mcp.defense;

import mcp.combat.CombatTools;
import mcp.construction.BuildConfig;
import mcp.construction.BuildTools;
import mcp.world.CoastSurvey;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.gen.Groups;
import mindustry.type.Item;
import mindustry.world.Tile;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 对舰按可航水面评估，对空按同一水面上空评估。只生成预览，不改变地图或单位状态。 */
public final class CoastalDefense {
    private static final int MAX_SHORE = 128;
    private final CoastSurvey coast;
    private final RouteDefense lanes;
    private final TurretCoverage coverage;
    private final int x, y, radius;
    private final int[] sea, air, weights;
    private record Threat(Tile tile, boolean air, float range, Jval report) {}
    private final List<Threat> threats = new ArrayList<>();
    private boolean truncated;
    private final List<CoastalBattery> selected = new ArrayList<>();
    private final Set<Tile> occupied = new HashSet<>();
    private final Map<Item, Integer> spent = new HashMap<>();
    private boolean stockLimited;

    public static String plan(JsonValue args) {
        try {
            if (!state.isGame()) throw new IllegalArgumentException("not in game");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            int x = number(args, "x"), y = number(args, "y");
            int r = args.has("radius") ? number(args, "radius") : 24;
            int n = args.has("max_turrets") ? number(args, "max_turrets") : 6;
            if (n < 1 || n > 12) throw new IllegalArgumentException("max_turrets must be 1..12");
            if (args.has("action") && !args.get("action").isString()) throw new IllegalArgumentException("expected plan or audit");
            String action = args.getString("action", "plan");
            if (!"plan".equals(action) && !"audit".equals(action)) throw new IllegalArgumentException("expected plan or audit");
            if (args.has("use_routes") && !args.get("use_routes").isBoolean()) throw new IllegalArgumentException("expected boolean use_routes");
            boolean forward = true, seen = false;
            for (var field : args) {
                if (!"forward".equals(field.name)) continue;
                if (seen || !field.isBoolean()) throw new IllegalArgumentException("expected boolean forward");
                forward = field.asBoolean();
                seen = true;
            }
            return new CoastalDefense(x, y, r, args.getBoolean("use_routes", true), forward).run(action, n).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return base().put("ok", false).put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private static Jval base() {
        return newObject().put("dry_run", true).put("queued", 0).put("plans", newArray())
            .put("batch_ready", false).put("requires_ammo", false);
    }

    private static int number(JsonValue args, String key) {
        if (!BuildConfig.integer(args.get(key))) throw new IllegalArgumentException("expected integer " + key);
        return args.getInt(key);
    }

    private CoastalDefense(int x, int y, int radius, boolean useRoutes, boolean forward) {
        this.x = x;
        this.y = y;
        this.radius = radius;
        coast = new CoastSurvey(x, y, radius);
        coverage = new TurretCoverage(x, y, radius);
        int n = coast.water().size();
        lanes = useRoutes && n > 0 ? new RouteDefense(x, y, radius, coverage, forward) : null;
        sea = new int[n];
        air = new int[n];
        weights = new int[n];
        Arrays.fill(weights, 1);
        for (int i = 0; i < n; i++) {
            Tile t = coast.water().get(i);
            sea[i] = coverage.ready(t, false);
            air[i] = coverage.ready(t, true);
            for (Tile spawn : spawner.getSpawns()) {
                if (t.within(spawn, state.rules.dropZoneRadius + 4 * tilesize)) {
                    weights[i]++;
                    break;
                }
            }
        }
        for (var u : Groups.unit) {
            if (!CombatTools.visible(u) || (!CombatTools.naval(u) && !u.isFlying())) continue;
            Tile t = u.tileOn();
            if (t == null || Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius) continue;
            if (threats.size() >= 32) {
                truncated = true;
                break;
            }
            float range = u.hasWeapons() && u.type.canAttack && u.type.targetGround ? u.range() : 0;
            Jval report = newObject().put("x", t.x).put("y", t.y).put("type", u.type.name)
                .put("domain", u.isFlying() ? "air" : "naval").put("ready_turrets", coverage.ready(t, u.isFlying()))
                .put("ground_attack_range_tiles", range / tilesize);
            threats.add(new Threat(t, u.isFlying(), range, report));
            for (int i = 0; i < n; i++) {
                if (t.within(coast.water().get(i), 5 * tilesize)) weights[i] = 4;
            }
        }
    }

    private Jval summary(int[] counts, boolean flying) {
        int covered = 0, overlap = 0, potential = 0;
        var gaps = newArray();
        for (int i = 0; i < counts.length; i++) {
            Tile t = coast.water().get(i);
            if (counts[i] > 0) covered++;
            if (counts[i] >= 2) overlap++;
            if (coverage.potential(t, flying) > 0) potential++;
        }
        // 从未覆盖格中均匀取例，便于缩小选区继续查漏。
        int missing = counts.length - covered, index = 0;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0 || index++ * 8 < gaps.asArray().size * missing) continue;
            Tile t = coast.water().get(i);
            gaps.add(newArray().add(t.x).add(t.y));
        }
        return newObject().put("samples", counts.length).put("covered", covered).put("overlap", overlap)
            .put("uncovered", missing).put("gap_examples", gaps).put("existing_potential", potential);
    }

    private Jval snapshot() {
        return newObject().put("naval", summary(sea, false)).put("air", summary(air, true));
    }

    private void choose(int limit, GroundRoutes ground) {
        var sites = new CoastalBattery.Sites(x, y, radius, ground);
        var options = CoastalBattery.options();
        var candidates = new ArrayList<CoastalBattery>();
        int size = coast.shore().size(), samples = Math.min(MAX_SHORE, size);
        for (int i = 0; i < samples; i++) {
            Tile shore = coast.shore().get(i * size / samples);
            for (int d = 0; d < 4; d++) {
                if (!CoastSurvey.water(shore.nearby(d))) continue;
                for (var gun : options) {
                    var battery = sites.find(shore, (d + 2) % 4, gun);
                    if (battery != null) candidates.add(battery);
                }
                break;
            }
        }
        for (int step = 0; step < limit; step++) {
            var affordable = new HashSet<CoastalBattery.Gun>();
            for (var gun : options) if (gun.affordable(spent)) affordable.add(gun);
            CoastalBattery best = null;
            int score = 0;
            for (var site : candidates) {
                if (!Collections.disjoint(site.footprint(), occupied)) continue;
                int gain = gain(site);
                if (gain <= score) continue;
                if (!affordable.contains(site.gun())) {
                    stockLimited = true;
                    continue;
                }
                best = site;
                score = gain;
            }
            if (best == null) break;
            selected.add(best);
            if (lanes != null) lanes.add(best);
            occupied.addAll(best.footprint());
            best.gun().reserve(spent);
            for (int i = 0; i < sea.length; i++) {
                if (!best.covers(coast.water().get(i))) continue;
                if (best.gun().block().targetGround) sea[i]++;
                if (best.gun().block().targetAir) air[i]++;
            }
        }
    }

    private boolean covers(CoastalBattery site, Threat threat) {
        var block = site.gun().block();
        return (threat.air ? block.targetAir : block.targetGround) && site.covers(threat.tile);
    }

    private int gain(CoastalBattery site) {
        int score = lanes == null ? 0 : lanes.gain(site);
        var block = site.gun().block();
        // 对舰优先填补空白，再补第二层。对空单独评分，避免纯对地炮阵被算作完整防线。
        for (int i = 0; i < sea.length; i++) {
            if (!site.covers(coast.water().get(i))) continue;
            if (block.targetGround) score += weights[i] * (sea[i] == 0 ? 8 : sea[i] == 1 ? 2 : 0);
            if (block.targetAir && air[i] == 0) score += weights[i] * 4;
        }
        // 给漏防的可见目标加权。同样覆盖时优先选能在敌方射程外开火的炮位。
        for (var threat : threats) {
            if (!covers(site, threat) || coverage.ready(threat.tile, threat.air) > 0) continue;
            boolean protectedByPlan = false;
            for (var prior : selected) if (covers(prior, threat)) protectedByPlan = true;
            if (!protectedByPlan) score += 512 + (site.distance2(threat.tile) > threat.range * threat.range ? 256 : 0);
        }
        return score;
    }

    private Jval run(String action, int limit) {
        var contacts = newArray();
        for (var threat : threats) contacts.add(threat.report);
        var spawns = newArray();
        for (var t : spawner.getSpawns()) spawns.add(newArray().add(t.x).add(t.y));
        var result = base().put("action", action).put("survey", read(coast.report())).put("turrets", read(coverage.report()))
            .put("contacts", contacts).put("contacts_truncated", truncated).put("spawn_tiles", spawns)
            .put("drop_zone_radius_tiles", state.rules.dropZoneRadius / tilesize)
            .put("current", snapshot());
        if (sea.length == 0) return result.put("ok", false).put("error", "no navigable water samples");
        boolean plan = action.equals("plan");
        // 岸炮、挡墙和补给口都要给同一片海岸上的陆军留路，独立于海军评分开关。
        var core = player.bestCore();
        GroundRoutes ground = null;
        if (core != null) {
            ground = new GroundRoutes(x, y, radius, core.tile, coverage);
            result.put("ground_routes", ground.prediction).put("ground_current", ground.snapshot("current"));
        } else {
            result.put("ground_routes", newObject().put("ok", false).put("error", "no_core"));
        }
        if (plan) choose(limit, ground);
        if (lanes != null) result.put("naval_routes", lanes.report(plan));
        if (!plan) return result.put("ok", true);
        for (var threat : threats) {
            int covering = 0, exposed = 0;
            for (var site : selected) {
                if (covers(site, threat)) covering++;
                if (site.distance2(threat.tile) <= threat.range * threat.range) exposed++;
            }
            threat.report.put("new_covering_after_loading", covering).put("new_in_enemy_range", exposed);
        }
        var stations = newArray();
        Jval plans = result.get("plans");
        for (var site : selected) stations.add(site.describe(plans));
        result.put("stations", stations).put("after_loading", snapshot()).put("stock_limited", stockLimited)
            .put("requires_ammo", !selected.isEmpty()).put("continuous_supply", false);
        if (selected.isEmpty()) {
            return result.put("ok", false).put("error", stockLimited ? "insufficient materials or initial ammo"
                : "no safe shore site with additional coverage");
        }
        var input = newObject().put("plans", plans);
        var preview = read(BuildTools.previewLayout(new JsonReader().parse(input.toString(Jformat.plain))));
        boolean ready = preview.getBool("ok", false) && !player.dead() && player.unit().canBuild();
        result.put("batch_ready", ready).put("ok", ready).put("construction", preview);
        if (!ready) result.put("error", "check construction preview and builder");
        return result;
    }
}
