package mcp;

import mcp.combat.CombatTools;
import mcp.construction.ConstructionTask;

import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.Team;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** 复用已初始化的空地图及玩家，不连接服务器，不发送卸货请求。 */
final class AutonomyTest {
    static void run() {
        var reader = new JsonReader();
        var bot = new BotDriver();
        var unit = player.unit();
        unit.set(10 * tilesize, 10 * tilesize);
        world.tile(5, 5).setBlock(Blocks.coreShard, unit.team, 0);
        CoreBuild core = (CoreBuild)world.tile(5, 5).build;
        core.storageCapacity = 4000;
        var ore = world.tile(12, 10);
        ore.setOverlay(Blocks.oreCopper);
        indexer.addIndex(ore);
        var on = reader.parse("{enabled:true}");
        var off = reader.parse("{enabled:false}");
        String result = bot.miner.configure(reader.parse("{enabled:true,item:copper}"));
        check(reader.parse(result).getBoolean("ok"), result);
        bot.update();
        check(unit.mineTile == ore, bot.miner.status());
        bot.setMoveTargetTile(24, 24);
        bot.update();
        check(unit.mineTile == null && !player.shooting, "manual override");
        bot.clearMoveTarget();
        bot.update();
        check(unit.mineTile == ore, "resume after movement");
        var enemy = UnitTypes.dagger.create(Team.crux);
        enemy.set(14 * tilesize, 10 * tilesize);
        enemy.add();
        state.teams.updateTeamStats();
        enemy.team.data().tree().insert(enemy);
        var seen = reader.parse(CombatTools.enemies(null));
        check(seen.getInt("visible_units") == 1 && seen.get("enemies").get(0).getInt("tile_x") == 14, seen.toString());
        bot.combat.configure(on);
        bot.update();
        check(bot.combat.tracking() && !player.shooting && unit.mineTile == null, bot.combat.status());
        bot.combat.configure(reader.parse("{enabled:true,fire:true}"));
        bot.update();
        check(player.shooting, "explicit firing");
        enemy.remove();
        bot.update();
        check(!player.shooting && unit.mineTile == ore, "resume after combat");
        bot.combat.configure(off);
        bot.miner.configure(off);
        check(!player.shooting && unit.mineTile == null, "release");
        world.tile(14, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        world.tile(13, 10).setBlock(Blocks.copperWall, unit.team, 0);
        world.tile(15, 10).setBlock(Blocks.copperWall, Team.crux, 0);
        world.tile(16, 10).setBlock(Blocks.router, Team.derelict, 0);
        world.tile(16, 10).build.items.add(mindustry.content.Items.copper, 1);
        var salvage = bot.salvage;
        String preview = salvage.command(null);
        check(reader.parse(preview).getInt("found") == 1 && !salvage.active(), preview);
        var start = reader.parse("{action:start,radius:10,limit:1}");
        salvage.command(start);
        bot.update();
        check(unit.plans.size == 1 && unit.plans.first().breaking && unit.plans.first().x == 14, "salvage target");
        world.tile(14, 10).setBlock(Blocks.copperWall, unit.team, 0);
        salvage.validate();
        check(unit.plans.isEmpty() && !salvage.active(), "protect replacement");
        world.tile(14, 10).setBlock(Blocks.copperWall, Team.derelict, 0);
        salvage.command(start);
        bot.update();
        salvage.stop();
        check(unit.plans.isEmpty(), "cancel only salvage");
        int copper = core.items.get(mindustry.content.Items.copper);
        salvage.command(start);
        bot.update();
        for (int i = 0; i < 300 && salvage.active(); i++) {
            arc.util.Time.delta = 1f;
            salvage.validate();
            unit.updateBuildLogic();
            bot.update();
        }
        check(world.build(14, 10) == null && core.items.get(mindustry.content.Items.copper) > copper,
            "salvage should refund copper " + salvage.status());
        clearBeforeBuilding(bot, reader, core);
        System.out.println("AutonomyTest OK");
    }

    // 复现指挥会话的两轮清场。机体离开核心时也要保持同一选区，首批完成后仍有障碍。
    private static void clearBeforeBuilding(BotDriver bot, JsonReader reader, CoreBuild core) {
        var unit = player.unit();
        for (int x = 8; x <= 18; x++) {
            for (int y = 12; y <= 17; y++) world.tile(x, y).setBlock(Blocks.conveyor, Team.derelict, 0);
        }
        var router = world.build(16, 10);
        var area = ",x:" + core.tileX() + ",y:" + core.tileY() + ",radius:32,limit:64}";
        var preview = reader.parse("{action:preview" + area);
        var start = reader.parse("{action:start" + area);
        var query = reader.parse("{action:status}");
        bot.duty.guard(reader.parse("{enabled:true,x:10,y:10}"));
        for (int left : new int[]{66, 2, 0}) {
            var scan = reader.parse(bot.salvage.command(preview));
            check(scan.getInt("found") == left && unit.plans.isEmpty(), scan.toString());
            if (left == 0) break;
            int size = Math.min(64, left);
            var batch = reader.parse(bot.salvage.command(start));
            check(batch.get("selected").size == size, batch.toString());
            if (left == 66) {
                bot.beforeLogic();
                bot.update();
                var paused = reader.parse(bot.salvage.command(query)).get("salvage");
                check(paused.getBoolean("paused") && paused.getInt("remaining") == size && unit.plans.isEmpty(),
                    "guard should defer salvage");
                bot.duty.guard(reader.parse("{enabled:false}"));
            }
            for (int tick = 0; tick < 6000 && bot.salvage.active(); tick++) {
                bot.beforeLogic();
                unit.updateBuildLogic();
                bot.update();
            }
            var status = reader.parse(bot.salvage.command(query)).get("salvage");
            check(status.getString("state").equals("completed") && status.getInt("removed") == size,
                status.toString());
        }
        check(world.build(16, 10) == router && router.items.total() == 1
            && world.build(13, 10).team == player.team() && world.build(15, 10).team == Team.crux,
            "protected buildings changed");
        var plan = reader.parse("{plans:[{x:18,y:17,block:copper-wall}],dry_run:false}");
        check(reader.parse(ConstructionTask.validate(plan)).getBoolean("ok") && unit.plans.isEmpty(), "validate cleared site");
        check(reader.parse(ConstructionTask.execute(plan)).getBoolean("ok"), "build on cleared site");
        for (int tick = 0; tick < 300; tick++) {
            ConstructionTask.tick();
            if (unit.plans.isEmpty()) break;
            unit.updateBuildLogic();
        }
        check(reader.parse(ConstructionTask.inspect(null)).getString("state").equals("completed")
            && world.build(18, 17).block == Blocks.copperWall && world.build(18, 17).team == player.team(),
            "construction after salvage");
        ConstructionTask.reset();
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
