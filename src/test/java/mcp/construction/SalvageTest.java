package mcp.construction;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.world.Build;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** 在 RegressionSuite 的空地图上调用原版建造逻辑。 */
public final class SalvageTest {
    private static final String START = "{action:start,x:14,y:10,radius:0}";
    private final AutoSalvage task = new AutoSalvage();
    private final JsonReader reader = new JsonReader();

    public static void run() {
        var test = new SalvageTest();
        player.unit().set(10 * tilesize, 10 * tilesize);
        world.tile(5, 5).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.unit().core();
        test.selection(core);
        test.cancelAndResume();
        test.invalidations(core);
        test.partialAndRefund(core);
        System.out.println("SalvageTest OK");
    }

    private JsonValue call(String args) {
        var result = reader.parse(task.command(reader.parse(args)));
        check(result.getBoolean("ok"), result.toString());
        return result;
    }

    private JsonValue status() {
        return call("{action:status}").get("salvage");
    }

    private void queue() {
        call(START);
        task.approach(player.unit());
        check(player.unit().plans.size == 1 && task.owns(player.unit().plans.first()), task.status());
    }

    private void selection(CoreBuild core) {
        var u = player.unit();
        world.tile(11, 10).setBlock(Blocks.copperWall, u.team, 0);
        world.tile(12, 10).setBlock(Blocks.copperWall, Team.crux, 0);
        world.tile(13, 10).setBlock(Blocks.duo, Team.derelict, 0);
        world.tile(14, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        world.tile(15, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        world.tile(16, 10).setBlock(Blocks.router, Team.derelict, 0);
        world.build(16, 10).items.add(Items.copper, 1);
        world.tile(17, 10).setBlock(Blocks.titaniumWall, Team.derelict, 0);
        int before = core.items.get(Items.copper);
        core.items.set(Items.copper, core.storageCapacity - 1);
        var preview = reader.parse(task.command(null));
        var selected = preview.get("selected");
        check(preview.getInt("found") == 3 && selected.size == 2, preview.toString());
        check(selected.get(0).getInt("x") == 14 && selected.get(0).getInt("estimated_items") == 1
            && selected.get(1).getInt("x") == 17, preview.toString());
        var totals = preview.get("estimated_by_item");
        check(totals.getInt("copper") == 1 && totals.getInt("titanium") > 0
            && preview.getInt("estimated_items") == 1 + totals.getInt("titanium"), preview.toString());
        boolean oldDerelictRepair = state.rules.derelictRepair;
        try {
            state.rules.derelictRepair = true;
            world.tile(18, 10).setBlock(Blocks.mechanicalDrill, Team.derelict, 0);
            var withDrill = reader.parse(task.command(reader.parse("{action:preview,x:14,y:10,radius:6}")));
            for (var item : withDrill.get("selected")) {
                check(!(item.getInt("x") == 18 && item.getInt("y") == 10),
                    "free-reclaimable derelict drill must not be salvaged: " + withDrill);
            }
        } finally {
            world.tile(18, 10).setAir();
            state.rules.derelictRepair = oldDerelictRepair;
        }
        check(!task.active() && u.plans.isEmpty() && core.items.get(Items.copper) == core.storageCapacity - 1,
            "preview must be read-only");
        core.items.set(Items.copper, before);
    }

    private void cancelAndResume() {
        var u = player.unit();
        queue();
        var pending = u.plans.first();
        String initial = task.status();
        for (String invalid : new String[]{"[]", "{action:1}", "{action:null}", "{action:pause}",
            "{action:start}", "{action:stop,x:14}", "{action:stop,action:stop}", "{action:status,limit:1}",
            "{action:stop,extra:true}", "{x:1}", "{x:-1,y:0}", "{x:4294967310,y:10}", "{limit:0}",
            "{limit:65}", "{limit:1.5}", "{radius:-1}", "{radius:129}", "{radius:\"0\"}", "{radius:false}"}) {
            var result = reader.parse(task.command(reader.parse(invalid)));
            check(!result.getBoolean("ok"), invalid);
        }
        call("{x:17,y:10,radius:0}");
        check(initial.equals(task.status()) && u.plans.size == 1 && u.plans.first() == pending, initial);

        // 即使坐标完全相同，也不能删除手工对象或提前恢复。
        var manual = new BuildPlan(14, 10);
        u.plans.addLast(manual);
        task.pause();
        task.pause();
        task.approach(u);
        check(status().getBoolean("paused") && task.active() && !task.owns(pending) && !task.owns(null)
            && !task.owns(manual) && u.plans.size == 1 && u.plans.first() == manual, task.status());
        u.plans.removeFirst();
        task.approach(u);
        check(!status().getBoolean("paused") && u.plans.size == 1 && u.plans.first() != pending
            && task.owns(u.plans.first()) && u.plans.first().x == 14, task.status());
        u.plans.addLast(manual);
        call("{action:stop}");
        check(!task.active() && status().getInt("cancelled") == 1 && u.plans.first() == manual, task.status());
        u.plans.removeFirst();
        queue();
        u.plans.addLast(manual);
        task.reset();
        check(u.plans.size == 1 && u.plans.removeFirst() == manual && status().getString("state").equals("idle")
            && status().getInt("estimated_items") == 0 && status().getInt("cancelled") == 0, task.status());
    }

    private void invalidations(CoreBuild core) {
        var tile = world.tile(14, 10);
        var u = player.unit();
        queue();
        tile.setBlock(Blocks.copperWall, Team.crux, 0);
        skipped("team_changed");
        tile.setBlock(Blocks.copperWall, Team.derelict, 0);
        queue();
        tile.setBlock(Blocks.copperWall, Team.derelict, 0);
        skipped("replaced");
        queue();
        task.pause();
        tile.setBlock(Blocks.copperWall, Team.derelict, 0);
        task.approach(u);
        skipped("replaced");
        queue();
        tile.setBlock(Blocks.copperWall, Team.derelict, 0);
        Build.beginBreak(u, u.team, 14, 10);
        skipped("unverified_transition");

        tile.setBlock(Blocks.router, Team.derelict, 0);
        queue();
        tile.build.items.add(Items.copper, 1);
        skipped("items_present");
        tile.setBlock(Blocks.copperWall, Team.derelict, 0);
        queue();
        int copper = core.items.get(Items.copper);
        core.items.set(Items.copper, core.storageCapacity);
        skipped("no_refund");
        core.items.set(Items.copper, copper);
        queue();
        u.plans.first().x++;
        skipped("plan_changed");
        queue();
        u.dead = true;
        try {
            task.validate();
            check(!task.active() && u.plans.isEmpty() && status().getString("reason").equals("unit_dead"), task.status());
        } finally {
            u.dead = false;
        }
        task.approach(u);
        check(u.plans.isEmpty(), "no restart after death");
        queue();
        tile.setAir();
        task.validate();
        check(status().getInt("removed") == 1 && status().get("actual_items").isNull(), task.status());
    }

    private void skipped(String reason) {
        var original = world.build(14, 10);
        task.validate();
        check(!task.active() && player.unit().plans.isEmpty() && status().getInt("skipped") == 1
            && status().get("skip_reasons").getInt(reason, 0) == 1, task.status());
        player.unit().updateBuildLogic();
        check(world.build(14, 10) == original, reason);
    }

    private void partialAndRefund(CoreBuild core) {
        var u = player.unit();
        world.tile(14, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        var batch = call("{action:start,x:14,y:10,radius:1,limit:2}");
        check(batch.get("selected").size == 2, batch.toString());
        world.tile(13, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        task.approach(u);
        Time.delta = 1f;
        task.validate();
        u.updateBuildLogic();
        check(world.build(14, 10) instanceof ConstructBuild, "expected real break transition");
        task.pause();
        check(status().get("skip_reasons").getInt("partial") == 1 && status().getBoolean("paused")
            && u.plans.isEmpty(), task.status());
        int copper = core.items.get(Items.copper);
        for (int tick = 0; tick < 300 && task.active(); tick++) {
            task.approach(u);
            task.validate();
            u.updateBuildLogic();
        }
        var end = status();
        int received = core.items.get(Items.copper) - copper;
        check(!task.active() && u.plans.isEmpty() && world.build(15, 10) == null
            && world.build(14, 10) instanceof ConstructBuild && world.build(13, 10).block == Blocks.copperWall,
            task.status());
        check(end.getInt("removed") == 1 && end.getInt("skipped") == 1 && end.get("actual_items").isNull()
            && received > 0 && received < end.get("estimated_by_item").getInt("copper")
            && end.getInt("estimated_items") == batch.getInt("estimated_items"), task.status());
        task.reset();
        check(status().getInt("removed") == 0 && status().get("skip_reasons").size == 0
            && status().get("last_skipped").isNull(), task.status());
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
