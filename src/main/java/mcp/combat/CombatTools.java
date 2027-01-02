package mcp.combat;

import mcp.core.Plans;
import mcp.mining.AutoMiner;

import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import mindustry.entities.Predict;
import mindustry.game.Team;
import mindustry.gen.*;

import java.util.*;

import static mindustry.Vars.*;
import static mcp.core.JsonText.quote;

/** 只访问客户端已经同步的实体。查询不改变目标，索敌和武器控制只在游戏主线程执行。 */
public final class CombatTools {
    private boolean enabled, fire;
    private Unit owner;
    private final CombatTactics tactics = new CombatTactics();
    private final BuildHold build = new BuildHold();

    public static boolean visible(Teamc entity) {
        return player != null && entity.team() != player.team() && entity.team() != Team.derelict
            && entity instanceof Healthc hp && hp.isValid() && !entity.inFogTo(player.team());
    }

    // v160.9 按水上移动组件标记 naval。悬浮、涉水或站在水面上都不足以判定为舰艇。
    public static boolean naval(Unit u) {
        return u.type.naval && !u.isFlying();
    }

    private static String capabilities(Unit u) {
        String domain = u.isFlying() ? "air" : naval(u) ? "naval" : "ground";
        // 无攻击武器时原版 range() 可能回退到采矿距离，维修挂载也会使 hasWeapons() 为真。
        boolean attack = u.hasWeapons() && u.type.canAttack;
        return ",\"domain\":" + quote(domain) + ",\"has_weapons\":" + u.hasWeapons()
            + ",\"can_attack\":" + attack + ",\"weapon_range_tiles\":" + (attack ? u.range() / tilesize : 0f)
            + ",\"can_target_air\":" + (attack && u.type.targetAir)
            + ",\"can_target_ground\":" + (attack && u.type.targetGround);
    }

    private static String describe(Teamc entity, float x, float y) {
        boolean unit = entity instanceof Unit;
        Healthc hp = (Healthc)entity;
        return "{\"id\":" + entity.id() + ",\"team\":" + quote(entity.team().name)
            + ",\"kind\":" + quote(unit ? (((Unit)entity).isFlying() ? "air" : "ground") : "building")
            + (entity instanceof Unit u ? capabilities(u) : "")
            + ",\"type\":" + quote(unit ? ((Unit)entity).type.name : ((Building)entity).block.name)
            + ",\"tile_x\":" + entity.tileX() + ",\"tile_y\":" + entity.tileY()
            + ",\"world_x\":" + entity.x() + ",\"world_y\":" + entity.y()
            + ",\"distance_tiles\":" + Math.round(entity.dst(x, y) * 10f / tilesize) / 10f
            + ",\"health\":" + hp.health() + ",\"max_health\":" + hp.maxHealth() + "}";
    }

