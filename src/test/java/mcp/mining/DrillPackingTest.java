package mcp.mining;

import mcp.RegressionSuite;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.Drill.DrillBuild;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

import static mindustry.Vars.*;

/** 固定图验证整排满钻和边角取舍、主矿种、区域覆盖率和预留出口。 */
public final class DrillPackingTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JsonValue pack(String args) {
        var reader = new JsonReader();
        int before = player.unit().plans.size;
        var input = reader.parse("{" + args + "}");
        var result = reader.parse(DrillPacking.pack(input));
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
        int covered = 0, full = 0, ore = 0;
        Drill drill = (Drill) content.block(result.getString("drill"));
        int area = drill.size * drill.size;
        Set<Tile> taken = new HashSet<>();
        for (var p : result.get("plans")) {
            Tile t = world.tile(p.getInt("x"), p.getInt("y"));
            check(content.block(p.getString("block")) == drill, "unexpected belt plan");
            t.getLinkedTilesAs(drill, tile -> check(tile.block() == Blocks.air && taken.add(tile), "overlap"));
        }
        if (result.getBoolean("dry_run")) taken.addAll(BuildSafety.reservations(player.unit()).keySet());
        for (var p : result.get("placements")) {
            int tiles = p.getInt("ore_tiles");
            check(tiles * 2 >= area && tiles > 1, "low yield");
            if (tiles == area) full++;
            ore += tiles;
            if (input.getBoolean("require_exit", true)) {
                check(p.get("exit_tiles").size > 0, "missing exit");
            }
            covered += p.getInt("patch_ore_tiles");
            for (var exit : p.get("exit_tiles")) {
                var t = world.tile(exit.getInt(0), exit.getInt(1));
                check(t != null && t.block() == Blocks.air && !taken.contains(t), "invalid exit");
                check(escape(t, taken), "blocked exit " + t);
            }
        }
        check(full == result.getInt("full_drills") && count - full == result.getInt("partial_drills"), args);
        double efficiency = count == 0 ? 0 : 100d * ore / (count * area);
        check(Math.abs(result.getDouble("efficiency_pct") - efficiency) < 0.006, args);
        check(covered == result.getInt("covered_ore_tiles")
            && covered + result.getInt("uncovered_ore_tiles") == result.getInt("patch_ore_tiles"), args);
        return result;
    }

    // 从报告出口独立搜索，至少能连续走到两格以外。
    private static boolean escape(Tile start, Set<Tile> taken) {
        var queue = new ArrayDeque<Tile>();
        var seen = new HashSet<Tile>();
        queue.add(start);
        while (!queue.isEmpty()) {
            Tile t = queue.remove();
            if (!seen.add(t) || t.block() != Blocks.air || taken.contains(t)
                || !Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) continue;
            if (Math.abs(t.x - start.x) + Math.abs(t.y - start.y) >= 2) return true;
            for (int dir = 0; dir < 4; dir++) if (t.nearby(dir) != null) queue.add(t.nearby(dir));
        }
        return false;
    }

    private static void rectangle(int left, int bottom, int width, int height, Block ore) {
        for (int x = left; x < left + width; x++) {
            for (int y = bottom; y < bottom + height; y++) world.tile(x, y).setOverlay(ore);
        }
    }

    private static void summary(String name, JsonValue layout) {
        System.out.println(name + " full=" + layout.getInt("full_drills") + " partial=" + layout.getInt("partial_drills")
            + " covered=" + layout.getInt("covered_ore_tiles") + "/" + layout.getInt("patch_ore_tiles")
            + " efficiency=" + layout.getDouble("efficiency_pct"));
    }

    private static void patterns() {
        String field = "x:15,y:15,radius:13,max_drills:64";
        for (boolean vertical : new boolean[]{false, true}) {
            RegressionSuite.reset();
            int left = vertical ? 9 : 6, bottom = vertical ? 7 : 10;
            rectangle(left, bottom, vertical ? 9 : 12, vertical ? 12 : 9, Blocks.oreCopper);
            var result = pack(field);
            summary(vertical ? "offset" : "rectangle", result);
            check(result.getInt("full_drills") == 24 && result.getInt("partial_drills") == 0, "paired rows");
            for (var p : result.get("placements")) {
                int x = p.getInt("x") - left, y = p.getInt("y") - bottom;
                int along = vertical ? y : x, across = vertical ? x : y;
                check(along % 2 == 0 && (across % 5 == 0 || across % 5 == 2), "row alignment");
            }
            check(pack("x:15,y:15,radius:35").getInt("full_drills") == 12, "whole map");
            check(pack("x:15,y:15,radius:13,max_drills:0").getBoolean("limit_reached"), "zero budget");
        }

        RegressionSuite.reset();
        rectangle(8, 9, 12, 9, Blocks.oreCopper);
        rectangle(12, 9, 3, 3, Blocks.air);
        rectangle(9, 18, 3, 1, Blocks.oreCopper);
        rectangle(20, 15, 1, 2, Blocks.oreCopper);
        var uneven = pack(field);
        summary("uneven", uneven);
        check(uneven.getInt("full_drills") >= 20 && uneven.getInt("partial_drills") <= 2, "uneven");
        for (int x = 5; x < 26; x++) world.tile(x, 15).setBlock(Blocks.conveyor, player.team(), 0);
        var old = pack(field);
        summary("old belt", old);
        check(old.getInt("full_drills") >= 18 && old.getInt("partial_drills") <= 2, "old belt layout");
        for (int x = 5; x < 26; x++) {
            Tile t = world.tile(x, 15);
            check(t.block() == Blocks.conveyor && t.build.rotation == 0, "changed old line");
        }

        RegressionSuite.reset();
        for (int x = 4; x <= 25; x += 3) {
            for (int y = 4; y <= 25; y += 3) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        var sparse = pack(field);
        summary("scattered", sparse);
        check(sparse.getInt("count") == 0 && sparse.getInt("uncovered_ore_tiles") == 64, "scattered");
        RegressionSuite.reset();
        rectangle(8, 8, 8, 2, Blocks.oreCopper);
        rectangle(16, 8, 1, 2, Blocks.oreCopper);
        rectangle(20, 8, 1, 2, Blocks.oreCopper);
        var edge = pack("x:11,y:8,radius:12");
        summary("shared", edge);
        check(edge.getInt("full_drills") == 4 && edge.getInt("partial_drills") == 1
            && edge.get("placements").get(4).getInt("x") == 16, "shared lane");

        RegressionSuite.reset();
        String large = "x:12,y:12,radius:0,drill:laser-drill";
        rectangle(11, 11, 2, 2, Blocks.oreCopper);
        world.tile(15, 12).setBlock(Blocks.conveyor, player.team(), 0);
        check(pack(large).getInt("count") == 0, "4/9 below half");
        world.tile(13, 12).setOverlay(Blocks.oreCopper);
        check(pack(large).getInt("partial_drills") == 1, "5/9 near belt");
        rectangle(11, 11, 3, 3, Blocks.oreCopper);
        check(pack(large).getInt("full_drills") == 1, "9/9");
        Drill laser = (Drill) Blocks.laserDrill;
        var blocked = laser.blockedItems;
        try {
            laser.blockedItems = arc.struct.Seq.with(Items.copper);
            check(pack(large).getString("stop_reason").equals("unmineable"), "blocked item");
        } finally {
            laser.blockedItems = blocked;
        }
        world.tile(12, 12).setBlock(laser, player.team());
        var built = (DrillBuild) world.tile(12, 12).build;
        check(built.dominantItem == Items.copper && built.dominantItems == 9, "original drill count");
    }

    public static void run() {
        rectangle(12, 10, 2, 2, Blocks.oreCopper);
        var coverage = pack("x:12,y:10,radius:0,auto_build:true,dry_run:true");
        check(coverage.getInt("full_drills") == 1 && coverage.getInt("queued") == 0, "cross-boundary preview");
        check(coverage.getInt("covered_ore_tiles") == 1 && coverage.getFloat("coverage_pct") == 100, coverage.toString());
        var empty = pack("x:20,y:20,radius:0,auto_build:true");
        check(!empty.getBoolean("auto_built") && empty.getInt("queued") == 0, "empty placement");

        world.tile(5, 5).setOverlay(Blocks.oreCopper);
        String isolated = "x:5,y:5,radius:0";
        var one = pack(isolated + ",auto_build:true,dry_run:true");
        check(one.getInt("count") == 0 && one.getString("stop_reason").equals("no_suitable_site"), "single ore");
        check(!pack(isolated + ",auto_build:true,dry_run:1").getBoolean("ok"), "invalid dry_run");
        check(player.unit().plans.isEmpty(), "preview mutated queue");
        world.tile(5, 6).setOverlay(Blocks.oreCopper);
        world.tile(6, 5).setOverlay(Blocks.oreLead);
        world.tile(8, 5).setBlock(Blocks.conveyor, player.team(), 0);
        world.tile(6, 6).setOverlay(Blocks.oreLead);
        check(pack(isolated).getInt("count") == 0, "wrong dominant ore");
        check(pack(isolated + ",item:lead").getInt("count") == 0, "ore outside patch");
        world.tile(6, 5).setOverlay(Blocks.oreCopper);
        world.tile(6, 6).setOverlay(Blocks.air);
        check(pack(isolated).get("placements").get(0).getInt("ore_tiles") == 3, "whole drill rate");
        world.tile(8, 5).setAir();
        world.tile(8, 5).setBlock(Blocks.conveyor, player.team(), 2);
        check(pack(isolated).getInt("count") == 0, "inward belt");
        world.tile(8, 5).setAir();
        check(pack(isolated).getInt("count") == 0, "isolated partial");
        world.tile(6, 6).setOverlay(Blocks.oreCopper);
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

        for (int x = 8; x <= 9; x++) {
            world.tile(x, 4).setBlock(Blocks.copperWall, player.team());
            world.tile(x, 6).setBlock(Blocks.copperWall, player.team());
        }
        world.tile(9, 5).setBlock(Blocks.copperWall, player.team());
        check(pack(isolated).getString("stop_reason").equals("no_suitable_exit"), "dead end");
        world.tile(9, 5).setAir();
        player.unit().addBuild(new BuildPlan(9, 5, 0, Blocks.conveyor));
        check(pack(isolated).getInt("count") == 0, "queued obstruction beyond first exit");
        player.unit().plans.clear();
        check(pack(isolated).getInt("full_drills") == 1, "reopened corridor");

        world.tile(15, 5).setOverlay(Blocks.oreLead);
        world.tile(16, 5).setOverlay(Blocks.oreLead);
        world.tile(19, 5).setOverlay(Blocks.oreLead);
        world.tile(20, 5).setOverlay(Blocks.oreLead);
        world.tile(20, 6).setOverlay(Blocks.oreLead);
        world.tile(15, 3).setBlock(Blocks.conveyor, player.team(), 3);
        world.tile(19, 3).setBlock(Blocks.conveyor, player.team(), 3);
        var boundary = pack("x:17,y:5,radius:2,item:lead,max_drills:1");
        check(boundary.getInt("covered_ore_tiles") == 2, "prefer in-region ore over higher out-of-region yield");
        rectangle(30, 30, 2, 2, Blocks.oreCopper);
        boolean edgeBuild = Build.validPlace(Blocks.mechanicalDrill, player.team(), 30, 30, 0);
        var corner = pack("x:31,y:31,radius:1,require_exit:false");
        check(corner.getInt("patch_ore_tiles") == 4 && corner.getInt("covered_ore_tiles") == (edgeBuild ? 4 : 0),
            "map corner");

        rectangle(13, 13, 8, 8, Blocks.oreCoal);
        world.tile(24, 24).setOverlay(Blocks.oreCoal);
        String patch = "x:17,y:17,radius:8,item:coal,drill:pneumatic-drill";
        var limited = pack(patch + ",max_drills:2");
        check(limited.getBoolean("limit_reached") && limited.getInt("covered_ore_tiles") == 8, "count limit");
        var full = pack(patch + ",max_drills:32");
        summary("coal", full);
        check(!full.getBoolean("limit_reached") && full.getInt("covered_ore_tiles") > 48
            && full.getInt("full_drills") >= 12, "expanded patch");
        boolean edge = false;
        for (var p : full.get("placements")) {
            check(p.get("exit_tiles").size > 0, "lost exit");
            if (p.getInt("x") >= 23 && p.getInt("y") >= 23) edge = true;
        }
        check(!edge, "single tile added after phase packing");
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
        patterns();
        System.out.println("DrillPackingTest OK");
    }
}
