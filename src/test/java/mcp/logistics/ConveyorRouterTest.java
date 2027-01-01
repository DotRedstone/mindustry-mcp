package mcp.logistics;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Block;

import static mcp.RegressionSuite.reset;
import static mindustry.Vars.*;

/** 在原版放置规则下验证寻路、取料口、交叉器与队列隔离。 */
public final class ConveyorRouterTest {
    private static void put(int x, int y, Block block, int rot) {
        world.tile(x, y).setBlock(block, player.team(), rot);
    }

    private static JsonValue route(int x, int y, boolean preview, boolean junctions) {
        int before = player.unit().plans.size;
        var args = new JsonReader().parse("{from_x:8,from_y:10,to_x:" + x + ",to_y:" + y
            + ",dry_run:" + preview + ",allow_junctions:" + junctions + "}");
        String raw = ConveyorRouter.route(args);
        JsonValue result = new JsonReader().parse(raw);
        int queued = result.getInt("queued");
        check(player.unit().plans.size == before + queued, raw);
        if (preview || !result.getBoolean("ok")) check(queued == 0, raw);
        return result;
    }

    private static JsonValue preview() {
        var r = route(16, 10, true, true);
        check(r.getBoolean("ok"), r.toString());
        return r.get("plans");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static boolean contains(JsonValue plans, int x, int y) {
        for (JsonValue p : plans) if (p.getInt("x") == x && p.getInt("y") == y) return true;
        return false;
    }

    public static void run() {
        check(preview().size == 9, "straight");
        put(12, 9, Blocks.conveyor, 1);
        check(!contains(preview(), 12, 10), "side input");
        put(12, 9, Blocks.conveyor, 0);
        check(preview().size == 9, "parallel lanes");
        put(12, 9, Blocks.router, 0);
        check(!contains(preview(), 12, 10), "router");
        put(12, 9, Blocks.underflowGate, 0);
        check(!contains(preview(), 12, 10), "gate");
        reset();
        put(8, 9, Blocks.conveyor, 1);
        put(7, 10, Blocks.conveyor, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "mixed pickup");
        reset();
        put(8, 10, Blocks.titaniumConveyor, 1);
        var path = preview();
        check(!contains(path, 8, 10) && contains(path, 8, 11), "preserve existing start");
        reset();
        put(16, 10, Blocks.graphitePress, 0);
        var edge = route(17, 11, true, true);
        check(edge.getBoolean("ok") && edge.getInt("length") == 8, "multiblock destination");
        reset();
        put(17, 10, Blocks.conveyor, 0);
        var end = preview();
        check(end.get(end.size - 1).getInt("rotation") != 0, "unintended output");
        reset();
        player.unit().addBuild(new BuildPlan(12, 9, 1, Blocks.conveyor));
        player.unit().addBuild(new BuildPlan(14, 9, 0, Blocks.mechanicalDrill));
        var detour = route(18, 10, true, true).get("plans");
        check(!contains(detour, 12, 10) && !contains(detour, 15, 10) && !contains(detour, 15, 11), "queued inputs");
        check(!route(15, 10, false, true).getBoolean("ok"), "reserved endpoint");
        reset();
        for (int y = 0; y < 32; y++) put(12, y, y >= 9 && y <= 11 ? Blocks.conveyor : Blocks.copperWall, 1);
        check(!route(16, 10, false, false).getBoolean("ok"), "junctions disabled");
        var crossing = route(16, 10, true, true);
        check(crossing.getBoolean("ok") && crossing.getInt("junctions") == 1, crossing.toString());
        put(12, 9, Blocks.conveyor, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "corner");
        put(12, 9, Blocks.conveyor, 1);
        var built = route(16, 10, false, true);
        check(built.getInt("queued") == 9 && player.unit().plans.first().block == Blocks.junction, "junction first");
        check(!route(16, 10, false, true).getBoolean("ok"), "overlapping queue");
        reset();
        put(9, 10, Blocks.conveyor, 2);
        check(!route(9, 10, false, true).getBoolean("ok"), "direct feedback");
        put(10, 10, Blocks.conveyor, 2);
        check(!route(10, 10, false, true).getBoolean("ok"), "indirect feedback");
        reset();
        put(16, 10, Blocks.copperWall, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "wall destination");
        put(16, 10, Blocks.junction, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "junction without output");
        System.out.println("ConveyorRouterTest OK");
    }
}
