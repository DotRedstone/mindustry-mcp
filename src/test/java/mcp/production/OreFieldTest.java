package mcp.production;

import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill.DrillBuild;

import java.util.ArrayList;

import static mindustry.Vars.*;

/** 对同一块矿比较限量开采与全区开采，按核心实际收到的物品验收。 */
public final class OreFieldTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void reset(Block ore) {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x >= 5 && t.x < 13 && t.y >= 12 && t.y < 20) t.setOverlay(ore);
            }
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(26, 16).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var item : content.items()) core.items.set(item, 1000);
    }

    private static JsonValue plan(String args) {
        var reader = new JsonReader();
        int before = player.unit().plans.size;
        String raw = ProductionPlanner.plan(reader.parse("{x:9,y:16,radius:7,drill:pneumatic-drill," + args + "}"));
        var result = reader.parse(raw);
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0, raw);
        if (result.getBoolean("ok")) {
            check(result.get("allow_merge").isBoolean(), raw);
            var batch = reader.parse(BuildTools.batchBuild(result));
            var task = reader.parse(ConstructionTask.validate(result));
            check(batch.getBoolean("ok") && task.getBoolean("ok"), batch + " " + task);
            check(batch.getInt("queued") == 0 && task.getInt("queued") == 0, "preview queued plans");
            double total = 0;
            double budget = result.getDouble("lane_budget_per_sec");
            check(budget > 0 && budget < result.getDouble("belt_per_sec"), "missing belt headroom");
            for (var lane : result.get("lanes")) {
                double rate = lane.getDouble("estimated_per_sec");
                check(rate > 0 && rate <= budget + 1e-6, lane.toString());
                double input = 0;
                for (var drill : result.get("drills")) {
                    if (drill.getInt("lane") == lane.getInt("id")) input += drill.getDouble("items_per_sec");
                }
                if (result.has("existing_drills")) {
                    for (var drill : result.get("existing_drills")) {
                        if (drill.getInt("lane") == lane.getInt("id")) input += drill.getDouble("items_per_sec");
                    }
                }
                check(Math.abs(rate - input) < 1e-5, "lane does not account for all assigned drills");
                total += rate;
            }
            check(Math.abs(total - result.getDouble("estimated_per_sec")) < 1e-5, "lane rates");
            for (var p : result.get("plans")) {
                check(world.tile(p.getInt("x"), p.getInt("y")).block() == Blocks.air, "preview changed world");
            }
        }
        check(player.unit().plans.size == before, "preview mutated queue");
        return result;
    }

    private static int deliver(JsonValue result, Item item) {
        check(result.getBoolean("ok"), result.toString());
        var line = new ArrayList<Building>();
        int covered = 0, count = 0;
        for (var p : result.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(content.block(p.getString("block")), player.team(), BuildSafety.rotation(p));
            if (tile.build instanceof DrillBuild drill) {
                check(drill.block == Blocks.pneumaticDrill && drill.dominantItem == item, p.toString());
                count++;
                covered += drill.dominantItems;
            }
            line.add(tile.build);
        }
        check(count == result.get("drills").size && covered == result.getInt("covered_ore_tiles"), "drill coverage");
        var core = player.bestCore();
        long outlets = line.stream().filter(b -> b.block instanceof Conveyor && b.front() == core).count();
        check(outlets == result.get("lanes").size, "expected separate lanes into core");
        int baseline = core.items.get(item);
        double clock = state.tick;
        float time = Time.time, delta = Time.delta;
        try {
            // 前 30 秒预热。持续 120 秒验收，排除仅靠首批库存和线路缓存维持的假象。
            Time.delta = 1;
            for (int tick = 0; tick < 1800 + 7200; tick++) {
                if (tick == 1800) baseline = core.items.get(item);
                Time.time++;
                state.tick++;
                for (var b : line) {
                    b.updateConsumption();
                    b.updateTile();
                    if (b instanceof DrillBuild && b.items.total() >= b.block.itemCapacity) {
                        throw new AssertionError("blocked drill " + b.tile);
                    }
                }
            }
            int delivered = core.items.get(item) - baseline;
            System.out.println(item.name + " drills=" + count + " covered=" + covered + " lanes="
                + result.get("lanes").size + " delivered=" + delivered + " over 120 game seconds");
            check(delivered >= result.getDouble("estimated_per_sec") * 120 * 0.9, "insufficient sustained delivery");
            return delivered;
        } finally {
            state.tick = clock;
            Time.time = time;
            Time.delta = delta;
        }
    }

    public static void run() {
        reset(Blocks.oreLead);
        var pair = plan("product:lead,max_drills:2");
        check(pair.getBoolean("ok") && pair.get("drills").size == 2, pair.toString());
        check(pair.getString("stop_reason").equals("max_drills") && pair.getInt("uncovered_ore_tiles") == 56, pair.toString());
        int limited = deliver(pair, Items.lead);
        var audit = new JsonReader().parse(ProductionTools.auditProduction(null));
        check(audit.get("ore_patches").size == 1 && audit.get("ore_patches").get(0).getBoolean("underdeveloped"), audit.toString());
        var expansion = plan("product:lead");
        check(expansion.getBoolean("ok") && expansion.get("drills").size > 2, expansion.toString());

        reset(Blocks.oreLead);
        var field = plan("product:lead,dry_run:false");
        check(field.getBoolean("ok") && field.getInt("patch_ore_tiles") == 64, field.toString());
        check(field.get("drills").size >= 8 && field.get("lanes").size >= 2, field.toString());
        check(field.getInt("covered_ore_tiles") >= 48 && field.getFloat("coverage_pct") >= 75, "belt corridors");
        check(deliver(field, Items.lead) >= 5 * limited, "field delivery should scale beyond two drills");

        // execute=true 直连入队并精简 plans 数组；省略 execute 保持只读预览
        reset(Blocks.oreLead);
        var prev = plan("product:lead");
        check(prev.getBoolean("dry_run") && prev.get("plans").size > 0 && player.unit().plans.isEmpty(), prev.toString());
        var execReader = new JsonReader();
        var exec = execReader.parse(ProductionPlanner.plan(execReader.parse(
            "{x:9,y:16,radius:7,drill:pneumatic-drill,product:lead,execute:true}")));
        check(exec.getBoolean("ok") && !exec.getBoolean("dry_run") && exec.getBoolean("executed")
            && exec.getLong("task_id") > 0 && exec.get("plans").size == 0 && exec.getInt("plans_count") > 0,
            "execute=true failed: " + exec);
        mcp.construction.ConstructionTask.reset();
        player.unit().plans.clear();

        reset(Blocks.oreCoal);
        world.tile(8, 16).setOverlay(Blocks.oreLead);
        var reserved = new BuildPlan(10, 16, 0, Blocks.mechanicalDrill);
        player.unit().addBuild(reserved);
        var coal = plan("product:coal");
        check(coal.getBoolean("ok") && coal.get("drills").size > 2, coal.toString());
        check(coal.getInt("full_drills") >= 8 && coal.getInt("partial_drills") <= 2, "mixed field drill efficiency");
        check(coal.getInt("covered_ore_tiles") >= 36 && coal.get("lanes").size == 1, "mixed field coverage or lane");
        for (var d : coal.get("drills")) check(d.getInt("ore_tiles") >= 2, "single-tile coal drill");
        // 钻头的初始进度会影响统计窗口内最后一轮交货。
        check(deliver(coal, Items.coal) >= 516, "insufficient mixed field delivery");
        int belts = 0, turns = 0;
        for (var p : coal.get("plans")) {
            var b = world.build(p.getInt("x"), p.getInt("y"));
            if (!(b.block instanceof Conveyor)) continue;
            belts++;
            if (b.front().block instanceof Conveyor && b.rotation != b.front().rotation) turns++;
        }
        check(belts <= 38 && turns <= 5, "mixed field belt detour");
        System.out.println("coal full=" + coal.getInt("full_drills") + " belts=" + belts + " turns=" + turns);
        check(player.unit().plans.first() == reserved && player.bestCore().items.get(Items.lead) == 1000, "queue or ore mix");
        reserved.tile().getLinkedTilesAs(reserved.block, t -> check(t.block() == Blocks.air, "reserved tile"));

        reset(Blocks.oreCoal);
        var reader = new JsonReader();
        for (String invalid : new String[]{"product:lead,target_per_sec:null", "product:graphite",
            "product:coal,max_drills:25", "product:titanium,drill:mechanical-drill", "product:lead,drill:router"}) {
            check(!reader.parse(ProductionPlanner.plan(reader.parse("{x:9,y:16," + invalid + "}"))).getBoolean("ok"), invalid);
        }
        check(!plan("product:coal,max_drills:0").getBoolean("ok"), "zero drill limit");
        player.bestCore().items.clear();
        var poor = plan("product:coal");
        check(!poor.getBoolean("ok") && poor.get("missing_cost").size > 0, poor.toString());
        reset(Blocks.oreTitanium);
        var titanium = reader.parse(ProductionPlanner.plan(reader.parse("{x:9,y:16,product:titanium}")));
        check(titanium.getBoolean("ok") && titanium.get("drills").get(0).getString("block").equals("pneumatic-drill"), titanium.toString());
        reset(Blocks.oreThorium);
        var thorium = reader.parse(ProductionPlanner.plan(reader.parse("{x:9,y:16,product:thorium}")));
        check(thorium.getBoolean("ok") && thorium.getBoolean("requires_external_power") && !thorium.getBoolean("executable"), thorium.toString());
        reset(Blocks.oreLead);
        world.tile(3, 16).setBlock(Blocks.scatter, Team.derelict, 0);
        world.tile(4, 19).setBlock(Blocks.pneumaticDrill, Team.derelict, 0);
        var withDerelict = plan("product:lead");
        check(withDerelict.getBoolean("ok") && withDerelict.get("drills").size >= 8,
            "derelict beside ore blocked field: " + withDerelict);
        reset(Blocks.oreLead);
        for (int y = 0; y < 32; y++) world.tile(19, y).setBlock(Blocks.copperWall, player.team(), 0);
        var blocked = plan("product:lead");
        check(!blocked.getBoolean("ok") && blocked.get("plans").size == 0, blocked.toString());

        // 场景 A：矿脉已有 2 台未接线气动钻且附近有己方防空炮，规划应接通旧钻并扩建新钻，仿真零堵塞。
        reset(Blocks.oreLead);
        world.tile(5, 12).setBlock(Blocks.pneumaticDrill, player.team(), 0);
        world.tile(7, 12).setBlock(Blocks.pneumaticDrill, player.team(), 0);
        world.tile(14, 15).setBlock(Blocks.scatter, player.team(), 0);
        var partialExisting = plan("product:lead");
        check(partialExisting.getBoolean("ok")
            && partialExisting.getInt("connected_existing_drills") == 2
            && partialExisting.get("existing_drills").size == 2
            && partialExisting.get("drills").size >= 4, partialExisting.toString());
        deliverWithExisting(partialExisting, Items.lead, Blocks.pneumaticDrill);

        // 场景 B：4x4 铅矿已铺满 4 台未接线机械钻（模拟 pack_drills 后），仍应自动连线回核。
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x >= 6 && t.x <= 9 && t.y >= 14 && t.y <= 17) t.setOverlay(Blocks.oreLead);
            }
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(26, 16).setBlock(Blocks.coreShard, player.team(), 0);
        var fullCore = player.bestCore();
        fullCore.storageCapacity = 4000;
        for (var item : content.items()) fullCore.items.set(item, 1000);
        world.tile(6, 14).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        world.tile(8, 14).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        world.tile(6, 16).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        world.tile(8, 16).setBlock(Blocks.mechanicalDrill, player.team(), 0);
        var allExisting = reader.parse(ProductionPlanner.plan(reader.parse(
            "{x:8,y:16,radius:6,drill:mechanical-drill,product:lead}")));
        check(allExisting.getBoolean("ok")
            && allExisting.get("drills").size == 0
            && allExisting.getInt("connected_existing_drills") == 4
            && allExisting.get("existing_drills").size == 4
            && allExisting.get("plans").size > 0, allExisting.toString());
        deliverWithExisting(allExisting, Items.lead, Blocks.mechanicalDrill);

        // 场景 C：省略 x,y 自动挑选安全矿脉（跳过位于出生点禁建区内的矿脉）。
        float oldDrop = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 4f * tilesize;
            if (!player.dead()) player.unit().remove();
            player.team().cores().clear();
            world.loadGenerator(40, 40, tiles -> {
                tiles.fill();
                for (var t : tiles) {
                    t.setFloor(Blocks.stone.asFloor());
                    if (t.x >= 20 && t.x <= 23 && t.y >= 20 && t.y <= 23) t.setOverlay(Blocks.oreLead);
                    if (t.x >= 6 && t.x <= 10 && t.y >= 18 && t.y <= 22) t.setOverlay(Blocks.oreLead);
                }
            });
            world.tile(22, 22).setOverlay(Blocks.spawn);
            spawner.reset();
            player.unit(UnitTypes.alpha.create(player.team()));
            player.unit().add();
            world.tile(34, 20).setBlock(Blocks.coreShard, player.team(), 0);
            var cCore = player.bestCore();
            cCore.storageCapacity = 4000;
            for (var item : content.items()) cCore.items.set(item, 1000);
            var autoPatch = reader.parse(ProductionPlanner.plan(reader.parse("{product:lead}")));
            check(autoPatch.getBoolean("ok") && autoPatch.getBoolean("auto_selected_patch")
                && autoPatch.getInt("x") < 14 && autoPatch.get("drills").size >= 1,
                "auto patch should avoid spawn drop zone: " + autoPatch);
            var built = new ArrayList<Building>();
            for (var p : autoPatch.get("plans")) {
                var tile = world.tile(p.getInt("x"), p.getInt("y"));
                tile.setBlock(content.block(p.getString("block")), player.team(), BuildSafety.rotation(p));
                if (p.has("bridge_to")) {
                    var bt = p.get("bridge_to");
                    tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
                }
                built.add(tile.build);
            }
            int baseline = cCore.items.get(Items.lead);
            double clock = state.tick;
            float time = Time.time, delta = Time.delta;
            try {
                Time.delta = 1;
                for (int tick = 0; tick < 1800 + 7200; tick++) {
                    if (tick == 1800) baseline = cCore.items.get(Items.lead);
                    Time.time++;
                    state.tick++;
                    for (var b : built) {
                        b.updateConsumption();
                        b.updateTile();
                        if (b instanceof DrillBuild && b.items.total() >= b.block.itemCapacity) {
                            throw new AssertionError("blocked auto drill " + b.tile);
                        }
                    }
                }
                check(cCore.items.get(Items.lead) - baseline >= autoPatch.getDouble("estimated_per_sec") * 120 * 0.9,
                    "insufficient auto patch delivery");
            } finally {
                state.tick = clock;
                Time.time = time;
                Time.delta = delta;
            }
        } finally {
            state.rules.dropZoneRadius = oldDrop;
        }

        // 场景 D：省略 x,y 连续调用应自动递进至第二块未饱和矿簇，且石墨>=120时默认选用气动钻。
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(56, 40, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x >= 34 && t.x <= 39 && t.y >= 17 && t.y <= 22) t.setOverlay(Blocks.oreLead);
                if (t.x >= 16 && t.x <= 21 && t.y >= 17 && t.y <= 22) t.setOverlay(Blocks.oreLead);
            }
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(48, 20).setBlock(Blocks.coreShard, player.team(), 0);
        var dCore = player.bestCore();
        dCore.storageCapacity = 4000;
        for (var item : content.items()) dCore.items.set(item, 1000);
        var first = reader.parse(ProductionPlanner.plan(reader.parse("{product:lead}")));
        check(first.getBoolean("ok") && first.getBoolean("auto_selected_patch")
            && first.getInt("x") >= 30 && first.get("drills").size >= 4
            && first.get("drills").get(0).getString("block").equals("pneumatic-drill"),
            "first auto patch should pick nearest with pneumatic drill: " + first);
        for (var p : first.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(content.block(p.getString("block")), player.team(), BuildSafety.rotation(p));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
        }
        var second = reader.parse(ProductionPlanner.plan(reader.parse("{product:lead}")));
        check(second.getBoolean("ok") && second.getBoolean("auto_selected_patch")
            && second.getInt("x") <= 24 && second.get("drills").size >= 4
            && second.get("drills").get(0).getString("block").equals("pneumatic-drill"),
            "second auto patch should advance to next patch: " + second);

        // 场景 E：超过 200 格跨山绕行远端矿脉，地形 walkToSink 启发式应快速找到路线且稳态交货达标。
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(240, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x >= 10 && t.x <= 15 && t.y >= 21 && t.y <= 26) t.setOverlay(Blocks.oreCopper);
            }
            for (int y = 0; y <= 36; y++) {
                tiles.getn(120, y).setBlock(Blocks.stoneWall);
            }
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        world.tile(226, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var eCore = player.bestCore();
        eCore.storageCapacity = 4000;
        for (var item : content.items()) eCore.items.set(item, 1000);
        var far = reader.parse(ProductionPlanner.plan(reader.parse("{product:copper,max_drills:4}")));
        check(far.getBoolean("ok") && far.getBoolean("auto_selected_patch") && far.get("drills").size >= 1,
            "far detour auto patch failed: " + far);
        var farBuilt = new ArrayList<Building>();
        for (var p : far.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(content.block(p.getString("block")), player.team(), BuildSafety.rotation(p));
            if (p.has("bridge_to")) {
                var bt = p.get("bridge_to");
                tile.build.configureAny(arc.math.geom.Point2.pack(bt.getInt(0), bt.getInt(1)));
            }
            farBuilt.add(tile.build);
        }
        int fBase = eCore.items.get(Items.copper);
        double fClock = state.tick;
        float fTime = Time.time, fDelta = Time.delta;
        try {
            Time.delta = 1f;
            for (int tick = 0; tick < 12000 + 3600; tick++) {
                if (tick == 12000) fBase = eCore.items.get(Items.copper);
                Time.time++; state.tick++;
                for (var b : farBuilt) {
                    if (b == null || b.dead()) continue;
                    b.updateConsumption();
                    b.updateTile();
                }
            }
            check(eCore.items.get(Items.copper) - fBase >= 30,
                "far detour delivered too little: " + (eCore.items.get(Items.copper) - fBase));
        } finally {
            state.tick = fClock; Time.time = fTime; Time.delta = fDelta;
        }
        player.team().cores().clear();
        System.out.println("OreFieldTest OK");
    }

    private static void deliverWithExisting(JsonValue result, Item item, Block expectedDrill) {
        var line = new ArrayList<Building>();
        for (var d : result.get("existing_drills")) {
            var b = world.build(d.getInt("x"), d.getInt("y"));
            check(b instanceof DrillBuild db && db.block == expectedDrill && db.dominantItem == item, d.toString());
            line.add(b);
        }
        for (var p : result.get("plans")) {
            var tile = world.tile(p.getInt("x"), p.getInt("y"));
            tile.setBlock(content.block(p.getString("block")), player.team(), BuildSafety.rotation(p));
            line.add(tile.build);
        }
        var core = player.bestCore();
        int baseline = core.items.get(item);
        double clock = state.tick;
        float time = Time.time, delta = Time.delta;
        try {
            Time.delta = 1;
            for (int tick = 0; tick < 1800 + 7200; tick++) {
                if (tick == 1800) baseline = core.items.get(item);
                Time.time++;
                state.tick++;
                for (var b : line) {
                    b.updateConsumption();
                    b.updateTile();
                    if (b instanceof DrillBuild && b.items.total() >= b.block.itemCapacity) {
                        throw new AssertionError("blocked drill " + b.tile);
                    }
                }
            }
            int delivered = core.items.get(item) - baseline;
            check(delivered >= result.getDouble("estimated_per_sec") * 120 * 0.9,
                "insufficient delivery with existing drills: " + delivered + " vs " + result.getDouble("estimated_per_sec"));
        } finally {
            state.tick = clock;
            Time.time = time;
            Time.delta = delta;
        }
    }
}
