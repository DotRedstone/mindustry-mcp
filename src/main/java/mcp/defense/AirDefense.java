package mcp.defense;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.GameGuards;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Groups;
import mindustry.type.Category;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mcp.defense.EnemyRoutes.xy;
import static mindustry.Vars.*;

/** 跨地形防空截线与后方设施的只读审计、施工和逐炮首装预览。 */
public final class AirDefense {
    private static final Set<String> FIELDS = Set.of("from_x", "from_y", "to_x", "to_y", "inner_x", "inner_y",
        "inner_radius", "inner_points", "action", "max_turrets", "dry_run");

    private AirDefense() {}

    public static String plan(JsonValue args) {
        var result = newObject().put("ok", false).put("dry_run", true).put("queued", 0).put("batch_ready", false)
            .put("requires_ammo", false).put("continuous_supply", false).put("allow_merge", false)
            .put("plans", newArray()).put("stations", newArray()).put("supply_items", newArray());
        try {
            if (!state.isGame() || player == null) throw new IllegalArgumentException("not in game");
            Args.checkFields(args, FIELDS);
            if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("invalid dry_run");
            if (args.has("action") && !args.get("action").isString()) throw new IllegalArgumentException("invalid action");
            String action = args.getString("action", "plan");
            if (!action.equals("audit") && !action.equals("plan")) throw new IllegalArgumentException("expected plan or audit");
            int limit = number(args, "max_turrets", 6), radius = number(args, "inner_radius", 40);
            if (limit < 1 || limit > 12) throw new IllegalArgumentException("max_turrets must be 1..12");
            if (radius < 1 || radius > 80) throw new IllegalArgumentException("inner_radius must be 1..80");
            boolean hasAnyEndpoint = args.has("from_x") || args.has("from_y") || args.has("to_x") || args.has("to_y");
            if (action.equals("audit") && !hasAnyEndpoint) {
                var core = GameGuards.activeCore();
                result.put("ok", true).put("action", "audit")
                    .put("core", core == null ? NULL : xy(core.tile))
                    .put("industry_perimeter", auditIndustryPerimeter());
                return result.toString(Jformat.plain);
            }
            Tile from = point(args.get("from_x"), args.get("from_y")), to = point(args.get("to_x"), args.get("to_y"));
            if (from == to) throw new IllegalArgumentException("expected distinct endpoints");
            var core = GameGuards.activeCore();
            Tile center = core == null ? null : core.tile;
            if (args.has("inner_x") || args.has("inner_y")) center = point(args.get("inner_x"), args.get("inner_y"));
            if (center == null && args.has("inner_radius")) throw new IllegalArgumentException("missing inner center");
            var inner = targets(args.get("inner_points"), core, center, radius);
            var line = new AirLine(from, to, inner);
            result.put("action", action).put("from", xy(from)).put("to", xy(to)).put("length_tiles", line.length)
                .put("core", core == null ? NULL : xy(core.tile)).put("inner_center", center == null ? NULL : xy(center))
                .put("inner_radius", radius);
            run(result, line, core, action, limit);
        } catch (IllegalArgumentException e) {
            result.put("error", e.getMessage());
        }
        return result.toString(Jformat.plain);
    }

    private static int number(JsonValue args, String key, int fallback) {
        return Args.optInt(args, key, fallback);
    }

    private static Tile point(JsonValue x, JsonValue y) {
        return Args.reqTile(x, y);
    }

    private static List<AirLine.Point> targets(JsonValue points, CoreBuild core, Tile center, int radius) {
        var targets = new LinkedHashMap<Tile, AirLine.Point>();
        if (core != null) targets.put(core.tile, new AirLine.Point(core.x / tilesize, core.y / tilesize, "core"));
        if (center != null) {
            for (var b : Groups.build) {
                if (b.team != player.team() || !b.isValid() || world.build(b.tileX(), b.tileY()) != b
                    || !b.within(center, radius * tilesize)) continue;
                String kind = b instanceof CoreBuild ? "core" : b.block instanceof PowerGenerator ? "generator"
                    : b.block.category == Category.crafting ? "crafting" : null;
                if (kind != null) targets.put(b.tile, new AirLine.Point(b.x / tilesize, b.y / tilesize, kind));
                if (targets.size() > 128) throw new IllegalArgumentException("too many inner targets, reduce inner_radius");
            }
        }
        var all = new LinkedHashSet<>(targets.values());
        if (points != null) {
            if (!points.isArray() || points.size > 32) throw new IllegalArgumentException("expected up to 32 inner_points");
            for (var pair : points) {
                if (!pair.isArray() || pair.size != 2) throw new IllegalArgumentException("expected [x,y]");
                var tile = point(pair.get(0), pair.get(1));
                if (all.stream().noneMatch(p -> p.x() == tile.x && p.y() == tile.y)) {
                    all.add(new AirLine.Point(tile.x, tile.y, "explicit"));
                }
            }
        }
        return List.copyOf(all);
    }

