package mcp.combat;

import mcp.mining.AutoMiner;

import arc.math.geom.Vec2;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.type.UnitType;

import static mindustry.Vars.*;

/** 在 RegressionSuite 重置的原版地图上运行，不推进网络或单位逻辑。 */
public final class CombatTacticsTest {
    private final JsonReader reader = new JsonReader();
    private final CombatTools combat = new CombatTools();
    private final AutoMiner miner = new AutoMiner();
    private final Unit u = player.unit();

    public static void run() {
        var test = new CombatTacticsTest();
        test.rangeAndControl();
        test.boundaries();
        test.priorityAndLoss();
        test.filters();
        test.intercept();
        test.respawn();
        System.out.println("CombatTacticsTest OK");
    }

    private void intercept() {
        var left = world.tile(4, 5);
        var right = world.tile(26, 24);
        var ground = enemy(10 * tilesize, 5 * tilesize);
        var air = enemy(26 * tilesize, 27 * tilesize);
        air.elevation = 1;
        var bait = UnitTypes.mono.create(Team.crux);
        bait.elevation = 0;
        bait.set(5 * tilesize, 5 * tilesize);
        bait.add();
        state.teams.updateTeamStats();
        boolean targetGround = u.type.targetGround;
        var bullet = u.mounts[0].weapon.bullet;
        boolean hitsAir = bullet.collidesAir;
        try {
            configure("{enabled:true,intercept:true,fire:true,protect_radius:8}");
            combat.update(u, false, miner);
            idle();
            left.setBlock(Blocks.coreShard, u.team, 0);
            right.setBlock(Blocks.coreShard, u.team, 0);
            for (int i = 0; i < 8; i++) combat.update(u, false, miner);
            check(status().get("target").getInt("id") == air.id, "all friendly cores");
            bullet.collidesAir = false;
            combat.update(u, false, miner);
            check(status().get("target").getInt("id") == ground.id, "attackers before unarmed units");
            u.type.targetGround = false;
            combat.update(u, false, miner);
            idle();
            bullet.collidesAir = hitsAir;
            combat.release();
            combat.update(u, false, miner);
            check(status().get("target").getInt("id") == air.id, "air only");
            right.setAir();
            combat.update(u, false, miner);
            idle();
        } finally {
            combat.reset();
            bullet.collidesAir = hitsAir;
            u.type.targetGround = targetGround;
            ground.remove();
            air.remove();
            bait.remove();
            left.setAir();
            right.setAir();
        }
    }

    private Unit enemy(float x, float y) {
        Unit other = UnitTypes.dagger.create(Team.crux);
        other.set(x, y);
        other.add();
        state.teams.updateTeamStats();
        other.team.data().tree().insert(other);
        return other;
    }

    private void configure(String args) {
        String result = combat.configure(reader.parse(args));
        check(reader.parse(result).getBoolean("ok"), result);
    }

    private JsonValue status() {
        return reader.parse(combat.status());
    }

    private void idle() {
        check(!combat.tracking() && combat.movement() == null && !player.shooting, combat.status());
    }

    private void rangeAndControl() {
        u.set(4 * tilesize, 16 * tilesize);
        float range = u.range();
        Unit other = enemy(u.x + range + 1f, u.y);
        configure("{enabled:true,fire:true}");
        combat.update(u, false, miner);
        idle();
        configure("{enabled:true,chase:true,standoff:0.75}");
        Vec2 velocity = u.vel.cpy();
        combat.update(u, false, miner);
        check(combat.tracking() && !player.shooting && !status().getBoolean("in_range"), combat.status());
        check(combat.movement() != null && Math.abs(combat.movement().dst(other) - range * 0.75f) < 0.01f
            && u.vel.equals(velocity), "approach without changing velocity");
        other.x = u.x + range * 0.75f;
        combat.update(u, false, miner);
        check(combat.movement() == null && status().getBoolean("in_range") && !player.shooting, combat.status());
        configure("{enabled:true,fire:true,chase:true}");
        combat.update(u, false, miner);
        check(player.shooting && u.mounts[0].shoot, combat.status());
        other.x = u.x + range + 0.1f;
        combat.update(u, false, miner);
        check(!player.shooting && !u.mounts[0].shoot && combat.movement() != null, combat.status());
        combat.update(u, true, miner);
        idle();
        other.x = u.x + tilesize;
        combat.update(u, false, miner);
        check(combat.movement() != null && player.shooting, combat.status());
        var plan = new BuildPlan(5, 5);
        u.addBuild(plan);
        String before = combat.status();
        for (String invalid : new String[]{"enabled:1", "enabled:true,fire:1", "enabled:true,chase:1",
            "enabled:true,chase_radius:0", "enabled:true,chase_radius:129", "enabled:false,standoff:1",
            "enabled:true,standoff:0", "enabled:true,standoff:null", "enabled:true,chase_radius:\"32\""}) {
            String result = combat.configure(reader.parse("{" + invalid + "}"));
            check(!reader.parse(result).getBoolean("ok") && combat.status().equals(before)
                && u.plans.size == 1 && u.plans.first() == plan, invalid);
        }
        combat.update(u, false, miner);
        idle();
        u.plans.clear();
        combat.update(u, false, miner);
        check(player.shooting, combat.status());
        combat.release();
        idle();
        check(status().getBoolean("enabled") && status().getBoolean("fire") && status().getBoolean("chase")
            && !u.mounts[0].shoot, combat.status());
        other.remove();
    }

