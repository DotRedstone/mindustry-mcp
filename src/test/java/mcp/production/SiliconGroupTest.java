package mcp.production;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.RegressionSuite;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;

import java.util.ArrayList;
import java.util.Arrays;

import static mindustry.Vars.*;

public final class SiliconGroupTest {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static Tile tile(int orientation, int x, int y) {
        if (orientation >= 4) x = 31 - x;
        return switch (orientation % 4) {
            case 0 -> world.tile(x, y);
            case 1 -> world.tile(31 - y, x);
            case 2 -> world.tile(31 - x, 31 - y);
            default -> world.tile(y, 31 - x);
        };
    }

    private static JsonValue map(int orientation, int offset) {
        RegressionSuite.reset();
        tile(orientation, 27, 16).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var item : content.items()) core.items.set(item, 1000);
        for (int x = 3; x <= 12; x++) {
            for (int y = 3; y <= 11; y++) {
                tile(orientation, x + offset, y).setOverlay(Blocks.oreCoal);
                tile(orientation, x + offset, y + 17 - offset).setFloor(Blocks.sand.asFloor());
            }
        }
        var center = tile(orientation, 14, 16);
        return new JsonReader().parse("{x:" + center.x + ",y:" + center.y + ",radius:14,product:silicon,target_per_sec:6}");
    }

    private static void measure(int orientation, int offset) {
        var args = map(orientation, offset);
        var reader = new JsonReader();
        var result = reader.parse(ProductionPlanner.plan(args));
        check(result.getBoolean("ok") && result.get("factories").size == 4, result.toString());
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0 && player.unit().plans.isEmpty(), "preview");
        check(result.getDouble("estimated_per_sec") == 6 && result.getBoolean("requires_external_power"), "capacity");
        var batch = reader.parse(BuildTools.batchBuild(result));
        check(batch.getBoolean("ok") && batch.getInt("queued") == 0, batch.toString());
        check(reader.parse(ConstructionTask.validate(result)).getBoolean("ok") && player.unit().plans.isEmpty(), "validate");
        int full = 0;
        for (var drill : result.get("drills")) {
            int size = content.block(drill.getString("block")).size;
            int tiles = drill.getInt("ore_tiles");
            check(tiles * 2 >= size * size, "sparse drill");
            if (tiles == size * size) full++;
        }
        check(full >= result.get("drills").size - 2, "too many partial drills");
        for (var plan : result.get("plans")) {
            check(world.tile(plan.getInt("x"), plan.getInt("y")).block() == Blocks.air, "mutated preview");
        }
        ProductionPlannerTest.construct(result);
        var core = player.bestCore();
        var line = new ArrayList<Building>();
        var factories = new ArrayList<GenericCrafterBuild>();
        int exits = 0;
        for (var p : result.get("plans")) {
            var b = world.build(p.getInt("x"), p.getInt("y"));
            line.add(b);
            if (b instanceof GenericCrafterBuild factory) factories.add(factory);
            if (b.block instanceof Conveyor && b.front() == core) exits++;
        }
        check(exits >= 2 && factories.size() == 4, "independent exits");
        int coal = core.items.get(Items.coal), sand = core.items.get(Items.sand), baseline = 0;
        double clock = state.tick;
        float delta = Time.delta, time = Time.time;
        int[] cycles = new int[4];
        float[] progress = new float[4];
        try {
            Time.delta = 1;
            for (int tick = 0; tick < 9000; tick++) {
                if (tick == 1800) baseline = core.items.get(Items.silicon);
                Time.time++;
                state.tick++;
                for (var b : line) {
                    if (b.power != null) b.power.status = 1;
                    b.updateConsumption();
                    b.updateTile();
                }
                for (int i = 0; i < factories.size(); i++) {
                    float next = factories.get(i).progress;
                    if (tick >= 1800 && next < progress[i]) cycles[i]++;
                    progress[i] = next;
                }
            }
            int delivered = core.items.get(Items.silicon) - baseline;
            check(core.items.get(Items.coal) == coal && core.items.get(Items.sand) == sand, "raw material leak");
            check(Arrays.stream(cycles).allMatch(n -> n == 180), Arrays.toString(cycles));
            check(Math.abs(delivered - 720) <= 4, "delivery " + delivered);
            System.out.println("silicon group orientation=" + orientation + " shift=" + offset + " exits=" + exits
                + " cycles=" + Arrays.toString(cycles) + " delivered=" + delivered);
        } finally {
            state.tick = clock;
            Time.delta = delta;
            Time.time = time;
        }
    }

    private static void rollback() {
        var args = map(0, 0);
        // 最后一对沙钻旁的旧带阻止接入，之前的工厂、出货和进料都应撤回。
        world.tile(14, 27).setBlock(Blocks.conveyor, player.team(), 2);
        var old = world.build(14, 27);
        var queued = new BuildPlan(21, 23, 1, Blocks.conveyor);
        player.unit().addBuild(queued);
        var layout = new PlannerLayout(player.bestCore());
        var group = new SiliconGroup(layout, CapacityAnalysis.recipe("silicon"), 14, 16, 14);
        check(!group.place() && group.feeds.isEmpty() && group.factories.isEmpty(), "partial group retained");
        check(layout.plans.isEmpty() && layout.lanes.lines.isEmpty() && !layout.lanes.requiresMerge(), "lane rollback");
        check(!layout.free(queued.tile()), "queue reservation lost");
        for (Tile t : world.tiles) {
            if (t.block() == Blocks.air && t != queued.tile()) check(layout.free(t), "occupied after rollback " + t);
        }
        var reader = new JsonReader();
        var result = reader.parse(ProductionPlanner.plan(args));
        check(!result.getBoolean("ok") && result.get("plans").size == 0
            && result.getString("error").contains("connected "), result.toString());
        check(player.unit().plans.size == 1 && player.unit().plans.first() == queued
            && world.build(14, 27) == old && old.rotation == 2, "old logistics changed");
        args.get("target_per_sec").set(3.0, "3");
        check(reader.parse(ProductionPlanner.plan(args)).getBoolean("ok"), "smaller plan after rollback");
        check(player.unit().plans.size == 1 && player.unit().plans.first() == queued
            && world.build(14, 27) == old && old.rotation == 2, "fallback changed old logistics");
    }

    private static void insufficientOre() {
        map(0, 0);
        // 一格煤的气动钻低于占地一半，即使激光钻能补足产量也跳过。
        world.tile(5, 11).clearOverlay();
        var layout = new PlannerLayout(player.bestCore());
        var group = new SiliconGroup(layout, CapacityAnalysis.recipe("silicon"), 14, 16, 14);
        check(!group.place() && layout.plans.isEmpty() && player.unit().plans.isEmpty(), "sparse booster");
    }

    private static void reservedOutlet() {
        map(0, 0);
        var plan = new BuildPlan(8, 9, 0, Blocks.conveyor);
        player.unit().addBuild(plan);
        var layout = new PlannerLayout(player.bestCore());
        var group = new SiliconGroup(layout, CapacityAnalysis.recipe("silicon"), 14, 16, 14);
        check(!group.place() && layout.plans.isEmpty() && layout.lanes.lines.isEmpty(), "reserved central outlet");
        check(player.unit().plans.size == 1 && player.unit().plans.first() == plan, "queue changed");
    }

    public static void run() {
        for (int n = 0; n < 8; n++) measure(n, n % 3);
        rollback();
        insufficientOre();
        reservedOutlet();
        player.team().cores().clear();
        System.out.println("SiliconGroupTest OK");
    }
}
