package mcp;

import mcp.combat.CombatTools;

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
        System.out.println("AutonomyTest OK");
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
