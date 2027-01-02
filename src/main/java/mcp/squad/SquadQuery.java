package mcp.squad;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.ai.UnitStance;
import mindustry.ai.types.CommandAI;
import mindustry.ai.types.LogicAI;
import mindustry.entities.Units;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.units.Reconstructor.ReconstructorBuild;
import mindustry.world.blocks.units.UnitFactory.UnitFactoryBuild;

import java.util.*;

import static mindustry.Vars.*;

/** [Squad] 只读查询本队单位、指挥状态、处理器接管标记及兵厂/重构厂产线。 */
public final class SquadQuery {
    private SquadQuery() {}

    private static final Set<String> FIELDS = Set.of(
        "unit_type", "x", "y", "radius", "limit", "include_factories"
    );

    private static final class TypeAgg {
        final String type;
        int total, commandable, playerControlled, logicControlled, damaged;
        double hpPctSum;

        TypeAgg(String type) { this.type = type; }

        Jval toJval() {
            return Jval.newObject()
                .put("type", type)
                .put("total", total)
                .put("commandable", commandable)
                .put("player_controlled", playerControlled)
                .put("logic_controlled", logicControlled)
                .put("damaged", damaged)
                .put("avg_hp_pct", total == 0 ? 0 : Math.round(hpPctSum / total));
        }
    }

    public static String listUnits(JsonValue args) {
        try {
            if (args != null) Args.checkFields(args, FIELDS);
            if (!GameGuards.activeTeam()) return error("requires an active team");
            String typeFilter = args != null && args.has("unit_type")
                ? Args.reqString(args, "unit_type").trim().toLowerCase(Locale.ROOT) : "";
            Tile centerTile = args == null ? null : Args.optTilePair(args, "");
            int radius = Args.optInt(args, "radius", 256, 1, 256);
            int limit = Args.optInt(args, "limit", 40, 1, 100);
            boolean includeFactories = Args.optBool(args, "include_factories", true);

            float refX = centerTile != null ? centerTile.worldx()
                : GameGuards.activeCore() != null ? GameGuards.activeCore().x
                : player.unit() != null ? player.unit().x : 0f;
            float refY = centerTile != null ? centerTile.worldy()
                : GameGuards.activeCore() != null ? GameGuards.activeCore().y
                : player.unit() != null ? player.unit().y : 0f;
            float maxDist2 = (float) radius * tilesize * radius * tilesize;

            Map<String, TypeAgg> aggMap = new TreeMap<>();
            List<Unit> matched = new ArrayList<>();
            int totalUnits = 0;

            for (Unit u : Groups.unit) {
                if (u == null || !u.isValid() || u.dead() || u.team != player.team()) continue;
                totalUnits++;
                boolean logicControlled = u.controller() instanceof LogicAI;
                double pct = u.maxHealth > 0 ? 100.0 * u.health / u.maxHealth : 0.0;
                TypeAgg agg = aggMap.computeIfAbsent(u.type.name, TypeAgg::new);
                agg.total++;
                if (u.isCommandable() && u.command() != null) agg.commandable++;
                if (u.isPlayer()) agg.playerControlled++;
                if (logicControlled) agg.logicControlled++;
                if (u.health + 0.01f < u.maxHealth) agg.damaged++;
                agg.hpPctSum += pct;

                if (!typeFilter.isEmpty() && !u.type.name.equalsIgnoreCase(typeFilter)) continue;
                if (centerTile != null && u.dst2(refX, refY) > maxDist2) continue;
                matched.add(u);
            }

            matched.sort(Comparator.comparingDouble(u -> u.dst2(refX, refY)));
            boolean truncated = matched.size() > limit;
            Jval unitArr = Jval.newArray();
            for (int i = 0; i < Math.min(limit, matched.size()); i++) {
                unitArr.add(describeUnit(matched.get(i)));
            }

            Jval byType = Jval.newArray();
            for (TypeAgg agg : aggMap.values()) byType.add(agg.toJval());

            Jval factories = Jval.newArray();
            if (includeFactories) {
                var data = state.teams.getOrNull(player.team());
                if (data != null) {
                    for (Building b : data.buildings) {
                        if (b == null || !b.isValid() || b.team != player.team()
                            || world.build(b.pos()) != b
                            || b instanceof ConstructBuild || !GameGuards.visible(b.tile)) continue;
                        if (b instanceof UnitFactoryBuild ufb) {
                            factories.add(describeFactory(ufb,
                                ufb.unit() == null ? null : ufb.unit().name,
                                ufb.fraction(),
                                ufb.command == null ? null : ufb.command.name));
                        } else if (b instanceof ReconstructorBuild rb) {
                            factories.add(describeFactory(rb,
                                rb.unit() == null ? null : rb.unit().name,
                                rb.fraction(),
                                rb.command == null ? null : rb.command.name));
                        }
                    }
                }
            }

            return Plans.toJson(Jval.newObject()
                .put("ok", true)
                .put("total_units", totalUnits)
                .put("unit_cap", Units.getCap(player.team()))
                .put("truncated", truncated)
                .put("by_type", byType)
                .put("units", unitArr)
                .put("factories", factories));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    private static Jval describeUnit(Unit u) {
        CommandAI cmd = u.isCommandable() ? u.command() : null;
        int hpPct = u.maxHealth > 0 ? (int) Math.round(100.0 * u.health / u.maxHealth) : 0;
        Jval out = Jval.newObject()
            .put("id", u.id)
            .put("type", u.type.name)
            .put("tile_x", u.tileX())
            .put("tile_y", u.tileY())
            .put("hp", Math.round(u.health * 10.0) / 10.0)
            .put("max_hp", Math.round(u.maxHealth * 10.0) / 10.0)
            .put("hp_pct", hpPct)
            .put("commandable", cmd != null)
            .put("is_player", u.isPlayer())
            .put("logic_controlled", u.controller() instanceof LogicAI)
            .put("flag", u.flag);
        String cmdName = cmd != null && cmd.currentCommand() != null ? cmd.currentCommand().name : null;
        Plans.putNullable(out, "command", cmdName);
        Jval stances = Jval.newArray();
        if (cmd != null) {
            for (UnitStance s : content.unitStances()) {
                if (cmd.hasStance(s)) stances.add(s.name);
            }
        }
        out.put("stances", stances);
        if (cmd != null && cmd.targetPos != null) {
            out.put("target_pos", Jval.newArray()
                .add(Math.round(cmd.targetPos.x / tilesize))
                .add(Math.round(cmd.targetPos.y / tilesize)));
        } else {
            out.put("target_pos", Jval.NULL);
        }
        return out;
    }

    private static Jval describeFactory(Building b, String unitName, float fraction, String cmdName) {
        Jval out = Jval.newObject()
            .put("x", b.tileX())
            .put("y", b.tileY())
            .put("block", b.block.name);
        Plans.putNullable(out, "unit", unitName);
        out.put("progress_pct", Math.round(fraction * 100f));
        Plans.putNullable(out, "command", cmdName);
        var pos = b.getCommandPosition();
        if (pos == null) {
            out.put("rally", Jval.NULL);
        } else {
            out.put("rally", Jval.newArray()
                .add(Math.round(pos.x / tilesize))
                .add(Math.round(pos.y / tilesize)));
        }
        return out;
    }

    private static String error(String message) {
        return Plans.toJson(Plans.putNullable(Jval.newObject().put("ok", false), "error", message));
    }
}
