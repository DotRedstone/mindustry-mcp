package mcp.core;

import mindustry.game.Teams.BlockPlan;

import java.util.HashMap;
import java.util.Map;

import static mindustry.Vars.*;

/** [Guards] 共享开局历史残骸幽灵基线，避免审计与抢修误把旧残骸当成新增战损。 */
public final class BaselineGhosts {
    private static final Map<Long, Short> baseline = new HashMap<>();

    private BaselineGhosts() {}

    private static long key(int x, int y) {
        return ((long) y << 16) | x;
    }

    public static void reset() {
        baseline.clear();
    }

    public static void captureIfMatchStart() {
        if (player == null || player.team() == null || state == null || state.wave > 1 || state.enemies != 0) return;
        var teamPlans = player.team().data().plans;
        if (teamPlans == null) return;
        for (BlockPlan bp : teamPlans) {
            if (bp == null || bp.block == null || bp.removed) continue;
            baseline.put(key(bp.x, bp.y), bp.block.id);
        }
    }

    public static void clearAt(int x, int y) {
        if (!baseline.isEmpty()) baseline.remove(key(x, y));
    }

    public static boolean isBaseline(int x, int y) {
        return !baseline.isEmpty() && baseline.containsKey(key(x, y));
    }
}
