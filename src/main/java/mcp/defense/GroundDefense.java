package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildConfig;
import mcp.construction.ConstructionTask;
import mindustry.world.Tile;

import java.util.HashSet;
import java.util.Set;

import static arc.util.serialization.Jval.*;
import static mcp.defense.EnemyRoutes.xy;
import static mindustry.Vars.*;

/** 只读地面防线。预估装弹后的覆盖时固定原路线，施工后应重新审计。 */
public final class GroundDefense {
    private static final Set<String> FIELDS = Set.of("action", "x", "y", "radius", "max_turrets", "forward", "blackout", "dry_run");

    private GroundDefense() {}

    public static String plan(JsonValue args) {
        try {
            if (!state.isGame() || player == null) throw new IllegalArgumentException("not in game");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            var seen = new HashSet<String>();
            for (var field : args) {
                if (field.name == null || !FIELDS.contains(field.name) || !seen.add(field.name)) {
                    throw new IllegalArgumentException("unexpected or duplicate field");
                }
            }
            if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("invalid dry_run");
            if (args.has("forward") && !args.get("forward").isBoolean()) throw new IllegalArgumentException("invalid forward");
            if (args.has("blackout") && !args.get("blackout").isBoolean()) throw new IllegalArgumentException("invalid blackout");
            if (args.has("action") && !args.get("action").isString()) throw new IllegalArgumentException("invalid action");
            String action = args.getString("action", "plan");
            if (!action.equals("audit") && !action.equals("plan")) throw new IllegalArgumentException("expected plan or audit");
            int radius = number(args, "radius", 32), limit = number(args, "max_turrets", 6);
            if (radius < 6 || radius > 40) throw new IllegalArgumentException("radius must be 6..40");
            if (limit < 1 || limit > 12) throw new IllegalArgumentException("max_turrets must be 1..12");
            var core = player.bestCore();
            if (core == null || world.build(core.tileX(), core.tileY()) != core || core.team != player.team()
                || !core.isValid()) throw new IllegalArgumentException("no_core");
            if (args.has("x") != args.has("y")) throw new IllegalArgumentException("expected x and y");
            int x = number(args, "x", core.tileX()), y = number(args, "y", core.tileY());
            if (world.tile(x, y) == null) throw new IllegalArgumentException("invalid center");
            return run(action, x, y, radius, limit, core.tile, args.getBoolean("forward", true),
                args.getBoolean("blackout", false)).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return base().put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private static int number(JsonValue args, String key, int fallback) {
        if (!args.has(key)) return fallback;
        if (!BuildConfig.integer(args.get(key))) throw new IllegalArgumentException("expected integer " + key);
        return args.getInt(key);
    }

    private static Jval base() {
        return newObject().put("ok", false).put("dry_run", true).put("queued", 0).put("batch_ready", false)
            .put("requires_ammo", false).put("continuous_supply", false).put("allow_merge", false)
            .put("plans", newArray()).put("stations", newArray()).put("supply_items", newArray());
    }

    private static String supplyProblem(Tile core) {
        var unit = player.unit();
        if (player.dead() || !unit.canBuild()) return "no_builder";
        if (!unit.type.flying || unit.itemCapacity() <= 0 || unit.team != player.team()
            || unit.controller() != player) return "invalid_carrier";
        if (unit.stack.amount != 0) return "cargo_not_empty";
        if (state.rules.onlyDepositCore) return "only_deposit_core";
        var source = unit.closestCore();
        if (source == null || !source.isValid() || source.team != unit.team || !source.interactable(unit.team)
            || source.items == null || source.items != core.build.items || !GroundBattery.insideLimits(source.tile)
            || world.build(source.tileX(), source.tileY()) != source) return "no_shared_supply_core";
        return null;
    }

    private static Jval run(String action, int x, int y, int radius, int limit, Tile core, boolean forward, boolean blackout) {
        var coverage = new TurretCoverage(x, y, radius);
        var routes = new GroundRoutes(x, y, radius, core, coverage);
        var current = routes.defenseSnapshot("current");
        var result = base().put("action", action).put("forward", forward).put("x", x).put("y", y).put("radius", radius)
            .put("core", xy(core)).put("drop_zone_radius_tiles", state.rules.dropZoneRadius / tilesize)
            .put("turrets", read(coverage.report())).put("ground_routes", routes.prediction).put("current", current)
            .put("blackout", blackout).put("without_power", routes.withoutPower());
        if (!routes.prediction.getBool("ok", false)) return result.put("error", routes.prediction.get("error"));
        if (routes.path.isEmpty()) return result.put("error", "no_ground_route_in_zone");
        if (action.equals("audit")) return result.put("ok", true);
        if (blackout) routes.simulateBlackout();
        if (routes.complete()) return result.put("error", "already_covered").put("stop_reason", "already_covered");
        String issue = supplyProblem(core);
        if (issue != null) return result.put("error", issue);
        result.put("supply_core", xy(player.unit().closestCore().tile));
        var battery = new GroundBattery(routes, x, y, radius, blackout);
        String problem = battery.choose(result, limit, forward);
        result.put("after_loading", routes.defenseSnapshot("after_loading"));
        if (problem != null) return result.put("error", problem);
        var input = newObject().put("plans", result.get("plans"));
        var preview = read(ConstructionTask.validate(new JsonReader().parse(input.toString(Jformat.plain))));
        boolean ready = preview.getBool("ok", false);
        if (!ready) result.put("error", "construction_validation_failed");
        return result.put("ok", ready).put("batch_ready", ready).put("requires_ammo", true).put("construction", preview);
    }
}
