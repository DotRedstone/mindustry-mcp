package mcp.squad;

import arc.math.geom.Vec2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.ai.UnitCommand;
import mindustry.ai.UnitStance;
import mindustry.ai.types.LogicAI;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.*;

import static mindustry.Vars.*;

/** [Squad] 封装原版 v8 RTS 军团指挥协议（移动、集火、命令、姿态、兵厂集结点）。 */
public final class SquadCommands {
    private SquadCommands() {}

    private static final int CHUNK_SIZE = 64;
    private static final int MAX_SELECT = 128;
    private static final Set<String> FIELDS = Set.of(
        "action", "unit_ids", "unit_type", "x", "y", "radius", "limit",
        "include_logic_controlled", "target_x", "target_y", "target_unit_id",
        "queue", "command", "stance", "enabled", "factory_x", "factory_y", "dry_run"
    );

    private record Selection(List<Unit> units, int skipped) {}

    public static String command(JsonValue args) {
        String action = "";
        try {
            Args.checkFields(args, FIELDS);
            if (!GameGuards.activeTeam()) return error(action, "requires an active team");
            action = Args.reqString(args, "action").trim().toLowerCase(Locale.ROOT);
            boolean dryRun = Args.optBool(args, "dry_run", false);
            if (!dryRun && state.gameOver) return error(action, "match is already over");
            return switch (action) {
                case "move" -> move(args, dryRun);
                case "attack" -> attack(args, dryRun);
                case "set_command" -> setCommand(args, dryRun);
                case "set_stance" -> setStance(args, dryRun);
                case "set_rally" -> setRally(args, dryRun);
                default -> error(action, "action must be move, attack, set_command, set_stance or set_rally");
            };
        } catch (IllegalArgumentException e) {
            return error(action, e.getMessage());
        }
    }

    private static String move(JsonValue args, boolean dryRun) {
        int tx = Args.reqInt(args, "target_x");
        int ty = Args.reqInt(args, "target_y");
        if (world.tile(tx, ty) == null) return error("move", "target coordinates out of bounds");
        boolean queue = Args.optBool(args, "queue", false);
        Selection sel = selectUnits(args);
        if (sel.units.isEmpty()) return error("move", "no matching commandable units");
        if (!dryRun) dispatchCommandUnits(sel.units, null, null, new Vec2(tx * tilesize, ty * tilesize), queue);
        return Plans.toJson(unitResult("move", dryRun, sel)
            .put("target_x", tx).put("target_y", ty).put("queue", queue));
    }

    private static String attack(JsonValue args, boolean dryRun) {
        boolean hasUnit = args.has("target_unit_id");
        boolean hasPos = args.has("target_x") || args.has("target_y");
        if (hasUnit == hasPos) {
            return error("attack", "specify either target_unit_id or target_x/target_y");
        }
        boolean queue = Args.optBool(args, "queue", false);
        Selection sel = selectUnits(args);
        if (sel.units.isEmpty()) return error("attack", "no matching commandable units");

        if (hasUnit) {
            int targetId = Args.reqInt(args, "target_unit_id");
            Unit target = Groups.unit.getByID(targetId);
            if (target == null || !target.isValid() || target.dead()) {
                return error("attack", "target unit not found");
            }
            if (target.team == player.team() || target.team == Team.derelict) {
                return error("attack", "target unit is not hostile");
            }
            if (target.inFogTo(player.team())) return error("attack", "target unit is in fog");
            if (!dryRun) {
                dispatchCommandUnits(sel.units, null, target, new Vec2(target.x, target.y), queue);
            }
            return Plans.toJson(unitResult("attack", dryRun, sel)
                .put("target_unit_id", target.id)
                .put("target_x", target.tileX())
                .put("target_y", target.tileY())
                .put("queue", queue));
        }

        int tx = Args.reqInt(args, "target_x");
        int ty = Args.reqInt(args, "target_y");
        Tile tile = world.tile(tx, ty);
        if (tile == null) return error("attack", "target coordinates out of bounds");
        Building targetBuild = tile.build != null && tile.build.team != player.team()
            && tile.build.team != Team.derelict && GameGuards.visible(tile.build.tile) ? tile.build : null;
        if (!dryRun) {
            dispatchCommandUnits(sel.units, targetBuild, null, new Vec2(tx * tilesize, ty * tilesize), queue);
        }
        Jval out = unitResult("attack", dryRun, sel)
            .put("target_x", tx).put("target_y", ty).put("queue", queue);
        out.put("target_building", targetBuild == null ? Jval.NULL : Jval.valueOf(targetBuild.block.name));
        return Plans.toJson(out);
    }

