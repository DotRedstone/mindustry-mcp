package mcp.defense;

import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.gen.PathTile;
import mindustry.world.blocks.defense.Door.DoorBuild;

import static mindustry.Vars.*;

public final class PathSnapshotTest {
    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static int at(int x, int y) {
        return PathSnapshot.pack(world.tile(x, y));
    }

    // 原版 packTile 会写入邻格索引，仅在随即重置的固定地图上作对照。
    private static void compareAll() {
        for (var t : world.tiles) {
            int actual = PathSnapshot.pack(t);
            int expected = pathfinder.packTile(t);
            if (actual != expected) throw new AssertionError(t + ": expected " + expected + ", got " + actual);
        }
    }

    public static void run() {
        boolean capture = state.rules.coreCapture;
        var core = world.tile(26, 24);
        try {
            state.rules.coreCapture = false;
            for (int x = 0; x <= 7; x++) {
                for (int y = 0; y <= 7; y++) world.tile(x, y).setFloor(Blocks.deepwater.asFloor());
            }
            world.tile(4, 4).setFloor(Blocks.water.asFloor());
            world.tile(12, 4).setFloor(Blocks.water.asFloor());
            world.tile(15, 4).setFloor(Blocks.slag.asFloor());
            world.tile(17, 4).setFloor(Blocks.space.asFloor());
            world.tile(20, 4).setBlock(Blocks.stoneWall);
            world.tile(20, 4).data = 3;
            check(PathTile.allDeep(at(0, 0)) && !PathTile.allDeep(at(3, 3)), "edge and diagonal");
            check(!PathTile.nearLiquid(at(12, 5)) && PathTile.nearLiquid(at(8, 7)), "shallow vs deep");
            check(!PathTile.nearDeep(at(8, 8)) && PathTile.nearGround(at(7, 7)), "orthogonal only");
            check(PathTile.legSolid(at(20, 4)) && PathTile.nearLegSolid(at(21, 4)), "leg obstruction");

            world.tile(5, 12).setBlock(Blocks.blastDoor, Team.crux);
            check(PathTile.teamPassable(at(5, 12)) && !PathTile.nearSolid(at(4, 12)), "team door");
            world.tile(6, 5).setBlock(Blocks.door, Team.crux);
            var door = (DoorBuild)world.build(6, 5);
            check(PathTile.liquid(at(6, 5)) && PathTile.solid(at(6, 5)), "closed door on water");
            world.tile(11, 12).setBlock(Blocks.copperWall, Team.derelict);
            var wall = world.build(11, 12);
            wall.health = 119.5f;
            world.tile(16, 12).setBlock(Blocks.surgeWallLarge, Team.crux);
            world.build(16, 12).health = 4000;
            world.tile(21, 12).setBlock(Blocks.conveyor, player.team());
            core.setBlock(Blocks.coreShard, Team.green);
            check(PathTile.health(at(11, 12)) == 2 && PathTile.team(at(11, 12)) == 0, "derelict wall");
            check(PathTile.health(at(17, 13)) == 80 && PathTile.nearSolid(at(18, 13)), "large wall");
            check(PathTile.health(at(21, 12)) == 0 && PathTile.health(at(26, 24)) == 0, "belt and core");
            compareAll();

            state.rules.coreCapture = true;
            door.open = true;
            wall.health = 40;
            check(!PathTile.solid(at(6, 5)) && PathTile.health(at(6, 5)) == 0, "opened door");
            check(PathTile.team(at(11, 12)) == 255 && PathTile.health(at(11, 12)) == 1, "live health and capture");
            check(PathTile.team(at(20, 4)) == 0, "natural wall is not derelict");
            compareAll();
        } finally {
            state.rules.coreCapture = capture;
            core.setAir();
        }
        System.out.println("PathSnapshotTest OK");
    }
}
