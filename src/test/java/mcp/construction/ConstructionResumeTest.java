package mcp.construction;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.combat.CombatTools;
import mcp.mining.AutoMiner;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.StringJoiner;

import static mcp.RegressionSuite.reset;
import static mindustry.Vars.*;

/** 在原版单位队列上区分追加、同格替换、回援暂停和换机中断。 */
public final class ConstructionResumeTest {
    private static final String single = "{plans:[{block:conveyor,x:12,y:12}]}";

    private static JsonValue read(String json) {
        return new JsonReader().parse(json);
    }

    private static JsonValue batch(String input) {
        return read(BuildTools.batchBuild(read(input)));
    }

    private static JsonValue start(String input) {
        return read(ConstructionTask.execute(read(input)));
    }

    private static JsonValue status() {
        return read(ConstructionTask.inspect(null));
    }

    private static JsonValue taskArgs(long id) {
        return read("{task_id:" + id + "}");
    }

    private static JsonValue resume(long id) {
        return read(ConstructionTask.resume(taskArgs(id)));
    }

    private static void receipt(JsonValue result, int before, int after) {
        check(result.getInt("unit_id") == player.unit().id && result.getInt("queue_before") == before
            && result.getInt("queue_after") == after && result.getInt("queued") == after - before, result.toString());
    }

    private static String row(int y, int count) {
        var plans = new StringJoiner(",", "{plans:[", "]}");
        for (int x = 4; x < 4 + count; x++) plans.add("{block:conveyor,x:" + x + ",y:" + y + "}");
        return plans.toString();
    }

    public static void run() {
        Time.delta = 1;
        ordinaryBatches();
        reset();
        rawBatches();
        reset();
        interruption();
        reset();
        int reference = buildWall(false);
        reset();
        int resumed = buildWall(true);
        check(reference == 26 && reference == resumed, "copper " + reference + " vs " + resumed);
        reset();
        lostSite();
        reset();
        boundaries();
        ConstructionTask.reset();
        System.out.println("ConstructionResumeTest OK copper=" + reference + "/" + resumed);
    }

    private static Unit setup() {
        Unit unit = player.unit();
        unit.set(12 * tilesize, 12 * tilesize);
        world.tile(5, 5).setBlock(Blocks.coreShard, unit.team, 0);
        player.bestCore().items.set(Items.copper, 1000);
        return unit;
    }

    private static Unit replace(Unit old) {
        Unit next = UnitTypes.alpha.create(old.team);
        next.set(old.x, old.y);
        player.unit(next);
        next.add();
        return next;
    }

    private static void ordinaryBatches() {
        Unit unit = setup();
        receipt(batch(row(10, 23)), 0, 23);
        receipt(batch(row(14, 19)), 23, 42);
        for (int i = 0; i < 2000 && !unit.plans.isEmpty(); i++) unit.updateBuildLogic();
        check(unit.plans.isEmpty() && player.bestCore().items.get(Items.copper) == 958, "raw cost");
        for (int i = 0; i < 42; i++) {
            check(world.tile(4 + i % 23, i < 23 ? 10 : 14).block() == Blocks.conveyor, "missing belt " + i);
        }
    }