    private void boundaries() {
        u.set(12 * tilesize, 16 * tilesize);
        Vec2 anchor = new Vec2(u.x, u.y);
        Unit other = enemy(u.x + 2 * tilesize, u.y);
        configure("{enabled:true,chase:true,chase_radius:6,fire:true}");
        combat.update(u, false, miner, anchor, 4 * tilesize);
        check(combat.movement() != null && combat.movement().getX() < u.x
            && combat.movement().dst(anchor) <= 4 * tilesize && player.shooting, combat.status());
        other.x = anchor.x + 4 * tilesize + 1;
        combat.update(u, false, miner, anchor, 4 * tilesize);
        idle();
        combat.release();
        u.x += 4 * tilesize;
        other.x = anchor.x + 7 * tilesize;
        combat.update(u, false, miner);
        idle();
        combat.release();
        combat.update(u, false, miner, new Vec2(u.x, u.y), 4 * tilesize);
        check(combat.tracking(), combat.status());
        combat.update(u, false, miner, anchor, Float.NaN);
        idle();
        combat.update(u, false, miner, anchor, 2 * tilesize);
        idle();
        other.remove();
    }

    private void priorityAndLoss() {
        u.set(12 * tilesize, 16 * tilesize);
        Unit first = enemy(u.x + 5 * tilesize, u.y);
        configure("{enabled:true,fire:true,chase:true}");
        combat.update(u, false, miner);
        check(status().get("target").getInt("id") == first.id, combat.status());
        Unit closing = enemy(u.x, u.y + 6 * tilesize);
        closing.vel.set(0, -2f);
        int cooldown = status().getInt("scan_cooldown");
        check(cooldown > 0 && cooldown < 30, "bounded cooldown");
        for (int i = 0; i < cooldown; i++) combat.update(u, false, miner);
        check(status().get("target").getInt("id") == first.id, combat.status());
        combat.update(u, false, miner);
        check(status().get("target").getInt("id") == closing.id, combat.status());
        closing.remove();
        combat.update(u, false, miner);
        idle();
        combat.release();
        combat.update(u, false, miner);
        check(player.shooting, combat.status());
        first.team = Team.derelict;
        combat.update(u, false, miner);
        idle();
        first.team = Team.crux;
        first.remove();
    }

    private void filters() {
        Unit other = enemy(u.x + 2 * tilesize, u.y);
        boolean air = u.type.targetAir, ground = u.type.targetGround, buildings = u.type.targetBuildingsMobile;
        boolean fog = state.rules.fog;
        var tile = world.tile(16, 16);
        try {
            configure("{enabled:true,fire:true,chase:true}");
            combat.update(u, false, miner);
            check(player.shooting, combat.status());
            state.rules.fog = true;
            combat.update(u, false, miner);
            idle();
            state.rules.fog = false;
            u.type.targetGround = false;
            combat.release();
            combat.update(u, false, miner);
            idle();
            other.elevation = 1f;
            u.type.targetAir = true;
            combat.release();
            combat.update(u, false, miner);
            check(player.shooting, combat.status());
            u.type.targetAir = false;
            combat.update(u, false, miner);
            idle();
            tile.setBlock(Blocks.copperWall, Team.crux, 0);
            u.type.targetGround = true;
            u.type.targetBuildingsMobile = true;
            combat.release();
            combat.update(u, false, miner);
            check(player.shooting && status().get("target").getString("kind").equals("building"), combat.status());
            tile.setBlock(Blocks.copperWall, player.team(), 0);
            combat.update(u, false, miner);
            idle();
        } finally {
            u.type.targetAir = air;
            u.type.targetGround = ground;
            u.type.targetBuildingsMobile = buildings;
            state.rules.fog = fog;
            other.remove();
            tile.setAir();
        }
    }

    private Unit replace(UnitType type) {
        player.unit().remove();
        Unit next = type.create(player.team());
        next.set(24 * tilesize, 16 * tilesize);
        player.unit(next);
        next.add();
        return next;
    }

    private void respawn() {
        configure("{enabled:true,fire:true,chase:true,chase_radius:5}");
        u.dead = true;
        check(!reader.parse(combat.configure(reader.parse("{enabled:true}"))).getBoolean("ok"), "dead unit");
        combat.update(u, false, miner);
        idle();
        u.dead = false;
        Unit next = replace(UnitTypes.alpha);
        Unit other = enemy(next.x - 2 * tilesize, next.y);
        combat.update(next, false, miner);
        check(player.shooting && combat.movement() != null, combat.status());
        Unit ground = replace(UnitTypes.dagger);
        combat.update(ground, false, miner);
        check(combat.tracking() && player.shooting && combat.movement() == null, combat.status());
        other.remove();
        configure("{enabled:false}");
        idle();
        check(!status().getBoolean("chase") && !status().getBoolean("fire"), combat.status());
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