    private static String setCommand(JsonValue args, boolean dryRun) {
        String name = Args.reqString(args, "command").trim();
        if (name.isEmpty()) return error("set_command", "command must not be empty");
        UnitCommand cmd = content.unitCommands().find(c -> c.name.equalsIgnoreCase(name));
        if (cmd == null) return error("set_command", "unknown unit command: " + name);
        Selection sel = selectUnits(args);
        List<Unit> allowed = new ArrayList<>();
        int skipped = sel.skipped;
        for (Unit u : sel.units) {
            if (u.type.allowCommand(u, cmd)) allowed.add(u);
            else skipped++;
        }
        if (allowed.isEmpty()) return error("set_command", "no selected unit supports command: " + cmd.name);
        if (!dryRun) {
            for (int i = 0; i < allowed.size(); i += CHUNK_SIZE) {
                int end = Math.min(allowed.size(), i + CHUNK_SIZE);
                Call.setUnitCommand(player, toIds(allowed.subList(i, end)), cmd);
            }
        }
        return Plans.toJson(unitResult("set_command", dryRun, new Selection(allowed, skipped))
            .put("command", cmd.name));
    }

    private static String setStance(JsonValue args, boolean dryRun) {
        String name = Args.reqString(args, "stance").trim();
        if (name.isEmpty()) return error("set_stance", "stance must not be empty");
        String normalized = name.replace("_", "");
        UnitStance stance = content.unitStances().find(s -> s.name.equalsIgnoreCase(name));
        if (stance == null) {
            stance = content.unitStances().find(s -> s.name.equalsIgnoreCase(normalized));
        }
        if (stance == null) return error("set_stance", "unknown unit stance: " + name);
        boolean enabled = Args.optBool(args, "enabled", true);
        Selection sel = selectUnits(args);
        List<Unit> allowed = new ArrayList<>();
        int skipped = sel.skipped;
        for (Unit u : sel.units) {
            if (u.type.allowStance(u, stance)) allowed.add(u);
            else skipped++;
        }
        if (allowed.isEmpty()) return error("set_stance", "no selected unit supports stance: " + stance.name);
        if (!dryRun) {
            for (int i = 0; i < allowed.size(); i += CHUNK_SIZE) {
                int end = Math.min(allowed.size(), i + CHUNK_SIZE);
                Call.setUnitStance(player, toIds(allowed.subList(i, end)), stance, enabled);
            }
        }
        return Plans.toJson(unitResult("set_stance", dryRun, new Selection(allowed, skipped))
            .put("stance", stance.name).put("enabled", enabled));
    }

    private static String setRally(JsonValue args, boolean dryRun) {
        int fx = Args.reqInt(args, "factory_x");
        int fy = Args.reqInt(args, "factory_y");
        int tx = Args.reqInt(args, "target_x");
        int ty = Args.reqInt(args, "target_y");
        Tile ft = world.tile(fx, fy);
        if (ft == null) return error("set_rally", "factory coordinates out of bounds");
        if (world.tile(tx, ty) == null) return error("set_rally", "target coordinates out of bounds");
        Building b = ft.build;
        if (b == null || b instanceof ConstructBuild) return error("set_rally", "no completed building at factory tile");
        if (b.team != player.team()) return error("set_rally", "building belongs to another team");
        if (!GameGuards.visible(b.tile)) return error("set_rally", "building is not visible");
        if (!b.isCommandable()) return error("set_rally", b.block.name + " does not support rally point");
        if (!dryRun) Call.commandBuilding(player, new int[]{b.pos()}, new Vec2(tx * tilesize, ty * tilesize));
        return Plans.toJson(Jval.newObject()
            .put("ok", true)
            .put("action", "set_rally")
            .put("dry_run", dryRun)
            .put("applied", !dryRun)
            .put("factory_x", b.tileX())
            .put("factory_y", b.tileY())
            .put("block", b.block.name)
            .put("target_x", tx)
            .put("target_y", ty));
    }