    private static void rawBatches() {
        Unit unit = setup();
        receipt(batch("{dry_run:true,plans:[{block:conveyor,x:12,y:12}]}"), 0, 0);
        var first = batch(row(10, 23));
        receipt(first, 0, 23);
        check(first.getInt("queued") == 23 && unit.plans.size == 23, first.toString());
        BuildPlan[] saved = new BuildPlan[23];
        for (int i = 0; i < saved.length; i++) saved[i] = unit.plans.get(i);
        var overlap = batch(row(10, 1));
        receipt(overlap, 23, 23);
        check(!overlap.getBoolean("ok") && unit.plans.size == 23, "overlap");
        var core = player.bestCore();
        core.items.clear();
        var missing = batch(row(14, 19));
        receipt(missing, 23, 23);
        check(!missing.getBoolean("ok") && missing.get("missing_cost").getInt("copper") == 19
            && unit.plans.size == 23, missing.toString());
        core.items.add(Items.copper, 1000);

        var combat = new CombatTools();
        var miner = new AutoMiner();
        var enemy = UnitTypes.dagger.create(Team.crux);
        enemy.set(8 * tilesize, 6 * tilesize);
        enemy.add();
        state.teams.updateTeamStats();
        combat.configure(read("{enabled:true,intercept:true}"));
        combat.update(unit, false, miner, null, 0);
        check(combat.tracking() && !unit.updateBuilding, combat.status());
        var second = batch(row(14, 19));
        receipt(second, 23, 42);
        combat.beforeLogic();
        unit.updateBuildLogic();
        check(second.getInt("queued") == 19 && unit.plans.size == 42, second.toString());
        for (int i = 0; i < saved.length; i++) check(unit.plans.get(i) == saved[i], "original order");
        enemy.remove();
        state.teams.updateTeamStats();
        combat.update(unit, false, miner, null, 0);
        check(!combat.tracking() && unit.updateBuilding && unit.plans.size == 42, "hold released");
        combat.reset();

        var direct = new BuildPlan(4, 10, 0, Blocks.copperWall);
        unit.addBuild(direct);
        check(unit.plans.size == 42 && !unit.plans.contains(saved[0], true) && unit.plans.last() == direct,
            "vanilla same-cell replacement");
        Unit next = replace(unit);
        check(next.plans.isEmpty() && unit.plans.isEmpty(), "Alpha switch cleared old queue");
        receipt(batch(single), 0, 1);
        check(next.plans.size == 1 && unit.plans.isEmpty(), "new queue");
        unit.remove();
    }

    private static void interruption() {
        Unit unit = setup();
        check(batch(row(9, 2)).getInt("queued") == 2, "manual plans");
        var started = start(single);
        long task = started.getLong("task_id");
        check(started.getInt("queued") == 1 && started.getInt("unit_id") == unit.id, "tracked plan");
        check(!start(row(16, 2)).getBoolean("ok") && unit.plans.size == 3, "second task");
        receipt(batch(row(16, 2)), 3, 5);
        unit.kill();
        check(player.dead(), "vanilla death");
        ConstructionTask.tick();
        check(status().getString("state").equals("invalidated") && status().getBoolean("resumable")
            && status().get("current_unit_id").isNull() && unit.plans.size == 4, "interruption");
        check(!resume(task).getBoolean("ok") && !batch(row(16, 2)).getBoolean("ok"), "dead builder");
        player.clearUnit();
        var noUnit = batch(single);
        check(!noUnit.getBoolean("ok") && noUnit.get("unit_id").isNull() && noUnit.getInt("queued") == 0, "no unit");
        Unit next = replace(unit);
        unit.remove();
        ConstructionTask.tick();
        check(next.plans.isEmpty(), "respawn did not inherit queue");
        check(!start(row(16, 2)).getBoolean("ok") && !resume(task + 1).getBoolean("ok")
            && !read(ConstructionTask.resume(read("{}"))).getBoolean("ok")
            && !read(ConstructionTask.resume(read("{task_id:" + task + ",dry_run:true}"))).getBoolean("ok"),
            "cannot overwrite interrupted task or resume with wrong arguments");
        var manual = new BuildPlan(19, 19, 0, Blocks.copperWall);
        var overlap = new BuildPlan(12, 12, 0, Blocks.conveyor);
        next.addBuild(manual);
        next.addBuild(overlap);
        check(!resume(task).getBoolean("ok") && next.plans.size == 2 && next.plans.last() == overlap,
            "do not adopt an identical plan");
        next.plans.remove(overlap, true);
        var core = player.bestCore();
        core.items.clear();
        check(resume(task).get("missing_cost").getInt("copper") == 1 && status().getBoolean("resumable"),
            "late shortage");
        core.items.add(Items.copper, 1);
        var result = resume(task);
        check(result.getLong("task_id") == task && result.getInt("unit_id") == next.id && result.getInt("resumes") == 1
            && result.getInt("queued") == 1 && next.plans.size == 2 && next.plans.first() == manual, result.toString());
        check(!resume(task).getBoolean("ok") && next.plans.size == 2, "duplicate resume");
        check(read(ConstructionTask.cancel(taskArgs(task))).getBoolean("ok") && !resume(task).getBoolean("ok")
            && next.plans.size == 1 && next.plans.first() == manual, "cancel resumed task");
    }

