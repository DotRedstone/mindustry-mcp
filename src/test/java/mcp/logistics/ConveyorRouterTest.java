package mcp.logistics;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill.DrillBuild;

import java.util.ArrayList;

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

        // 1. 直接从钻头起线回核，验证不覆盖原钻且能持续送达。
        reset();
        var reader = new JsonReader();
        for (int dx = 8; dx <= 9; dx++) for (int dy = 10; dy <= 11; dy++) world.tile(dx, dy).setOverlay(Blocks.oreCopper);
        world.tile(18, 10).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        core.items.set(Items.copper, 0);
        put(8, 10, Blocks.mechanicalDrill, 0);
        var drill = (DrillBuild) world.build(8, 10);
        var fromDrill = reader.parse(ConveyorRouter.route(reader.parse("{from_x:8,from_y:10,to_x:18,to_y:10,dry_run:false}")));
        check(fromDrill.getBoolean("ok") && fromDrill.getInt("queued") > 0 && !contains(fromDrill.get("plans"), 8, 10), fromDrill.toString());
        var builtList = new ArrayList<Building>();
        builtList.add(drill);
        for (JsonValue p : fromDrill.get("plans")) {
            put(p.getInt("x"), p.getInt("y"), content.block(p.getString("block")), p.getInt("rotation"));
            builtList.add(world.build(p.getInt("x"), p.getInt("y")));
        }
        check(world.build(8, 10) == drill, "drill overwritten");
        float oldDelta = Time.delta;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 1200; tick++) {
                Time.time += 1f;
                for (Building b : builtList) {
                    b.updateConsumption();
                    b.updateTile();
                }
            }
        } finally {
            Time.delta = oldDelta;
        }
        check(core.items.get(Items.copper) > 0, "drill route did not deliver copper");

        // 2. 复现 R2 铜矿断头带被两排同矿钻头夹住，延伸至核心。
        reset();
        for (int x = 10; x <= 17; x++) for (int y = 8; y <= 12; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        world.tile(4, 10).setBlock(Blocks.coreShard, player.team(), 0);
        for (int x = 12; x <= 16; x++) put(x, 10, Blocks.conveyor, 2);
        put(11, 11, Blocks.mechanicalDrill, 0);
        put(13, 11, Blocks.mechanicalDrill, 0);
        put(11, 8, Blocks.mechanicalDrill, 0);
        put(13, 8, Blocks.mechanicalDrill, 0);
        world.build(12, 10).items.add(Items.copper, 1);
        var deadEnd = reader.parse(ConveyorRouter.route(reader.parse("{from_x:12,from_y:10,to_x:4,to_y:10,dry_run:true}")));
        check(deadEnd.getBoolean("ok") && deadEnd.get("plans").size > 0, "dead-end copper belt blocked by drills: " + deadEnd);

        // 3. 空格起点同时贴两台同矿铅钻通过；混矿起点拒绝；铜带紧贴煤钻必须绕开。
        reset();
        for (int x = 7; x <= 11; x++) for (int y = 8; y <= 12; y++) world.tile(x, y).setOverlay(Blocks.oreLead);
        put(8, 11, Blocks.mechanicalDrill, 0);
        put(8, 8, Blocks.mechanicalDrill, 0);
        var sameOre = reader.parse(ConveyorRouter.route(reader.parse("{from_x:8,from_y:10,to_x:16,to_y:10,dry_run:true}")));
        check(sameOre.getBoolean("ok"), "empty start touching two lead drills: " + sameOre);

        reset();
        for (int x = 8; x <= 9; x++) for (int y = 11; y <= 12; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        for (int x = 8; x <= 9; x++) for (int y = 8; y <= 9; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        put(8, 11, Blocks.mechanicalDrill, 0);
        put(8, 8, Blocks.mechanicalDrill, 0);
        var mixedOre = reader.parse(ConveyorRouter.route(reader.parse("{from_x:8,from_y:10,to_x:16,to_y:10,dry_run:true}")));
        check(!mixedOre.getBoolean("ok"), "empty start touching copper and coal drills must fail: " + mixedOre);

        reset();
        for (int x = 7; x <= 8; x++) for (int y = 10; y <= 11; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        for (int x = 12; x <= 13; x++) for (int y = 11; y <= 12; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        put(7, 10, Blocks.mechanicalDrill, 0);
        put(12, 11, Blocks.mechanicalDrill, 0);
        for (int y = 0; y < 32; y++) if (y != 10 && y != 11 && y != 12) put(12, y, Blocks.copperWall, 0);
        var copperPastCoal = reader.parse(ConveyorRouter.route(reader.parse("{from_x:7,from_y:10,to_x:18,to_y:10,dry_run:true}")));
        check(!copperPastCoal.getBoolean("ok"), "copper belt passing coal drill must fail: " + copperPastCoal);

        // 4. allow_merge 默认拒绝多带汇入，显式开启后允许同矿汇入。
        reset();
        for (int x = 7; x <= 8; x++) for (int y = 14; y <= 15; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        for (int x = 11; x <= 12; x++) for (int y = 10; y <= 11; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        put(7, 14, Blocks.mechanicalDrill, 0);
        put(11, 10, Blocks.mechanicalDrill, 0);
        for (int x = 9; x <= 18; x++) put(x, 14, Blocks.conveyor, 0);
        world.build(14, 14).items.add(Items.copper, 1);
        var noMerge = reader.parse(ConveyorRouter.route(reader.parse("{from_x:11,from_y:10,to_x:14,to_y:14,allow_merge:false,dry_run:true}")));
        check(!noMerge.getBoolean("ok"), "expected merge rejected: " + noMerge);
        var yesMerge = reader.parse(ConveyorRouter.route(reader.parse("{from_x:11,from_y:10,to_x:14,to_y:14,allow_merge:true,dry_run:true}")));
        check(yesMerge.getBoolean("ok"), "expected same-ore merge allowed: " + yesMerge);
        System.out.println("ConveyorRouterTest OK");
    }
}
