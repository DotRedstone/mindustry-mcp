package mcp.construction;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;

import static mindustry.Vars.*;

/** 复用 RegressionSuite 初始化的原版环境，在空地图上驱动原版建造逻辑。 */
public final class ConstructionTaskTest {
    private static final String line = "{batch_size:2,plans:[{block:conveyor,x:10,y:10,rot:1},"
        + "{block:conveyor,x:10,y:11,rotation:1},{block:conveyor,x:10,y:12,rot:1}]}";
    private static final String single = "{plans:[{block:conveyor,x:15,y:10,rot:1}]}";

    private static JsonValue parse(String json) {
        return new JsonReader().parse(json);
    }

    private static JsonValue start(String json) {
        return parse(ConstructionTask.execute(parse(json)));
    }

    private static JsonValue status(String expected) {
        JsonValue report = parse(ConstructionTask.inspect(null));
        check(report.getString("state").equals(expected), report.toString());
        return report;
    }

    private static void buildFrame() {
        Time.delta = 1f;
        ConstructionTask.tick();
        player.unit().updateBuildLogic();
    }

    public static void run() {
        var unit = player.unit();
        unit.set(12 * tilesize, 12 * tilesize);
        world.tile(5, 5).setBlock(Blocks.coreShard, unit.team, 0);
        var core = player.bestCore();
        core.items.clear();
        check(parse(ConstructionTask.validate(parse(line))).get("missing_cost").has("copper"), "missing resources");
        core.items.add(Items.copper, 1000);
        var input = parse(line);
        check(parse(ConstructionTask.validate(input)).getInt("valid_count") == 3, "preview");
        check(input.get("plans").size == 3 && start("{dry_run:true,plans:[{block:conveyor,x:10,y:10}]}").getBoolean("ok"), "dry run");
        for (String invalid : new String[]{
            "{plans:[]}", "{batch_size:0,plans:[{block:conveyor,x:10,y:10}]}",
            "{plans:[{block:conveyor,x:10,y:10,rot:1,rotation:2}]}",
            "{plans:[{block:conveyor,x:10.5,y:10}]}",
            "{batch_size:1,plans:[{block:conveyor,x:10,y:10},{block:conveyor,x:11,y:10,rot:2}]}",
            "{batch_size:1,plans:[{block:conveyor,x:10,y:10},{block:conveyor,x:10,y:10}]}",
            "{batch_size:1,plans:[{block:conveyor,x:10,y:10},{block:titanium-conveyor,x:11,y:10}]}"
        }) check(!start(invalid).getBoolean("ok"), invalid);
        check(unit.plans.isEmpty(), "preview or failure queued work");
        status("idle");

        core.items.add(Items.lead, 100);
        core.items.add(Items.graphite, 100);
        world.tile(25, 10).setBlock(Blocks.itemBridge, unit.team, 0);
        var configured = start("{plans:[{block:sorter,x:21,y:10,config_item:copper},"
            + "{block:bridge-conveyor,x:22,y:10,bridge_to:[25,10]}]}");
        check(configured.getBoolean("ok") && unit.plans.first().config == Items.copper
            && new arc.math.geom.Point2(3, 0).equals(unit.plans.last().config), configured.toString());
        ConstructionTask.cancel(null);
        configurations();
        var started = start(line);
        check(started.getInt("queued") == 2 && unit.plans.size == 2, started.toString());
        check(!start(single).getBoolean("ok") && unit.plans.size == 2, "second task");
        check(parse(ConstructionTask.validate(parse(single))).getBoolean("ok")
            && status("running").getLong("task_id") == started.getLong("task_id"), "preview preserved active task");
        boolean secondBatch = false;
        for (int i = 0; i < 300; i++) {
            Time.delta = 1f;
            ConstructionTask.tick();
            if (!unit.plans.isEmpty() && unit.plans.first().y == 12) {
                secondBatch = true;
                check(world.build(10, 10).rotation == 1 && world.build(10, 11).rotation == 1, "premature second batch");
            }
            unit.updateBuildLogic();
        }
        check(secondBatch && status("completed").getInt("completed") == 3 && unit.plans.isEmpty(), "batch completion");
        check(start(line).getInt("queued") == 0, "idempotent replay");
        world.tile(10, 11).setAir();
        check(parse(ConstructionTask.validate(parse(line))).get("total_cost").getInt("copper") == 1, "charge only missing");
        check(start(line).getInt("queued") == 1 && unit.plans.first().y == 11, "resume missing target");
        for (int i = 0; i < 100; i++) buildFrame();
        status("completed");

        String split = "{batch_size:1,plans:[{block:conveyor,x:18,y:10},{block:conveyor,x:19,y:10}]}";
        check(start(split).getInt("queued") == 1, "first batch");
        var reserved = new BuildPlan(19, 10, 0, Blocks.copperWall);
        unit.addBuild(reserved);
        world.tile(18, 10).setBlock(Blocks.conveyor, unit.team, 0);
        ConstructionTask.tick();
        check(status("blocked").getString("reason").contains("overlaps") && unit.plans.first() == reserved, "late reservation");
        unit.plans.remove(reserved, true);
        world.tile(18, 10).setAir();
        start(split);
        core.items.clear();
        world.tile(18, 10).setBlock(Blocks.conveyor, unit.team, 0);
        ConstructionTask.tick();
        check(status("blocked").get("failure").get("missing_cost").has("copper") && unit.plans.isEmpty(), "late shortage");
        core.items.add(Items.copper, 1000);
        check(start(split).getInt("queued") == 1, "resume after shortage");
        world.tile(18, 10).setAir();
        world.tile(19, 10).setBlock(Blocks.conveyor, unit.team, 0);
        ConstructionTask.tick();
        check(status("blocked").getInt("remaining") == 1, "recheck previously verified targets");

        var manual = new BuildPlan(20, 20, 0, Blocks.copperWall);
        unit.addBuild(manual);
        check(start(single).getInt("queued") == 1, "unrelated manual queue");
        check(!parse(ConstructionTask.cancel(parse("{task_id:-1}"))).getBoolean("ok") && unit.plans.size == 2, "stale cancel");
        ConstructionTask.cancel(null);
        check(unit.plans.size == 1 && unit.plans.first() == manual, "preserve manual queue");
        unit.plans.remove(manual, true);
        String wall = "{plans:[{block:copper-wall-large,x:15,y:10}]}";
        start(wall);
        for (int i = 0; i < 50 && !(world.build(15, 10) instanceof ConstructBuild); i++) buildFrame();
        check(world.build(15, 10) instanceof ConstructBuild, ConstructionTask.inspect(null));
        ConstructionTask.cancel(null);
        check(unit.plans.isEmpty() && world.build(15, 10) instanceof ConstructBuild, "cancel left construction intact");
        var resumed = start(wall);
        check(resumed.getBoolean("ok"), resumed.toString());
        for (int i = 0; i < 600; i++) buildFrame();
        status("completed");

        world.tile(15, 10).setAir();
        start(single);
        world.tile(15, 10).setBlock(Blocks.conveyor, unit.team, 2);
        ConstructionTask.tick();
        check(status("blocked").getInt("completed") == 0 && unit.plans.isEmpty(), "wrong rotation");
        world.tile(15, 10).setAir();
        start(single);
        world.tile(15, 10).setBlock(Blocks.conveyor, Team.crux, 1);
        ConstructionTask.tick();
        check(status("blocked").getInt("completed") == 0, "enemy building");
        world.tile(15, 10).setAir();
        start(single);
        world.tile(15, 10).setBlock(Blocks.router, unit.team, 0);
        ConstructionTask.tick();
        check(status("blocked").getInt("completed") == 0, "different block");
        world.tile(15, 10).setAir();

        start(single);
        long now = System.nanoTime() / 1_000_000;
        for (int i = 0; i < 3; i++) {
            unit.plans.removeFirst();
            ConstructionTask.tick(now);
            check(unit.plans.isEmpty(), "sync grace");
            now += 1100;
            ConstructionTask.tick(now);
        }
        check(status("blocked").getInt("retries") == 2 && unit.plans.isEmpty(), "bounded retries");
        start(single);
        ConstructionTask.tick(now + 61_000);
        status("timed_out");
        check(unit.plans.isEmpty(), "timeout cleanup");

        start(single);
        var held = unit.buildPlan();
        unit.updateBuilding = false;
        ConstructionTask.tick(now + 20_000);
        ConstructionTask.tick(now + 110_000);
        check(status("running").getBoolean("construction_paused") && unit.buildPlan() == held, "hold budget");
        unit.updateBuilding = true;
        ConstructionTask.tick(now + 110_000);
        ConstructionTask.tick(now + 145_000);
        check(!status("running").getBoolean("construction_paused") && unit.buildPlan() == held, "resume budget");
        ConstructionTask.tick(now + 152_000);
        status("timed_out");

        start(single);
        var replacement = new BuildPlan(15, 10, 1, Blocks.conveyor);
        unit.addBuild(replacement);
        ConstructionTask.tick(now);
        ConstructionTask.tick(now + 1100);
        check(status("blocked").getInt("queued") == 0 && unit.plans.first() == replacement, "manual replacement");
        unit.plans.remove(replacement, true);
        start(single);
        player.unit(UnitTypes.alpha.create(unit.team));
        player.unit().add();
        player.unit().addBuild(replacement);
        unit.addBuild(manual);
        ConstructionTask.tick();
        status("invalidated");
        check(unit.plans.size == 1 && unit.plans.first() == manual && player.unit().plans.first() == replacement, "respawn");
        player.unit().plans.remove(replacement, true);
        start(single);
        player.unit().addBuild(manual);
        ConstructionTask.reset();
        status("idle");
        check(player.unit().plans.size == 1 && player.unit().plans.first() == manual, "reset");
        player.unit().plans.remove(manual, true);
        // 炮塔开火/索敌会改变 rotation，不应被误判为已验收建筑变更。
        player.bestCore().items.set(Items.copper, 200);
        player.bestCore().items.set(Items.lead, 200);
        var turretStart = start("{plans:[{block:scatter,x:18,y:16,rotation:0}]}");
        check(turretStart.getBoolean("ok"), "scatter start failed: " + turretStart);
        world.tile(18, 16).setBlock(Blocks.scatter, player.team(), 0);
        ConstructionTask.tick();
        status("completed");
        world.build(18, 16).rotation = 2;
        var turretReport = parse(ConstructionTask.inspect(null));
        var turretPlan = turretReport.get("plans").get(0);
        check(turretPlan.getBoolean("built") && turretPlan.get("conflict").isNull(),
            "turret rotation drift should not conflict: " + turretReport);
        ConstructionTask.reset();
        world.tile(18, 16).setAir();
        unit.remove();
        check(start(single).getInt("queued") == 1, "before map change");
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        ConstructionTask.tick();
        status("idle");
        check(player.unit().plans.isEmpty(), "map change");
        System.out.println("ConstructionTaskTest OK");
    }

