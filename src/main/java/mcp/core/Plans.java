package mcp.core;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.units.UnitFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static mindustry.Vars.player;
import static mindustry.Vars.state;
import static mindustry.Vars.world;

/** [Plans] BuildPlan 占地、朝向解析与 Jval 序列化辅助工具。 */
public final class Plans {
    private static volatile Consumer<Map<Tile, BuildPlan>> extraReservations;

    private Plans() {}

    public static void registerExtraReservations(Consumer<Map<Tile, BuildPlan>> provider) {
        extraReservations = provider;
    }

    public static boolean isFreeDerelictRepair(BuildPlan plan) {
        if (plan == null || plan.breaking || plan.block == null || !plan.block.allowDerelictRepair
            || state == null || state.rules == null || !state.rules.derelictRepair
            || world == null || player == null || player.team() == Team.derelict) return false;
        Tile t = world.tile(plan.x, plan.y);
        return t != null && t.build != null && t.team() == Team.derelict
            && t.build.tile == t && t.block() == plan.block;
    }

    public static Map<Tile, BuildPlan> reservations(Unit unit) {
        Map<Tile, BuildPlan> result = new HashMap<>();
        if (unit == null) return result;
        for (BuildPlan p : unit.plans) {
            Tile t = p.tile();
            if (t == null) continue;
            if (p.breaking && t.build != null) t = t.build.tile;
            t.getLinkedTilesAs(p.breaking ? t.block() : p.block, part -> result.put(part, p));
        }
        Consumer<Map<Tile, BuildPlan>> extra = extraReservations;
        if (extra != null && unit == player.unit()) extra.accept(result);
        return result;
    }

    public static int rotation(JsonValue args) {
        int rot = args.getInt("rotation", args.getInt("rot", 0));
        return rot >= 0 && rot <= 3 && args.getInt("rot", rot) == rot ? rot : -1;
    }

    public static Jval toJval(BuildPlan plan) {
        Jval obj = Jval.newObject()
            .put("x", plan.x)
            .put("y", plan.y)
            .put("block", plan.block.name)
            .put("rotation", plan.rotation);
        if (plan.config instanceof Item item) {
            obj.put("config_item", item.name);
        } else if (plan.config instanceof Point2 offset) {
            obj.put("bridge_to", Jval.newArray().add(plan.x + offset.x).add(plan.y + offset.y));
        } else if (plan.config instanceof Integer idx && plan.block instanceof UnitFactory factory
            && idx >= 0 && idx < factory.plans.size) {
            obj.put("config_unit", factory.plans.get(idx).unit.name);
        }
        return obj;
    }

    public static Jval xy(Tile tile) {
        return Jval.newObject().put("x", tile.x).put("y", tile.y);
    }

    // Jval.put(String, String) 传入 null 会抛 NPE，可空字符串须显式写入 Jval.NULL。
    public static Jval putNullable(Jval obj, String key, String value) {
        return value == null ? obj.put(key, Jval.NULL) : obj.put(key, value);
    }

    public static String toJson(Jval value) {
        return value.toString(Jval.Jformat.plain);
    }

    public static String errorJson(String message) {
        return toJson(putNullable(Jval.newObject().put("ok", false), "error", message));
    }
}