    private static Selection selectUnits(JsonValue args) {
        boolean includeLogic = Args.optBool(args, "include_logic_controlled", false);
        if (args.has("unit_ids")) {
            JsonValue arr = args.get("unit_ids");
            if (arr == null || !arr.isArray() || arr.size < 1 || arr.size > MAX_SELECT) {
                throw new IllegalArgumentException("unit_ids must be an integer array of size 1.." + MAX_SELECT);
            }
            Set<Integer> seen = new LinkedHashSet<>();
            List<Unit> selected = new ArrayList<>();
            int skipped = 0;
            for (JsonValue item : arr) {
                if (!Args.isInt(item)) throw new IllegalArgumentException("unit_ids must contain integers");
                int id = item.asInt();
                if (!seen.add(id)) continue;
                Unit u = Groups.unit.getByID(id);
                if (eligible(u, includeLogic)) selected.add(u);
                else skipped++;
            }
            return new Selection(selected, skipped);
        }

        String typeFilter = args.has("unit_type")
            ? Args.reqString(args, "unit_type").trim().toLowerCase(Locale.ROOT) : "";
        Tile center = Args.optTilePair(args, "");
        int radius = Args.optInt(args, "radius", 48, 1, 256);
        int limit = Args.optInt(args, "limit", 64, 1, MAX_SELECT);
        float refX = center != null ? center.worldx()
            : GameGuards.activeCore() != null ? GameGuards.activeCore().x
            : player.unit() != null ? player.unit().x : 0f;
        float refY = center != null ? center.worldy()
            : GameGuards.activeCore() != null ? GameGuards.activeCore().y
            : player.unit() != null ? player.unit().y : 0f;
        float maxDist2 = (float) radius * tilesize * radius * tilesize;

        List<Unit> candidates = new ArrayList<>();
        int skipped = 0;
        for (Unit u : Groups.unit) {
            if (u == null || !u.isValid() || u.dead() || u.team != player.team()) continue;
            if (!typeFilter.isEmpty() && !u.type.name.equalsIgnoreCase(typeFilter)) continue;
            if (center != null && u.dst2(refX, refY) > maxDist2) continue;
            if (!eligible(u, includeLogic)) {
                skipped++;
                continue;
            }
            candidates.add(u);
        }
        candidates.sort(Comparator.comparingDouble(u -> u.dst2(refX, refY)));
        if (candidates.size() > limit) {
            candidates = new ArrayList<>(candidates.subList(0, limit));
        }
        return new Selection(candidates, skipped);
    }

    private static boolean eligible(Unit u, boolean includeLogic) {
        if (u == null || !u.isValid() || u.dead() || u.team != player.team()) return false;
        if (!u.isCommandable() || u.command() == null || u.isPlayer()) return false;
        return includeLogic || !(u.controller() instanceof LogicAI);
    }

    private static void dispatchCommandUnits(
        List<Unit> units, Building buildTarget, Unit unitTarget, Vec2 posTarget, boolean queue
    ) {
        for (int i = 0; i < units.size(); i += CHUNK_SIZE) {
            int end = Math.min(units.size(), i + CHUNK_SIZE);
            int[] chunk = toIds(units.subList(i, end));
            boolean isLast = end == units.size();
            Call.commandUnits(player, chunk, buildTarget, unitTarget, posTarget, queue, isLast);
        }
    }

    private static int[] toIds(List<Unit> units) {
        int[] ids = new int[units.size()];
        for (int i = 0; i < units.size(); i++) ids[i] = units.get(i).id;
        return ids;
    }

    private static Jval unitResult(String action, boolean dryRun, Selection sel) {
        Jval ids = Jval.newArray();
        for (Unit u : sel.units) ids.add(u.id);
        return Jval.newObject()
            .put("ok", true)
            .put("action", action)
            .put("dry_run", dryRun)
            .put("applied", !dryRun)
            .put("selected_count", sel.units.size())
            .put("skipped_count", sel.skipped)
            .put("unit_ids", ids);
    }

    private static String error(String action, String message) {
        Jval out = Jval.newObject()
            .put("ok", false)
            .put("action", action)
            .put("applied", false);
        Plans.putNullable(out, "error", message);
        return Plans.toJson(out);
    }
}
