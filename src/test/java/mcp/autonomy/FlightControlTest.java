package mcp.autonomy;

import arc.util.Time;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Unit;

import static mindustry.Vars.player;

/** 在 ConveyorRouterTest 重置的原版空地图上运行。 */
public final class FlightControlTest {
    public static void run() {
        float delta = Time.delta, mouseX = player.mouseX, mouseY = player.mouseY;
        boolean shooting = player.shooting;
        boolean added = player.isAdded();
        Unit unit = player.unit();
        try {
            // 未注册的玩家会在首次 update 后被原版替换成 AI 控制器。
            if (!added) player.add();
            check(unit.type == UnitTypes.alpha && unit.isPlayer(), "expected player alpha");
            for (float step : new float[]{0.5f, 1f, 3f}) approach(unit, step, 96.35f, 68.25f);
            approach(unit, 3f, 80.25f, 80.125f);
            Time.delta = 1f;
            retreat(unit);
            manualMovement();
            invalidInput();
            System.out.println("FlightControlTest OK");
        } finally {
            if (!added) {
                player.remove();
                player.unit(unit);
            }
            Time.delta = delta;
            player.mouseX = mouseX;
            player.mouseY = mouseY;
            player.shooting = shooting;
        }
    }

    private static void approach(Unit unit, float step, float x, float y) {
        unit.set(80f, 80f);
        unit.vel.set(-2f, 1f);
        Time.delta = 0.5f;
        for (int i = 0; i < 100; i++) {
            float dx = x - unit.x, dy = y - unit.y;
            float limit = unit.speed() * 0.9f;
            if (FlightControl.move(unit, x, y, 0f, false)) {
                check(unit.dst(x, y) <= 0.01f && unit.vel.isZero(), "zero-radius docking");
                unit.update();
                check(FlightControl.move(unit, x, y, 0f, false), "stay docked");
                return;
            }
            check(unit.vel.len() <= limit + 0.0001f, "speed cap");
            check(unit.vel.dot(dx, dy) > 0f, "direction");
            // 原版逻辑在下一帧消耗本次指令，时标可能已改变。
            Time.delta = step;
            float expectedX = unit.x + unit.vel.x * step, expectedY = unit.y + unit.vel.y * step;
            unit.update();
            check(unit.isPlayer(), "lost player controller");
            check(Math.abs(unit.x - expectedX) < 0.0001f && Math.abs(unit.y - expectedY) < 0.0001f,
                "native step " + i + " at delta " + step + " expected " + expectedX + "," + expectedY
                    + " got " + unit.x + "," + unit.y + " vel " + unit.vel);
            check(unit.dst(x, y) < Math.hypot(dx, dy) && dx * (x - unit.x) + dy * (y - unit.y) >= -0.0001f,
                "overshoot at delta " + step);
        }
        throw new AssertionError("failed to dock at delta " + step);
    }

    private static void retreat(Unit unit) {
        unit.set(100f, 100f);
        unit.rotation = 0f;
        unit.vel.set(1f, 0f);
        player.mouseX = 160f;
        player.mouseY = 100f;
        player.shooting = true;
        unit.aim(player.mouseX, player.mouseY, true);
        unit.controlWeapons(true);
        check(!FlightControl.move(unit, 60f, 100f, 0f, true), "retreat");
        check(unit.vel.x < 0f && unit.vel.y == 0f && unit.vel.len() <= unit.speed() * 0.9f + 0.0001f,
            "reverse strafe cap");
        float vx = unit.vel.x;
        FlightControl.idle(unit);
        check(unit.vel.x == vx * 0.8f, "idle damping");
        check(FlightControl.move(unit, 92f, 100f, 8f, true) && unit.vel.isZero(), "radius boundary");
        check(player.shooting && player.mouseX == 160f && player.mouseY == 100f, "player aim");
        check(unit.rotation == 0f && unit.aimX == 160f && unit.aimY == 100f && unit.isShooting, "unit aim");
        check(unit.mounts.length > 0, "expected weapons");
        for (var mount : unit.mounts) {
            check(mount.shoot && mount.rotate && mount.aimX == 160f && mount.aimY == 100f, "weapon aim");
        }
        unit.controlWeapons(false);
    }

    private static void manualMovement() {
        var ground = UnitTypes.dagger.create(player.team());
        ground.set(80f, 80f);
        ground.rotation = 90f;
        check(!FlightControl.move(ground, 160f, 80f, 8f, false), "ground travel");
        check(ground.aimX == 160f && ground.aimY == 80f && ground.rotation < 90f, "manual facing");
        ground.move(ground.vel.x * Time.delta, ground.vel.y * Time.delta);
        check(ground.x > 80f && ground.y == 80f, "ground displacement");

        var builder = UnitTypes.alpha.create(player.team());
        builder.set(80f, 80f);
        var plan = new BuildPlan(20, 12, 0, Blocks.conveyor);
        builder.addBuild(plan);
        check(!FlightControl.move(builder, Float.NaN, plan.drawy(), 32f, false)
            && builder.plans.size == 1 && builder.buildPlan() == plan, "invalid destination changed queue");
        check(!FlightControl.move(builder, plan.drawx(), plan.drawy(), 32f, false), "approach build");
        check(builder.buildPlan() == plan && builder.aimX == plan.drawx() && builder.aimY == plan.drawy(),
            "preserve build plan");
    }

    private static void invalidInput() {
        var unit = UnitTypes.alpha.create(player.team());
        unit.set(80f, 80f);
        unit.vel.set(1f, 2f);
        unit.aim(120f, 80f);
        check(!FlightControl.move(unit, Float.NaN, 0f, 0f, false), "NaN");
        check(!FlightControl.move(unit, 0f, Float.POSITIVE_INFINITY, 0f, false), "infinity");
        check(!FlightControl.move(unit, 0f, 0f, -1f, false), "negative radius");
        check(!FlightControl.move(unit, 0f, 0f, Float.NaN, false), "NaN radius");
        check(unit.vel.x == 1f && unit.vel.y == 2f && unit.aimX == 120f && unit.aimY == 80f, "invalid write");
        unit.speedMultiplier = 0f;
        check(!FlightControl.move(unit, 100f, 80f, 0f, false) && unit.vel.isZero(), "immobile");
        unit.speedMultiplier = 1f;
        check(FlightControl.move(unit, Math.nextUp(unit.x), unit.y, 0f, false) && unit.vel.isZero(), "tiny gap");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
