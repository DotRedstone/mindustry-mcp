package mcp.defense;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.GameGuards;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;

import java.util.ArrayList;
import java.util.List;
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
            Args.checkFields(args, FIELDS);
            if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("invalid dry_run");
            if (args.has("forward") && !args.get("forward").isBoolean()) throw new IllegalArgumentException("invalid forward");
            if (args.has("blackout") && !args.get("blackout").isBoolean()) throw new IllegalArgumentException("invalid blackout");
            if (args.has("action") && !args.get("action").isString()) throw new IllegalArgumentException("invalid action");
            String action = args.getString("action", "plan");
            if (!action.equals("audit") && !action.equals("plan")) throw new IllegalArgumentException("expected plan or audit");
            int radius = number(args, "radius", 32), limit = number(args, "max_turrets", 6);
            if (radius < 6 || radius > 40) throw new IllegalArgumentException("radius must be 6..40");
            if (limit < 1 || limit > 12) throw new IllegalArgumentException("max_turrets must be 1..12");
            var core = GameGuards.activeCore();
            if (core == null) throw new IllegalArgumentException("no_core");
            if (args.has("x") != args.has("y")) throw new IllegalArgumentException("expected x and y");
            boolean defaultedToCore = !args.has("x");
            int x = number(args, "x", core.tileX()), y = number(args, "y", core.tileY());
            if (world.tile(x, y) == null) throw new IllegalArgumentException("invalid center");
            return run(action, x, y, radius, limit, core.tile, args.getBoolean("forward", true),
                args.getBoolean("blackout", false), defaultedToCore).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return base().put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private static int number(JsonValue args, String key, int fallback) {
        return Args.optInt(args, key, fallback);
    }

    private static Jval base() {
        return newObject().put("ok", false).put("dry_run", true).put("queued", 0).put("batch_ready", false)
            .put("requires_ammo", false).put("continuous_supply", false).put("allow_merge", false)
            .put("plans", newArray()).put("stations", newArray()).put("supply_items", newArray());
    }

    private static String supplyProblem(Tile core) {
        return GameGuards.carrierIssue(core);
    }

    private static Jval run(String action, int x, int y, int radius, int limit, Tile core,
                            boolean forward, boolean blackout, boolean defaultedToCore) {
        var coverage = new TurretCoverage(x, y, radius);
        var routes = new GroundRoutes(x, y, radius, core, coverage);
        var current = routes.defenseSnapshot("current");
        int readyTurrets = 0, unreadyTurrets = 0;
        for (Jval t : coverage.reportJval().asArray()) {
            if (t.getBool("ready", false)) readyTurrets++;
            else unreadyTurrets++;
        }
        Jval warnings = newArray();
        if (defaultedToCore) {
            warnings.add("x,y omitted; defaulted to core — pass explicit front-line spawn exit coordinates for forward defense");
        }
        if (unreadyTurrets > 0) {
            warnings.add(unreadyTurrets + " turret(s) in zone are NOT ready (empty ammo, unpowered, or missing liquid) and do not provide fire");
        }
        int entryUncovered = current.getInt("entry_uncovered_routes", 0);
        if (entryUncovered > 0) {
            warnings.add(entryUncovered + " route(s) enter the defense zone uncovered before reaching fire");
        }
        var result = base().put("action", action).put("forward", forward).put("x", x).put("y", y).put("radius", radius)
            .put("core", xy(core)).put("drop_zone_radius_tiles", state.rules.dropZoneRadius / tilesize)
            .put("turrets", coverage.reportJval())
            .put("ready_turrets", readyTurrets).put("unready_turrets", unreadyTurrets).put("warnings", warnings)
            .put("ground_routes", routes.prediction).put("current", current)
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
        List<BuildPlan> goals = new ArrayList<>();
        String problem = battery.choose(result, goals, limit, forward);
        result.put("after_loading", routes.defenseSnapshot("after_loading"));
        if (problem != null) return result.put("error", problem);
        var preview = ConstructionTask.validatePlans(goals, false);
        boolean ready = preview.getBool("ok", false);
        if (!ready) result.put("error", "construction_validation_failed");
        else warnings.add("bare un-belted turrets require manual ammo — prefer plan_belted_defense(mode=front_line/belt_aa) for belt-fed automated defense");
        return result.put("ok", ready).put("batch_ready", ready).put("requires_ammo", true).put("construction", preview);
    }
}
