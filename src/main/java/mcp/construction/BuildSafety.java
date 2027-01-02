package mcp.construction;

import mcp.core.Plans;
import mcp.logistics.PlanSafety;
import arc.util.serialization.JsonValue;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Unit;
import mindustry.world.Tile;

import java.util.List;
import java.util.Map;

/** 施工模块门面，委托给 mcp.core.Plans 与 mcp.logistics.PlanSafety。 */
public final class BuildSafety {
    private BuildSafety() {}

    public static Map<Tile, BuildPlan> reservations(Unit unit) {
        return Plans.reservations(unit);
    }

    public static int rotation(JsonValue args) {
        return Plans.rotation(args);
    }

    public static List<String> check(List<BuildPlan> plans, boolean allowMerge) {
        return PlanSafety.check(plans, allowMerge);
    }
}
