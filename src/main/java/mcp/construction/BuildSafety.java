package mcp.construction;

import mcp.logistics.BeltIsolation;
import arc.util.serialization.JsonValue;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.*;

import static mindustry.Vars.player;

/** 按本批计划、当前单位队列、地图的顺序解析最终占地，避免建造顺序影响判定。 */
public final class BuildSafety {
    private BuildSafety() {}

    public static Map<Tile, BuildPlan> reservations(Unit unit) {
        Map<Tile, BuildPlan> result = new HashMap<>();
        if (unit == null) return result;
        for (BuildPlan p : unit.plans) {
            Tile t = p.tile();
            if (t == null) continue;
            if (p.breaking && t.build != null) t = t.build.tile;
            t.getLinkedTilesAs(p.breaking ? t.block() : p.block, part -> result.put(part, p));
        }
        return result;
    }

    public static int rotation(JsonValue args) {
        int rot = args.getInt("rotation", args.getInt("rot", 0));
        return rot >= 0 && rot <= 3 && args.getInt("rot", rot) == rot ? rot : -1;
    }

    private static int belt(Tile t, Map<Tile, BuildPlan> layout) {
        if (t == null) return -1;
        BuildPlan p = layout.get(t);
        if (p != null) return !p.breaking && p.block instanceof Conveyor ? p.rotation : -1;
        return t.build != null && t.team() == player.team() && t.block() instanceof Conveyor ? t.build.rotation : -1;
    }

    public static List<String> check(List<BuildPlan> plans, boolean allowMerge) {
        Map<Tile, BuildPlan> layout = reservations(player.unit());
        Set<Tile> affected = new LinkedHashSet<>();
        List<String> errors = new ArrayList<>();
        for (BuildPlan p : plans) {
            Tile tile = p.tile();
            for (Tile t : tile.getLinkedTilesAs(p.block, new arc.struct.Seq<>())) {
                if (layout.putIfAbsent(t, p) != null) {
                    errors.add("overlaps queued or batch plan at (" + t.x + "," + t.y + ")");
                    break;
                }
            }
            if (p.block instanceof Conveyor) {
                affected.add(tile);
                affected.add(tile.nearby(p.rotation));
            }
        }
        if (!errors.isEmpty()) return errors;
        for (Tile t : affected) {
            int out = belt(t, layout);
            if (out < 0) continue;
            int count = 0;
            for (int dir = 0; dir < 4; dir++) {
                if (belt(t.nearby(dir), layout) != (dir + 2) % 4) continue;
                if (dir == out) errors.add("opposing belts at (" + t.x + "," + t.y + ")");
                else count++;
            }
            if (count > 1 && !allowMerge) {
                errors.add("multiple belt inputs at (" + t.x + "," + t.y + "), set allow_merge for intentional merges");
            }
        }
        if (errors.isEmpty()) {
            String conflict = BeltIsolation.check(plans, layout);
            if (conflict != null) errors.add(conflict);
        }
        return errors;
    }
}
