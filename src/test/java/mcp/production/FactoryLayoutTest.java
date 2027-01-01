package mcp.production;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.RegressionSuite;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;

import java.util.ArrayList;

import static mindustry.Vars.*;

/** 指定产量的选址回归。固定地图只推进本次计划，逐台检查生产周期。 */
public final class FactoryLayoutTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void reset() {
        RegressionSuite.reset();
        world.tile(27, 16).setBlock(Blocks.coreShard, player.team(), 0);
        player.bestCore().storageCapacity = 4000;
        for (var item : content.items()) player.bestCore().items.set(item, 1000);
    }

    private static JsonValue plan(String area, Item product, double rate) {
        var reader = new JsonReader();
        var args = reader.parse("{" + area + ",product:" + product.name + ",target_per_sec:" + rate + "}");
        var result = reader.parse(ProductionPlanner.plan(args));
        check(result.getBoolean("dry_run") && player.unit().plans.isEmpty(), "preview changed queue");
        return result;
    }

    private static void sparse() {
        reset();
        var area = "x:15,y:16,radius:14";
        world.tile(23, 16).setOverlay(Blocks.oreCopper);
        check(!plan(area, Items.copper, 0.05).getBoolean("ok"), "one-tile drill");
        world.tile(23, 17).setOverlay(Blocks.oreCopper);
        var nearby = plan(area, Items.copper, 0.1);
        check(nearby.getBoolean("ok") && nearby.get("drills").get(0).getInt("ore_tiles") == 2, "nearby pair");
        for (int i = 6; i <= 9; i++) {
            for (int j = 14; j <= 17; j++) world.tile(i, j).setOverlay(Blocks.oreCopper);
        }
        var full = plan(area, Items.copper, 0.1).get("drills").get(0);
        check(full.getInt("ore_tiles") == 4 && full.getString("block").equals("mechanical-drill"), "full low tier");
        player.bestCore().items.set(Items.titanium, 0);
        var stocked = plan(area, Items.copper, 0.7);
        check(stocked.getBoolean("ok"), stocked.toString());
        for (var d : stocked.get("drills")) check(!d.getString("block").equals("laser-drill"), "missing titanium");

        reset();
        for (int i = 0; i < 3; i++) world.tile(5 + i % 2, 16 + i / 2).setOverlay(Blocks.oreLead);
        check(!plan(area, Items.lead, 0.1).getBoolean("ok"), "long route for sparse ore");
    }

    private static void terrain() {
        reset();
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        var edge = plan("x:1,y:1,radius:4", Items.graphite, 0.5);
        check(edge.getBoolean("ok"), edge.toString());
        for (var group : new String[]{"factories", "drills"}) {
            for (var p : edge.get(group)) {
                var b = content.block(p.getString("block"));
                int left = p.getInt("x") + b.sizeOffset, bottom = p.getInt("y") + b.sizeOffset;
                check(left >= 0 && bottom >= 0 && left + b.size <= 6 && bottom + b.size <= 6, "outside selection");
            }
        }

        reset();
        for (int x = 0; x <= 24; x++) {
            for (int y = 0; y < 32; y++) world.tile(x, y).setFloor(Blocks.sand.asFloor());
        }
        for (int x = 4; x <= 10; x++) {
            for (int y = 12; y <= 18; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        var sand = plan("x:12,y:16,radius:12", Items.silicon, 1.5);
        check(sand.getBoolean("ok"), sand.toString());
        var factory = sand.get("factories").get(0);
        check(factory.getInt("x") >= 13, "buried coal");
        for (var d : sand.get("drills")) check(gap(factory, d) >= 2, "crowded on sand");
    }

    private static int gap(JsonValue factory, JsonValue drill) {
        var block = content.block(drill.getString("block"));
        int dx = drill.getInt("x") + block.sizeOffset - factory.getInt("x");
        int dy = drill.getInt("y") + block.sizeOffset - factory.getInt("y");
        int size = content.block(factory.getString("block")).size;
        return Math.max(Math.max(-dx - block.size, dx - size), Math.max(-dy - block.size, dy - size));
    }

    private static void measure(Item product, int count, int cycles, int aligned) {
        var result = plan("x:14,y:16,radius:14", product, cycles * count / 120d);
        check(result.getBoolean("ok") && result.get("factories").size == count, result.toString());
        int column = result.get("factories").get(0).getInt("x"), same = 0, clearance = Integer.MAX_VALUE;
        for (var f : result.get("factories")) {
            if (f.getInt("x") == column) same++;
            check(f.getInt("x") >= 15 && f.getInt("x") < 26, "factory outside delivery side");
            for (var d : result.get("drills")) {
                int size = content.block(d.getString("block")).size;
                check(d.getInt("ore_tiles") == size * size, "partial drill on dense patch");
                clearance = Math.min(clearance, gap(f, d));
            }
        }
        check(same >= aligned && clearance >= 2, "crowded or scattered factories");
        var line = new ArrayList<Building>();
        var machines = new ArrayList<GenericCrafterBuild>();
        for (var p : result.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(content.block(p.getString("block")), player.team(), p.getInt("rotation"));
            line.add(tile.build);
            if (tile.build instanceof GenericCrafterBuild b) machines.add(b);
        }
        var core = player.bestCore();
        int coal = core.items.get(Items.coal), sand = core.items.get(Items.sand), baseline = 0;
        int[] crafts = new int[count];
        float time = Time.time, delta = Time.delta;
        double clock = state.tick;
        try {
            Time.delta = 1;
            for (int tick = 0; tick < 9000; tick++) {
                if (tick == 1800) baseline = core.items.get(product);
                Time.time++;
                state.tick++;
                for (var b : line) {
                    if (b.power != null) b.power.status = 1;
                    float before = b instanceof GenericCrafterBuild m ? m.progress : 0;
                    b.updateConsumption();
                    b.updateTile();
                    if (tick >= 1800 && b instanceof GenericCrafterBuild m && m.progress < before) crafts[machines.indexOf(m)]++;
                }
            }
            int delivered = core.items.get(product) - baseline;
            for (int n : crafts) check(n >= cycles - 1, "starved machine");
            check(delivered >= count * (cycles - 1), "under-delivery");
            check(core.items.get(Items.coal) == coal && core.items.get(Items.sand) == sand, "ore leak");
            System.out.println(product + " aligned=" + same + "/" + count + " gap=" + clearance
                + " last=" + crafts[count - 1] + " delivered=" + delivered);
        } finally {
            Time.time = time;
            Time.delta = delta;
            state.tick = clock;
        }
    }

    /** 依赖同物料、同目标的产线合流。 */
    public static void parallelSilicon() {
        reset();
        for (int x = 3; x <= 12; x++) {
            for (int y = 3; y <= 11; y++) {
                world.tile(x, y).setOverlay(Blocks.oreCoal);
                world.tile(x, y + 17).setFloor(Blocks.sand.asFloor());
            }
        }
        measure(Items.silicon, 3, 180, 2);
        player.team().cores().clear();
    }

    public static void run() {
        sparse();
        terrain();
        reset();
        for (int x = 3; x <= 12; x++) {
            for (int y = 5; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        measure(Items.graphite, 6, 80, 6);
        player.team().cores().clear();
        System.out.println("FactoryLayoutTest OK");
    }
}
