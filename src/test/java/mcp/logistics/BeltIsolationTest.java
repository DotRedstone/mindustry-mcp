package mcp.logistics;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.mining.DrillPacking;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Block;

import static mcp.RegressionSuite.reset;
import static mindustry.Vars.*;
import static mindustry.content.Blocks.*;

public final class BeltIsolationTest {
    private static final String PRESS = "{block:graphite-press,x:10,y:10}";
    private static final String IN = "{block:conveyor,x:11,y:9,rotation:1}";
    private static final String SIDE = "{block:conveyor,x:10,y:9,rotation:0}";
    private static final String DRILL = "{block:mechanical-drill,x:13,y:10}";

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static Building put(int x, int y, Block block, int rotation) {
        world.tile(x, y).setBlock(block, player.team(), rotation);
        return world.build(x, y);
    }

    private static void coal(int x, int y) {
        for (int i = x; i <= x + 1; i++) {
            for (int j = y; j <= y + 1; j++) world.tile(i, j).setOverlay(oreCoal);
        }
    }

    private static void batch(String plans, String reason) {
        var reader = new JsonReader();
        var args = reader.parse("{plans:[" + plans + "],allow_merge:true,batch_size:1,dry_run:true}");
        int size = player.unit().plans.size;
        for (String raw : new String[]{BuildTools.batchBuild(args), ConstructionTask.validate(args)}) {
            var result = reader.parse(raw);
            check(reason == null ? result.getBoolean("ok") : !result.getBoolean("ok") && raw.contains(reason), raw);
        }
        if (reason != null) {
            args.get("dry_run").set(false);
            for (String raw : new String[]{BuildTools.batchBuild(args), ConstructionTask.execute(args)}) {
                check(!reader.parse(raw).getBoolean("ok") && raw.contains(reason), raw);
            }
        }
        check(player.unit().plans.size == size, "preview or failure queued plans");
    }

    private static void feedback() {
        batch(PRESS + "," + IN + "," + SIDE, "factory feedback");
        batch(SIDE + "," + IN + "," + PRESS, "factory feedback");
        batch(PRESS + "," + IN + "," + SIDE.replace("conveyor", "titanium-conveyor"), "factory feedback");
        batch(PRESS + "," + IN + "," + SIDE.replace("conveyor", "armored-conveyor"), null);
        batch(PRESS + "," + IN + ",{block:conveyor,x:11,y:8,rotation:1}", null);
        var press = put(10, 10, graphitePress, 0);
        var inlet = put(11, 9, conveyor, 1);
        var reader = new JsonReader();
        var refused = BuildTools.queueBuild(reader.parse(SIDE));
        check(refused.contains("factory feedback") && player.unit().plans.isEmpty(), refused);
        var side = put(10, 9, conveyor, 0);
        check(!inlet.acceptItem(press, Items.graphite) && side.acceptItem(press, Items.graphite), "vanilla intake geometry");
        press.offload(Items.graphite);
        for (int i = 0; i < 100; i++) {
            side.updateConsumption();
            inlet.updateConsumption();
            side.updateTile();
            inlet.updateTile();
        }
        check(inlet.items.get(Items.graphite) == 1 && press.items.get(Items.graphite) == 0, "graphite did not jam inlet");
        var trace = FlowAnalysis.trace(reader.parse("{x:10,y:10}"));
        check(trace.contains("factory_feedback"), trace);
        var area = FlowAnalysis.analyze(reader.parse("{x:10,y:10,radius:3}"));
        check(area.contains("factory_feedback"), area);
        world.tile(10, 9).setAir();
        var armor = put(10, 9, armoredConveyor, 0);
        check(!armor.acceptItem(press, Items.graphite), "armor admitted side dump");
        world.tile(10, 9).setAir();
        world.tile(10, 10).setAir();
        player.unit().addBuild(new BuildPlan(10, 10, 0, graphitePress));
        batch(SIDE, "factory feedback");
    }

    private static void outputs() {
        reset();
        coal(13, 10);
        String line = "{block:conveyor,x:10,y:9},{block:conveyor,x:11,y:9},"
            + "{block:junction,x:12,y:9},{block:conveyor,x:13,y:9}";
        batch(line + "," + PRESS + "," + DRILL, "mixed producer outputs");
        batch(line.replace("block:conveyor,x:13", "block:armored-conveyor,x:13")
            + "," + PRESS + "," + DRILL, null);
        coal(10, 10);
        batch(line + ",{block:mechanical-drill,x:10,y:10}," + DRILL, null);
        var drill = put(13, 10, mechanicalDrill, 0);
        var belt = put(13, 9, conveyor, 0);
        drill.offload(Items.coal);
        check(belt.items.get(Items.coal) == 1, "vanilla drill failed to side dump");
        batch(PRESS + ",{block:conveyor,x:10,y:9},{block:conveyor,x:11,y:9},{block:conveyor,x:12,y:9}",
            "mixed producer outputs");
        world.tile(13, 10).setAir();
        put(10, 10, graphitePress, 0);
        for (int x = 10; x < 13; x++) put(x, 9, conveyor, 0);
        var reader = new JsonReader();
        for (boolean preview : new boolean[]{true, false}) {
            var args = reader.parse("{item:coal,x:13,y:10,radius:0,auto_build:true,dry_run:" + preview + "}");
            var result = DrillPacking.pack(args);
            check(result.contains("mixed producer outputs") && player.unit().plans.isEmpty(), result);
        }
        reset();
        put(12, 10, graphitePress, 0);
        var route = reader.parse(ConveyorRouter.route(reader.parse("{from_x:8,from_y:9,to_x:13,to_y:11,dry_run:true}")));
        check(route.getBoolean("ok"), route.toString());
        int adjacent = 0;
        for (var p : route.get("plans")) {
            var t = world.tile(p.getInt("x"), p.getInt("y"));
            for (int d = 0; d < 4; d++) {
                if (t.nearby(d).block() == graphitePress) {
                    check(d == p.getInt("rotation"), "router exposed side input");
                    adjacent++;
                }
            }
        }
        check(adjacent == 1, "expected a single inward step");
        reset();
        coal(13, 10);
        put(13, 10, mechanicalDrill, 0);
        put(10, 10, graphitePress, 0);
        put(12, 10, conveyor, 2);
        put(16, 10, container, 0);
        batch("{block:conveyor,x:15,y:10}", "split drill output");
        reset();
        coal(13, 10);
        put(13, 10, mechanicalDrill, 0);
        put(11, 10, graphitePress, 0);
        put(16, 10, container, 0);
        batch("{block:conveyor,x:15,y:10}", "split drill output");
    }

    public static void run() {
        boolean infinite = state.rules.infiniteResources;
        float delta = Time.delta;
        try {
            state.rules.infiniteResources = true;
            Time.delta = 1;
            feedback();
            outputs();
            System.out.println("BeltIsolationTest OK");
        } finally {
            state.rules.infiniteResources = infinite;
            Time.delta = delta;
        }
    }
}
