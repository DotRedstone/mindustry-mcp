package mcp;

import mcp.logistics.RearmTest;
import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;

import static mindustry.Vars.*;

/** 跨模块验证接管与恢复。调用顺序和线上客户端的原版逻辑前后钩子一致。 */
final class DriverIntegrationTest {
    private static final JsonReader reader = new JsonReader();

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void mode(BotDriver bot, String expected) {
        bot.beforeLogic();
        bot.update();
        check(reader.parse(bot.autonomy.status()).getString("mode").equals(expected), bot.autonomy.status());
    }

    static void run() {
        var bot = new BotDriver();
        var u = player.unit();
        u.set(12 * tilesize, 12 * tilesize);
        u.health = u.maxHealth;
        bot.duty.guard(reader.parse("{enabled:true,x:16,y:12,radius:12}"));
        bot.retreat.configure(reader.parse("{enabled:true,x:3,y:3}"));
        mode(bot, "DUTY");
        check(u.vel.x > 0 && !player.shooting, "guard without firing");
        var foe = UnitTypes.dagger.create(Team.crux);
        foe.set(15 * tilesize, 12 * tilesize);
        foe.add();
        state.teams.updateTeamStats();
        foe.team.data().tree().insert(foe);
        bot.combat.configure(reader.parse("{enabled:true,fire:true,chase:true}"));
        mode(bot, "COMBAT");
        check(player.shooting && u.vel.x < 0 && player.mouseX > u.x, "aim retained during retreat");
        u.health = u.maxHealth * 0.2f;
        mode(bot, "RETREAT");
        check(!player.shooting, "withdrawal releases weapons");
        foe.remove();
        bot.setMoveTargetTile(22, 12);
        mode(bot, "MOVE");
        bot.clearMoveTarget();
        u.health = u.maxHealth * 0.5f;
        mode(bot, "RETREAT");
        u.health = u.maxHealth;
        mode(bot, "DUTY");
        bot.controlAutonomy(reader.parse("{action:pause}"));
        mode(bot, "PAUSED");
        bot.controlAutonomy(reader.parse("{action:resume}"));
        mode(bot, "DUTY");

        u.remove();
        var replacement = UnitTypes.alpha.create(player.team());
        replacement.set(3 * tilesize, 3 * tilesize);
        player.unit(replacement);
        replacement.add();
        mode(bot, "DUTY");
        check(replacement.vel.x > 0 && replacement.vel.y > 0, "return after respawn");
        bot.setMoveTargetTile(20, 20);
        var manual = new BuildPlan(21, 21, 0, Blocks.conveyor);
        replacement.addBuild(manual);
        bot.controlAutonomy(reader.parse("{action:stop}"));
        mode(bot, "BUILD");
        check(!bot.duty.active() && !player.shooting && replacement.plans.first() == manual, "keep manual plan");
        replacement.plans.remove(manual, true);
        mode(bot, "MOVE");
        bot.clearMoveTarget();
        mode(bot, "IDLE");
        bot.duty.patrol(reader.parse("{enabled:true,points:[[12,12],[19,10]]}"));
        mode(bot, "DUTY");
        bot.reset();
        mode(bot, "IDLE");
        check(!bot.duty.active() && !bot.autonomy.paused(), "no stale duty");
        interceptOverrides(bot);
        interceptRearm();
        System.out.println("DriverIntegrationTest OK");
    }

    private static void interceptRearm() {
        var fixture = new RearmTest();
        var carrier = new BotDriver(fixture.driverFixture());
        carrier.duty.guard(reader.parse("{enabled:true,x:16,y:12,radius:12}"));
        mode(carrier, "DUTY");
        check(!carrier.rearm.active(), "guard should defer new trips");
        carrier.duty.reset();
        mode(carrier, "SUPPLY");
        check(carrier.lastAction.equals("rearm") && carrier.rearm.active(), carrier.rearm.status());
        check(fixture.withdrawals() == 1, "withdraw once before interception");
        var enemy = UnitTypes.dagger.create(Team.crux);
        enemy.set(7 * tilesize, 3 * tilesize);
        enemy.add();
        state.teams.updateTeamStats();
        carrier.combat.configure(reader.parse("{enabled:true,intercept:true,fire:true}"));
        mode(carrier, "COMBAT");
        check(player.shooting && reader.parse(carrier.rearm.status()).getBoolean("paused"),
            "interrupt ammo delivery while waiting for cargo");
        enemy.remove();
        mode(carrier, "SUPPLY");
        check(!player.shooting && carrier.lastAction.equals("rearm") && fixture.withdrawals() == 1,
            "resume order without another withdrawal");
        carrier.controlAutonomy(reader.parse("{action:pause}"));
        mode(carrier, "PAUSED");
        check(reader.parse(carrier.rearm.status()).getBoolean("paused"), "pause rearm");
        carrier.controlAutonomy(reader.parse("{action:resume}"));
        mode(carrier, "SUPPLY");
        carrier.controlAutonomy(reader.parse("{action:stop}"));
        mode(carrier, "IDLE");
        check(!carrier.rearm.enabled() && !carrier.rearm.active(), "stop rearm");
    }

