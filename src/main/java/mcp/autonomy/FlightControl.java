package mcp.autonomy;

import arc.util.Time;
import arc.util.Tmp;
import mindustry.gen.Unit;

/** 主线程执行单帧移动。目的地和停靠半径均为世界单位。 */
public final class FlightControl {
    private static final float ARRIVAL_EPSILON = 0.01f;
    private static final float MAX_DELTA = 3f;
    private static final float SPEED_RATIO = 0.9f;

    private FlightControl() {}

    /** 仅在当前位置已进入停靠范围并清零速度后返回 true。 */
    public static boolean move(Unit unit, float destX, float destY, float stopDist, boolean preserveAim) {
        if (unit == null || unit.type == null || !Float.isFinite(stopDist) || stopDist < 0f
            || !Float.isFinite(Time.delta) || Time.delta < 0f) return false;

        float dx = destX - unit.x;
        float dy = destY - unit.y;
        float distance = (float)Math.hypot(dx, dy);
        if (!Float.isFinite(distance)) return false;
        if (distance <= Math.max(stopDist, ARRIVAL_EPSILON)) {
            unit.vel.setZero();
            return true;
        }

        float limit = unit.speed() * SPEED_RATIO;
        if (!Float.isFinite(limit)) return false;
        if (limit <= 0f) {
            unit.vel.setZero();
            return false;
        }

        // 驱动在原版逻辑之后运行，下一帧的步长可能比当前帧大。
        float speed = Math.min(limit, distance / Math.max(MAX_DELTA, Time.delta));
        unit.vel.set(dx / distance * speed, dy / distance * speed);
        // 玩家飞行时转向或后退会改变原版侧移惩罚。
        if (unit.isFlying() && unit.isPlayer()) unit.vel.limit(unit.speed() * SPEED_RATIO);
        // 保留原版移动钩子（如机甲步态），同速输入使 moveAt 不再叠加加速度。
        unit.moveAt(Tmp.v1.set(unit.vel));
        if (!preserveAim) {
            unit.lookAt(destX, destY);
            unit.aim(destX, destY);
        }
        return false;
    }

    public static void idle(Unit unit) {
        if (unit != null) unit.vel.scl(0.8f);
    }
}