    private static void frame() {
        ConstructionTask.tick();
        player.unit().updateBuildLogic();
    }

    private static int buildWall(boolean interrupt) {
        Unit unit = setup();
        var core = player.bestCore();
        var started = start("{batch_size:1,plans:[{block:conveyor,x:10,y:10},"
            + "{block:copper-wall-large,x:14,y:14},{block:conveyor,x:18,y:18}]}");
        long task = started.getLong("task_id");
        if (interrupt) {
            for (int i = 0; i < 500; i++) {
                frame();
                if (world.build(14, 14) instanceof ConstructBuild c && c.progress > 0.4f) break;
            }
            var site = (ConstructBuild)world.build(14, 14);
            var built = world.build(10, 10);
            int left = core.items.get(Items.copper);
            check(built != null && site.progress > 0.4f && left < 999, "partially paid construction");
            Unit next = replace(unit);
            unit.remove();
            ConstructionTask.tick();
            check(status().getBoolean("resumable") && status().getInt("completed") == 1, "partial task");
            var reserved = new BuildPlan(18, 18, 0, Blocks.copperWall);
            next.addBuild(reserved);
            check(!resume(task).getBoolean("ok") && next.plans.size == 1 && next.buildPlan() == reserved,
                "revalidate later batches");
            next.plans.remove(reserved, true);
            var result = resume(task);
            check(result.getInt("queued") == 1 && next.buildPlan().progress == site.progress
                && world.build(14, 14) == site && world.build(10, 10) == built && core.items.get(Items.copper) == left,
                result.toString());
        }
        for (int i = 0; i < 1000; i++) frame();
        check(status().getString("state").equals("completed") && status().getInt("completed") == 3
            && player.unit().plans.isEmpty(), status().toString());
        return 1000 - core.items.get(Items.copper);
    }

    private static long switchBuilder() {
        Unit old = player.unit();
        long task = start(single).getLong("task_id");
        replace(old);
        old.remove();
        ConstructionTask.tick();
        check(status().getBoolean("resumable"), "switched builder");
        return task;
    }

    private static void lostSite() {
        Unit old = setup();
        long task = start("{plans:[{block:copper-wall-large,x:14,y:14}]}").getLong("task_id");
        for (int i = 0; i < 100 && world.build(14, 14) == null; i++) frame();
        check(world.build(14, 14) instanceof ConstructBuild, "construction started");
        Unit next = replace(old);
        old.remove();
        ConstructionTask.tick();
        world.tile(14, 14).setAir();
        check(!resume(task).getBoolean("ok") && next.plans.isEmpty(), "do not rebuild destroyed construction");
        ConstructionTask.reset();
    }

    private static void boundaries() {
        setup();
        long task = switchBuilder();
        var tile = world.tile(12, 12);
        tile.setBlock(Blocks.conveyor, player.team(), 2);
        check(!resume(task).getBoolean("ok") && player.unit().plans.isEmpty(), "changed orientation");
        tile.setBlock(Blocks.conveyor, player.team(), 0);
        check(resume(task).getString("state").equals("completed") && player.unit().plans.isEmpty(),
            "completed by teammate");
        tile.setAir();
        task = switchBuilder();
        check(read(ConstructionTask.cancel(taskArgs(task))).getBoolean("ok") && !resume(task).getBoolean("ok"),
            "cancel interrupted task");
        task = switchBuilder();
        Team team = player.team();
        player.team(Team.crux);
        check(!resume(task).getBoolean("ok"), "changed team before tick");
        ConstructionTask.tick();
        player.team(team);
        check(!resume(task).getBoolean("ok") && player.unit().plans.isEmpty(), "changed team");
        task = switchBuilder();
        reset();
        setup();
        check(!resume(task).getBoolean("ok") && player.unit().plans.isEmpty(), "new map");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