    public static String enemies(JsonValue args) {
        if (!state.isGame()) return "{\"ok\":false,\"error\":\"not in game\"}";
        if (args == null) args = new JsonValue(JsonValue.ValueType.object);
        if (args.has("x") != args.has("y")) return "{\"ok\":false,\"error\":\"supply both x and y\"}";
        if (args.has("attack_recon") && !args.get("attack_recon").isBoolean()) {
            return "{\"ok\":false,\"error\":\"attack_recon must be a boolean\"}";
        }
        boolean attackRecon = args.getBoolean("attack_recon", false);
        int limit = args.getInt("limit", 24);
        int radius = args.getInt("radius", -1);
        if (limit < 1 || limit > 100 || (args.has("radius") && radius < 0)) {
            return "{\"ok\":false,\"error\":\"limit must be 1..100 and radius nonnegative\"}";
        }
        float x = args.has("x") ? args.getInt("x") * (float)tilesize : player.x;
        float y = args.has("y") ? args.getInt("y") * (float)tilesize : player.y;
        List<Teamc> seen = new ArrayList<>();
        int navalUnits = 0;
        for (Unit u : Groups.unit) {
            if (!visible(u)) continue;
            seen.add(u);
            if (naval(u)) navalUnits++;
        }
        int units = seen.size();
        if (args.getBoolean("include_buildings", false)) {
            for (Building b : Groups.build) if (visible(b)) seen.add(b);
        }
        if (radius >= 0) seen.removeIf(e -> !e.within(x, y, radius * (float)tilesize));
        seen.sort(Comparator.comparingDouble((Teamc e) -> e.dst2(x, y)).thenComparingInt(Teamc::id));
        var list = new StringJoiner(",", "[", "]");
        for (int i = 0; i < Math.min(limit, seen.size()); i++) list.add(describe(seen.get(i), x, y));
        var markers = new StringJoiner(",", "[", "]");
        var spawns = spawner == null ? null : spawner.getSpawns();
        int markerCount = spawns == null ? 0 : spawns.size;
        for (int i = 0; i < Math.min(markerCount, WaveForecast.MAX_MARKERS); i++) {
            var t = spawns.get(i);
            if (t != null) markers.add("[" + t.x + "," + t.y + "]");
        }
        return "{\"ok\":true,\"spawn_tiles\":" + markers + ",\"scope\":\"client_visible\",\"wave\":" + state.wave
            + ",\"spawn_tiles_truncated\":" + (markerCount > WaveForecast.MAX_MARKERS)
            + ",\"next_wave\":" + WaveForecast.report(spawns)
            + ",\"tick\":" + state.tick + ",\"wave_enemies\":" + state.enemies
            + ",\"visible_units\":" + units + ",\"visible_naval\":" + navalUnits + ",\"matched\":" + seen.size()
            + ",\"truncated\":" + (seen.size() > limit) + ",\"tile_size\":" + tilesize
            + (attackRecon ? ",\"attack_recon\":" + Plans.toJson(AttackRecon.analyze()) : "")
            + ",\"origin_world\":[" + x + "," + y + "],\"enemies\":" + list + "}";
    }

    public String configure(JsonValue args) {
        if (args == null || !args.isObject() || !args.has("enabled") || !args.get("enabled").isBoolean()
            || (args.has("fire") && !args.get("fire").isBoolean())
            || (args.has("chase") && !args.get("chase").isBoolean())
            || (args.has("intercept") && !args.get("intercept").isBoolean())) {
            return "{\"ok\":false,\"error\":\"enabled and optional fire, chase and intercept must be booleans\"}";
        }
        if (!numberInRange(args.get("chase_radius"), 1, 128)
            || !numberInRange(args.get("standoff"), 0.25, 0.95)) {
            return "{\"ok\":false,\"error\":\"chase_radius must be 1..128 tiles and standoff 0.25..0.95\"}";
        }
        boolean on = args.getBoolean("enabled");
        boolean intercept = args.getBoolean("intercept", false);
        boolean point = args.has("x") || args.has("y");
        if (!intercept && (point || args.has("protect_radius"))) {
            return "{\"ok\":false,\"error\":\"x,y and protect_radius require intercept:true\"}";
        }
        if (!numberInRange(args.get("protect_radius"), 1, 128)) {
            return "{\"ok\":false,\"error\":\"protect_radius must be 1..128 tiles\"}";
        }
        if (point && (!integer(args.get("x")) || !integer(args.get("y")) || !state.isGame()
            || !world.isInMapArea(args.getInt("x"), args.getInt("y")))) {
            return "{\"ok\":false,\"error\":\"supply both integer x and y in map area\"}";
        }
        if (on && (!state.isGame() || player == null || player.dead() || !player.unit().isValid())) {
            return "{\"ok\":false,\"error\":\"no active unit\"}";
        }
        reset();
        if (on) {
            enabled = true;
            fire = args.getBoolean("fire", false);
            tactics.configure(player.unit(), args.getBoolean("chase", false),
                args.getFloat("chase_radius", CombatTactics.defaultRadius),
                args.getFloat("standoff", CombatTactics.defaultStandoff),
                intercept ? new Intercept(args.getInt("x", -1), args.getInt("y", -1),
                    args.getFloat("protect_radius", CombatTactics.defaultRadius)) : null);
        }
        return "{\"ok\":true,\"auto_target\":" + status() + "}";
    }

