package mcp.combat;

import mcp.core.JsonText;

import arc.math.Mathf;
import arc.math.geom.Position;
import arc.math.geom.Vec2;
import mindustry.entities.Units;
import mindustry.gen.Building;
import mindustry.gen.Teamc;
import mindustry.gen.Unit;

import static mindustry.Vars.*;

/** 仅在主线程选择目标并给出本帧的飞行建议。速度和其他任务的优先级由驱动器处理。 */
final class CombatTactics {
    static final float defaultRadius = 32f, defaultStandoff = 0.8f;
    private static final int scanInterval = 8;

    private boolean chase, inRange;
    private float radius = defaultRadius, standoff = defaultStandoff;
    private final Vec2 origin = new Vec2(), goal = new Vec2();
    private int originUnit, cooldown;
    private Teamc target;
    private Intercept intercept;
    private Position movement;
    private String phase = "searching";

    void configure(Unit u, boolean chase, float radius, float standoff, Intercept intercept) {
        this.intercept = intercept;
        this.chase = chase;
        this.radius = radius;
        this.standoff = standoff;
        origin.set(u);
        originUnit = u.id;
    }

    // 手动接管、暂时丢敌都不移动追击起点。换单位时在新单位首次出现处重新划界。
    void bind(Unit u) {
        if (originUnit != u.id) {
            originUnit = u.id;
            origin.set(u);
            release();
        }
    }

    void reset() {
        intercept = null;
        chase = false;
        radius = defaultRadius;
        standoff = defaultStandoff;
    }

    void release() {
        if (intercept != null) intercept.clear();
        target = null;
        movement = null;
        inRange = false;
        phase = "searching";
        cooldown = 0;
    }

    Teamc target() {
        return target;
    }

    Intercept intercept() {
        return intercept;
    }

    boolean inRange() {
        return inRange;
    }

    Position movement() {
        return movement;
    }

    String status(boolean enabled, boolean active) {
        return ",\"chase\":" + chase + ",\"chase_radius\":" + radius + ",\"standoff\":" + standoff
            + ",\"intercept\":" + (intercept != null) + (intercept == null ? "" : intercept.status())
            + ",\"phase\":" + JsonText.quote(!enabled ? "off" : !active ? "paused" : phase)
            + ",\"in_range\":" + inRange + ",\"scan_cooldown\":" + cooldown
            + ",\"movement_tile\":" + (movement() == null ? "null" : "[" + goal.x / tilesize + "," + goal.y / tilesize + "]");
    }

    Teamc update(Unit u, Position anchor, float radiusWorld) {
        boolean flyer = u.type.flying && u.isFlying();
        if (intercept != null) {
            // 敌人死亡、出圈或失去视野时立即重扫，避免两次交火之间短暂恢复施工。
            if (cooldown == 0 || target != null && !intercept.retain(u, flyer)) {
                intercept.scan(u, flyer);
                cooldown = scanInterval;
            }
            target = intercept.target;
            return track(u, flyer, intercept.center, intercept.limit, target == null ? 0 : intercept.weapon.range());
        }
        boolean mobile = chase && flyer;
        float range = u.range();
        float search = mobile ? Math.max(range, radius * tilesize) : range;
        Position center = anchor != null ? anchor : mobile ? origin : null;
        float limit = anchor != null ? radiusWorld : radius * tilesize;
        if (center != null && (!Float.isFinite(limit) || limit < 0 || !(u.dst2(center) <= limit * limit))) {
            release();
            phase = "outside";
            return null;
        }

        // 失效立即撤销，不等下次空间查询。射程内目标优先于需要追击的目标。
        if (target != null && !legal(u, target, search, center, limit)) target = null;
        if (cooldown == 0) {
            target = find(u, range, center, limit);
            if (target == null && search > range) target = find(u, search, center, limit);
            cooldown = scanInterval;
        }
        return track(u, mobile, center, limit, range);
    }

    private Teamc track(Unit u, boolean mobile, Position center, float limit, float range) {
        cooldown--;
        inRange = target != null && u.dst2(target) <= range * range;
        movement = null;
        phase = target == null ? "searching" : "holding";
        if (target != null && mobile) position(u, center, limit, range);
        return target;
    }

    private static Teamc find(Unit u, float distance, Position center, float limit) {
        return Units.bestTarget(u.team, u.x, u.y, distance,
            other -> legal(u, other, distance, center, limit),
            building -> legal(u, building, distance, center, limit),
            (other, x, y) -> {
                // 以短期预计最近距离提高迎面接近单位的优先级，不追踪视野外轨迹。
                float dx = other.x - x, dy = other.y - y;
                float vx = other.vel.x - u.vel.x, vy = other.vel.y - u.vel.y;
                float t = Mathf.clamp(-(dx * vx + dy * vy) / Math.max(0.001f, vx * vx + vy * vy), 0f, 12f);
                return Mathf.len2(dx + vx * t, dy + vy * t);
            });
    }

    private static boolean legal(Unit u, Teamc candidate, float distance, Position center, float limit) {
        // 原版范围查询会允许命中箱局部相交。追击边界和射击都按中心点复核。
        return candidate.dst2(u) <= distance * distance && (center == null || candidate.dst2(center) <= limit * limit)
            && CombatTools.visible(candidate) && u.canTarget(candidate)
            && !Units.invalidateTarget(candidate, u, distance)
            && (!(candidate instanceof Building b) || (u.type.targetBuildingsMobile && b.block.targetable
                && !b.block.privileged && b.isDiscovered(u.team)));
    }

    private void position(Unit u, Position center, float limit, float range) {
        float distance = u.dst(target), desired = range * standoff;
        if (Math.abs(distance - desired) <= range * 0.05f && inRange) return;
        goal.set(u).sub(target);
        if (goal.isZero()) goal.set(center).sub(u);
        if (goal.isZero()) goal.set(1f, 0f);
        goal.setLength(desired).add(target);
        goal.x = Mathf.clamp(goal.x, 0f, (world.width() - 1) * tilesize);
        goal.y = Mathf.clamp(goal.y, 0f, (world.height() - 1) * tilesize);
        var rules = state.rules;
        if (intercept != null && rules.limitMapArea) {
            goal.x = Mathf.clamp(goal.x, rules.limitX * tilesize, (rules.limitX + rules.limitWidth - 1) * tilesize);
            goal.y = Mathf.clamp(goal.y, rules.limitY * tilesize, (rules.limitY + rules.limitHeight - 1) * tilesize);
        }
        goal.sub(center).limit(limit).add(center);
        if (!goal.within(u, 0.5f)) {
            movement = goal;
            phase = distance > desired ? "approaching" : "backing_off";
        }
    }
}
