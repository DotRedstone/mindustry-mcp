package mcp.construction;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import mcp.core.Args;
import mcp.core.Plans;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.units.UnitFactory;

import java.util.Collection;
import java.util.Map;

import static mindustry.Vars.*;

/** 先把单项配置写入尚未入队的计划，再按完整布局校验桥的接收端。 */
public final class BuildConfig {
    private final Map<Tile, BuildPlan> layout;

    BuildConfig(Collection<BuildPlan> plans) {
        if (plans.stream().noneMatch(p -> p.config instanceof Point2)) {
            layout = Map.of();
            return;
        }
        layout = Plans.reservations(player.unit());
        for (BuildPlan plan : plans) {
            plan.tile().getLinkedTilesAs(plan.block, tile -> layout.put(tile, plan));
        }
    }

    public static boolean integer(JsonValue value) {
        return Args.isInt(value);
    }

    static String applyItem(BuildPlan plan, Item selected) {
        if (!plan.block.configurations.containsKey(Item.class)) return plan.block.name + " does not support config_item";
        if (selected == null) return "unknown config_item";
        // 与原版 ItemSelection 的可选物品范围一致。
        if (!selected.unlockedNow() || !selected.isOnPlanet(state.getPlanet()) || selected.isHidden()) {
            return "config_item unavailable: " + selected.name;
        }
        plan.config = selected;
        return null;
    }

    static String applyBridge(BuildPlan plan, int x, int y) {
        if (!(plan.block instanceof ItemBridge bridge)) return plan.block.name + " does not support bridge_to";
        if (world.tile(x, y) == null) return "bridge_to outside map";
        if (x == plan.x && y == plan.y) return "bridge_to cannot link to itself";
        if (!bridge.positionsValid(plan.x, plan.y, x, y)) {
            return "bridge_to must be in the same row or column within range " + bridge.range;
        }
        plan.config = new Point2(x - plan.x, y - plan.y);
        return null;
    }

    static String applyUnit(BuildPlan plan, String unitName) {
        if (!(plan.block instanceof UnitFactory factory)) return plan.block.name + " does not support config_unit";
        if (unitName == null || unitName.isBlank()) return "config_unit must be a non-empty unit name";
        String needle = unitName.trim();
        for (int i = 0; i < factory.plans.size; i++) {
            var unit = factory.plans.get(i).unit;
            if (unit.name.equalsIgnoreCase(needle)) {
                if (state.rules.isBanned(unit)) return "config_unit banned: " + unit.name;
                plan.config = Integer.valueOf(i);
                return null;
            }
        }
        return "unsupported unit " + needle + " for " + factory.name;
    }

    static String apply(BuildPlan plan, JsonValue args) {
        JsonValue target = args.get("bridge_to");
        JsonValue item = args.get("config_item");
        JsonValue unit = args.get("config_unit");
        JsonValue logic = args.get("config_logic");
        int count = (target != null ? 1 : 0) + (item != null ? 1 : 0) + (unit != null ? 1 : 0) + (logic != null ? 1 : 0);
        if (count > 1) return "bridge_to, config_item, config_unit and config_logic are mutually exclusive";
        if (item != null) {
            if (!plan.block.configurations.containsKey(Item.class)) return plan.block.name + " does not support config_item";
            if (!item.isString() || item.asString().isBlank()) return "config_item must be a non-empty item name";
            String name = item.asString().trim();
            Item selected = content.items().find(i -> i.name.equalsIgnoreCase(name));
            return applyItem(plan, selected);
        }
        if (unit != null) {
            if (!(plan.block instanceof UnitFactory)) return plan.block.name + " does not support config_unit";
            if (!unit.isString() || unit.asString().isBlank()) return "config_unit must be a non-empty unit name";
            return applyUnit(plan, unit.asString());
        }
        if (logic != null) {
            try {
                plan.config = LogicTemplateConfig.compile(logic, plan.block, plan.x, plan.y).configBytes();
                return null;
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }
        if (target != null) {
            if (!(plan.block instanceof ItemBridge)) return plan.block.name + " does not support bridge_to";
            if (!target.isArray() || target.size != 2 || !Args.isInt(target.get(0)) || !Args.isInt(target.get(1))) {
                return "bridge_to must be an array of two integer coordinates";
            }
            return applyBridge(plan, target.getInt(0), target.getInt(1));
        }
        return null;
    }

    String linkError(BuildPlan plan) {
        if (!(plan.config instanceof Point2 offset)) return null;
        Tile target = world.tile(plan.x + offset.x, plan.y + offset.y);
        BuildPlan receiver = layout.get(target);
        // 原版 linkValid 读取当前地图，发送端尚未建成时无法据此判定阵营或同批接收端。
        boolean reverse = false;
        if (receiver != null) {
            if (receiver.breaking || receiver.block != plan.block) return "bridge_to requires a matching bridge plan";
            reverse = receiver.config instanceof Point2 back && back.x == -offset.x && back.y == -offset.y
                || receiver.config instanceof Integer pos && pos == plan.tile().pos();
        }
        // 旧队列可能尚未清理，不能让计划掩盖已建成的敌方桥或已失效的落点。
        if (target.block() == plan.block && target.build instanceof ItemBridgeBuild bridge) {
            if (target.team() != player.team()) return "bridge_to must target a friendly bridge";
            reverse |= bridge.link == plan.tile().pos();
        } else if (receiver == null || !receiver.placeable(player.team())) {
            return "bridge_to requires an existing or planned " + plan.block.name;
        }
        return reverse ? "bridge_to cannot link two bridges to each other" : null;
    }
}