    private static boolean integer(JsonValue v) {
        return v != null && v.isNumber() && v.asDouble() == v.asInt();
    }

    private static boolean numberInRange(JsonValue value, double min, double max) {
        return value == null || (value.isNumber() && value.asDouble() >= min && value.asDouble() <= max);
    }

    public String status() {
        Teamc target = tactics.target();
        return "{\"enabled\":" + enabled + ",\"fire\":" + fire
            + tactics.status(enabled, owner != null)
            + ",\"construction_paused\":" + build.active()
            + ",\"shooting\":" + (owner != null && player != null && owner == player.unit() && player.shooting)
            + ",\"target\":" + (target != null && visible(target) ? describe(target, player.x, player.y) : "null") + "}";
    }

    public void reset() {
        enabled = fire = false;
        release();
        tactics.reset();
    }

    public void release() {
        build.release();
        releaseAim();
    }

    private void releaseAim() {
        if (owner != null && player != null) {
            player.shooting = false;
            if (player.unit() == owner) owner.controlWeapons(false);
        }
        owner = null;
        tactics.release();
    }

    public boolean interceptEnabled() {
        return tactics.intercept() != null;
    }

    public void withdraw(Unit u) {
        releaseAim();
        if (interceptEnabled()) build.hold(u);
    }

    public void beforeLogic() {
        if (!build.active()) return;
        if (player == null || player.dead() || !state.isPlaying() || state.isEditor() || state.gameOver) {
            release();
            return;
        }
        Unit u = player.unit();
        if (!build.heldBy(u)) {
            release();
            return;
        }
        build.hold(u);
        // 原版可能在驱动器下一次选敌前消费上一帧的开火请求。
        if (player.shooting && (!tracking() || !u.canShoot() || !control.input.canShoot()
            || !tactics.intercept().retain(u, u.type.flying && u.isFlying())
            || !u.within(tactics.target(), tactics.intercept().weapon.range()))) {
            player.shooting = false;
            u.controlWeapons(false);
        }
    }

    public boolean tracking() {
        return tactics.target() != null;
    }

    public Position movement() {
        return tactics.movement();
    }

    void update(Unit u, boolean moving, AutoMiner miner) {
        update(u, moving, miner, null, 0f);
    }

    public void update(Unit u, boolean moving, AutoMiner miner, Position anchor, float radiusWorld) {
        if (!enabled) return;
        if (owner != u) release();
        if (u == null || !u.isValid() || player == null || player.unit() != u || player.dead()) {
            release();
            return;
        }
        tactics.bind(u);
        var type = u.type;
        if (moving || (!interceptEnabled() && u.buildPlan() != null) || !state.isPlaying() || state.isEditor() || state.gameOver
            || !type.canAttack || !u.hasWeapons() || u instanceof BlockUnitc
            || !u.canShoot() || type.weapons.contains(w -> w.bullet.killShooter)) {
            release();
            return;
        }
        owner = u;
        Teamc target = tactics.update(u, anchor, radiusWorld);
        if (interceptEnabled() && target != null) build.hold(u);
        else build.release();
        if (target != null) {
            miner.pause("combat");
            if (u.mineTile != null || !control.input.canShoot()) {
                release();
                return;
            }
            float x = target.x(), y = target.y();
            var weapon = interceptEnabled() ? tactics.intercept().weapon : type.weapons.first();
            if (interceptEnabled() ? weapon.predictTarget : type.weapons.contains(w -> w.predictTarget)) {
                var aim = Predict.intercept(u, target, weapon.bullet);
                x = aim.x;
                y = aim.y;
            }
            player.mouseX = x;
            player.mouseY = y;
            u.aim(x, y, true);
            if (type.omniMovement && type.faceTarget) u.lookAt(x, y);
        }
        player.shooting = fire && tactics.inRange();
        u.controlWeapons(player.shooting);
    }
}
