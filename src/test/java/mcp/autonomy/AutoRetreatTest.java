package mcp.autonomy;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.Team;
import mindustry.gen.Unit;

import static mindustry.Vars.*;

/** 由 RegressionSuite 在 reset 后调用。血量和设施供给由测试模拟同步。 */
public final class AutoRetreatTest {
    private static final JsonReader reader = new JsonReader();

    public static void run() {
        var mode = new AutoRetreat();
        var u = player.unit();
        u.set(20 * tilesize, 20 * tilesize);
        u.health = u.maxHealth / 4;
        check(mode.update(u) == null && !mode.retreating(), mode.status());
        configure(mode, "{enabled:true,retreat_pct:25,resume_pct:75,x:0,y:31}");
        var goal = mode.update(u);
        check(mode.retreating() && goal != null && goal.getX() == 0 && goal.getY() == 31 * tilesize, mode.status());
        check(u.x == 20 * tilesize && u.y == 20 * tilesize && u.health == u.maxHealth / 4
            && u.plans.isEmpty() && !player.shooting, "decision must not drive the unit");
        String previous = mode.status();
        for (String input : new String[]{"{}", "{enabled:1}", "{enabled:true,x:1}", "{enabled:true,y:2}",
            "{enabled:true,x:0.5,y:4}", "{enabled:true,x:32,y:0}", "{enabled:true,x:0,y:-1}",
            "{enabled:true,retreat_pct:0}", "{enabled:true,resume_pct:101}", "{enabled:true,retreat_pct:80}",
            "{enabled:false,retreat_pct:90,resume_pct:20}", "{enabled:true,resume_pct:\"75\"}"}) {
            check(!reader.parse(mode.configure(reader.parse(input))).getBoolean("ok")
                && previous.equals(mode.status()), input);
        }
        u.health = u.maxHealth / 2;
        u.set(goal);
        check(mode.update(u) == null && mode.retreating() && phase(mode, "waiting"), mode.status());
        configure(mode, "{enabled:true,retreat_pct:25,resume_pct:75,x:0,y:31}");
        check(mode.update(u) == null && mode.retreating(), "reconfigure inside hysteresis");
        u.health = 3 * u.maxHealth / 4;
        check(mode.update(u) == null && !mode.retreating() && reason(mode, "recovered"), mode.status());
        u.health = u.maxHealth / 2;
        check(mode.update(u) == null && !mode.retreating(), mode.status());
        u.health = u.maxHealth / 4;
        mode.update(u);
        mode.respawn();
        check(!mode.retreating() && status(mode).get("target_tile").isNull() && status(mode).getBoolean("enabled"),
            mode.status());
        var replacement = UnitTypes.alpha.create(u.team);
        replacement.add();
        replacement.health = replacement.maxHealth / 2;
        check(mode.update(replacement) == null && !mode.retreating(), mode.status());
        replacement.health = replacement.maxHealth / 4;
        check(mode.update(replacement) != null && status(mode).getDouble("resume_pct") == 75, mode.status());
        replacement.remove();
        var ground = UnitTypes.dagger.create(u.team);
        ground.add();
        ground.health = 1;
        check(mode.update(ground) == null && !mode.retreating(), mode.status());
        ground.remove();
        mode.reset();
        check(!status(mode).getBoolean("enabled") && status(mode).get("safe_tile").isNull()
            && status(mode).getDouble("retreat_pct") == 30, mode.status());

        facilities(mode, u);
        shelterRelease(mode, u);
        evasion(mode, u);
        configure(mode, "{enabled:false}");
        check(!mode.retreating() && phase(mode, "off") && mode.update(u) == null, mode.status());
        System.out.println("AutoRetreatTest OK");
    }

    private static void facilities(AutoRetreat mode, Unit u) {
        u.set(-3 * tilesize, 12 * tilesize);
        configure(mode, "{enabled:true}");
        var edge = mode.update(u);
        check(edge != null && edge.getX() == 0 && reason(mode, "return_to_map"), mode.status());
        u.set(12 * tilesize, 12 * tilesize);
        mode.respawn();
        check(mode.update(u) == null && mode.retreating() && reason(mode, "no_safe_site"), mode.status());
        world.tile(9, 9).setBlock(Blocks.coreShard, u.team, 0);
        var core = world.build(9, 9);
        check(mode.update(u) == null, "waiting should throttle searches");
        for (int i = 0; i < 12; i++) mode.update(u);
        check(mode.update(u) == core && reason(mode, "core_shelter"), mode.status());
        u.set(core);
        for (int i = 0; i < 25; i++) {
            check(mode.update(u) == null && mode.retreating() && phase(mode, "waiting")
                && u.health == u.maxHealth / 4, mode.status());
        }
        world.tile(14, 14).setBlock(Blocks.mender, u.team, 0);
        world.tile(16, 16).setBlock(Blocks.repairPoint, u.team, 0);
        var point = world.build(16, 16);
        point.potentialEfficiency = 0;
        world.tile(24, 24).setBlock(Blocks.unitRepairTower, u.team, 0);
        var tower = world.build(24, 24);
        tower.potentialEfficiency = 1;
        for (int i = 0; i < 12; i++) mode.update(u);
        check(mode.update(u) == tower && reason(mode, "repair_facility"), mode.status());
        point.potentialEfficiency = 1;
        tower.enabled = false;
        check(mode.update(u) == point, mode.status());
        u.set(point);
        check(mode.update(u) == null && mode.retreating() && reason(mode, "repair_facility"), mode.status());
        world.tile(16, 16).setBlock(Blocks.repairPoint, Team.crux, 0);
        world.build(16, 16).potentialEfficiency = 1;
        check(mode.update(u) == core, mode.status());
        world.tile(9, 9).setAir();
        check(mode.update(u) == null && mode.retreating() && reason(mode, "no_safe_site"), mode.status());
        tower.enabled = true;
        for (int i = 0; i < 12; i++) mode.update(u);
        check(mode.update(u) == tower, mode.status());
        tower.potentialEfficiency = 0;
        check(mode.update(u) == null && reason(mode, "no_safe_site"), mode.status());
        u.health = u.maxHealth;
        check(mode.update(u) == null && !mode.retreating(), mode.status());
    }

