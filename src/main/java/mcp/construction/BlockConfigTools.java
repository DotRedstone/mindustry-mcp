package mcp.construction;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.ai.UnitCommand;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.logic.LogicBlock.LogicBuild;
import mindustry.world.blocks.logic.SwitchBlock.SwitchBuild;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.power.PowerNode.PowerNodeBuild;
import mindustry.world.blocks.units.UnitFactory;
import mindustry.world.blocks.units.UnitFactory.UnitFactoryBuild;

import java.util.Locale;
import java.util.Set;

import static mindustry.Vars.*;

/** [Config] 统一配置已建成的友方建筑，封装原版 Call.tileConfig。 */
public final class BlockConfigTools {
    private BlockConfigTools() {}

    private static final Set<String> FIELDS = Set.of(
        "action", "x", "y", "item", "liquid", "unit", "command",
        "target_x", "target_y", "enabled", "logic_template", "dry_run"
    );

    public static String configure(JsonValue args) {
        String action = "inspect";
        try {
            Args.checkFields(args, FIELDS);
            action = Args.optString(args, "action", "inspect").trim().toLowerCase(Locale.ROOT);
            boolean dryRun = Args.optBool(args, "dry_run", false);
            if (!GameGuards.activeTeam()) return error(action, "requires an active team");
            int x = Args.reqInt(args, "x");
            int y = Args.reqInt(args, "y");
            Tile tile = world.tile(x, y);
            if (tile == null) return error(action, "coordinates out of bounds");
            Building b = tile.build;
            if (b == null || b instanceof ConstructBuild) return error(action, "no completed building at tile");
            if (b.team != player.team()) return error(action, "building belongs to another team");
            if (!GameGuards.visible(b.tile)) return error(action, "building is not visible");
            if (!b.interactable(player.team())) return error(action, "building is not interactable");
            if (!"inspect".equals(action) && !dryRun && state.gameOver) {
                return error(action, "match is already over");
            }
            return switch (action) {
                case "inspect" -> Plans.toJson(inspect(b));
                case "set_item" -> setItem(b, args, dryRun);
                case "set_liquid" -> setLiquid(b, args, dryRun);
                case "set_unit" -> setUnit(b, args, dryRun);
                case "set_unit_command" -> setUnitCommand(b, args, dryRun);
                case "power_link" -> powerLink(b, args, true, dryRun);
                case "power_unlink" -> powerLink(b, args, false, dryRun);
                case "bridge_link" -> bridgeLink(b, args, dryRun);
                case "set_switch" -> setSwitch(b, args, dryRun);
                case "set_logic_template" -> setLogicTemplate(b, args, dryRun);
                case "clear" -> clear(b, dryRun);
                default -> error(action, "unsupported action: " + action);
            };
        } catch (IllegalArgumentException e) {
            return error(action, e.getMessage());
        }
    }

    private static Jval base(Building b, String action, boolean dryRun, boolean applied) {
        return Jval.newObject()
            .put("ok", true)
            .put("action", action)
            .put("dry_run", dryRun)
            .put("applied", applied)
            .put("x", b.tileX())
            .put("y", b.tileY())
            .put("block", b.block.name)
            .put("configurable", b.block.configurable)
            .put("enabled", b.enabled);
    }

    private static Jval inspect(Building b) {
        Jval out = base(b, "inspect", true, false);
        Object cfg = b.config();
        if (cfg instanceof Item item) out.put("config_item", item.name);
        else if (cfg instanceof Liquid liquid) out.put("config_liquid", liquid.name);

        if (b instanceof UnitFactoryBuild ufb && b.block instanceof UnitFactory uf) {
            String unitName = ufb.currentPlan >= 0 && ufb.currentPlan < uf.plans.size
                ? uf.plans.get(ufb.currentPlan).unit.name : null;
            Plans.putNullable(out, "config_unit", unitName);
            Jval units = Jval.newArray();
            for (var p : uf.plans) units.add(p.unit.name);
            out.put("available_units", units);
            Plans.putNullable(out, "unit_command", ufb.command == null ? null : ufb.command.name);
        } else if (b instanceof PowerNodeBuild && b.block instanceof PowerNode node) {
            Jval links = Jval.newArray();
            for (int i = 0; i < b.power.links.size; i++) {
                int pos = b.power.links.get(i);
                links.add(Jval.newArray().add(Point2.x(pos)).add(Point2.y(pos)));
            }
            out.put("power_links", links)
                .put("links", b.power.links.size)
                .put("max_links", node.maxNodes)
                .put("range_tiles", node.laserRange);
        } else if (b instanceof ItemBridgeBuild ibb) {
            if (ibb.link == -1) out.put("bridge_to", Jval.NULL);
            else out.put("bridge_to", Jval.newArray().add(Point2.x(ibb.link)).add(Point2.y(ibb.link)));
        } else if (b instanceof SwitchBuild) {
            out.put("switch_enabled", b.enabled);
        } else if (b instanceof LogicBuild lb) {
            out.put("logic_instructions", lb.executor.instructions.length)
                .put("ipt", lb.ipt);
        }
        return out;
    }