    private static void run(Jval result, AirLine line, CoreBuild core, String action, int limit) {
        var current = line.new Layer();
        var potential = line.new Layer();
        var turrets = newArray();
        TurretCoverage.scan((b, max) -> ((Turret)b.block).targetAir && line.relevant(b.x / tilesize, b.y / tilesize, max),
            fire -> {
                var b = fire.build();
                float x = b.x / tilesize, y = b.y / tilesize;
                potential.add(x, y, ((Turret)b.block).minRange / tilesize, fire.max());
                if (fire.air()) current.add(x, y, fire.min(), fire.range());
                turrets.add(fire.report());
            });
        result.put("turrets", turrets).put("current", current.snapshot()).put("potential", potential.snapshot());
        if (action.equals("audit")) {
            result.put("ok", true).put("industry_perimeter", auditIndustryPerimeter());
            return;
        }
        if (core == null) throw new IllegalArgumentException("no_core");
        if (current.gaps().isEmpty() && current.missing().isEmpty()) throw new IllegalArgumentException("already_covered");
        checkSupply(core);
        result.put("supply_core", xy(player.unit().closestCore().tile));
        List<BuildPlan> goals = new ArrayList<>();
        var battery = new AirBattery(line, core);
        battery.choose(result, goals, current, limit);
        var preview = ConstructionTask.validatePlans(goals, false);
        result.put("construction", preview);
        if (!preview.getBool("ok", false)) {
            result.put("plans", newArray()).put("stations", newArray()).put("supply_items", newArray());
            throw new IllegalArgumentException("construction_validation_failed");
        }
        result.put("ok", true).put("batch_ready", true).put("requires_ammo", true).put("after_loading", current.snapshot())
            .put("warnings", newArray().add("bare un-belted turrets require manual ammo — prefer plan_belted_defense(mode=front_line/belt_aa) for belt-fed automated defense"));
    }

    private static void checkSupply(CoreBuild core) {
        String issue = GameGuards.carrierIssue(core.tile);
        if (issue != null) throw new IllegalArgumentException(issue);
    }

    private static double pointToSegDist(double px, double py, double x1, double y1, double x2, double y2) {
        double vx = x2 - x1, vy = y2 - y1;
        double wx = px - x1, wy = py - y1;
        double c1 = vx * wx + vy * wy;
        if (c1 <= 0) return Math.hypot(px - x1, py - y1);
        double c2 = vx * vx + vy * vy;
        if (c2 <= c1) return Math.hypot(px - x2, py - y2);
        double t = c1 / c2;
        return Math.hypot(px - (x1 + t * vx), py - (y1 + t * vy));
    }

