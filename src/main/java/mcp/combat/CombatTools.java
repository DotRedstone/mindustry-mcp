package mcp.combat;

import mcp.mining.AutoMiner;

import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import mindustry.entities.Predict;
import mindustry.game.Team;
import mindustry.gen.*;

import java.util.*;

import static mindustry.Vars.*;
import static mcp.JsonText.quote;

/** 只访问客户端已经同步的实体。查询不改变目标，索敌和武器控制只在游戏主线程执行。 */
public final class CombatTools {
    private boolean enabled, fire;
    private Unit owner;
    private final CombatTactics tactics = new CombatTactics();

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
        for (var t : spawner.getSpawns()) markers.add("[" + t.x + "," + t.y + "]");
        return "{\"ok\":true,\"spawn_tiles\":" + markers + ",\"scope\":\"client_visible\",\"wave\":" + state.wave
            + ",\"tick\":" + state.tick + ",\"wave_enemies\":" + state.enemies
            + ",\"visible_units\":" + units + ",\"visible_naval\":" + navalUnits + ",\"matched\":" + seen.size()
            + ",\"truncated\":" + (seen.size() > limit) + ",\"tile_size\":" + tilesize
            + ",\"origin_world\":[" + x + "," + y + "],\"enemies\":" + list + "}";
    }

    public String configure(JsonValue args) {
        if (args == null || !args.isObject() || !args.has("enabled") || !args.get("enabled").isBoolean()
            || (args.has("fire") && !args.get("fire").isBoolean())
            || (args.has("chase") && !args.get("chase").isBoolean())) {
            return "{\"ok\":false,\"error\":\"enabled and optional fire and chase must be booleans\"}";
        }
        if (!numberInRange(args.get("chase_radius"), 1, 128)
            || !numberInRange(args.get("standoff"), 0.25, 0.95)) {
            return "{\"ok\":false,\"error\":\"chase_radius must be 1..128 tiles and standoff 0.25..0.95\"}";
        }
        boolean on = args.getBoolean("enabled");
        if (on && (!state.isGame() || player == null || player.dead() || !player.unit().isValid())) {
            return "{\"ok\":false,\"error\":\"no active unit\"}";
        }
        reset();
        if (on) {
            enabled = true;
            fire = args.getBoolean("fire", false);
            tactics.configure(player.unit(), args.getBoolean("chase", false),
                args.getFloat("chase_radius", CombatTactics.defaultRadius),
                args.getFloat("standoff", CombatTactics.defaultStandoff));
        }
        return "{\"ok\":true,\"auto_target\":" + status() + "}";
    }

    private static boolean numberInRange(JsonValue value, double min, double max) {
        return value == null || (value.isNumber() && value.asDouble() >= min && value.asDouble() <= max);
    }

    public String status() {
        Teamc target = tactics.target();
        return "{\"enabled\":" + enabled + ",\"fire\":" + fire
            + tactics.status(enabled, owner != null)
            + ",\"shooting\":" + (owner != null && player != null && owner == player.unit() && player.shooting)
            + ",\"target\":" + (target != null && visible(target) ? describe(target, player.x, player.y) : "null") + "}";
    }

    public void reset() {
        enabled = fire = false;
        release();
        tactics.reset();
    }

    public void release() {
        if (owner != null && player != null) {
            player.shooting = false;
            if (player.unit() == owner) owner.controlWeapons(false);
        }
        owner = null;
        tactics.release();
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
        if (moving || u.buildPlan() != null || !state.isPlaying() || state.isEditor()
            || !type.canAttack || !u.hasWeapons() || u instanceof BlockUnitc
            || !u.canShoot() || type.weapons.contains(w -> w.bullet.killShooter)) {
            release();
            return;
        }
        owner = u;
        Teamc target = tactics.update(u, anchor, radiusWorld);
        if (target != null) {
            miner.pause("combat");
            if (u.mineTile != null || !control.input.canShoot()) {
                release();
                return;
            }
            float x = target.x(), y = target.y();
            if (type.weapons.contains(w -> w.predictTarget)) {
                var aim = Predict.intercept(u, target, type.weapons.first().bullet);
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