    private static String setItem(Building b, JsonValue args, boolean dryRun) {
        if (!b.block.configurable || !b.block.configurations.containsKey(Item.class)) {
            return error("set_item", b.block.name + " does not support item configuration");
        }
        String name = Args.reqString(args, "item").trim();
        if (name.isEmpty()) return error("set_item", "item must not be empty");
        Item selected = content.items().find(i -> i.name.equalsIgnoreCase(name));
        if (selected == null) return error("set_item", "unknown item: " + name);
        if (!selected.unlockedNow() || !selected.isOnPlanet(state.getPlanet()) || selected.isHidden()) {
            return error("set_item", "item unavailable: " + selected.name);
        }
        if (!dryRun) b.configure(selected);
        return Plans.toJson(base(b, "set_item", dryRun, !dryRun).put("config_item", selected.name));
    }

    private static String setLiquid(Building b, JsonValue args, boolean dryRun) {
        if (!b.block.configurable || !b.block.configurations.containsKey(Liquid.class)) {
            return error("set_liquid", b.block.name + " does not support liquid configuration");
        }
        String name = Args.reqString(args, "liquid").trim();
        if (name.isEmpty()) return error("set_liquid", "liquid must not be empty");
        Liquid selected = content.liquids().find(l -> l.name.equalsIgnoreCase(name));
        if (selected == null) return error("set_liquid", "unknown liquid: " + name);
        if (selected.isHidden()) return error("set_liquid", "liquid unavailable: " + selected.name);
        if (!dryRun) b.configure(selected);
        return Plans.toJson(base(b, "set_liquid", dryRun, !dryRun).put("config_liquid", selected.name));
    }

    private static String setUnit(Building b, JsonValue args, boolean dryRun) {
        if (!(b instanceof UnitFactoryBuild) || !(b.block instanceof UnitFactory uf)) {
            return error("set_unit", b.block.name + " is not a unit factory");
        }
        String needle = Args.reqString(args, "unit").trim();
        if (needle.isEmpty()) return error("set_unit", "unit must not be empty");
        for (int i = 0; i < uf.plans.size; i++) {
            var unit = uf.plans.get(i).unit;
            if (unit.name.equalsIgnoreCase(needle)) {
                if (state.rules.isBanned(unit)) return error("set_unit", "unit is banned: " + unit.name);
                if (!dryRun) b.configure(Integer.valueOf(i));
                return Plans.toJson(base(b, "set_unit", dryRun, !dryRun).put("config_unit", unit.name));
            }
        }
        return error("set_unit", "unsupported unit " + needle + " for " + uf.name);
    }

    private static String setUnitCommand(Building b, JsonValue args, boolean dryRun) {
        if (!(b instanceof UnitFactoryBuild ufb) || !(b.block instanceof UnitFactory uf)) {
            return error("set_unit_command", b.block.name + " is not a unit factory");
        }
        String needle = Args.reqString(args, "command").trim();
        if (needle.isEmpty()) return error("set_unit_command", "command must not be empty");
        UnitCommand cmd = content.unitCommands().find(c -> c.name.equalsIgnoreCase(needle));
        if (cmd == null) return error("set_unit_command", "unknown unit command: " + needle);
        if (ufb.currentPlan >= 0 && ufb.currentPlan < uf.plans.size) {
            var unit = uf.plans.get(ufb.currentPlan).unit;
            if (!unit.commands.contains(cmd)) {
                return error("set_unit_command", "command " + cmd.name + " unsupported by " + unit.name);
            }
        }
        if (!dryRun) b.configure(cmd);
        return Plans.toJson(base(b, "set_unit_command", dryRun, !dryRun).put("unit_command", cmd.name));
    }

