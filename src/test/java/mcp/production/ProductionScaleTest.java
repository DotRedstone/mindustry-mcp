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
import mindustry.type.Item;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;

import java.util.ArrayList;
import java.util.Arrays;

import static mindustry.Vars.*;

public final class ProductionScaleTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void reset() {
        RegressionSuite.reset();
        world.tile(27, 16).setBlock(Blocks.coreShard, player.team(), 0);
        player.bestCore().storageCapacity = 4000;
        for (var item : content.items()) player.bestCore().items.set(item, 1000);
    }

    private static void measure(String args, Item item, int machines, int beltLimit) {
        JsonReader reader = new JsonReader();
        var result = reader.parse(ProductionPlanner.plan(reader.parse("{x:14,y:16,radius:14," + args + "}")));
        check(player.unit().plans.isEmpty(), "planner queued");
        if (!result.getBoolean("ok")) {
            check(item == Items.silicon && machines == 4 && result.get("plans").size == 0
                && result.getString("error").contains("connected "), result.toString());
            System.out.println(args + " " + result.getString("error"));
            return;
        }
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0, "preview");
        check(result.get("factories").size == machines, "incomplete plan");
        var batch = reader.parse(BuildTools.batchBuild(result));
        check(batch.getBoolean("ok") && batch.getInt("queued") == 0, "batch");
        check(reader.parse(ConstructionTask.validate(result)).getBoolean("ok"), "task");
        check(player.unit().plans.isEmpty(), "preview changed queue");
        for (var p : result.get("plans")) {
            check(world.tile(p.getInt("x"), p.getInt("y")).block() == Blocks.air, "preview or overwrite");
        }
        var line = new ArrayList<Building>();
        int covered = 0, belts = 0, turns = 0, full = 0;
        for (var d : result.get("drills")) {
            int n = d.getInt("ore_tiles");
            covered += n;
            int size = content.block(d.getString("block")).size;
            if (n == size * size) full++;
            if (item == Items.lead) check(n >= 2, "single-tile drill");
        }
        ProductionPlannerTest.construct(result);
        for (var p : result.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            check(tile.block() == content.block(p.getString("block")), "wrong block");
            line.add(tile.build);
            if (tile.block() instanceof Conveyor) {
                belts++;
                Building next = tile.build.front();
                if (next.block instanceof Conveyor && next.rotation != tile.build.rotation) turns++;
            }
        }
        check(belts <= beltLimit, "excessive belt length " + belts);
        if (item == Items.graphite) {
            long exits = line.stream().filter(b -> b.block instanceof Conveyor && b.front() == player.bestCore()).count();
            check(exits == 1 && turns <= 4, "expected one short graphite trunk");
            for (var b : line) {
                if (!(b instanceof GenericCrafterBuild)) continue;
                for (var other : b.proximity) {
                    if (!(other.block instanceof Conveyor)) continue;
                    check(other.front() == b ? other.tileX() < b.tileX() : other.tileX() > b.tileX(),
                        "graphite press input and output sides");
                }
            }
        }
        if (item == Items.lead) {
            check(full == result.getInt("full_drills") && full >= 17, "full drill coverage");
            check(result.getInt("partial_drills") == result.get("drills").size - full && result.getInt("partial_drills") <= 2,
                "too many partial drills");
            check(turns <= 14 && covered == result.getInt("covered_ore_tiles"), "irregular trunk or incorrect ore count");
            for (var lane : result.get("lanes")) {
                check(lane.getDouble("estimated_per_sec") <= result.getDouble("lane_budget_per_sec"), "overbooked");
            }
        }
        var core = player.bestCore();
        // 按 plans 中的落位顺序记录每台机器的生产周期，防止总量掩盖末台断料。
        var factories = line.stream().filter(GenericCrafterBuild.class::isInstance).map(GenericCrafterBuild.class::cast).toList();
        int[] crafts = new int[machines];
        float[] progress = new float[machines];
        int baseline = 0, coal = core.items.get(Items.coal), sand = core.items.get(Items.sand);
        double clock = state.tick;
        float time = Time.time, delta = Time.delta;
        try {
            Time.delta = 1;
            // 仅推进新线，已有两钻保持静止。预热 30 秒后以 120 秒核心净增量计新增交货。
            for (int tick = 0; tick < 9000; tick++) {
                if (tick == 1800) baseline = core.items.get(item);
                Time.time++;
                state.tick++;
                for (var b : line) {
                    if (b.power != null) b.power.status = 1;
                    b.updateConsumption();
                    b.updateTile();
                }
                for (int i = 0; i < factories.size(); i++) {
                    float next = factories.get(i).progress;
                    if (tick >= 1800 && next < progress[i]) crafts[i]++;
                    progress[i] = next;
                }
            }
            int delivered = core.items.get(item) - baseline;
            check(coal == core.items.get(Items.coal) && sand == core.items.get(Items.sand), "raw material leaked to core");
            double goal = machines == 0 ? result.getDouble("estimated_per_sec") : result.getDouble("target_per_sec");
            for (int completed : crafts) check(completed >= goal * 120 / machines - 1, "starved factory " + Arrays.toString(crafts));
            check(delivered >= goal * 120 - Math.max(2, machines), "under-delivery " + delivered);
            System.out.println(args + " drills=" + result.get("drills").size + " full=" + full
                + " turns=" + turns + " covered=" + covered + " belts=" + belts
                + " factories=" + result.get("factories").size + " crafts=" + Arrays.toString(crafts) + " estimated=" + result.getDouble("estimated_per_sec")
                + " delivered=" + delivered + " leak=" + (core.items.get(Items.coal) + core.items.get(Items.sand) - coal - sand));
        } finally {
            state.tick = clock;
            Time.time = time;
            Time.delta = delta;
        }
    }

    private static void field(boolean irregular, boolean old, int minFull, int minCovered, int maxBelts, int maxTurns) {
        reset();
        for (int x = 3; x <= 14; x++) {
            for (int y = 9; y <= 22; y++) {
                boolean ore = irregular ? x + y >= 16 && x + y <= 33 && (x < 9 || y < 15 || y > 17) : y >= 11 && y <= 20;
                if (ore) world.tile(x, y).setOverlay(Blocks.oreLead);
            }
        }
        var existing = new ArrayList<Building>();
        if (old) {
            world.tile(11, 12).setBlock(Blocks.pneumaticDrill, player.team(), 0);
            world.tile(13, 12).setBlock(Blocks.pneumaticDrill, player.team(), 0);
            for (int x = 11; x < 26; x++) world.tile(x, 11).setBlock(Blocks.conveyor, player.team(), 0);
            for (int y = 11; y < 15; y++) world.tile(26, y).setBlock(Blocks.conveyor, player.team(), 1);
            for (var t : world.tiles) if (t.build != null && t == t.build.tile) existing.add(t.build);
        }
        System.out.print("irregular=" + irregular + " old=" + old + " ");
        measure("product:lead,drill:pneumatic-drill", Items.lead, 0, maxBelts);
        int full = 0, covered = 0, turns = 0;
        for (var tile : world.tiles) {
            var b = tile.build;
            if (b == null || tile != b.tile || existing.contains(b)) continue;
            if (b instanceof mindustry.world.blocks.production.Drill.DrillBuild drill) {
                covered += drill.dominantItems;
                if (drill.dominantItems == 4) full++;
            }
            if (b.block instanceof Conveyor && b.front().block instanceof Conveyor && b.rotation != b.front().rotation) turns++;
        }
        check(full >= minFull && covered >= minCovered, "field yield regression");
        check(turns <= maxTurns, "field trunk detour");
        for (var b : existing) {
            check(b.tile.build == b, "old building replaced");
            if (b.block instanceof Conveyor) check(b.rotation == (b.tileX() == 26 ? 1 : 0), "old belt changed");
        }
    }

    private static void sparse() {
        reset();
        var reader = new JsonReader();
        var args = reader.parse("{product:lead,x:12,y:12,radius:5}");
        for (int n = 0; n < 3; n++) {
            world.tile(12 + n % 2, 12 + n / 2).setOverlay(Blocks.oreLead);
            var plan = reader.parse(ProductionPlanner.plan(args));
            check(!plan.getBoolean("ok") && plan.get("plans").size == 0 && plan.has("error"), "low-yield long route");
        }
        check(player.unit().plans.isEmpty() && world.build(12, 12) == null, "failed preview changed world");
        reset();
        var laser = reader.parse("{product:thorium,x:24,y:16,radius:3}");
        for (int n = 0; n < 5; n++) {
            world.tile(23 + n % 3, 15 + n / 3).setOverlay(Blocks.oreThorium);
            var plan = reader.parse(ProductionPlanner.plan(laser));
            if (n < 4) check(!plan.getBoolean("ok"), "less than half a laser footprint");
            else check(plan.getBoolean("ok") && plan.getInt("partial_drills") == 1
                && plan.get("plans").size == 1, "direct partial laser delivery");
        }
    }

    private static void orientations() {
        var reader = new JsonReader();
        for (int direction = 0; direction < 4; direction++) {
            reset();
            int x = direction % 2 == 0 ? (direction == 0 ? 23 : 4) : 14;
            int y = direction % 2 != 0 ? (direction == 1 ? 25 : 4) : 14;
            world.tile(x, y).setBlock(Blocks.container, player.team(), 0);
            for (int i = 10; i < 18; i++) {
                for (int j = 10; j < 18; j++) world.tile(i, j).setOverlay(Blocks.oreLead);
            }
            var args = reader.parse("{product:lead,x:14,y:14,radius:6,to_x:" + x + ",to_y:" + y + "}");
            var plan = reader.parse(ProductionPlanner.plan(args));
            check(plan.getBoolean("ok") && plan.getInt("full_drills") >= 8, "direction " + direction);
            check(reader.parse(BuildTools.batchBuild(plan)).getBoolean("ok") && player.unit().plans.isEmpty(), "preview");
        }
    }

    private static void rollback() {
        reset();
        var layout = new PlannerLayout(player.bestCore());
        var cargo = new PlannerLanes.Cargo(Items.graphite, layout.destination, 2);
        check(layout.connect(new BuildPlan(10, 15, 0, Blocks.graphitePress), cargo), "trunk");
        int mark = layout.plans.size();
        var belt = layout.plans.get(1);
        check(!layout.lanes.accepts(belt, new PlannerLanes.Cargo(Items.coal, layout.destination, 1), 1), "different item");
        check(!layout.lanes.accepts(belt, new PlannerLanes.Cargo(Items.graphite, layout.plans.get(0), 1), 1), "different sink");
        check(!layout.lanes.accepts(belt, cargo, 160), "shared length limit");
        check(layout.connect(new BuildPlan(16, 11, 0, Blocks.graphitePress), cargo), "branch");
        check(layout.lanes.requiresMerge() && !layout.lanes.accepts(belt, cargo, 1), "branch rate missing");
        layout.undo(mark);
        check(!layout.lanes.requiresMerge() && layout.lanes.accepts(belt, cargo, 1)
            && layout.free(world.tile(16, 11)), "rollback failed");
    }

    private static void graphite(int count, boolean narrow) {
        reset();
        for (int x = 3; x <= 12; x++) {
            for (int y = 5; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        // 深水隔开矿区与核心，唯一的过带口必须由多厂共用。
        if (narrow) {
            for (int y = 0; y < 32; y++) if (y != 16) world.tile(23, y).setFloor(Blocks.deepwater.asFloor());
        }
        System.out.print("narrow=" + narrow + " ");
        double rate = CapacityAnalysis.recipe("graphite").outputPerSec() * count;
        measure("product:graphite,target_per_sec:" + rate, Items.graphite, count, count * 10);
    }

    public static void run() {
        sparse();
        orientations();
        rollback();
        // 不规则矿脉、已有两钻、最低满钻数、最低覆盖格数、带长及转弯上限。
        field(false, false, 20, 80, 74, 2);
        field(false, true, 17, 68, 78, 6);
        field(true, false, 21, 88, 72, 2);
        field(true, true, 19, 79, 82, 8);
        for (int count : new int[]{2, 4, 6}) graphite(count, false);
        graphite(6, true);
        for (int count : new int[]{2, 3, 4}) {
            reset();
            for (int x = 3; x <= 12; x++) {
                for (int y = 3; y <= 11; y++) {
                    world.tile(x, y).setOverlay(Blocks.oreCoal);
                    world.tile(x, y + 17).setFloor(Blocks.sand.asFloor());
                }
            }
            measure("product:silicon,target_per_sec:" + (count * 1.5), Items.silicon, count, count == 2 ? 110 : 512);
        }
        player.team().cores().clear();
        System.out.println("ProductionScaleTest OK");
    }
}
