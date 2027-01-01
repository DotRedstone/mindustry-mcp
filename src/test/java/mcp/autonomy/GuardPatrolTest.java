package mcp.autonomy;

import arc.math.geom.Position;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Rules;

import static mindustry.Vars.*;

/** 复用 ConveyorRouterTest 的 32×32 地图、原版单位和主线程。 */
public final class GuardPatrolTest {
    private static final JsonReader reader = new JsonReader();

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static boolean at(Position point, int x, int y) {
        return point != null && point.getX() == x * tilesize && point.getY() == y * tilesize;
    }

    private static JsonValue status(GuardPatrol duty) {
        return reader.parse(duty.status());
    }

    private static void ok(String result) {
        check(reader.parse(result).getBoolean("ok"), result);
    }

    private static void rejected(GuardPatrol duty, String before, String result) {
        check(!reader.parse(result).getBoolean("ok") && duty.status().equals(before), result);
    }

    public static void run() {
        var duty = new GuardPatrol();
        var unit = player.unit();
        var guard = reader.parse("{enabled:true,x:10,y:12}");
        var off = reader.parse("{enabled:false}");
        String initial = duty.status();
        check(!duty.active() && duty.anchor() == null && duty.radiusWorld() == 0
            && duty.update(unit) == null, initial);
        unit.set(0, 0);
        ok(duty.guard(guard));
        check(duty.active() && at(duty.anchor(), 10, 12) && duty.radiusWorld() == 12 * tilesize
            && duty.update(unit) == duty.anchor(), duty.status());
        unit.set(duty.anchor());
        check(duty.update(unit) == null && status(duty).getString("phase").equals("holding"), duty.status());
        unit.x += tilesize * 0.6f;
        check(duty.update(unit) == null, "small drift");
        unit.x += tilesize;
        check(at(duty.update(unit), 10, 12), "return inside chase radius");
        ok(duty.patrol(off));
        check(status(duty).getString("mode").equals("guard"), duty.status());

        ok(duty.patrol(reader.parse("{enabled:true,points:[[3,4],[4,4]],radius:64,dwell_ticks:2}")));
        check(duty.radiusWorld() == 64 * tilesize && at(duty.update(unit), 3, 4), duty.status());
        unit.set(duty.anchor());
        check(duty.update(unit) == null && status(duty).getInt("dwell_remaining") == 1, duty.status());
        String before = duty.status();
        ok(duty.guard(off));
        check(duty.status().equals(before), "unrelated stop");
        rejectInvalid(duty, before);
        state.set(GameState.State.paused);
        rejected(duty, before, duty.guard(guard));
        check(duty.update(unit) == null && status(duty).getInt("dwell_remaining") == 1, "paused");
        state.set(GameState.State.playing);

        // 手动插队、战斗期间主控跳过 update，模拟时间推进和单位偏离目标。
        double tick = state.tick;
        state.tick += 120;
        unit.set(0, 0);
        check(at(duty.update(unit), 3, 4) && status(duty).getInt("dwell_remaining") == 1, duty.status());
        state.tick = tick;
        unit.set(duty.anchor());
        check(duty.update(unit) == null && status(duty).getInt("dwell_remaining") == 0, duty.status());
        check(at(duty.update(unit), 4, 4) && status(duty).getInt("index") == 1, duty.status());
        unit.set(duty.anchor());
        check(duty.update(unit) == null, "second point");

        unit.remove();
        duty.respawn();
        duty.respawn();
        check(status(duty).getString("phase").equals("respawning") && at(duty.anchor(), 4, 4), duty.status());
        rejected(duty, duty.status(), duty.guard(guard));
        var ground = UnitTypes.dagger.create(player.team());
        player.unit(ground);
        ground.add();
        rejected(duty, duty.status(), duty.guard(guard));
        check(duty.update(ground) == null && at(duty.anchor(), 4, 4), duty.status());
        ground.remove();
        var next = UnitTypes.alpha.create(player.team());
        player.unit(next);
        next.add();
        next.set(0, 0);
        check(at(duty.update(next), 4, 4) && status(duty).getInt("dwell_remaining") == 2, duty.status());
        next.set(duty.anchor());
        check(duty.update(next) == null && duty.update(next) == null && at(duty.update(next), 3, 4),
            "full dwell and wrap after respawn");

        ok(duty.patrol(reader.parse("{enabled:true,points:[[0,0],[31,31]]}")));
        next.set(0, 0);
        check(at(duty.update(next), 31, 31), "no dwell");
        ok(duty.patrol(off));
        check(!duty.active(), duty.status());
        ok(duty.patrol(reader.parse("{enabled:true,points:[" + "[1,1],".repeat(15) + "[1,1]]}")));
        next.set(duty.anchor());
        check(duty.update(next) == null && status(duty).getInt("index") == 1, "one advance per update");
        ok(duty.guard(guard));
        ok(duty.guard(off));
        check(!duty.active(), duty.status());
        ok(duty.guard(guard));
        duty.reset();
        next.remove();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
        duty.respawn();
        check(duty.status().equals(initial) && duty.anchor() == null && duty.radiusWorld() == 0
            && duty.update(player.unit()) == null, "map reset must discard duty");
        System.out.println("GuardPatrolTest OK");
    }

    private static void rejectInvalid(GuardPatrol duty, String before) {
        var unit = player.unit();
        var queued = new BuildPlan(15, 12, 1, Blocks.conveyor);
        unit.addBuild(queued);
        rejected(duty, before, duty.guard(null));
        for (var args : new String[]{"{}", "{enabled:1}", "{enabled:true,x:0}", "{enabled:true,x:-1,y:1}",
            "{enabled:true,x:32,y:0}", "{enabled:true,x:4294967296,y:0}", "{enabled:true,x:1.5,y:1}",
            "{enabled:true,x:1,y:1,radius:65}", "{enabled:true,x:1,y:1,radius:0}"}) {
            rejected(duty, before, duty.guard(reader.parse(args)));
        }
        for (var args : new String[]{"points:[[0,0]]", "points:[[0,0],[1,32]]", "points:[[0,0],[1,2,3]]",
            "points:[[0,0],[1,\"2\"]]", "points:[[0,0],[1,2]],dwell_ticks:-1",
            "points:[[0,0],[1,2]],dwell_ticks:1.5", "points:[" + "[1,1],".repeat(16) + "[1,1]]"}) {
            rejected(duty, before, duty.patrol(reader.parse("{enabled:true," + args + "}")));
        }
        var rules = state.rules;
        try {
            state.rules = new Rules();
            state.rules.limitMapArea = true;
            state.rules.limitWidth = state.rules.limitHeight = 8;
            rejected(duty, before, duty.guard(reader.parse("{enabled:true,x:12,y:12}")));
        } finally {
            state.rules = rules;
        }
        check(unit.plans.size == 1 && unit.plans.first() == queued, "preserve queue");
        unit.plans.remove(queued);
    }
}