    private static String powerLink(Building b, JsonValue args, boolean connect, boolean dryRun) {
        String action = connect ? "power_link" : "power_unlink";
        if (!(b instanceof PowerNodeBuild) || !(b.block instanceof PowerNode node)) {
            return error(action, b.block.name + " is not a power node");
        }
        int tx = Args.reqInt(args, "target_x");
        int ty = Args.reqInt(args, "target_y");
        Tile targetTile = world.tile(tx, ty);
        if (targetTile == null) return error(action, "target coordinates out of bounds");
        Building dst = targetTile.build;
        if (dst == null || dst instanceof ConstructBuild) return error(action, "no completed building at target");
        if (dst.team != player.team()) return error(action, "target belongs to another team");
        if (!GameGuards.visible(dst.tile)) return error(action, "target is not visible");
        if (dst == b) return error(action, "cannot link power node to itself");
        if (dst.power == null || !dst.block.hasPower || !dst.block.connectedPower) {
            return error(action, "target does not support power connections");
        }

        boolean linked = b.power.links.contains(dst.pos());
        if (connect == linked) {
            return Plans.toJson(base(b, action, dryRun, false)
                .put("changed", false)
                .put("linked", linked)
                .put("target_x", dst.tileX())
                .put("target_y", dst.tileY()));
        }
        if (connect) {
            if (b.power.links.size >= node.maxNodes) {
                return error(action, "source power node reached max_links (" + node.maxNodes + ")");
            }
            if (dst.block instanceof PowerNode dstNode && dst.power.links.size >= dstNode.maxNodes) {
                return error(action, "target power node reached max_links (" + dstNode.maxNodes + ")");
            }
            if (PowerNode.insulated(b, dst)) {
                return error(action, "power link blocked by insulated block");
            }
            if (!node.linkValid(b, dst, true)) {
                return error(action, "power link out of range or invalid");
            }
        }
        if (!dryRun) b.configure(dst.pos());
        boolean after = dryRun ? connect : b.power.links.contains(dst.pos());
        return Plans.toJson(base(b, action, dryRun, !dryRun)
            .put("changed", !dryRun)
            .put("linked", after)
            .put("target_x", dst.tileX())
            .put("target_y", dst.tileY()));
    }

    private static String bridgeLink(Building b, JsonValue args, boolean dryRun) {
        if (!(b instanceof ItemBridgeBuild src) || !(b.block instanceof ItemBridge bridge)) {
            return error("bridge_link", b.block.name + " is not an item or liquid bridge");
        }
        int tx = Args.reqInt(args, "target_x");
        int ty = Args.reqInt(args, "target_y");
        Tile targetTile = world.tile(tx, ty);
        if (targetTile == null) return error("bridge_link", "target coordinates out of bounds");
        Building dst = targetTile.build;
        if (!(dst instanceof ItemBridgeBuild dstBridge) || dst.block != b.block) {
            return error("bridge_link", "target must be a matching " + b.block.name);
        }
        if (dst.team != player.team()) return error("bridge_link", "target belongs to another team");
        if (!GameGuards.visible(dst.tile)) return error("bridge_link", "target is not visible");
        if (dst == b) return error("bridge_link", "cannot link bridge to itself");
        if (!bridge.positionsValid(b.tileX(), b.tileY(), dst.tileX(), dst.tileY())) {
            return error("bridge_link", "target must be aligned within range " + bridge.range);
        }
        if (dstBridge.link == src.pos()) {
            return error("bridge_link", "cannot link two bridges to each other");
        }
        if (!dryRun) b.configure(dst.pos());
        return Plans.toJson(base(b, "bridge_link", dryRun, !dryRun)
            .put("bridge_to", Jval.newArray().add(dst.tileX()).add(dst.tileY())));
    }

    private static String setSwitch(Building b, JsonValue args, boolean dryRun) {
        if (!(b instanceof SwitchBuild)) return error("set_switch", b.block.name + " is not a switch");
        if (!args.has("enabled")) return error("set_switch", "expected boolean enabled");
        boolean enabled = Args.optBool(args, "enabled", true);
        if (!dryRun) b.configure(enabled);
        return Plans.toJson(base(b, "set_switch", dryRun, !dryRun).put("switch_enabled", enabled));
    }

    private static String setLogicTemplate(Building b, JsonValue args, boolean dryRun) {
        if (!(b instanceof LogicBuild) || !LogicTemplateConfig.isAllowedProcessor(b.block)) {
            return error("set_logic_template", b.block.name + " is not a supported logic processor");
        }
        if (!args.has("logic_template")) {
            return error("set_logic_template", "logic_template object is required");
        }
        var compiled = LogicTemplateConfig.compile(args.get("logic_template"), b.block, b.tileX(), b.tileY());
        if (!dryRun) b.configure(compiled.configBytes());
        return Plans.toJson(base(b, "set_logic_template", dryRun, !dryRun)
            .put("template", compiled.template())
            .put("flag", compiled.flag())
            .put("instruction_count", compiled.instructionCount())
            .put("config_logic", compiled.descriptor()));
    }

    private static String clear(Building b, boolean dryRun) {
        if (!b.block.configurable) return error("clear", b.block.name + " is not configurable");
        if (!dryRun) {
            if (b instanceof ItemBridgeBuild) b.configure(-1);
            else if (b instanceof PowerNodeBuild) b.configure(new Point2[0]);
            else b.configure(null);
        }
        return Plans.toJson(base(b, "clear", dryRun, !dryRun));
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
