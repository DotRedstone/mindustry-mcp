package mcp.production;

import arc.math.geom.Geometry;
import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.RegressionSuite;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.BufferItem;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor.ConveyorBuild;
import mindustry.world.blocks.distribution.Junction.JunctionBuild;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static mindustry.Vars.*;

public final class FactoryArrayTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void reset() {
        RegressionSuite.reset();
        world.tile(3, 3).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 1000);
    }

    private static JsonValue plan(String args) {
        var queue = player.unit().plans;
        int size = queue.size;
        var reader = new JsonReader();
        var result = reader.parse(FactoryArray.plan(reader.parse("{" + args + "}")));
        check(result.getInt("queued") == 0 && result.getBoolean("dry_run") && !result.getBoolean("executable")
            && queue.size == size, "preview");
        check(result.getBoolean("ok") == result.getBoolean("batch_ready"), "batch readiness");
        if (result.getBoolean("ok")) {
            var check = reader.parse(ConstructionTask.validate(result));
            check(check.getBoolean("ok") && queue.size == size, check.toString());
            check(reader.parse(ConstructionTask.execute(result)).getInt("queued") == 0 && queue.size == size, "forwarded dry run");
        }
        return result;
    }

    private static Tile tile(JsonValue p) {
        return world.tile(p.getInt("x"), p.getInt("y"));
    }

    private record Feed(Building source, Building belt, Item item) {}

    private final List<Feed> feeds = new ArrayList<>();
    private final List<Building> line = new ArrayList<>();
    private final List<GenericCrafterBuild> factories = new ArrayList<>();
    private final Building sink;
    private final Item product;
    private final int rotation;
    private final Tile origin;

    private FactoryArrayTest(JsonValue result) {
        check(result.getBoolean("ok"), result.getString("error", ""));
        rotation = result.getInt("rotation");
        product = content.item(result.getString("product"));
        var belt = content.block(result.getString("belt"));
        var row = result.get("groups").get(0);
        origin = tile(row.get("inputs").get(0));
        for (var p : row.get("inputs")) {
            check(p.getDouble("required_per_sec") < p.getDouble("belt_per_sec") && p.getInt("rotation") == rotation, "port budget");
            Tile extension = tile(p.get("extension"));
            Tile source = extension.nearby((rotation + 2) % 4);
            source.setBlock(belt, player.team(), rotation);
            extension.setBlock(belt, player.team(), rotation);
            feeds.add(new Feed(source.build, extension.build, content.item(p.getString("item"))));
            line.add(extension.build);
        }
        for (var p : result.get("plans")) {
            Tile t = tile(p);
            t.setBlock(content.block(p.getString("block")), player.team(), p.getInt("rotation"));
            line.add(t.build);
        }
        for (var f : row.get("factories")) factories.add((GenericCrafterBuild)tile(f).build);
        Tile out = tile(row.get("output").get("extension"));
        out.setBlock(belt, player.team(), rotation);
        line.add(out.build);
        Tile storage = out.nearby(rotation).nearby(rotation);
        storage.setBlock(Blocks.vault, player.team(), 0);
        sink = storage.build;
    }

    private void checkLanes(Building b) {
        int dx = Geometry.d4x(rotation), dy = Geometry.d4y(rotation);
        int u = (b.tileX() - origin.x) * dx + (b.tileY() - origin.y) * dy;
        int v = (b.tileY() - origin.y) * dx - (b.tileX() - origin.x) * dy;
        if (b instanceof ConveyorBuild c) {
            Item expected = v < feeds.size() ? feeds.get(v).item : v == feeds.size()
                ? feeds.get((u % 2) * (feeds.size() - 1)).item : product;
            check(c.items.total() == c.items.get(expected), "mixed belt");
        } else if (b instanceof JunctionBuild j) {
            for (int d = 0; d < 4; d++) {
                Item expected = d == rotation ? feeds.get(v).item
                    : d == (rotation + 1) % 4 && v == 1 ? feeds.get(0).item : null;
                for (int i = 0; i < j.buffer.indexes[d]; i++) {
                    check(content.item(BufferItem.item(j.buffer.buffers[d][i])) == expected, "wrong junction lane");
                }
            }
        }
    }

    // 用原版接收判定向外接直带供料。进度回绕一次才算一个完整生产周期。
    private int[] advance(int seconds, Item cut) {
        return advance(seconds, cut, 1);
    }

    private int[] advance(int seconds, Item cut, int sandInterval) {
        int[] cycles = new int[factories.size()];
        float[] before = new float[cycles.length];
        for (int tick = 0; tick < seconds * 60; tick++) {
            Time.time++;
            for (var f : feeds) {
                if (f.item == Items.sand && tick % sandInterval != 0) continue;
                if (f.item != cut && f.belt.acceptItem(f.source, f.item)) f.belt.handleItem(f.source, f.item);
            }
            for (int i = 0; i < before.length; i++) before[i] = factories.get(i).progress;
            for (var b : line) {
                if (b.power != null) b.power.status = 1;
                b.updateConsumption();
                b.updateTile();
                checkLanes(b);
            }
            for (int i = 0; i < before.length; i++) if (factories.get(i).progress < before[i]) cycles[i]++;
            check(sink.items.total() == sink.items.get(product), "raw material in vault");
        }
        return cycles;
    }

    private void sustained(String label) {
        sink.items.clear();
        advance(60, null);
        sink.items.clear();
        int[] cycles = advance(60, null);
        double expected = CapacityAnalysis.recipe(product.name).outputPerSec() * 60;
        int delivered = sink.items.total();
        String report = label + " cycles=" + Arrays.toString(cycles) + " delivered=" + delivered;
        for (int n : cycles) check(Math.abs(n - expected) <= 1, report);
        check(Math.abs(delivered - expected * cycles.length) <= cycles.length, report);
        System.out.println(report);
    }

    private void recover() {
        if (product == Items.silicon && factories.size() == 3) {
            // 限制为每秒最多 6 沙，排除缓存短时补足后，末台应先于首台缺料。
            sink.items.clear();
            advance(60, null, 10);
            sink.items.clear();
            int[] cycles = advance(60, null, 10);
            check(cycles[0] > cycles[2] && sink.items.total() <= 183, "expected tail starvation");
            System.out.println("limited sand cycles=" + Arrays.toString(cycles) + " delivered=" + sink.items.total());
            sustained("restored full sand");
        }
        for (var f : feeds) {
            sink.items.clear();
            advance(60, f.item);
            int baseline = sink.items.total();
            for (int n : advance(10, f.item)) check(n == 0, "production despite cut");
            check(sink.items.total() == baseline, "unexpected delivery during cut");
            sustained("restored " + f.item.name);
        }
        sink.items.set(product, sink.getMaximumAccepted(product));
        advance(60, null);
        for (int n : advance(10, null)) check(n == 0, "production despite blocked output");
        for (var f : factories) check(f.items.get(product) == f.getMaximumAccepted(product), "not backed up");
        sustained("unblocked " + product.name);
    }

    private static void measure(String product, int count, String belt, int rotation) {
        reset();
        int x = rotation == 2 || rotation == 1 ? 24 : 7;
        int y = rotation == 3 || rotation == 2 ? 24 : 7;
        var p = plan("x:" + x + ",y:" + y + ",rotation:" + rotation + ",product:" + product + ",count:" + count + ",belt:" + belt);
        var rig = new FactoryArrayTest(p);
        check(p.getInt("max_per_group") == count && p.get("groups").size == 1, "group size");
        String name = product + " " + belt + " " + rotation;
        rig.sustained(name);
        Collections.reverse(rig.line);
        rig.sustained(name + " reverse");
        rig.recover();
    }

    private static void rejected(String args) {
        var result = plan(args);
        check(!result.getBoolean("ok") && result.get("plans").size == 0 && result.has("error"), args);
    }

    private static void safety() {
        reset();
        String base = "x:8,y:8,product:silicon,count:3";
        String titanium = base + ",belt:titanium-conveyor";
        for (String extra : List.of(",rotation:4", ",rotation:1.5", ",belt:router", ",count:1", ",dry_run:1")) {
            rejected(base + extra);
        }
        rejected("x:8,y:8,product:copper,count:1");
        rejected("x:0,y:8,product:silicon,count:1");
        rejected("x:8,y:8,product:silicon,count:0");
        rejected("x:8,y:8,product:silicon,count:33");
        rejected("x:8,y:8,product:silicon,count:1.5");
        rejected("x:8,y:8,product:silicon");
        var split = plan(base + ",dry_run:false");
        check(split.getBoolean("ok"), split.toString());
        check(split.get("groups").size == 3 && split.get("bounds").getInt("max_y") == 27, "ordinary split");
        for (var row : split.get("groups")) {
            check(row.get("factories").size == 1 && row.get("inputs").get(0).getDouble("required_per_sec") == 3
                && row.get("output").getDouble("required_per_sec") == 1.5, "ordinary port");
        }
        var full = plan(titanium);
        check(full.get("inputs_per_sec").getDouble("coal") == 4.5 && full.get("inputs_per_sec").getDouble("sand") == 9
            && full.getDouble("power_needed_per_sec") == 90 && full.getDouble("capacity_per_sec") == 4.5, "silicon demand");
        check(full.get("groups").get(0).get("output").getDouble("belt_per_sec") == 10
            && split.get("groups").get(0).get("output").getDouble("belt_per_sec") == 5, "nominal speeds");
        var glass = plan("x:8,y:8,product:metaglass,count:5,belt:titanium-conveyor");
        check(glass.get("groups").size == 2 && glass.get("groups").get(1).get("factories").size == 1, "kiln split");
        check(!plan("x:8,y:8,product:graphite,count:3").getBoolean("requires_external_power"), "press power");
        check(world.tile(8, 8).block() == Blocks.air && player.unit().plans.isEmpty(), "preview mutated map");

        for (var b : List.of(Blocks.siliconSmelter, Blocks.underflowGate, Blocks.titaniumConveyor, Blocks.junction)) {
            state.rules.bannedBlocks.add(b);
            try {
                rejected(titanium);
            } finally {
                state.rules.bannedBlocks.remove(b);
            }
        }
        for (Tile t : List.of(world.tile(9, 7), world.tile(10, 12), world.tile(7, 8), world.tile(16, 13))) {
            t.setBlock(Blocks.conveyor, player.team(), 3);
            rejected(titanium);
            check(t.block() == Blocks.conveyor, "changed existing belt");
            t.setAir();
            player.unit().addBuild(new BuildPlan(t.x, t.y, 0, Blocks.router));
            rejected(titanium);
            player.unit().plans.clear();
        }
        world.tile(10, 12).setFloor(Blocks.deepwater.asFloor());
        rejected(titanium);
        world.tile(10, 12).setFloor(Blocks.stone.asFloor());
        world.tile(7, 8).setFloor(Blocks.deepwater.asFloor());
        rejected(titanium);
        world.tile(7, 8).setFloor(Blocks.stone.asFloor());
        player.bestCore().items.clear();
        var poor = plan(titanium);
        check(!poor.getBoolean("ok") && poor.get("missing_cost").has("copper")
            && poor.get("plans").size == full.get("plans").size, "cost preview");
    }

    // 另用实际的分批施工检查旋转后多排计划和每座 2×2 建筑的锚点。
    private static void construct() {
        reset();
        var result = plan("x:22,y:10,rotation:1,product:metaglass,count:3");
        check(result.getBoolean("ok") && result.get("groups").size == 2, "rotated rows");
        var unit = player.unit();
        unit.set(16 * tilesize, 16 * tilesize);
        var reader = new JsonReader();
        result.get("dry_run").set(false);
        try {
            check(reader.parse(ConstructionTask.execute(result)).getBoolean("ok"), "submit");
            for (int i = 0; i < 20000; i++) {
                ConstructionTask.tick();
                if (unit.plans.isEmpty()) break;
                unit.updateBuildLogic();
            }
            var status = reader.parse(ConstructionTask.inspect(null));
            check(status.getString("state").equals("completed"), status.toString());
            for (var p : result.get("plans")) {
                var b = tile(p).build;
                check(b != null && b.block.name.equals(p.getString("block")) && b.tile == tile(p)
                    && (!b.block.rotate || b.rotation == p.getInt("rotation")), "built goal");
            }
        } finally {
            ConstructionTask.reset();
        }
    }

    public static void run() {
        float time = Time.time, delta = Time.delta;
        try {
            Time.delta = 1;
            safety();
            construct();
            measure("silicon", 3, "titanium-conveyor", 0);
            measure("metaglass", 4, "titanium-conveyor", 1);
            measure("graphite", 7, "titanium-conveyor", 2);
            measure("silicon", 1, "conveyor", 3);
            measure("metaglass", 2, "conveyor", 0);
            measure("graphite", 3, "conveyor", 0);
        } finally {
            Time.time = time;
            Time.delta = delta;
            player.team().cores().clear();
        }
        System.out.println("FactoryArrayTest OK");
    }
}
