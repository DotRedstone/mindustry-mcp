package mcp;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.entities.units.UnitController;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.StringJoiner;

import static mindustry.Vars.*;

/** 固定地图模拟从远处工地回援，推进原版武器、弹丸、碰撞与施工。 */
final class InterceptTest {
    private final BotDriver bot = new BotDriver();
    private final JsonReader reader = new JsonReader();
    private final Unit u = player.unit();

    static void run() {
        var test = new InterceptTest();
        test.setup();
        test.battle();
        test.bot.reset();
        test.u.remove();
        player.remove();
        System.out.println("InterceptTest OK");
    }

    private void setup() {
        world.loadGenerator(128, 48, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        u.set(112 * tilesize, 20 * tilesize);
        u.updateLastPosition();
        // 原版只允许已加入实体组的玩家持续控制机体。
        player.add();
        world.tile(8, 20).setBlock(Blocks.coreShard, u.team, 0);
        player.bestCore().items.add(Items.copper, 2000);
        Time.delta = 1;
    }

    private Unit enemy(int x, int y) {
        var foe = UnitTypes.dagger.create(Team.crux);
        foe.set(x * tilesize, y * tilesize);
        foe.controller(new UnitController() {
            public void unit(Unit unit) {}
            public Unit unit() { return foe; }
        });
        foe.add();
        return foe;
    }

    private void tick() {
        bot.beforeLogic();
        ConstructionTask.tick();
        state.teams.updateTeamStats();
        Groups.bullet.updatePhysics();
        Groups.unit.updatePhysics();
        Groups.unit.update();
        Groups.bullet.update();
        Groups.bullet.collide();
        bot.update();
    }

    private void battle() {
        var tools = new ToolRegistry.Builder();
        AutonomyTools.register(tools, bot);
        var result = tools.build().call("set_auto_target", reader.parse("{enabled:true,intercept:true,fire:true}"));
        check(reader.parse(result).getBoolean("ok"), result);
        bot.duty.guard(reader.parse("{enabled:true,x:112,y:20,radius:4}"));
        var plans = new StringJoiner(",", "{batch_size:16,plans:[", "]}");
        for (int x = 85; x < 117; x++) plans.add("{block:conveyor,x:" + x + ",y:24}");
        var started = reader.parse(ConstructionTask.execute(reader.parse(plans.toString())));
        check(started.getBoolean("ok"), started.toString());
        var manual = new BuildPlan(118, 25, 0, Blocks.copperWallLarge);
        u.addBuild(manual, false);
        tick();
        check(world.build(118, 25) instanceof ConstructBuild, "construction in progress");
        check(u.activelyBuilding() && !control.input.canShoot(), "vanilla building veto");
        var decoy = enemy(111, 19);
        var first = enemy(12, 20);
        var second = enemy(34, 25);
        var core = player.bestCore();
        float initialHealth = core.health;
        first.aim(core);
        first.controlWeapons(true);
        var head = u.buildPlan();
        int count = u.plans.size;
        int detect = -1, shot = -1, hit = -1, kill = -1, clear = -1;
        for (int t = 1; t <= 1200; t++) {
            if (!first.dead) first.lookAt(core);
            if (second.x > 14 * tilesize) second.vel.set(-0.25f, 0);
            tick();
            if (detect < 0) {
                if (!bot.combat.tracking()) continue;
                detect = t;
                check(target() == first.id && u.vel.x < 0 && !player.shooting, bot.combat.status());
            }
            if (shot < 0 && Groups.bullet.contains(b -> b.owner == u)) shot = t;
            if (hit < 0 && first.health < first.maxHealth) hit = t;
            if (kill < 0 && first.dead) {
                kill = t;
                check(target() == second.id, "switch immediately " + bot.combat.status());
            }
            if (second.dead) {
                clear = t;
                break;
            }
            check(!u.updateBuilding && !control.input.isBuilding && control.input.canShoot()
                && u.buildPlan() == head && u.plans.size == count && u.plans.contains(manual, true),
                "queue changed during interception " + bot.combat.status());
        }
        System.out.println("Intercept ticks detect=" + detect + " shot=" + shot + " hit=" + hit + " kill=" + kill + " clear=" + clear
            + " core=" + core.health + "/" + initialHealth);
        check(core.isValid() && core.health < initialHealth, "core survived enemy fire");
        check(detect > 0 && detect <= 8 && shot > detect && shot < 400 && hit > shot && kill >= hit && clear > kill,
            bot.combat.status() + " x=" + u.x + " hp=" + first.health);
        check(u.updateBuilding && control.input.isBuilding && !player.shooting && !bot.combat.tracking()
            && u.vel.x > 0 && u.plans.contains(manual, true) && !decoy.dead, "return to work");
        for (int t = 0; t < 2000 && !u.plans.isEmpty(); t++) tick();
        tick();
        var task = reader.parse(ConstructionTask.inspect(null));
        check(task.getLong("task_id") == started.getLong("task_id") && task.getInt("completed") == 32
            && task.getString("state").equals("completed") && world.tile(118, 25).block() == Blocks.copperWallLarge
            && bot.lastAction.equals("duty"), task.toString());
        decoy.remove();
    }

    private int target() {
        var value = reader.parse(bot.combat.status()).get("target");
        return value.isNull() ? -1 : value.getInt("id");
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
