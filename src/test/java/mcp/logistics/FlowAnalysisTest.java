package mcp.logistics;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Items;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.OverflowGate.OverflowGateBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;

import static mindustry.Vars.*;
import static mindustry.content.Blocks.*;

/** 在 ConveyorRouterTest 初始化的原版环境内验证真实建筑与计划叠加。 */
public final class FlowAnalysisTest {
    public static void run() {
        crossing();
        bridges();
        branches();
        diagnostics();
        limits();
        System.out.println("FlowAnalysisTest OK");
    }

    private static void reset() {
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(stone.asFloor());
        });
    }

    private static Building put(int x, int y, Block block, int rotation) {
        var t = world.tile(x, y);
        t.setBlock(block, player.team(), rotation);
        return t.build;
    }

    private static JsonValue query(boolean trace, String args) {
        JsonReader reader = new JsonReader();
        JsonValue input = reader.parse("{" + args + "}");
        return reader.parse(trace ? FlowAnalysis.trace(input) : FlowAnalysis.analyze(input));
    }

    private static JsonValue trace(String args) {
        JsonValue result = query(true, args);
        check(result.getBoolean("ok"), result);
        return result;
    }

    private static boolean has(JsonValue result, String section, String type, int x, int y) {
        for (var row : result.get(section)) {
            if (row.getInt("x") == x && row.getInt("y") == y && type.equals(row.getString("type"))) return true;
        }
        return false;
    }

    private static boolean edge(JsonValue r, String type, int x, int y) {
        for (var row : r.get("edges")) {
            if (row.get("to").getInt(0) == x && row.get("to").getInt(1) == y && type.equals(row.getString("type"))) return true;
        }
        return false;
    }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void crossing() {
        reset();
        var left = put(9, 10, conveyor, 0);
        var below = put(10, 9, conveyor, 1);
        var cross = put(10, 10, junction, 0);
        put(11, 10, conveyor, 0);
        put(10, 11, conveyor, 1);
        put(12, 10, itemVoid, 0);
        put(10, 12, itemVoid, 0);
        check(cross.acceptItem(left, Items.copper) && cross.acceptItem(below, Items.lead), "junction accepts both");
        left.items.add(Items.copper, 1);
        below.items.add(Items.lead, 1);
        var east = trace("x:9,y:10");
        var north = trace("x:10,y:9,item:lead");
        check(edge(east, "straight", 11, 10) && !edge(east, "straight", 10, 11)
            && has(east, "exits", "receiver", 12, 10) && east.get("exits").size == 1, east);
        check(edge(north, "straight", 10, 11) && !edge(north, "straight", 11, 10), north);
        var area = query(false, "x:10,y:10,radius:2");
        check(area.get("issues").size == 0 && area.get("exits").size == 2, area);
        var boundary = query(false, "x:10,y:10,radius:0");
        check(boundary.get("sources").size == 2 && boundary.get("exits").size == 2, boundary);
        for (var exit : boundary.get("exits"))
            check(exit.getString("item").equals(exit.getInt("x") == 11 ? "copper" : "lead"), boundary);
        var before = put(10, 10, conveyor, 1);
        int queued = player.unit().plans.size;
        var preview = trace("x:9,y:10,plans:[{x:10,y:10,block:junction}]");
        check(edge(preview, "straight", 11, 10) && !edge(preview, "straight", 10, 11), preview);
        check(world.build(10, 10) == before && before.rotation == 1 && player.unit().plans.size == queued, "preview mutated world");
        area = query(false, "x:10,y:10,radius:2");
        check(has(area, "issues", "mixing", 10, 10) && has(area, "issues", "bottleneck", 10, 10), area);
        before.items.add(Items.lead, 1);
        before.items.add(Items.copper, 1);
        var mixed = trace("x:10,y:10");
        check(mixed.get("issues").get(0).getString("confidence").equals("known")
            && has(mixed, "issues", "mixing", 10, 10), mixed);
    }

    private static void bridges() {
        reset();
        var belt = put(7, 8, conveyor, 0);
        var a = (ItemBridgeBuild)put(8, 8, itemBridge, 0);
        var b = (ItemBridgeBuild)put(11, 8, itemBridge, 0);
        a.link = b.pos();
        b.incoming.add(a.pos());
        var reverse = put(9, 8, conveyor, 2);
        var back = put(10, 8, conveyor, 2);
        var side = put(11, 9, conveyor, 1);
        check(a.acceptItem(belt, Items.copper) && !a.acceptItem(reverse, Items.copper), "bridge input");
        check(!b.canDump(back, Items.copper) && b.canDump(side, Items.copper), "bridge output");
        var r = trace("x:7,y:8");
        check(edge(r, "bridge", 11, 8) && edge(r, "dump", 11, 9) && !edge(r, "dump", 10, 8), r);
        var boundary = query(false, "x:8,y:8,radius:0");
        check(has(boundary, "sources", "boundary", 7, 8) && !has(boundary, "sources", "boundary", 9, 8)
            && has(boundary, "exits", "boundary", 11, 8), boundary);
        put(11, 10, itemVoid, 0);
        r = trace("x:7,y:8");
        check(r.get("exits").get(0).getString("confidence").equals("possible"), r);
        var chain = (ItemBridgeBuild)put(11, 11, itemBridge, 0);
        b.link = chain.pos();
        r = trace("x:7,y:8");
        check(edge(r, "bridge", 11, 11) && !edge(r, "dump", 11, 9), r);
        b.link = -1;
        r = trace("x:9,y:8");
        check(has(r, "issues", "dead_end", 9, 8) && r.get("edges").size == 0, r);
        r = trace("x:7,y:8,plans:[{x:11,y:8,block:bridge-conveyor,bridge_to:[8,8]}]");
        check(has(r, "issues", "dead_end", 7, 8) && b.link == -1, r);
        r = trace("x:8,y:8,plans:[{x:8,y:8,block:bridge-conveyor,bridge_to:[11,9]}]");
        check(has(r, "issues", "invalid_bridge", 8, 8), r);
        r = trace("x:7,y:8,plans:[{x:8,y:8,block:bridge-conveyor,bridge_to:[8,11]},{x:8,y:11,block:bridge-conveyor}]");
        check(edge(r, "bridge", 8, 11) && !edge(r, "bridge", 11, 8) && a.link == b.pos(), r);
    }

    private static void branches() {
        reset();
        var from = put(8, 8, conveyor, 0);
        var sort = (SorterBuild)put(9, 8, sorter, 0);
        sort.sortItem = Items.copper;
        var straight = put(10, 8, conveyor, 0);
        var side = put(9, 9, conveyor, 1);
        check(sort.getTileTarget(Items.copper, from, false) == straight && sort.getTileTarget(Items.lead, from, false) == side, "sort target");
        var r = trace("x:8,y:8,item:copper");
        check(edge(r, "sort_straight", 10, 8) && !edge(r, "sort_side", 9, 9), r);
        r = trace("x:8,y:8,item:lead");
        check(!edge(r, "sort_straight", 10, 8) && edge(r, "sort_side", 9, 9), r);
        r = trace("x:8,y:8");
        check(edge(r, "sort_straight", 10, 8) && edge(r, "sort_side", 9, 9), r);
        from.items.add(Items.lead, 1);
        r = trace("x:9,y:8");
        check(!edge(r, "sort_straight", 10, 8) && edge(r, "sort_side", 9, 9), r);
        r = trace("x:8,y:8,item:copper,plans:[{x:9,y:8,block:inverted-sorter,config_item:copper}]");
        check(!edge(r, "sort_straight", 10, 8) && edge(r, "sort_side", 9, 9), r);
        var gate = (OverflowGateBuild)put(9, 8, underflowGate, 0);
        check(gate.getTileTarget(Items.copper, from, false) == side, "underflow target");
        r = trace("x:8,y:8,item:copper");
        check(edge(r, "preferred", 9, 9) && edge(r, "fallback", 10, 8), r);
        gate.enabled = false;
        r = trace("x:8,y:8,item:copper");
        check(edge(r, "fallback", 9, 9) && edge(r, "preferred", 10, 8), r);
        put(10, 8, overflowGate, 0);
        put(11, 8, sorter, 0);
        r = trace("x:8,y:8,item:copper");
        check(has(r, "issues", "instant_chain", 10, 8), r);
        put(9, 8, router, 0);
        put(10, 8, armoredConveyor, 1);
        r = trace("x:8,y:8");
        check(edge(r, "dump", 9, 9) && !edge(r, "dump", 10, 8) && !edge(r, "dump", 8, 8), r);
        reset();
        put(8, 9, conveyor, 0);
        put(9, 8, distributor, 0);
        put(11, 9, conveyor, 0);
        r = trace("x:8,y:9");
        check(edge(r, "dump", 11, 9), r);
        r = query(false, "x:9,y:8,radius:0");
        check(has(r, "sources", "boundary", 8, 9) && has(r, "exits", "boundary", 11, 9), r);
    }

    private static void diagnostics() {
        reset();
        put(5, 5, titaniumConveyor, 0);
        put(6, 5, conveyor, 2);
        var r = trace("x:5,y:5");
        check(has(r, "issues", "head_on", 5, 5) && r.get("edges").size == 0, r);
        put(6, 5, conveyor, 1);
        put(6, 6, conveyor, 2);
        put(5, 6, conveyor, 3);
        r = trace("x:5,y:5");
        check(has(r, "issues", "loop", 5, 5) && has(r, "issues", "bottleneck", 5, 5), r);
        put(6, 5, conveyor, 0);
        put(7, 4, graphitePress, 0);
        r = trace("x:5,y:5,item:coal");
        check(has(r, "exits", "receiver", 7, 4), r);
        r = trace("x:5,y:5,item:copper");
        check(has(r, "issues", "dead_end", 6, 5), r);
        put(9, 5, conveyor, 0);
        r = trace("x:8,y:5");
        check(has(r, "sources", "start", 7, 4) && edge(r, "dump", 9, 5)
            && r.get("sources").get(0).getString("item").equals("graphite"), r);
        r = trace("x:8,y:5,item:copper");
        check(has(r, "issues", "wrong_output", 7, 4) && r.get("edges").size == 0, r);
        put(10, 5, plastaniumConveyor, 0);
        r = trace("x:9,y:5");
        check(has(r, "exits", "unknown_receiver", 10, 5), r);
        put(10, 5, copperWall, 0);
        r = trace("x:9,y:5");
        check(has(r, "issues", "dead_end", 9, 5), r);
        world.tile(10, 5).setBlock(conveyor, mindustry.game.Team.crux, 0);
        r = trace("x:9,y:5");
        check(r.get("edges").size == 0 && has(r, "issues", "dead_end", 9, 5), r);
        check(!query(true, "x:10,y:5,plans:[{x:10,y:5,block:router}]").getBoolean("ok"), "foreign plan");
        reset();
        put(5, 5, conveyor, 0);
        put(6, 5, router, 0);
        put(6, 6, conveyor, 0);
        put(6, 4, conveyor, 0);
        put(7, 6, conveyor, 3);
        put(7, 4, conveyor, 1);
        put(7, 5, conveyor, 0);
        r = trace("x:5,y:5,item:copper");
        check(has(r, "issues", "mixing", 7, 5) && !has(r, "issues", "loop", 7, 5), r);
    }

    private static void limits() {
        reset();
        for (int x = 1; x <= 20; x++) put(x, 5, conveyor, 0);
        var r = trace("x:1,y:5,max_nodes:3");
        check(r.getInt("visited") == 3 && r.getBoolean("truncated") && r.get("issues").size == 0, r);
        r = trace("x:1,y:5,limit:2");
        check(r.getBoolean("truncated") && r.get("nodes").size == 2 && has(r, "issues", "dead_end", 20, 5), r);
        for (String args : new String[]{"x:1,y:5,item:missing", "x:1,y:5,plans:[{x:3,y:5,block:conveyor,rot:1,rotation:2}]",
            "x:1,y:5,plans:[{x:3,y:5,block:router},{x:3,y:5,block:junction}]", "x:1,y:5,max_nodes:0",
            "x:1,y:5,plans:[{x:31,y:31,block:graphite-press}]", "x:1.5,y:5", "x:1", "x:30,y:30"}) {
            check(!query(true, args).getBoolean("ok"), args);
        }
        check(!query(false, "x:1,y:5,radius:33").getBoolean("ok"), "radius");
        reset();
        for (int y = 1; y <= 10; y++) {
            for (int x = 1; x <= 30; x++) {
                int dir = y % 2 == 1 ? (x == 30 ? 1 : 0) : (x == 1 ? 1 : 2);
                put(x, y, conveyor, dir);
            }
        }
        r = trace("x:1,y:1");
        check(r.getInt("visited") == 256 && r.getBoolean("truncated") && r.get("issues").size == 0, r);
    }
}