    private static void interceptOverrides(BotDriver bot) {
        var u = player.unit();
        u.set(28 * tilesize, 15 * tilesize);
        bot.duty.guard(reader.parse("{enabled:true,x:28,y:15,radius:2}"));
        bot.retreat.configure(reader.parse("{enabled:true,x:29,y:29}"));
        var foe = UnitTypes.flare.create(Team.crux);
        foe.set(4 * tilesize, 14 * tilesize);
        foe.add();
        state.teams.updateTeamStats();
        var config = reader.parse("{enabled:true,intercept:true,x:4,y:15,protect_radius:3,fire:true}");
        bot.combat.configure(config);
        mode(bot, "COMBAT");
        check(u.vel.x < 0 && !player.shooting && bot.combat.movement().within(4 * tilesize, 15 * tilesize, 3 * tilesize + 0.001f),
            bot.combat.status());
        u.set(10 * tilesize, 15 * tilesize);
        mode(bot, "COMBAT");
        check(player.shooting && u.mounts[0].shoot, "engage in range");
        bot.setMoveTargetTile(18, 14);
        mode(bot, "MOVE");
        check(!player.shooting && u.updateBuilding && control.input.isBuilding, "manual release");
        bot.clearMoveTarget();
        bot.combat.configure(reader.parse("{enabled:true,intercept:true,x:4,y:15}"));
        mode(bot, "COMBAT");
        check(!player.shooting && !u.mounts[0].shoot, "intercept does not grant fire permission");

        var wall = world.tile(9, 15);
        wall.setBlock(Blocks.copperWall, u.team, 0);
        var manual = new BuildPlan(11, 15, 0, Blocks.conveyor);
        u.addBuild(new BuildPlan(9, 15));
        u.addBuild(manual);
        bot.combat.configure(config);
        mode(bot, "COMBAT");
        String before = bot.combat.status();
        for (String invalid : new String[]{"intercept:1", "intercept:true,x:4", "intercept:true,x:4.5,y:3",
            "intercept:true,x:32,y:4", "intercept:true,protect_radius:0", "intercept:true,protect_radius:129",
            "intercept:true,protect_radius:null", "protect_radius:5"}) {
            var result = bot.combat.configure(reader.parse("{enabled:true," + invalid + "}"));
            check(!reader.parse(result).getBoolean("ok") && bot.combat.status().equals(before)
                && player.shooting && !u.updateBuilding && u.plans.size == 2, invalid);
        }
        wall.setAir();
        wall.setBlock(Blocks.copperWall, u.team, 0);
        bot.controlAutonomy(reader.parse("{action:pause}"));
        mode(bot, "BUILD");
        check(!player.shooting && u.updateBuilding && control.input.isBuilding
            && u.plans.size == 1 && u.buildPlan() == manual, "do not break a replacement");
        bot.controlAutonomy(reader.parse("{action:resume}"));
        mode(bot, "COMBAT");
        u.health = u.maxHealth * 0.2f;
        mode(bot, "RETREAT");
        check(!player.shooting && !u.updateBuilding && u.buildPlan() == manual, "withdraw with queue");
        u.health = u.maxHealth;
        mode(bot, "COMBAT");
        state.rules.fog = true;
        mode(bot, "BUILD");
        check(!player.shooting && u.updateBuilding, "stop on lost vision");
        state.rules.fog = false;
        bot.combat.configure(config);
        mode(bot, "COMBAT");
        foe.set(8 * tilesize, 14 * tilesize);
        mode(bot, "BUILD");
        check(!player.shooting && u.buildPlan() == manual, "do not chase beyond protection zone");
        u.plans.remove(manual, true);
        mode(bot, "DUTY");
        check(u.vel.x > 0, "return to guard");
        foe.set(4 * tilesize, 14 * tilesize);
        state.teams.updateTeamStats();
        bot.combat.configure(config);
        mode(bot, "COMBAT");
        u.remove();
        var next = UnitTypes.alpha.create(player.team());
        next.set(9 * tilesize, 14 * tilesize);
        player.unit(next);
        next.add();
        mode(bot, "COMBAT");
        check(u.updateBuilding && !next.updateBuilding && player.shooting, "rebind after respawn");
        bot.controlAutonomy(reader.parse("{action:stop}"));
        mode(bot, "IDLE");
        check(next.updateBuilding && control.input.isBuilding && !player.shooting && !bot.combat.interceptEnabled(), "stop");
        foe.remove();
    }
}
