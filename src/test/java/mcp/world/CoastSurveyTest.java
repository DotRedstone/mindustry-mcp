package mcp.world;

import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.world.Block;

import java.util.HashSet;

import static mindustry.Vars.*;

public final class CoastSurveyTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void patch(int x, int y, int width, int height, Block floor) {
        for (int i = x; i < x + width; i++) {
            for (int j = y; j < y + height; j++) world.tile(i, j).setFloor(floor.asFloor());
        }
    }

    public static void run() {
        var reader = new JsonReader();
        world.tile(0, 0).setOverlay(Blocks.oreScrap);
        world.tile(1, 0).setOverlay(Blocks.oreThorium);
        var ores = reader.parse(WorldTools.inspectRegion(reader.parse("{x:0,y:0,radius:1}")));
        check(ores.get("grid").getString(1).equals("?rh") && ores.getString("legend").contains("r=scrap"), ores.toString());
        var dry = new CoastSurvey(16, 16, 40);
        check(dry.water().isEmpty() && dry.shore().isEmpty() && !CoastSurvey.water(null), dry.report());
        var boat = UnitTypes.risso.create(player.team());
        Block[] water = {Blocks.water, Blocks.deepwater, Blocks.taintedWater, Blocks.deepTaintedWater,
            Blocks.sandWater, Blocks.darksandWater, Blocks.darksandTaintedWater};
        for (int i = 0; i < water.length; i++) {
            patch(4 + i, 8, 1, 6, water[i]);
            check(boat.canPass(4 + i, 8) && CoastSurvey.water(world.tile(4 + i, 8)), water[i].name);
        }
        world.tile(6, 10).setBlock(Blocks.copperWall, player.team(), 0);
        check(!boat.canPass(6, 10) && !CoastSurvey.water(world.tile(6, 10)), "submerged wall");
        world.tile(3, 8).setBlock(Blocks.stoneWall);
        world.tile(3, 9).setBlock(Blocks.copperWall, player.team(), 0);
        patch(3, 10, 1, 1, Blocks.tar);
        patch(11, 14, 3, 3, Blocks.water);
        patch(20, 19, 4, 5, Blocks.slag);
        patch(24, 19, 4, 5, Blocks.tar);
        patch(24, 24, 4, 5, Blocks.cryofluid);
        var local = new CoastSurvey(16, 16, 16);
        var stats = reader.parse(local.report());
        check(stats.getInt("ignored_water_tiles") == 9 && stats.getInt("water_bodies") == 1, local.report());
        check(!stats.getBoolean("sampled") && local.water().size() == 41, local.report());
        check(local.shore().size() == 24 && local.shore().contains(world.tile(3, 9)), local.report());
        check(!local.shore().contains(world.tile(3, 8)) && !local.shore().contains(world.tile(3, 10)), "shore exclusions");
        check(!local.shore().contains(world.tile(3, 7)) && !local.shore().contains(world.tile(14, 15)), "puddle or diagonal");

        world.tile(3, 8).setAir();
        world.tile(3, 9).setAir();
        world.tile(6, 10).setAir();
        patch(0, 0, 32, 32, Blocks.stone);
        patch(0, 0, 32, 10, Blocks.deepwater);
        patch(1, 11, 4, 4, Blocks.taintedWater);
        patch(0, 16, 32, 16, Blocks.water);
        var full = new CoastSurvey(16, 16, 40);
        stats = reader.parse(full.report());
        check(stats.getBoolean("sampled") && stats.getInt("water_tiles") == 848 && stats.getInt("water_bodies") == 3,
            full.report());
        check(full.water().size() == 512 && new HashSet<>(full.water()).size() == 512, full.report());
        check(full.shore().size() == 72 && new HashSet<>(full.shore()).size() == 72, full.report());
        check(full.water().stream().filter(t -> t.y < 10).count() == 193, "south");
        check(full.water().stream().filter(t -> t.y >= 16).count() == 309, "north");
        check(full.water().stream().anyMatch(t -> t.y == 31 && t.x >= 24), "far shore");
        check(full.water().equals(new CoastSurvey(16, 16, 40).water()), "unstable sample");
        var corner = new CoastSurvey(0, 0, 6);
        check(corner.water().size() == 49 && corner.shore().isEmpty(), corner.report());
        check(corner.water().stream().allMatch(t -> t.x <= 6 && t.y <= 6), "bounds");
        check(player.unit().plans.isEmpty(), "survey modified builder queue");
        System.out.println("CoastSurveyTest OK");
    }
}
