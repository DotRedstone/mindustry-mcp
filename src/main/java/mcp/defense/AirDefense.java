package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildConfig;
import mcp.construction.ConstructionTask;
import mindustry.gen.Groups;
import mindustry.type.Category;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.power.PowerGenerator;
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
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            var seen = new HashSet<String>();
            for (var field : args) {
                if (field.name == null || !FIELDS.contains(field.name) || !seen.add(field.name)) {
                    throw new IllegalArgumentException("unexpected or duplicate field");
                }
            }
            if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("invalid dry_run");
            if (args.has("action") && !args.get("action").isString()) throw new IllegalArgumentException("invalid action");
            String action = args.getString("action", "plan");
            if (!action.equals("audit") && !action.equals("plan")) throw new IllegalArgumentException("expected plan or audit");
            int limit = number(args, "max_turrets", 6), radius = number(args, "inner_radius", 40);
            if (limit < 1 || limit > 12) throw new IllegalArgumentException("max_turrets must be 1..12");
            if (radius < 1 || radius > 80) throw new IllegalArgumentException("inner_radius must be 1..80");
            Tile from = point(args.get("from_x"), args.get("from_y")), to = point(args.get("to_x"), args.get("to_y"));
            if (from == to) throw new IllegalArgumentException("expected distinct endpoints");
            var core = player.bestCore();
            if (core != null && (!core.isValid() || core.team != player.team() || world.build(core.tileX(), core.tileY()) != core)) {
                core = null;
            }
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
        if (!args.has(key)) return fallback;
        if (!BuildConfig.integer(args.get(key))) throw new IllegalArgumentException("expected integer " + key);
        return args.getInt(key);
    }

    private static Tile point(JsonValue x, JsonValue y) {
        if (!BuildConfig.integer(x) || !BuildConfig.integer(y) || world.tile(x.asInt(), y.asInt()) == null) {
            throw new IllegalArgumentException("expected integer coordinates inside map");
        }
        return world.tile(x.asInt(), y.asInt());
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
                turrets.add(read(fire.report()).put("ready_air", fire.air()));
            });
        result.put("turrets", turrets).put("current", current.snapshot()).put("potential", potential.snapshot());
        if (action.equals("audit")) {
            result.put("ok", true);
            return;
        }
        if (core == null) throw new IllegalArgumentException("no_core");
        if (current.gaps().isEmpty() && current.missing().isEmpty()) throw new IllegalArgumentException("already_covered");
        checkSupply(core);
        result.put("supply_core", xy(player.unit().closestCore().tile));
        var battery = new AirBattery(line, core);
        battery.choose(result, current, limit);
        var input = newObject().put("plans", result.get("plans"));
        var preview = read(ConstructionTask.validate(new JsonReader().parse(input.toString(Jformat.plain))));
        result.put("construction", preview);
        if (!preview.getBool("ok", false)) {
            result.put("plans", newArray()).put("stations", newArray()).put("supply_items", newArray());
            throw new IllegalArgumentException("construction_validation_failed");
        }
        result.put("ok", true).put("batch_ready", true).put("requires_ammo", true).put("after_loading", current.snapshot());
    }

    private static void checkSupply(CoreBuild core) {
        var unit = player.unit();
        if (player.dead() || !unit.canBuild()) throw new IllegalArgumentException("no_builder");
        if (!unit.type.flying || unit.itemCapacity() <= 0 || unit.team != player.team() || unit.controller() != player) {
            throw new IllegalArgumentException("invalid_carrier");
        }
        if (unit.stack.amount != 0) throw new IllegalArgumentException("cargo_not_empty");
        if (state.rules.onlyDepositCore) throw new IllegalArgumentException("only_deposit_core");
        var source = unit.closestCore();
        if (source == null || !source.isValid() || source.team != unit.team || !source.interactable(unit.team)
            || source.items == null || source.items != core.items || !GroundBattery.insideLimits(source.tile)
            || world.build(source.tileX(), source.tileY()) != source) throw new IllegalArgumentException("no_shared_supply_core");
    }
}