    private static void shelterRelease(AutoRetreat mode, Unit u) {
        world.tile(16, 16).setAir();
        world.tile(24, 24).setAir();
        world.tile(9, 9).setBlock(Blocks.coreShard, u.team, 0);
        var core = world.build(9, 9);
        mode.reset();
        configure(mode, "{enabled:true,retreat_pct:30,resume_pct:80}");
        u.set(core);
        u.health = u.maxHealth * 0.2f;
        // 到达核心后前 179 帧继续等待，满 180 帧仍无修理设施且未回血则释放撤退锁。
        for (int i = 0; i < 179; i++) {
            check(mode.update(u) == null && mode.retreating() && phase(mode, "waiting")
                && reason(mode, "core_shelter"), "frame " + i + ": " + mode.status());
        }
        check(mode.update(u) == null && !mode.retreating() && reason(mode, "no_repair_facility"),
            "must release after shelter timeout: " + mode.status());
        // 释锁后不抖动重触发。
        for (int i = 0; i < 30; i++) {
            check(mode.update(u) == null && !mode.retreating() && reason(mode, "no_repair_facility"),
                "released must stay unlocked: " + mode.status());
        }
        // 受到新伤害立即重新撤退。
        u.health = u.maxHealth * 0.15f;
        check(mode.retreating() == false, "precondition");
        mode.update(u);
        check(mode.retreating() && reason(mode, "core_shelter"), "new damage must re-enter retreat: " + mode.status());
        // 外部缓慢回血会重置计时，不提前误释放。
        for (int i = 0; i < 150; i++) mode.update(u);
        u.health = u.maxHealth * 0.25f;
        mode.update(u);
        for (int i = 0; i < 150; i++) {
            check(mode.update(u) == null && mode.retreating(), "healing should reset timer: " + mode.status());
        }
        // 继续不回血至释锁。
        for (int i = 0; i < 35; i++) mode.update(u);
        check(!mode.retreating() && reason(mode, "no_repair_facility"), "should release after healing stops: " + mode.status());
        // 新建可用修理设施后自动重新撤退去回血。
        world.tile(16, 16).setBlock(Blocks.repairPoint, u.team, 0);
        world.build(16, 16).potentialEfficiency = 1;
        for (int i = 0; i < 65; i++) mode.update(u);
        check(mode.retreating() && reason(mode, "repair_facility"), "new repair facility should trigger retreat: " + mode.status());
        world.tile(16, 16).setAir();
        world.tile(9, 9).setAir();
        mode.reset();
        configure(mode, "{enabled:true}");
    }

    private static void evasion(AutoRetreat mode, Unit u) {
        u.set(0, 0);
        u.health = u.maxHealth / 4;
        var enemy = UnitTypes.dagger.create(Team.crux);
        enemy.set(tilesize, 0);
        enemy.add();
        state.teams.updateTeamStats();
        enemy.team.data().tree().insert(enemy);
        var escape = mode.update(u);
        check(escape != null && escape.getX() == 0 && reason(mode, "evading") && enemy.dst2(escape) > enemy.dst2(u)
            && world.tileWorld(escape.getX(), escape.getY()) != null, mode.status());
        enemy.remove();
        for (int i = 0; i < 12; i++) mode.update(u);
        check(mode.update(u) == null && reason(mode, "no_safe_site"), mode.status());
        world.tile(5, 0).setBlock(Blocks.duo, Team.crux, 0);
        for (int i = 0; i < 12; i++) mode.update(u);
        check(mode.update(u) != null && reason(mode, "evading"), mode.status());
    }

    private static void configure(AutoRetreat mode, String input) {
        var result = reader.parse(mode.configure(reader.parse(input)));
        check(result.getBoolean("ok") && result.has("auto_retreat"), result.toString());
    }

    private static JsonValue status(AutoRetreat mode) {
        return reader.parse(mode.status());
    }

    private static boolean phase(AutoRetreat mode, String value) {
        return value.equals(status(mode).getString("phase"));
    }

    private static boolean reason(AutoRetreat mode, String value) {
        return value.equals(status(mode).getString("reason"));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
