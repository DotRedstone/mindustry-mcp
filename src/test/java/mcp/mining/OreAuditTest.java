package mcp.mining;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Block;
import mindustry.world.blocks.production.Drill.DrillBuild;

import java.util.ArrayList;

import static mindustry.Vars.*;

public final class OreAuditTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private static void patch(int x, int y, int w, int h, Block ore) {
        for (int i = x; i < x + w; i++) {
            for (int j = y; j < y + h; j++) world.tile(i, j).setOverlay(ore);
        }
    }

    private static DrillBuild drill(int x, int y) {
        world.tile(x, y).setBlock(Blocks.pneumaticDrill, player.team());
        return (DrillBuild) world.build(x, y);
    }

    private static JsonValue audit(boolean expected, DrillBuild... drills) {
        var warnings = new ArrayList<String>();
        var audit = new OreAudit();
        for (var db : drills) audit.add(db);
        String raw = audit.report(warnings);
        var result = new JsonReader().parse(raw);
        check(result.size == 1 && result.get(0).getBoolean("underdeveloped") == expected, raw);
        check(warnings.size() == (expected ? 1 : 0), warnings.toString());
        if (expected) check(warnings.get(0).contains("plan_production"), warnings.toString());
        return result.get(0);
    }

    public static void run() {
        patch(3, 3, 10, 6, Blocks.oreCoal);
        var a = drill(3, 3);
        var b = drill(6, 3);
        for (int j = 3; j < 9; j++) world.tile(5, j).setBlock(Blocks.conveyor, player.team());
        var plan = new BuildPlan(10, 4, 0, Blocks.pneumaticDrill);
        player.unit().addBuild(plan);
        var r = audit(true, a, b);
        check(r.getInt("drills") == 2 && r.getInt("ore_tiles") == 60 && r.getInt("covered_ore_tiles") == 8
            && r.getInt("free_ore_tiles") == 42 && r.getFloat("coverage_pct") == 13.33f, r.toString());
        check(r.getString("item").equals("coal") && r.getInt("x") == 7 && r.getInt("y") == 5 && r.getInt("radius") >= 5, r.toString());
        check(player.unit().plans.size == 1 && player.unit().plans.first() == plan, "preview changed queue");
        player.unit().plans.clear();
        var c = drill(r.get("candidate").getInt("x"), r.get("candidate").getInt("y"));
        check(c.dominantItem == Items.coal && c.dominantItems >= 2, "invalid expansion sample");

        patch(20, 3, 4, 2, Blocks.oreLead);
        var d = drill(20, 3);
        audit(true, d);
        player.unit().addBuild(new BuildPlan(22, 3, 0, Blocks.pneumaticDrill));
        check(audit(false, d).getInt("free_ore_tiles") == 0, "reserved expansion");
        player.unit().plans.clear();
        var e = drill(22, 3);
        check(audit(false, d, e).getInt("coverage_pct") == 100, "fully covered");

        // 单列铜矿旁边都是铅矿，2×2 同票时原版选择铅。
        patch(3, 15, 6, 6, Blocks.oreLead);
        patch(3, 17, 6, 1, Blocks.oreCopper);
        patch(3, 16, 2, 1, Blocks.oreCopper);
        var f = drill(3, 16);
        check(f.dominantItem == Items.copper && audit(false, f).getInt("free_ore_tiles") == 4, "wrong ore");

        patch(16, 15, 4, 2, Blocks.oreCoal);
        var g = drill(16, 15);
        for (int x = 17; x <= 20; x++) {
            world.tile(x, 14).setBlock(Blocks.copperWall, player.team());
            world.tile(x, 17).setBlock(Blocks.copperWall, player.team());
        }
        for (int y = 15; y <= 16; y++) world.tile(20, y).setBlock(Blocks.copperWall, player.team());
        check(audit(false, g).getInt("free_ore_tiles") == 4, "sealed expansion");

        for (int x = 1; x < 30; x++) for (int y = 23; y < 30; y++) world.tile(x, y).setFloor(Blocks.sand.asFloor());
        var audit = new OreAudit();
        audit.add(drill(9, 26));
        check(audit.report(new ArrayList<>()).equals("[]"), "sand plain");
        patch(28, 29, 4, 3, Blocks.oreLead);
        var edge = drill(30, 30);
        check(audit(true, edge).getInt("free_ore_tiles") == 8, "map edge");
        edge.tile.setAir();
        audit.add(edge);
        check(audit.report(new ArrayList<>()).equals("[]"), "stale drill");
        System.out.println("OreAuditTest OK");
    }
}