    private static Jval auditIndustryPerimeter() {
        record AirGun(float x, float y, float min, float range) {}
        record Asset(int tx, int ty, float x, float y, String kind) {}

        List<AirGun> ready = new ArrayList<>();
        List<AirGun> potential = new ArrayList<>();
        TurretCoverage.scan((b, max) -> ((Turret) b.block).targetAir,
            fire -> {
                var b = fire.build();
                float x = b.x / tilesize, y = b.y / tilesize;
                potential.add(new AirGun(x, y, ((Turret) b.block).minRange / tilesize, fire.max()));
                if (fire.air()) ready.add(new AirGun(x, y, fire.min(), fire.range()));
            });

        List<Asset> assets = new ArrayList<>();
        for (var b : Groups.build) {
            if (b.team != player.team() || !b.isValid() || world.build(b.tileX(), b.tileY()) != b) continue;
            String kind = b instanceof CoreBuild ? "core"
                : b.block instanceof PowerGenerator ? "generator"
                : b.block instanceof GenericCrafter ? "crafting"
                : b.block instanceof Drill ? "drill" : null;
            if (kind != null) assets.add(new Asset(b.tileX(), b.tileY(), b.x / tilesize, b.y / tilesize, kind));
        }

        List<Tile> spawns = new ArrayList<>();
        if (spawner != null) {
            for (Tile sp : spawner.getSpawns()) {
                if (sp != null) spawns.add(sp);
            }
        }
        Map<String, int[]> byKind = new LinkedHashMap<>();
        for (String k : List.of("core", "generator", "crafting", "drill")) byKind.put(k, new int[4]); // total, intercepted, exposed, direct

        int total = assets.size(), interceptedTotal = 0, exposedTotal = 0, directTotal = 0, potIntercepted = 0;
        double minChord = Double.POSITIVE_INFINITY;
        Jval exposedSamples = newArray();

        for (Asset a : assets) {
            int[] stats = byKind.get(a.kind);
            stats[0]++;

            boolean directDome = false;
            for (AirGun g : ready) {
                double d = Math.hypot(g.x - a.x, g.y - a.y);
                if (d <= g.range && d >= g.min) { directDome = true; break; }
            }
            if (directDome) { directTotal++; stats[3]++; }

            boolean intercepted = true;
            double assetWorstChord = Double.POSITIVE_INFINITY;
            if (spawns.isEmpty()) {
                intercepted = directDome;
                if (directDome) assetWorstChord = 0.0;
            } else {
                for (Tile sp : spawns) {
                    if (sp == null) continue;
                    double bestChord = -1.0;
                    for (AirGun g : ready) {
                        double d = pointToSegDist(g.x, g.y, sp.x + 0.5, sp.y + 0.5, a.x, a.y);
                        if (d <= g.range) {
                            double chord = 2.0 * Math.sqrt(Math.max(0.0, g.range * g.range - d * d));
                            if (chord > bestChord) bestChord = chord;
                        }
                    }
                    if (bestChord < 0.0) { intercepted = false; break; }
                    if (bestChord < assetWorstChord) assetWorstChord = bestChord;
                }
            }

            boolean potOk = true;
            if (spawns.isEmpty()) {
                potOk = false;
                for (AirGun g : potential) {
                    double d = Math.hypot(g.x - a.x, g.y - a.y);
                    if (d <= g.range && d >= g.min) { potOk = true; break; }
                }
            } else {
                for (Tile sp : spawns) {
                    if (sp == null) continue;
                    boolean hit = false;
                    for (AirGun g : potential) {
                        if (pointToSegDist(g.x, g.y, sp.x + 0.5, sp.y + 0.5, a.x, a.y) <= g.range) {
                            hit = true;
                            break;
                        }
                    }
                    if (!hit) { potOk = false; break; }
                }
            }
            if (potOk) potIntercepted++;

            if (intercepted) {
                interceptedTotal++;
                stats[1]++;
                if (Double.isFinite(assetWorstChord) && assetWorstChord < minChord) minChord = assetWorstChord;
            } else {
                exposedTotal++;
                stats[2]++;
                if (exposedSamples.asArray().size < 12) {
                    exposedSamples.add(newArray().add(a.tx).add(a.ty).add(a.kind));
                }
            }
        }

        Jval kindObj = newObject();
        for (var e : byKind.entrySet()) {
            int[] s = e.getValue();
            kindObj.put(e.getKey(), newObject()
                .put("total", s[0]).put("intercepted", s[1]).put("exposed", s[2]).put("direct_dome", s[3]));
        }
        return newObject()
            .put("assets_total", total)
            .put("intercepted_total", interceptedTotal)
            .put("exposed_total", exposedTotal)
            .put("direct_dome_total", directTotal)
            .put("potential_intercepted_total", potIntercepted)
            .put("min_fire_chord_tiles", Double.isFinite(minChord) ? Math.round(minChord * 10.0) / 10.0 : 0.0)
            .put("by_kind", kindObj)
            .put("exposed_samples", exposedSamples);
    }
}
