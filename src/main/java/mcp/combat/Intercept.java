package mcp.combat;

import arc.math.Mathf;
import arc.math.geom.Position;
import arc.math.geom.Vec2;
import mindustry.entities.Units;
import mindustry.gen.Unit;
import mindustry.type.Weapon;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** 按受保护位置选敌，机体当前位置只影响是否能接敌。 */
final class Intercept {
    private final Vec2 point;
    final float limit;
    Position center;
    Unit target;
    Weapon weapon;
    private int priority;
    private float score;

    Intercept(int x, int y, float radius) {
        point = x < 0 ? null : new Vec2(x * tilesize, y * tilesize);
        limit = radius * tilesize;
    }

    String status() {
        return ",\"protect_radius\":" + limit / tilesize + ",\"protect\":\"" + (point == null ? "cores" : "point")
            + "\",\"protect_tile\":" + tile(point) + ",\"engaged_center_tile\":" + tile(center)
            + ",\"engagement_range_tiles\":" + (weapon == null ? "null" : weapon.range() / tilesize);
    }

    private static String tile(Position p) {
        return p == null ? "null" : "[" + p.getX() / tilesize + "," + p.getY() / tilesize + "]";
    }

    void clear() {
        center = null;
        target = null;
        weapon = null;
    }

    private static boolean valid(Unit u, Position p) {
        return !(p instanceof CoreBuild c) || c.team == u.team && c.isValid()
            && world.isInMapArea(c.tileX(), c.tileY()) && world.build(c.tileX(), c.tileY()) == c;
    }

    boolean retain(Unit u, boolean mobile) {
        if (target == null || !valid(u, center)) return false;
        weapon = selectWeapon(u, target, center, mobile);
        return weapon != null;
    }

    void scan(Unit u, boolean mobile) {
        clear();
        if (point != null) scan(u, point, mobile);
        else for (var core : u.team.cores()) {
            if (valid(u, core)) scan(u, core, mobile);
        }
    }

    private void scan(Unit u, Position p, boolean mobile) {
        Units.nearbyEnemies(u.team, p.getX(), p.getY(), limit, other -> {
            Weapon usable = selectWeapon(u, other, p, mobile);
            if (usable == null) return;
            boolean attacks = other.type.canAttack && other.hasWeapons();
            int rank = !attacks ? 3 : !other.type.targetGround ? 2 : other.within(p, other.range()) ? 0 : 1;
            // 同档先看当前距离，再计入短期逼近程度。最近距离相同也不会反复切换目标。
            float dx = other.x - p.getX(), dy = other.y - p.getY();
            float t = Mathf.clamp(-(dx * other.vel.x + dy * other.vel.y) / Math.max(0.001f, other.vel.len2()), 0, 12);
            float distance = other.dst2(p) + Mathf.len2(dx + t * other.vel.x, dy + t * other.vel.y);
            if (target != null && (rank > priority || rank == priority &&
                (distance > score || distance == score && other.id >= target.id))) return;
            priority = rank;
            score = distance;
            center = p;
            target = other;
            weapon = usable;
        });
    }

    // 混合挂载的最大射程不一定适用于当前空地目标。预判也使用同一件武器。
    private Weapon selectWeapon(Unit u, Unit other, Position p, boolean mobile) {
        if (!other.within(p, limit) || !CombatTools.visible(other) || !other.hittable() || !u.canTarget(other)
            || Units.invalidateTarget(other, u, Float.MAX_VALUE)) return null;
        Weapon best = null;
        for (var mount : u.mounts) {
            Weapon w = mount.weapon;
            if (!w.controllable || w.noAttack || !other.checkTarget(w.bullet.collidesAir, w.bullet.collidesGround)
                || !(w.range() > 0) || !mobile && !u.within(other, w.range())) continue;
            if (best == null || w.range() > best.range()) best = w;
        }
        return best;
    }
}
