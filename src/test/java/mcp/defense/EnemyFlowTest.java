package mcp.defense;

import arc.struct.IntQueue;
import arc.struct.IntSeq;
import mindustry.ai.Pathfinder;
import mindustry.ai.Pathfinder.Flowfield;
import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.world.Tile;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static mindustry.Vars.*;
import static mindustry.ai.Pathfinder.costGround;
import static mindustry.ai.Pathfinder.costNaval;

/** 用 v160.9 完成刷新的流场逐格对照，跳过异步注册和单位避让。 */
public final class EnemyFlowTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Reference extends Flowfield {
        private final List<Tile> goals;

        Reference(int type, List<Tile> goals) throws ReflectiveOperationException {
            team = Team.crux;
            cost = Pathfinder.costTypes.get(type);
            this.goals = goals;
            var setup = Flowfield.class.getDeclaredMethod("setup");
            setup.setAccessible(true);
            setup.invoke(this);
            Arrays.fill(weights, -1);
            updateTargetPositions();
        }

        @Override
        protected void getPositions(IntSeq out) {
            for (var t : goals) out.add(t.array());
        }

        // 模拟 registerPath 的首次播种，避免将测试流场加入原版后台线程。
        void initial() throws ReflectiveOperationException {
            var field = Flowfield.class.getDeclaredField("frontier");
            field.setAccessible(true);
            var queue = (IntQueue)field.get(this);
            for (var t : goals) {
                weights[t.array()] = 0;
                queue.addFirst(t.array());
            }
            propagate();
        }

        void refresh() throws ReflectiveOperationException {
            var targets = Pathfinder.class.getDeclaredMethod("updateTargets", Flowfield.class);
            targets.setAccessible(true);
            targets.invoke(pathfinder, this);
            propagate();
        }

        private void propagate() throws ReflectiveOperationException {
            var update = Pathfinder.class.getDeclaredMethod("updateFrontier", Flowfield.class, long.class);
            update.setAccessible(true);
            update.invoke(pathfinder, this, -1L);
            check(hasCompleteWeights(), "incomplete reference field");
        }
    }

    private static EnemyFlow compare(String map, int cost, Tile... goals) throws ReflectiveOperationException {
        var targets = List.of(goals);
        var reference = new Reference(cost, targets);
        reference.refresh();
        var actual = new EnemyFlow(Team.crux, cost, targets);
        for (Tile tile : world.tiles) {
            int expected = reference.completeWeights[tile.array()];
            int weight = actual.weight(tile);
            Tile next = actual.next(tile), target = pathfinder.getTargetTile(tile, reference, true, 0);
            if (weight != expected || next != target) {
                throw new AssertionError(map + " cost=" + cost + " " + tile + " weight=" + weight
                    + " expected=" + expected + " next=" + next + " expected=" + target);
            }
        }
        return actual;
    }

    private static void verify() throws ReflectiveOperationException {
        var goal = world.tile(24, 24);
        var first = new Reference(costGround, List.of(goal));
        first.initial();
        // 首轮只设置权重，未设置搜索代号，邻居会将空地目标改写为 2。刷新时目标才稳定为 0。
        check(first.completeWeights[goal.array()] == 2, "initial field no longer rewrites the seed");
        first.refresh();
        check(first.completeWeights[goal.array()] == 0, "refreshed seed");
        check(pathfinder.getTargetTile(world.tile(4, 4), first) == world.tile(5, 5), "open diagonal");
        compare("plain", costGround, goal);

        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (Tile t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x == 16 || (t.x == 4 && t.y == 5)) t.setBlock(Blocks.stoneWall);
                if (t.x == 22 && t.y > 4) t.setBlock(Blocks.copperWall, Team.crux, 0);
                if (t.x == 10 && t.y < 28) t.setBlock(Blocks.copperWall, Team.sharded, 0);
            }
        });
        var blocked = compare("corner and isolated half", costGround, world.tile(14, 14));
        check(blocked.next(world.tile(4, 4)) != world.tile(5, 5), "diagonal corner cut");
        check(blocked.weight(world.tile(29, 29)) == -1, "unreachable half");
        compare("multiple targets", costGround, world.tile(14, 14), world.tile(30, 2));

        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (Tile t : tiles) {
                t.setFloor((t.y < 6 || t.y > 24 ? Blocks.stone : t.y <= 8 ? Blocks.water : Blocks.deepwater).asFloor());
                if (t.x == 15 && t.y != 16) t.setBlock(Blocks.stoneWall);
            }
        });
        compare("deep water", costGround, world.tile(28, 28));
        var strait = compare("strait", costNaval, world.tile(28, 18));
        Tile boat = world.tile(2, 9);
        boolean crossed = false;
        for (int i = 0; i < 1024 && strait.weight(boat) > 0; i++) {
            boat = strait.next(boat);
            if (boat == world.tile(15, 16)) crossed = true;
        }
        check(crossed && boat == world.tile(28, 18), "missed the only opening");
        compare("naval land targets", costNaval, world.tile(28, 28), world.tile(3, 2));

        var random = new Random(1609);
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (Tile t : tiles) {
                int r = random.nextInt(10);
                t.setFloor((r < 3 ? Blocks.stone : r < 6 ? Blocks.water : r < 9 ? Blocks.deepwater : Blocks.slag).asFloor());
                if (random.nextInt(6) == 0) t.setBlock(Blocks.stoneWall);
            }
            for (int i : new int[]{2, 27}) {
                tiles.get(i, i).setAir();
                tiles.get(i, i).setFloor(Blocks.water.asFloor());
            }
        });
        for (int type : new int[]{costGround, costNaval}) {
            compare("mixed terrain", type, world.tile(2, 2), world.tile(27, 27));
        }
    }

    public static void run() {
        try {
            verify();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("v160.9 Pathfinder API changed", e);
        }
        System.out.println("EnemyFlowTest OK");
    }
}
