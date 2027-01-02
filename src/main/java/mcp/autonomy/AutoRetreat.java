package mcp.autonomy;

import arc.math.Mathf;
import arc.math.geom.Position;
import arc.math.geom.Vec2;
import arc.util.serialization.JsonValue;
import mindustry.entities.Units;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.units.RepairTower;
import mindustry.world.blocks.units.RepairTurret;
import mindustry.world.meta.BlockFlag;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 主线程只读决策。等待时仍接管自主行为，移动和暂停其他行为由驱动器负责。 */
public final class AutoRetreat {
    private static final int scanFrames = 12;
    private static final int shelterReleaseFrames = 180;
    private static final int repairRecheckFrames = 60;
    private static final float sight = 32 * tilesize;
    private record Config(boolean enabled, double retreat, double resume, int x, int y) {}
    private static final Config defaults = new Config(false, 30, 80, -1, -1);
    private Config config = defaults;
    private Unit owner;
    private boolean active;
    private int untilScan;
    private int shelterFrames;
    private int repairRecheck;
    private float shelterHealth = Float.NaN;
    private float releasedAtHealth = Float.NaN;
    private Building site;
    private Position goal;
    private String phase = "off", reason = "disabled";

    public String configure(JsonValue args) {
        if (args == null || !args.isObject() || !args.has("enabled") || !args.get("enabled").isBoolean()) {
            return error("enabled must be a boolean");
        }
        boolean enabled = args.getBoolean("enabled");
        double low = percent(args.get("retreat_pct"), defaults.retreat);
        double high = percent(args.get("resume_pct"), defaults.resume);
        if (!(0 < low && low < high && high <= 100)) return error("require 0 < retreat_pct < resume_pct <= 100");
        int x = -1, y = -1;
        if (args.has("x") || args.has("y")) {
            if (!integer(args.get("x")) || !integer(args.get("y"))) return error("supply both integer x and y");
            x = args.getInt("x");
            y = args.getInt("y");
            if (!state.isGame() || !world.isInMapArea(x, y)) return error("point outside playable map");
        }
        if (enabled && (!state.isGame() || state.isEditor() || player == null || player.dead() || !capable(player.unit()))) {
            return error("requires an active flying unit");
        }
        if (!enabled) {
            reset();
        } else {
            config = new Config(true, low, high, x, y);
            // 重发配置时保留同一机体在两个阈值之间的撤退状态。
            if (owner != player.unit()) respawn();
            clearGoal();
            resetShelter();
            releasedAtHealth = Float.NaN;
            repairRecheck = 0;
            phase = active ? "waiting" : "monitoring";
            reason = "configured";
        }
        return "{\"ok\":true,\"auto_retreat\":" + status() + "}";
    }

    private static String error(String message) {
        return "{\"ok\":false,\"error\":" + quote(message) + "}";
    }

    private static double percent(JsonValue v, double fallback) {
        return v == null ? fallback : v.isNumber() ? v.asDouble() : Double.NaN;
    }

    private static boolean integer(JsonValue v) {
        return v != null && v.isNumber() && v.asDouble() == v.asInt();
    }

    public String status() {
        return "{\"enabled\":" + config.enabled + ",\"retreating\":" + active
            + ",\"phase\":" + quote(phase) + ",\"reason\":" + quote(reason)
            + ",\"retreat_pct\":" + config.retreat + ",\"resume_pct\":" + config.resume
            + ",\"safe_tile\":" + (config.x < 0 ? "null" : "[" + config.x + "," + config.y + "]")
            + ",\"target_tile\":" + (goal == null ? "null" : "[" + goal.getX() / tilesize + "," + goal.getY() / tilesize + "]")
            + ",\"building_id\":" + (site == null ? "null" : site.id) + "}";
    }

    public boolean retreating() {
        return active;
    }

    public void reset() {
        config = defaults;
        respawn();
    }

    public void respawn() {
        owner = null;
        active = false;
        clearGoal();
        resetShelter();
        releasedAtHealth = Float.NaN;
        repairRecheck = 0;
        phase = config.enabled ? "monitoring" : "off";
        reason = config.enabled ? "awaiting_unit" : "disabled";
    }

