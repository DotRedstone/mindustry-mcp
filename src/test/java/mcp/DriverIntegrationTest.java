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
        var carrier = new BotDriver(RearmTest.driverFixture());
        carrier.duty.guard(reader.parse("{enabled:true,x:16,y:12,radius:12}"));
        mode(carrier, "DUTY");
        check(!carrier.rearm.active(), "guard should defer new trips");
        carrier.duty.reset();
        mode(carrier, "SUPPLY");
        check(carrier.lastAction.equals("rearm") && carrier.rearm.active(), carrier.rearm.status());
        carrier.controlAutonomy(reader.parse("{action:pause}"));
        mode(carrier, "PAUSED");
        check(reader.parse(carrier.rearm.status()).getBoolean("paused"), "pause rearm");
        carrier.controlAutonomy(reader.parse("{action:resume}"));
        mode(carrier, "SUPPLY");
        carrier.controlAutonomy(reader.parse("{action:stop}"));
        mode(carrier, "IDLE");
        check(!carrier.rearm.enabled() && !carrier.rearm.active(), "stop rearm");
        System.out.println("DriverIntegrationTest OK");
    }
}
