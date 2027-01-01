package mcp.combat;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.type.UnitType;

import java.util.ArrayList;
import java.util.List;

import static mindustry.Vars.*;

/** 固定图核对客户端敌情快照，不改变索敌或飞行状态。 */
public final class NavalContactTest {
    private final List<Unit> spawned = new ArrayList<>();
    private final JsonReader reader = new JsonReader();

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private Unit add(UnitType type, Team team, int x) {
        Unit u = type.create(team);
        u.set(x * tilesize, 12 * tilesize);
        u.add();
        spawned.add(u);
        return u;
    }

    private JsonValue query(String args) {
        return reader.parse(CombatTools.enemies(reader.parse("{" + args + "}")));
    }

    private static JsonValue contact(JsonValue report, Unit unit, String domain) {
        for (var row : report.get("enemies")) {
            if (row.getInt("id") != unit.id || !row.getString("type").equals(unit.type.name)) continue;
            check(row.getString("domain").equals(domain), row.toString());
            check(row.getString("kind").equals(domain.equals("air") ? "air" : "ground"), row.toString());
            return row;
        }
        throw new AssertionError("missing " + unit.type.name);
    }

    private void verify() {
        for (int x = 4; x <= 10; x++) world.tile(x, 12).setFloor(Blocks.water.asFloor());
        var boat = add(UnitTypes.risso, Team.crux, 4);
        var hover = add(UnitTypes.elude, Team.crux, 6);
        var walker = add(UnitTypes.atrax, Team.crux, 7);
        var plane = add(UnitTypes.flare, Team.crux, 9);
        var tank = add(UnitTypes.fortress, Team.crux, 12);
        var miner = add(UnitTypes.mono, Team.crux, 13);
        var repair = add(UnitTypes.evoke, Team.crux, 14);
        var distant = add(UnitTypes.minke, Team.crux, 24);
        add(UnitTypes.risso, player.team(), 5);
        add(UnitTypes.risso, Team.derelict, 8);
        world.tile(11, 12).setBlock(Blocks.duo, Team.crux);
        check(CombatTools.naval(boat) && CombatTools.naval(distant), "naval classification independent of floor");
        check(!CombatTools.naval(hover) && !CombatTools.naval(walker) && !CombatTools.naval(plane), "water tile");

        String origin = "x:4,y:12,include_buildings:true";
        var full = query(origin);
        check(full.getInt("visible_units") == 8 && full.getInt("visible_naval") == 2, full.toString());
        check(full.getInt("matched") == 9, full.toString());
        for (var row : full.get("enemies")) {
            if (row.getString("kind").equals("building")) check(!row.has("domain"), "building retains old fields");
        }
        for (var ship : List.of(boat, distant)) {
            var row = contact(full, ship, "naval");
            check(row.getBoolean("has_weapons") && row.getBoolean("can_attack")
                && row.getBoolean("can_target_air") && row.getBoolean("can_target_ground"), row.toString());
            check(Math.abs(row.getFloat("weapon_range_tiles") - ship.range() / tilesize) < 0.001f, "ship range");
        }
        contact(full, hover, "ground");
        contact(full, walker, "ground");
        contact(full, plane, "air");
        var land = contact(full, tank, "ground");
        check(!land.getBoolean("can_target_air") && land.getBoolean("can_target_ground"), "ground only");
        for (var unit : List.of(miner, repair)) {
            var row = contact(full, unit, "air");
            check(row.getBoolean("has_weapons") == (unit == repair), "repair mount");
            check(!row.getBoolean("can_attack") && !row.getBoolean("can_target_air")
                && !row.getBoolean("can_target_ground") && row.getFloat("weapon_range_tiles") == 0, row.toString());
        }

        var nearby = query(origin + ",radius:4,limit:1");
        check(nearby.getInt("visible_units") == 8 && nearby.getInt("visible_naval") == 2, "global counters");
        check(nearby.getInt("matched") == 3 && nearby.getBoolean("truncated")
            && nearby.get("enemies").size == 1, nearby.toString());
        contact(nearby, boat, "naval");
        distant.remove();
        check(query(origin).getInt("visible_naval") == 1, "removed ship");
    }

    public static void run() {
        var test = new NavalContactTest();
        try {
            test.verify();
        } finally {
            for (Unit unit : test.spawned) if (unit.isAdded()) unit.remove();
            world.tile(11, 12).setAir();
        }
        System.out.println("NavalContactTest OK");
    }
}