    private void resetShelter() {
        shelterFrames = 0;
        shelterHealth = Float.NaN;
    }

    private void clearGoal() {
        site = null;
        goal = null;
        untilScan = 0;
    }

    private static boolean capable(Unit u) {
        return u != null && u.isValid() && u.type.flying && u.isFlying()
            && u.health > 0 && Float.isFinite(u.health) && u.maxHealth > 0 && Float.isFinite(u.maxHealth);
    }

    public Position update(Unit u) {
        if (!config.enabled) return null;
        if (!capable(u) || !state.isPlaying() || state.isEditor()) {
            respawn();
            reason = "requires_active_flyer";
            return null;
        }
        if (owner != u) respawn();
        owner = u;
        double pct = 100d * u.health / u.maxHealth;
        if (active ? pct >= config.resume : pct > config.retreat) {
            if (active) clearGoal();
            active = false;
            resetShelter();
            releasedAtHealth = Float.NaN;
            repairRecheck = 0;
            phase = "monitoring";
            reason = pct >= config.resume ? "recovered" : "above_retreat_threshold";
            return null;
        }
        // 核心本身不提供治疗，释锁后仅在受新伤害或出现真实修理设施时重新撤退。
        if (!active && !Float.isNaN(releasedAtHealth)) {
            if (u.health < releasedAtHealth - 0.01f) {
                releasedAtHealth = Float.NaN;
                repairRecheck = 0;
            } else {
                if (repairRecheck <= 0) {
                    repairRecheck = repairRecheckFrames;
                    if (hasSafeRepairFacility(u)) {
                        releasedAtHealth = Float.NaN;
                    }
                } else {
                    repairRecheck--;
                }
                if (!Float.isNaN(releasedAtHealth)) {
                    phase = "monitoring";
                    reason = "no_repair_facility";
                    return null;
                }
            }
        }
        active = true;
        if (untilScan <= 0 || (site != null && !usable(u, site))
            || (goal instanceof Vec2 point && !world.isInMapArea((int)point.x / tilesize, (int)point.y / tilesize))) {
            choose(u);
            if (goal == null && !world.isInMapArea(u.tileX(), u.tileY())) {
                goal = bounded(u.tileX(), u.tileY());
                reason = "return_to_map";
            }
            untilScan = scanFrames;
        }
        untilScan--;
        if (goal == null || (u.within(goal, tilesize) && world.isInMapArea(u.tileX(), u.tileY()))) {
            if (site instanceof CoreBuild && u.within(site, tilesize) && "core_shelter".equals(reason)) {
                if (!Float.isNaN(shelterHealth) && u.health > shelterHealth + 0.01f) {
                    shelterFrames = 0;
                    shelterHealth = u.health;
                } else {
                    shelterHealth = u.health;
                    shelterFrames++;
                    if (shelterFrames >= shelterReleaseFrames) {
                        choose(u);
                        if (site instanceof CoreBuild && "core_shelter".equals(reason)) {
                            active = false;
                            releasedAtHealth = u.health;
                            repairRecheck = repairRecheckFrames;
                            clearGoal();
                            resetShelter();
                            phase = "monitoring";
                            reason = "no_repair_facility";
                            return null;
                        }
                        resetShelter();
                        if (goal != null && !u.within(goal, tilesize)) {
                            phase = "moving";
                            return goal;
                        }
                    }
                }
            } else {
                resetShelter();
            }
            phase = "waiting";
            return null;
        }
        resetShelter();
        phase = "moving";
        return goal;
    }

    private static boolean usable(Unit u, Building b) {
        if (b.team != u.team || !b.isValid() || !world.isInMapArea(b.tile.x, b.tile.y)
            || world.build(b.tile.x, b.tile.y) != b) return false;
        if (b instanceof CoreBuild) return true;
        // 空闲维修点尚未锁定单位时 efficiency 可能为零，canConsume 读取潜在效率。
        return b.enabled && b.canConsume() && (b.block instanceof RepairTurret
            || (b.block instanceof RepairTower && !b.isHealSuppressed()));
    }

