package mcp.production;

import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.logistics.FlowAnalysis;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill.DrillBuild;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.HashMap;
import java.util.Map;

import static mindustry.Vars.*;

/** 原版固定地图上的纯预览、建造校验和料线隔离。 */
public final class ProductionPlannerTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void reset() {
        if (!player.dead()) player.unit().remove();
        // loadGenerator 不会移除上一张测试地图注册的核心。
        player.team().cores().clear();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(26, 16).setBlock(Blocks.coreShard, player.team(), 0);
        CoreBuild core = player.bestCore();
        core.storageCapacity = 4000;
        for (var item : content.items()) core.items.set(item, 1000);
    }

    private static void patch(int x, int y, int size, Block ore) {
        for (int i = x; i < x + size; i++) {
            for (int j = y; j < y + size; j++) {
                if (ore == Blocks.sand) world.tile(i, j).setFloor(ore.asFloor());
                else world.tile(i, j).setOverlay(ore);
            }
        }
    }

    private static JsonValue plan(String args) {
        int before = player.unit().plans.size;
        var reader = new JsonReader();
        String raw = ProductionPlanner.plan(reader.parse("{x:14,y:16,radius:14," + args + "}"));
        var result = reader.parse(raw);
        check(result.getInt("queued") == 0 && result.getBoolean("dry_run") && player.unit().plans.size == before, raw);
        if (result.getBoolean("ok")) {
            check(result.get("plans").size > 0 && result.getDouble("estimated_per_sec") >= result.getDouble("target_per_sec"), raw);
            var batch = reader.parse(BuildTools.batchBuild(result));
            check(batch.getBoolean("ok") && batch.getInt("queued") == 0 && player.unit().plans.size == before, raw);
        } else {
            check(!result.getBoolean("executable") && !result.getBoolean("batch_ready"), raw);
        }
        return result;
    }

    private static void apply(JsonValue result) {
        check(result.getBoolean("ok"), result.toString());
        for (var p : result.get("plans")) {
            var block = content.blocks().find(b -> b.name.equals(p.getString("block")));
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(block, player.team(), p.getInt("rotation"));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
        }
        verifyRoutes(result);
    }

    private record Delivery(Building receiver, String item) {}

    private static Building building(JsonValue machine) {
        return world.build(machine.getInt("x"), machine.getInt("y"));
    }

    private static void verifyRoutes(JsonValue result) {
        Map<Building, Delivery> sources = new HashMap<>(), belts = new HashMap<>();
        java.util.Set<Building> bridges = new java.util.HashSet<>();
        for (var p : result.get("plans")) {
            var b = building(p);
            if (b != null && b.block instanceof mindustry.world.blocks.distribution.ItemBridge) bridges.add(b);
        }
        for (var d : result.get("drills")) {
            var b = (DrillBuild) building(d);
            check(b.dominantItem.name.equals(d.getString("item")) && b.dominantItems == d.getInt("ore_tiles"), d.toString());
            sources.put(b, new Delivery(world.build(d.getInt("to_x"), d.getInt("to_y")), d.getString("item")));
        }
        for (var f : result.get("factories")) {
            sources.put(building(f), new Delivery(world.build(result.getInt("to_x"), result.getInt("to_y")), result.getString("product")));
        }
        for (var entry : sources.entrySet()) {
            var from = entry.getKey();
            var delivery = entry.getValue();
            var to = delivery.receiver;
            Building end = null;
            for (var b : from.proximity) {
                if (b == to) {
                    check(end == null || end == from, "multiple destinations");
                    end = from;
                    continue;
                }
                if (!(b.block instanceof Conveyor) || b.front() == from) continue;
                var current = b;
                Building prev = from;
                for (int n = 0; current != to; n++) {
                    check(n < PlannerLayout.MAX_LENGTH && current != null, "broken or cyclic path");
                    if (current instanceof mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild br) {
                        check(bridges.contains(br) && delivery.equals(belts.computeIfAbsent(br, ignored -> delivery)), "mixed bridge");
                        Building linked = world.build(br.link);
                        check(linked != null && bridges.contains(linked) && delivery.equals(belts.computeIfAbsent(linked, ignored -> delivery)), "broken bridge link");
                        Building next = null;
                        for (var adj : linked.proximity) {
                            if (adj == to || (adj.block instanceof Conveyor && adj.front() != linked)) {
                                next = adj;
                                break;
                            }
                        }
                        if (next == to) {
                            check(end == null || end == linked, "multiple output lanes");
                            end = linked;
                        }
                        prev = linked;
                        current = next;
                        continue;
                    }
                    check(current.block instanceof Conveyor, "broken or cyclic path");
                    check(delivery.equals(belts.computeIfAbsent(current, ignored -> delivery)), "mixed line");
                    for (var adj : current.proximity) {
                        if (!(adj.block instanceof Conveyor) && !bridges.contains(adj)) {
                            check(delivery.equals(sources.get(adj)) || adj == to && current.front() == to, "foreign side input");
                        }
                    }
                    if (current.front() == to) {
                        check(end == null || end == current, "multiple output lanes");
                        end = current;
                    }
                    prev = current;
                    current = current.front();
                }
            }
            check(end != null, "no output for " + from);
        }
        for (var p : result.get("plans")) {
            if (building(p).block instanceof Conveyor) check(belts.containsKey(building(p)), "unused belt");
        }
    }

    // 直接提交规划器给出的 plans，检验多批次边界，不使用 setBlock 代替施工。
    static void construct(JsonValue result) {
        var reader = new JsonReader();
        var args = reader.parse("{batch_size:4,allow_merge:" + result.getBoolean("allow_merge") + ",plans:" + result.get("plans").toJson(arc.util.serialization.JsonWriter.OutputType.json) + "}");
        var overlay = reader.parse("{x:16,y:16,radius:16,plans:" + args.get("plans").toJson(arc.util.serialization.JsonWriter.OutputType.json) + "}");
        var flow = reader.parse(FlowAnalysis.analyze(overlay));
        check(flow.getBoolean("ok") && flow.getBoolean("preview") && flow.getInt("visited") > 0, flow.toString());
        var preview = reader.parse(ConstructionTask.validate(args));
        check(preview.getBoolean("ok") && player.unit().plans.isEmpty(), preview.toString());
        var unit = player.unit();
        unit.set(16 * tilesize, 16 * tilesize);
        float delta = Time.delta;
        try {
            var task = reader.parse(ConstructionTask.execute(args));
            check(task.getBoolean("ok") && task.getInt("total") > 4, task.toString());
            Time.delta = 1f;
            for (int frame = 0; frame < 20000; frame++) {
                ConstructionTask.tick();
                if (unit.plans.isEmpty()) break;
                check(unit.plans.size <= 4, "batch limit");
                unit.updateBuildLogic();
            }
            var report = reader.parse(ConstructionTask.inspect(null));
            check(report.getString("state").equals("completed") && report.getInt("remaining") == 0, report.toString());
            verifyRoutes(result);
            check(reader.parse(ConstructionTask.execute(args)).getInt("queued") == 0, "replay");
        } finally {
            Time.delta = delta;
            ConstructionTask.reset();
        }
    }

    // 在固定地图上逐 tick 推进本批建筑，模拟外部满电，检查成品实际到达并且核心没有收到原料。
    private static void deliverSilicon(JsonValue result) {
        var core = player.bestCore();
        int silicon = core.items.get(Items.silicon), coal = core.items.get(Items.coal), sand = core.items.get(Items.sand);
        double clock = state.tick;
        var reader = new JsonReader();
        var window = reader.parse(ProductionSampler.sample(reader.parse("{action:start,x:16,y:16,radius:24,limit:32,window_ticks:1800}")));
        check(window.getBoolean("ok"), window.toString());
        var line = new java.util.ArrayList<mindustry.gen.Building>();
        for (var p : result.get("plans")) line.add(world.build(p.getInt("x"), p.getInt("y")));
        float time = Time.time, delta = Time.delta;
        try {
            Time.delta = 1;
            // 最初 30 秒留给预热和料带填充。隔离地图只有本线会改变核心的硅库存。
            int baseline = silicon;
            for (int tick = 0; tick < 1800 + 18000; tick++) {
                if (tick == 1800) baseline = core.items.get(Items.silicon);
                Time.time++;
                for (var b : line) {
                    if (b.power != null) b.power.status = 1;
                    b.updateConsumption();
                    b.updateTile();
                }
                state.tick++;
                ProductionSampler.tick();
            }
            var sample = reader.parse(ProductionSampler.sample(null));
            check(sample.getString("status").equals("completed") && sample.getInt("samples") == 120, sample.toString());
            check(baseline > silicon, "no silicon delivered");
            int delivered = core.items.get(Items.silicon) - baseline;
            double target = result.getDouble("target_per_sec");
            System.out.println("silicon target=" + target + " delivered=" + delivered + " over 300 game seconds");
            check(delivered >= target * 300 - result.get("factories").size, "insufficient sustained silicon output");
            check(core.items.get(Items.coal) == coal && core.items.get(Items.sand) == sand, "ore leaked to core");
        } finally {
            ProductionSampler.reset();
            state.tick = clock;
            Time.time = time;
            Time.delta = delta;
        }
    }

    public static void run() {
        reset();
        patch(7, 14, 2, Blocks.oreCopper);
        world.tile(15, 15).setBlock(Blocks.router, player.team(), 0);
        player.unit().addBuild(new BuildPlan(14, 14, 1, Blocks.conveyor));
        var copper = plan("product:copper,target_per_sec:0.3,dry_run:false");
        check(copper.getBoolean("executable") && copper.get("drills").size == 1, copper.toString());
        check(copper.get("drills").get(0).getString("block").equals("mechanical-drill"), copper.toString());
        check(world.build(7, 14) == null && player.bestCore().items.get(Items.copper) == 1000, "preview mutated world");
        for (var p : copper.get("plans")) {
            check(Math.abs(p.getInt("x") - 14) + Math.abs(p.getInt("y") - 14) > 1, "queued belt");
        }
        apply(copper);

        reset();
        patch(4, 4, 8, Blocks.oreCoal);
        patch(4, 20, 8, Blocks.sand);
        var silicon = plan("product:silicon,target_per_sec:1.5");
        check(silicon.getBoolean("ok") && silicon.get("factories").size == 1, silicon.toString());
        var inputs = silicon.get("inputs_per_sec");
        check(inputs.getDouble("coal") == 1.5 && inputs.getDouble("sand") == 3, "silicon recipe");
        check(silicon.getDouble("power_needed_per_sec") >= 30 && !silicon.getBoolean("executable"), "external power");
        var belt = (Conveyor) Blocks.conveyor;
        float speed = belt.displayedSpeed;
        try {
            belt.displayedSpeed = 1;
            check(!plan("product:silicon,target_per_sec:1.5").getBoolean("ok"), "insufficient output bandwidth");
        } finally {
            belt.displayedSpeed = speed;
        }
        construct(silicon);
        deliverSilicon(silicon);

        reset();
        patch(4, 4, 8, Blocks.oreCoal);
        patch(4, 20, 8, Blocks.sand);
        var multi = plan("product:silicon,target_per_sec:2");
        check(multi.getBoolean("ok") && multi.get("factories").size == 2, multi.toString());
        check(multi.get("target_inputs_per_sec").getDouble("sand") == 4, "actual demand");
        construct(multi);
        deliverSilicon(multi);

        reset();
        patch(5, 12, 6, Blocks.oreLead);
        world.tile(7, 14).setOverlay(Blocks.oreCopper);
        check(!plan("product:copper,target_per_sec:0.05").getBoolean("ok"), "copper is not dominant");
        patch(7, 14, 2, Blocks.oreCopper);
        apply(plan("product:copper,target_per_sec:0.25"));

        reset();
        patch(23, 16, 2, Blocks.oreCopper);
        var direct = plan("product:copper,target_per_sec:0.3");
        check(direct.getBoolean("ok") && direct.get("plans").size == 1, direct.toString());
        apply(direct);

        reset();
        patch(7, 14, 2, Blocks.oreCopper);
        player.unit().remove();
        player.unit(UnitTypes.dagger.create(player.team()));
        player.unit().add();
        var noBuilder = new JsonReader().parse(ProductionPlanner.plan(new JsonReader().parse(
            "{x:14,y:16,radius:14,product:copper,target_per_sec:0.25}")));
        check(!noBuilder.getBoolean("ok") && !noBuilder.getBoolean("batch_ready") && !noBuilder.getBoolean("executable")
            && noBuilder.get("plans").size > 0 && noBuilder.has("total_cost") && player.unit().plans.isEmpty(), noBuilder.toString());

        reset();
        patch(7, 14, 2, Blocks.oreLead);
        world.tile(20, 20).setBlock(Blocks.container, player.team(), 0);
        var lead = plan("product:lead,target_per_sec:0.25,to_x:21,to_y:21");
        check(lead.getBoolean("ok") && lead.getInt("to_x") == 20, lead.toString());
        check(!plan("product:lead,target_per_sec:0.25,to_x:20").getBoolean("ok"), "partial target");
        world.tile(20, 20).setBlock(Blocks.container, Team.crux, 0);
        check(!plan("product:lead,target_per_sec:0.25,to_x:20,to_y:20").getBoolean("ok"), "enemy target");
        player.bestCore().items.clear();
        var poor = plan("product:lead,target_per_sec:0.25");
        check(!poor.getBoolean("ok") && poor.get("missing_cost").has("copper"), poor.toString());

        reset();
        patch(5, 5, 6, Blocks.oreCoal);
        check(!plan("product:silicon,target_per_sec:1").getBoolean("ok"), "no sand");
        apply(plan("product:graphite,target_per_sec:0.5"));
        reset();
        patch(5, 5, 6, Blocks.oreLead);
        patch(5, 20, 6, Blocks.sand);
        apply(plan("product:metaglass,target_per_sec:0.5"));

        reset();
        patch(7, 14, 2, Blocks.oreCopper);
        player.unit().addBuild(new BuildPlan(26, 16));
        check(!plan("product:copper,target_per_sec:0.2").getBoolean("ok"), "queued destination removal");
        player.unit().plans.clear();
        check(!plan("product:copper,target_per_sec:10").getBoolean("ok"), "not enough ore");
        for (int y = 0; y < 32; y++) world.tile(16, y).setBlock(Blocks.copperWall, player.team(), 0);
        var unreachable = plan("product:copper,target_per_sec:0.25");
        check(unreachable.get("plans").size == 0, unreachable.toString());
        check(!plan("product:copper,target_per_sec:0").getBoolean("ok"), "invalid target");
        check(!plan("product:titanium,target_per_sec:1").getBoolean("ok"), "unsupported product");

        // 交叉器正交跨带：铜线穿过南北向铅主干，两种矿物在仿真中互不串料。
        reset();
        patch(7, 14, 2, Blocks.oreCopper);
        world.tile(16, 1).setOverlay(Blocks.oreLead);
        world.tile(15, 1).setOverlay(Blocks.oreLead);
        world.tile(16, 2).setOverlay(Blocks.oreLead);
        world.tile(15, 2).setOverlay(Blocks.oreLead);
        world.tile(15, 1).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        world.tile(16, 29).setBlock(Blocks.container, player.team(), 0);
        for (int y = 3; y <= 28; y++) world.tile(16, y).setBlock(Blocks.conveyor, player.team(), 1);
        var crossing = plan("product:copper,target_per_sec:0.3");
        check(crossing.getBoolean("ok"), "junction crossing failed: " + crossing);
        boolean hasJunction = false;
        var simBuildings = new java.util.LinkedHashSet<Building>();
        for (var p : crossing.get("plans")) {
            var block = content.blocks().find(b -> b.name.equals(p.getString("block")));
            if (block == Blocks.junction) {
                hasJunction = true;
                check(p.getInt("x") == 16, "unexpected junction x: " + p);
            }
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(block, player.team(), p.getInt("rotation"));
            simBuildings.add(tile.build);
        }
        check(hasJunction, "expected junction crossing in plans: " + crossing);
        simBuildings.add(world.build(15, 1));
        for (int y = 3; y <= 28; y++) simBuildings.add(world.build(16, y));
        var leadBox = world.build(16, 29);
        var cCore = player.bestCore();
        int cStart = cCore.items.get(Items.copper), lStart = cCore.items.get(Items.lead);
        float oldTime = Time.time, oldDelta = Time.delta;
        double oldTick = state.tick;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 3600; tick++) {
                Time.time++;
                state.tick++;
                for (var b : simBuildings) {
                    if (b == null || b.dead()) continue;
                    b.updateConsumption();
                    b.updateTile();
                }
            }
            check(cCore.items.get(Items.copper) > cStart && cCore.items.get(Items.lead) == lStart,
                "core copper/lead leak after junction crossing");
            check(leadBox.items.get(Items.lead) > 0 && leadBox.items.get(Items.copper) == 0,
                "container lead/copper leak after junction crossing");
        } finally {
            state.tick = oldTick;
            Time.time = oldTime;
            Time.delta = oldDelta;
        }

        // 自动选址工厂：省略 x,y 规划硅与石墨产线并仿真交货。
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(48, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(40, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var sCore = player.bestCore();
        sCore.storageCapacity = 4000;
        for (var item : content.items()) sCore.items.set(item, 1000);
        patch(10, 10, 6, Blocks.oreCoal);
        patch(10, 22, 6, Blocks.sand);
        var reader = new JsonReader();
        var autoSi = reader.parse(ProductionPlanner.plan(reader.parse("{product:silicon,target_per_sec:1.5}")));
        check(autoSi.getBoolean("ok") && autoSi.getBoolean("auto_selected_site") && autoSi.get("factories").size == 1,
            "auto silicon failed: " + autoSi);
        apply(autoSi);
        deliverSilicon(autoSi);
        var autoGr = reader.parse(ProductionPlanner.plan(reader.parse("{product:graphite,target_per_sec:0.5}")));
        check(autoGr.getBoolean("ok") && autoGr.getBoolean("auto_selected_site") && autoGr.get("factories").size == 1,
            "auto graphite failed: " + autoGr);

        // 平行夹缝直入核心：两侧已有同向旧带时，新线应可从中间空口直入核心且不串料。
        reset();
        patch(7, 15, 2, Blocks.oreCopper);
        for (int x = 18; x <= 24; x++) {
            world.tile(x, 15).setBlock(Blocks.conveyor, player.team(), 0);
            world.tile(x, 17).setBlock(Blocks.conveyor, player.team(), 0);
        }
        var squeezed = plan("product:copper,target_per_sec:0.3");
        check(squeezed.getBoolean("ok"), "parallel core gap failed: " + squeezed);
        boolean usedMiddleGap = false;
        for (var p : squeezed.get("plans")) {
            if (p.getInt("x") == 24 && p.getInt("y") == 16 && p.getString("block").equals("conveyor")) {
                usedMiddleGap = true;
            }
        }
        check(usedMiddleGap, "expected belt entering core via parallel gap (24,16): " + squeezed);
        apply(squeezed);

        // 无钛自动贴核扩口：核心 8/12 面被墙堵死且 titanium=0，应自动补建 distributor 扩口并入核零串料。
        reset();
        var colCore = player.bestCore();
        colCore.items.set(Items.titanium, 0);
        // Core at (26,16) occupies 25..27, 15..17. Block west (24,15..17), south (25..27,14), east (28,15..16) -> 8/12 blocked.
        // Leave north (25..27,18..19) open for a 2x2 distributor pinwheel slot.
        for (int y = 15; y <= 17; y++) world.tile(24, y).setBlock(Blocks.copperWall, player.team(), 0);
        for (int x = 25; x <= 27; x++) world.tile(x, 14).setBlock(Blocks.copperWall, player.team(), 0);
        world.tile(28, 15).setBlock(Blocks.copperWall, player.team(), 0);
        world.tile(28, 16).setBlock(Blocks.copperWall, player.team(), 0);
        patch(8, 22, 4, Blocks.oreLead);
        var autoCol = reader.parse(ProductionPlanner.plan(reader.parse("{product:lead}")));
        check(autoCol.getBoolean("ok") && autoCol.getInt("added_collectors") >= 1,
            "expected auto core distributor collector: " + autoCol);
        boolean hasDist = false;
        for (var p : autoCol.get("plans")) {
            if (p.getString("block").equals("distributor")) hasDist = true;
        }
        check(hasDist, "expected zero-titanium distributor in plans: " + autoCol);
        var colBatch = reader.parse(BuildTools.batchBuild(autoCol));
        check(colBatch.getBoolean("ok") && colBatch.getInt("queued") == 0, "collector batchBuild failed: " + colBatch);
        var colBuildings = new java.util.ArrayList<Building>();
        for (var p : autoCol.get("plans")) {
            var blk = content.blocks().find(b -> b.name.equals(p.getString("block")));
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(blk, player.team(), p.getInt("rotation"));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
            colBuildings.add(tile.build);
        }
        int colLeadStart = colCore.items.get(Items.lead), colCopperStart = colCore.items.get(Items.copper);
        float cOldTime = Time.time, cOldDelta = Time.delta;
        double cOldTick = state.tick;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 3600; tick++) {
                Time.time++; state.tick++;
                for (var b : colBuildings) {
                    if (b == null || b.dead()) continue;
                    b.updateConsumption();
                    b.updateTile();
                }
            }
            check(colCore.items.get(Items.lead) > colLeadStart + 20 && colCore.items.get(Items.copper) == colCopperStart,
                "distributor collector delivery/isolation failed: lead=" + (colCore.items.get(Items.lead) - colLeadStart));
        } finally {
            state.tick = cOldTick; Time.time = cOldTime; Time.delta = cOldDelta;
        }

        // 同矿旧带余量并线：先放 2 台铅钻连核（占用远低于 3.78/s），旁侧新铅矿应并入旧铅带并置 allow_merge=true。
        reset();
        var mCore = player.bestCore();
        patch(8, 15, 2, Blocks.oreLead);
        patch(10, 15, 2, Blocks.oreLead);
        world.tile(8, 15).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        world.tile(10, 15).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        for (int x = 12; x <= 24; x++) world.tile(x, 16).setBlock(Blocks.conveyor, player.team(), 0);
        var existingChain = new java.util.ArrayList<Building>();
        existingChain.add(world.build(8, 15));
        existingChain.add(world.build(10, 15));
        for (int x = 12; x <= 24; x++) existingChain.add(world.build(x, 16));
        patch(16, 20, 4, Blocks.oreLead);
        // 堵住北/南/西核心入口，迫使其复核并利用旧铅带 (12..24,16) 并线入核。
        for (int x = 25; x <= 27; x++) {
            world.tile(x, 14).setBlock(Blocks.copperWall, player.team(), 0);
            world.tile(x, 18).setBlock(Blocks.copperWall, player.team(), 0);
        }
        world.tile(24, 15).setBlock(Blocks.copperWall, player.team(), 0);
        world.tile(24, 17).setBlock(Blocks.copperWall, player.team(), 0);
        for (int y = 15; y <= 17; y++) world.tile(28, y).setBlock(Blocks.copperWall, player.team(), 0);
        var merged = reader.parse(ProductionPlanner.plan(reader.parse("{product:lead}")));
        check(merged.getBoolean("ok") && merged.getBoolean("allow_merge")
            && merged.getInt("merged_existing_routes") >= 1,
            "expected merge onto existing lead belt: " + merged);
        var mergeBatch = reader.parse(BuildTools.batchBuild(merged));
        check(mergeBatch.getBoolean("ok") && mergeBatch.getInt("queued") == 0, "merge batchBuild failed: " + mergeBatch);
        var allMerge = new java.util.ArrayList<Building>(existingChain);
        for (var p : merged.get("plans")) {
            var blk = content.blocks().find(b -> b.name.equals(p.getString("block")));
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(blk, player.team(), p.getInt("rotation"));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
            allMerge.add(tile.build);
        }
        int mLeadStart = mCore.items.get(Items.lead);
        float mOldTime = Time.time, mOldDelta = Time.delta;
        double mOldTick = state.tick;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 3600; tick++) {
                Time.time++; state.tick++;
                for (var b : allMerge) {
                    if (b == null || b.dead()) continue;
                    b.updateConsumption();
                    b.updateTile();
                    if (b instanceof DrillBuild && b.items.total() >= b.block.itemCapacity) {
                        throw new AssertionError("merged drill blocked at " + b.tile);
                    }
                }
            }
            int mDelivered = mCore.items.get(Items.lead) - mLeadStart;
            check(mDelivered >= 100, "merged lead belt under-delivered: " + mDelivered);
        } finally {
            state.tick = mOldTick; Time.time = mOldTime; Time.delta = mOldDelta;
        }

        // 零钛 item-bridge 跨 2 层传送带+交叉器围墙入核（receiver 需留 1 格缓冲避免原版桥侧泄串料）。
        reset();
        var bCore = player.bestCore();
        bCore.items.set(Items.titanium, 0);
        // Core at (26,16) occupies 25..27, 15..17. Build 2-layer wall of conveyors+junctions at x=21..22, y=2..29.
        for (int y = 2; y <= 29; y++) {
            world.tile(21, y).setBlock(Blocks.conveyor, player.team(), 1);
            world.tile(22, y).setBlock(Blocks.junction, player.team(), 0);
        }
        // Seal top/bottom/east paths around core so the copper line must bridge over x=21..22.
        for (int x = 21; x <= 29; x++) {
            world.tile(x, 1).setBlock(Blocks.copperWall, player.team(), 0);
            world.tile(x, 30).setBlock(Blocks.copperWall, player.team(), 0);
        }
        for (int y = 2; y <= 29; y++) {
            world.tile(29, y).setBlock(Blocks.copperWall, player.team(), 0);
        }
        patch(10, 15, 4, Blocks.oreCopper);
        var bridged = reader.parse(ProductionPlanner.plan(reader.parse("{product:copper,max_drills:2}")));
        check(bridged.getBoolean("ok") && bridged.getInt("bridges") >= 1,
            "expected item-bridge over conveyor+junction ring: " + bridged);
        boolean hasBridgeTo = false;
        for (var p : bridged.get("plans")) {
            if (p.getString("block").equals("bridge-conveyor") && p.has("bridge_to")) hasBridgeTo = true;
        }
        check(hasBridgeTo, "expected bridge_to config on bridge-conveyor: " + bridged);
        var bridgeBatch = reader.parse(BuildTools.batchBuild(bridged));
        check(bridgeBatch.getBoolean("ok") && bridgeBatch.getInt("queued") == 0, "bridge batchBuild failed: " + bridgeBatch);
        var brBuildings = new java.util.ArrayList<Building>();
        for (var p : bridged.get("plans")) {
            var blk = content.blocks().find(b -> b.name.equals(p.getString("block")));
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(blk, player.team(), p.getInt("rotation"));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
            brBuildings.add(tile.build);
        }
        int bCuStart = bCore.items.get(Items.copper), bLdStart = bCore.items.get(Items.lead);
        float bOldTime = Time.time, bOldDelta = Time.delta;
        double bOldTick = state.tick;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 3600; tick++) {
                Time.time++; state.tick++;
                for (var b : brBuildings) {
                    if (b == null || b.dead()) continue;
                    b.updateConsumption();
                    b.updateTile();
                }
            }
            check(bCore.items.get(Items.copper) > bCuStart + 10 && bCore.items.get(Items.lead) == bLdStart,
                "bridge crossing delivery/isolation failed: copper=" + (bCore.items.get(Items.copper) - bCuStart));
        } finally {
            state.tick = bOldTick; Time.time = bOldTime; Time.delta = bOldDelta;
        }

        player.team().cores().clear();
        System.out.println("ProductionPlannerTest OK");
    }
}
