package mcp.mining;

import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Build;
import mindustry.world.Tile;

import java.util.HashSet;
import java.util.Set;

import static mindustry.Vars.*;

/** 固定图验证单格补边、主矿种、区域覆盖率和预留出口。 */
public final class DrillPackingTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JsonValue pack(String args) {
        var reader = new JsonReader();
        int before = player.unit().plans.size;
        var result = reader.parse(DrillPacking.pack(reader.parse("{" + args + "}")));
        check(player.unit().plans.size == before + result.getInt("queued"), args);
        if (!result.getBoolean("ok")) {
            check(result.getInt("queued") == 0, args);
            return result;
        }
        int count = result.getInt("count");
        check(result.get("plans").size == count && result.get("placements").size == count, args);
        if (result.getBoolean("dry_run")) {
            check(result.getInt("queued") == 0 && !result.getBoolean("auto_built"), args);
        }
        int covered = 0;
        Set<Tile> taken = new HashSet<>();
        for (var p : result.get("plans")) {
            Tile t = world.tile(p.getInt("x"), p.getInt("y"));
            t.getLinkedTilesAs(content.block(p.getString("block")), tile -> check(taken.add(tile), "overlap"));
        }
        for (var p : result.get("placements")) {
            covered += p.getInt("patch_ore_tiles");
            for (var exit : p.get("exit_tiles")) {
                var t = world.tile(exit.getInt(0), exit.getInt(1));
                check(t != null && t.block() == Blocks.air && !taken.contains(t), "invalid exit");
            }
        }
        check(covered == result.getInt("covered_ore_tiles")
            && covered + result.getInt("uncovered_ore_tiles") == result.getInt("patch_ore_tiles"), args);
        return result;
    }

    public static void run() {
        for (int x = 12; x <= 13; x++) {
            for (int y = 10; y <= 11; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        var coverage = pack("x:12,y:10,radius:0");
        check(coverage.getInt("covered_ore_tiles") == 1 && coverage.getFloat("coverage_pct") == 100, coverage.toString());
        var empty = pack("x:20,y:20,radius:0,auto_build:true");
        check(!empty.getBoolean("auto_built") && empty.getInt("queued") == 0, "empty placement");

        world.tile(5, 5).setOverlay(Blocks.oreCopper);
        String isolated = "x:5,y:5,radius:0";
        var one = pack(isolated + ",auto_build:true,dry_run:true");
        check(one.getInt("count") == 1 && one.getFloat("coverage_pct") == 100, "single ore");
        check(!pack(isolated + ",auto_build:true,dry_run:1").getBoolean("ok"), "invalid dry_run");
        check(player.unit().plans.isEmpty(), "preview mutated queue");
        world.tile(6, 5).setOverlay(Blocks.oreLead);
        world.tile(6, 6).setOverlay(Blocks.oreLead);
        check(pack(isolated).getInt("count") == 0, "wrong dominant ore");
        check(pack(isolated + ",item:lead").getInt("count") == 0, "ore outside patch");
        world.tile(6, 5).setOverlay(Blocks.oreCopper);
        world.tile(6, 6).setOverlay(Blocks.oreCopper);
        check(pack(isolated).get("placements").get(0).getInt("ore_tiles") == 3, "whole drill rate");
        player.unit().addBuild(new BuildPlan(6, 6, 0, Blocks.conveyor));
        check(pack(isolated).getInt("count") == 0, "queue reservation");
        player.unit().plans.clear();

        for (int x = 4; x <= 7; x++) {
            for (int y = 4; y <= 7; y++) {
                if (x == 4 || y == 4 || x == 7 || y == 7) world.tile(x, y).setBlock(Blocks.copperWall, player.team());
            }
        }
        check(pack(isolated).getInt("count") == 0, "trapped drill");
        check(pack(isolated + ",require_exit:false").getInt("count") == 1, "allow enclosed");
        world.tile(7, 5).setAir();
        player.unit().addBuild(new BuildPlan(7, 5, 0, Blocks.conveyor));
        check(pack(isolated).getInt("count") == 0, "reserved exit");
        player.unit().plans.clear();

        world.tile(15, 5).setOverlay(Blocks.oreLead);
        world.tile(16, 5).setOverlay(Blocks.oreLead);
        world.tile(19, 5).setOverlay(Blocks.oreLead);
        world.tile(20, 5).setOverlay(Blocks.oreLead);
        world.tile(20, 6).setOverlay(Blocks.oreLead);
        var boundary = pack("x:17,y:5,radius:2,item:lead,max_drills:1");
        check(boundary.getInt("covered_ore_tiles") == 2, "prefer in-region ore over higher out-of-region yield");
        world.tile(31, 31).setOverlay(Blocks.oreCopper);
        boolean edgeBuild = Build.validPlace(Blocks.mechanicalDrill, player.team(), 30, 30, 0);
        var corner = pack("x:31,y:31,radius:1,require_exit:false");
        check(corner.getInt("patch_ore_tiles") == 1 && corner.getInt("covered_ore_tiles") == (edgeBuild ? 1 : 0),
            "map corner");

        for (int x = 13; x < 21; x++) {
            for (int y = 13; y < 21; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        world.tile(24, 24).setOverlay(Blocks.oreCoal);
        String patch = "x:17,y:17,radius:8,item:coal,drill:pneumatic-drill";
        var limited = pack(patch + ",max_drills:2");
        check(limited.getBoolean("limit_reached") && limited.getInt("covered_ore_tiles") == 8, "count limit");
        var full = pack(patch + ",max_drills:32");
        check(!full.getBoolean("limit_reached") && full.getInt("covered_ore_tiles") > 48, "expanded patch");
        boolean edge = false;
        for (var p : full.get("placements")) {
            check(p.get("exit_tiles").size > 0, "lost exit");
            if (p.getInt("x") >= 23 && p.getInt("y") >= 23) edge = true;
        }
        check(edge, "single tile omitted after phase packing");
        var reader = new JsonReader();
        boolean infinite = state.rules.infiniteResources;
        try {
            state.rules.infiniteResources = true;
            String batch = BuildTools.batchBuild(full), construction = ConstructionTask.validate(full);
            check(reader.parse(batch).getBoolean("ok"), batch);
            check(reader.parse(construction).getBoolean("ok"), construction);
        } finally {
            state.rules.infiniteResources = infinite;
        }
        check(player.unit().plans.isEmpty(), "preview should leave queue empty");
        check(pack(isolated + ",auto_build:true").getInt("queued") == 1, "explicit queue");
        player.unit().plans.clear();
        System.out.println("DrillPackingTest OK");
    }
}