    private boolean hasSafeRepairFacility(Unit u) {
        if (config.x >= 0) return false;
        var threat = scanThreat(u);
        return threat.margin > 0 && nearest(u, indexer.getFlagged(u.team, BlockFlag.repair), threat) != null;
    }

    private static Threat scanThreat(Unit u) {
        var threat = new Threat();
        Units.nearbyEnemies(u.team, u.x, u.y, sight, enemy -> {
            if (enemy.team != Team.derelict && enemy.isValid() && enemy.type.canAttack && enemy.type.targetAir
                && enemy.hasWeapons() && !enemy.inFogTo(u.team)) threat.consider(u, enemy, enemy.range());
        });
        indexer.allBuildings(u.x, u.y, sight, b -> {
            if (b.team != u.team && b.team != Team.derelict && b.isValid() && b.enabled
                && b.block instanceof Turret turret && turret.targetAir && !b.inFogTo(u.team)) {
                threat.consider(u, b, turret.range);
            }
        });
        return threat;
    }

    private void choose(Unit u) {
        clearGoal();
        var threat = scanThreat(u);
        if (threat.margin <= 0) {
            goal = threat.escape(u);
            reason = goal == null ? "no_escape" : "evading";
            return;
        }
        if (config.x >= 0) {
            if (!world.isInMapArea(config.x, config.y)) {
                reason = "point_outside_map";
            } else {
                var point = new Vec2(config.x * tilesize, config.y * tilesize);
                if (threat.safe(point)) goal = point;
                reason = goal == null ? "point_threatened" : "configured_point";
            }
            return;
        }
        site = nearest(u, indexer.getFlagged(u.team, BlockFlag.repair), threat);
        if (site == null) site = nearest(u, u.team.cores(), threat);
        goal = site;
        reason = site == null ? "no_safe_site" : site instanceof CoreBuild ? "core_shelter" : "repair_facility";
    }

    private static Building nearest(Unit u, Iterable<? extends Building> candidates, Threat threat) {
        Building best = null;
        for (Building b : candidates) {
            if (usable(u, b) && threat.safe(b) && (best == null || u.dst2(b) < u.dst2(best))) best = b;
        }
        return best;
    }

    private static Vec2 bounded(int x, int y) {
        var rules = state.rules;
        if (rules.limitMapArea) {
            x = Mathf.clamp(x, rules.limitX, rules.limitX + rules.limitWidth - 1);
            y = Mathf.clamp(y, rules.limitY, rules.limitY + rules.limitHeight - 1);
        }
        return new Vec2(Mathf.clamp(x, 0, world.width() - 1) * tilesize,
            Mathf.clamp(y, 0, world.height() - 1) * tilesize);
    }

    /** 仅考虑局部射程余量最小的可见对空威胁，避免为每个候选建筑重复扫描。 */
    private static final class Threat {
        Position source;
        float radius, margin = Float.POSITIVE_INFINITY;

        void consider(Unit u, Position enemy, float range) {
            float buffer = range + u.hitSize / 2 + 2 * tilesize;
            float gap = u.dst(enemy) - buffer;
            if (gap < margin) {
                source = enemy;
                radius = buffer;
                margin = gap;
            }
        }

        boolean safe(Position p) {
            return source == null || !p.within(source, radius);
        }

        Position escape(Unit u) {
            // 贴边时沿边寻找能增大间距的格，重合时也无需归一化零向量。
            float best = u.dst2(source);
            Vec2 point = null;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    Vec2 p = bounded(u.tileX() + dx * 8, u.tileY() + dy * 8);
                    // 终点更远仍可能先掠过敌人，排除起步时缩短间距的方向。
                    if ((p.x - u.x) * (u.x - source.getX()) + (p.y - u.y) * (u.y - source.getY()) < 0) continue;
                    float distance = source.dst2(p);
                    if (distance > best) {
                        best = distance;
                        point = p;
                    }
                }
            }
            return point;
        }
    }
}