    private static void configurations() {
        var unit = player.unit();
        var sorter = world.tile(21, 10);
        var source = world.tile(22, 10);
        var target = world.tile(25, 10);
        String item = "{plans:[{block:sorter,x:21,y:10,config_item:copper}]}";
        String bridge = "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[25,10]}]}";
        for (String invalid : new String[]{
            "{plans:[{block:conveyor,x:21,y:10,config_item:copper}]}",
            "{plans:[{block:sorter,x:21,y:10,config_item:unknown}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[25,10],config_item:copper}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[21,10]}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[22,10]}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[25,11]}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:12,bridge_to:[25,12]},"
                + "{block:bridge-conveyor,x:25,y:12,bridge_to:[25,15]},"
                + "{block:bridge-conveyor,x:25,y:15,bridge_to:[22,15]},"
                + "{block:bridge-conveyor,x:22,y:15,bridge_to:[22,12]}]}",
            "{plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[25,10]},"
                + "{block:bridge-conveyor,x:25,y:10,bridge_to:[22,10]}]}"
        }) {
            check(!parse(ConstructionTask.validate(parse(invalid))).getBoolean("ok")
                && !start(invalid).getBoolean("ok") && unit.plans.isEmpty(), invalid);
        }

        sorter.setBlock(Blocks.sorter, unit.team, 0);
        SorterBuild filter = (SorterBuild)sorter.build;
        filter.sortItem = Items.lead;
        var wrongItem = start(item);
        check(!parse(ConstructionTask.validate(parse(item))).getBoolean("ok")
            && wrongItem.getString("error").contains("config_item") && filter.sortItem == Items.lead
            && wrongItem.get("plan").getString("actual_config_item").equals("lead")
            && unit.plans.isEmpty(), "preserve existing filter");
        filter.sortItem = Items.copper;
        check(start(item).getInt("completed") == 1 && unit.plans.isEmpty(), "accept existing filter");
        sorter.setAir();
        check(start(item).getInt("queued") == 1, "new sorter");
        long now = System.nanoTime() / 1_000_000;
        sorter.setBlock(Blocks.sorter, unit.team, 0);
        filter = (SorterBuild)sorter.build;
        ConstructionTask.tick(now);
        check(status("running").getInt("completed") == 0 && unit.plans.isEmpty(), "wait for item sync");
        filter.sortItem = Items.copper;
        ConstructionTask.tick(now + 500);
        check(status("completed").get("plans").get(0).getString("actual_config_item").equals("copper"), "item sync");
        sorter.setAir();
        start(item);
        sorter.setBlock(Blocks.sorter, unit.team, 0);
        filter = (SorterBuild)sorter.build;
        filter.sortItem = Items.lead;
        ConstructionTask.tick(now);
        ConstructionTask.tick(now + 2100);
        check(status("blocked").getString("reason").contains("config_item") && filter.sortItem == Items.lead
            && unit.plans.isEmpty(), "wrong new filter");
        sorter.setAir();

        source.setBlock(Blocks.itemBridge, unit.team, 0);
        ItemBridgeBuild sender = (ItemBridgeBuild)source.build;
        sender.link = sorter.pos();
        check(!parse(ConstructionTask.validate(parse(bridge))).getBoolean("ok")
            && start(bridge).getString("error").contains("bridge_to") && sender.link == sorter.pos()
            && unit.plans.isEmpty(), "preserve existing link");
        sender.link = target.pos();
        check(start(bridge).getInt("completed") == 1 && unit.plans.isEmpty(), "accept existing link");
        ((ItemBridgeBuild)target.build).link = source.pos();
        check(!start(bridge).getBoolean("ok"), "reject reverse link");
        ((ItemBridgeBuild)target.build).link = -1;
        source.setAir();
        start(bridge);
        source.setBlock(Blocks.itemBridge, unit.team, 0);
        sender = (ItemBridgeBuild)source.build;
        sender.link = sorter.pos();
        ConstructionTask.tick(now);
        check(status("running").getInt("completed") == 0 && unit.plans.isEmpty(), "wait for link sync");
        ConstructionTask.tick(now + 2100);
        var mismatch = status("blocked").get("plans").get(0);
        check(mismatch.get("actual_bridge_to").getInt(0) == sorter.x && mismatch.get("bridge_to").getInt(0) == target.x
            && sender.link == sorter.pos() && unit.plans.isEmpty(), "wrong new link");
        source.setAir();
        target.setAir();
        check(!parse(ConstructionTask.validate(parse(bridge))).getBoolean("ok")
            && start(bridge).getString("error").contains("bridge_to") && unit.plans.isEmpty(), "missing receiver");

        String chain = "{batch_size:1,plans:[{block:bridge-conveyor,x:22,y:10,bridge_to:[25,10]},"
            + "{block:bridge-conveyor,x:25,y:10,bridge_to:[28,10]},{block:bridge-conveyor,x:28,y:10},"
            + "{block:sorter,x:21,y:10,config_item:copper}]}";
        check(parse(ConstructionTask.validate(parse(chain))).getBoolean("ok") && unit.plans.isEmpty(), "chain preview");
        var started = start(chain);
        check(started.getInt("queued") == 1 && unit.plans.first().x == 28, started.toString());
        for (int i = 0; i < 1000; i++) buildFrame();
        check(status("completed").getInt("completed") == 4 && ((ItemBridgeBuild)source.build).link == target.pos()
            && ((ItemBridgeBuild)target.build).link == world.tile(28, 10).pos() && sorter.build.config() == Items.copper,
            "receiver-first chain and filter");
        check(start(chain).getInt("queued") == 0, "idempotent configured replay");
        source.setAir();
        check(start(chain).getInt("queued") == 1, "resume configured chain");
        ((SorterBuild)sorter.build).sortItem = Items.lead;
        for (int i = 0; i < 300; i++) buildFrame();
        check(status("blocked").getString("reason").contains("config_item") && sorter.build.config() == Items.lead
            && unit.plans.isEmpty(), "recheck previously verified configuration");
        for (int x : new int[]{21, 22, 25, 28}) world.tile(x, 10).setAir();

        // FIFO 队列续排与 cancel 清空验证
        world.tile(15, 10).setAir();
        world.tile(16, 10).setAir();
        var q1 = ConstructionTask.executeOrQueue(java.util.List.of(new BuildPlan(15, 10, 1, Blocks.conveyor)), false);
        var q2 = ConstructionTask.executeOrQueue(java.util.List.of(new BuildPlan(16, 10, 1, Blocks.conveyor)), false);
        check(q1.getBool("ok", false) && "running".equals(q1.getString("state")), "q1 start: " + q1);
        check(q2.getBool("ok", false) && "queued".equals(q2.getString("state"))
            && q2.getInt("queue_position", 0) == 1 && q2.getInt("pending_tasks", 0) == 1, "q2 queue: " + q2);
        for (int i = 0; i < 400; i++) buildFrame();
        check(status("completed").getInt("pending_tasks") == 0
            && world.build(15, 10) != null && world.build(15, 10).block == Blocks.conveyor
            && world.build(16, 10) != null && world.build(16, 10).block == Blocks.conveyor,
            "FIFO queued build did not finish");
        world.tile(15, 10).setAir();
        world.tile(16, 10).setAir();
        ConstructionTask.executeOrQueue(java.util.List.of(new BuildPlan(15, 10, 1, Blocks.conveyor)), false);
        ConstructionTask.executeOrQueue(java.util.List.of(new BuildPlan(16, 10, 1, Blocks.conveyor)), false);
        var cancelled = parse(ConstructionTask.cancel(null));
        check(cancelled.getBoolean("ok") && cancelled.getInt("pending_tasks") == 0, "cancel clears pending queue: " + cancelled);
        world.tile(15, 10).setAir();
        world.tile(16, 10).setAir();
        ConstructionTask.reset();
        // 验证运行中任务的未建批次与 FIFO 排队任务均计入 Plans.reservations
        world.tile(15, 10).setAir();
        world.tile(16, 10).setAir();
        String multi = "{batch_size:2,plans:[{block:conveyor,x:10,y:10,rot:0},{block:conveyor,x:11,y:10,rot:0},"
            + "{block:conveyor,x:12,y:10,rot:0},{block:conveyor,x:13,y:10,rot:0}]}";
        for (int x = 10; x <= 14; x++) world.tile(x, 10).setAir();
        var m = start(multi);
        check(m.getBoolean("ok") && m.getInt("queued") == 2, "multi start: " + m);
        var qTask = ConstructionTask.executeOrQueue(java.util.List.of(new BuildPlan(14, 10, 0, Blocks.conveyor)), false);
        check(qTask.getBool("ok", false) && "queued".equals(qTask.getString("state")), "qTask: " + qTask);
        var resv = mcp.core.Plans.reservations(player.unit());
        check(resv.containsKey(world.tile(12, 10)) && resv.containsKey(world.tile(13, 10))
            && resv.containsKey(world.tile(14, 10)), "missing deferred/FIFO task reservations: " + resv.keySet());
        for (int i = 0; i < 600; i++) buildFrame();
        check(status("completed").getInt("pending_tasks") == 0
            && world.build(13, 10) != null && world.build(14, 10) != null,
            "deferred + FIFO tasks did not complete cleanly");
        for (int x = 10; x <= 14; x++) world.tile(x, 10).setAir();
        ConstructionTask.reset();
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
