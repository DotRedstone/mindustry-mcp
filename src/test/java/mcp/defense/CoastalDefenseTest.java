package mcp.defense;

import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.world.WorldTools;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import static mindustry.Vars.*;

public final class CoastalDefenseTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JsonValue plan(String args) {
        var reader = new JsonReader();
        int before = player.unit().plans.size;
        String raw = CoastalDefense.plan(reader.parse("{" + args + "}"));
        var r = reader.parse(raw);
        check(r.getBoolean("dry_run") && r.getInt("queued") == 0 && player.unit().plans.size == before, raw);
        if (r.getBoolean("batch_ready")) {
            check(reader.parse(BuildTools.batchBuild(r)).getBoolean("ok"), "batch preview");
            check(reader.parse(ConstructionTask.validate(r)).getBoolean("ok"), "task preview");
            check(player.unit().plans.size == before, "unexpected build");
        }
        return r;
    }

    private static int covered(JsonValue result, String phase, String domain) {
        return result.get(phase).get(domain).getInt("covered");
    }

    public static void run() {
        check(!plan("x:10,y:10").getBoolean("ok"), "dry land");
        check(!plan("x:10,y:10,radius:41").getBoolean("ok"), "radius");
        check(!plan("x:10,y:10,max_turrets:0").getBoolean("ok"), "limit");
        check(!plan("x:10,y:10,action:execute").getBoolean("ok"), "execution");
        player.team().cores().clear();
        world.loadGenerator(96, 96, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor((t.x < 41 ? Blocks.deepwater : t.x < 43 ? Blocks.water : Blocks.stone).asFloor());
        });
        // 四个朝向都验证偶数边长炮台的偏移、挡墙和补给口。
        var sites = new CoastalBattery.Sites(65, 48, 20);
        var scatter = CoastalBattery.Gun.of(Blocks.scatter, mindustry.content.Items.lead);
        for (int d = 0; d < 4; d++) {
            var site = sites.find(world.tile(65, 48), d, scatter);
            check(site != null && site.walls().size() == 2 && site.footprint().size() == 7, "battery shape");
            for (var wall : site.walls()) {
                var inside = wall.nearby(d);
                check(inside.x >= site.anchor().x && inside.x <= site.anchor().x + 1
                    && inside.y >= site.anchor().y && inside.y <= site.anchor().y + 1, "wall facing");
            }
            check(site.port() == world.tile(65, 48).nearby(d).nearby(d).nearby(d), "rear port");
        }
        var reader = new JsonReader();
        var terrain = reader.parse(WorldTools.inspectRegion(reader.parse("{x:42,y:48,radius:2}")));
        check(terrain.get("terrain").getString(2).equals("~ww.."), terrain.toString());
        world.tile(80, 48).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        float old = state.rules.dropZoneRadius;
        var spawn = world.tile(36, 48);
        var boat = UnitTypes.risso.create(Team.crux);
        boat.set(24 * tilesize, 24 * tilesize);
        boat.add();
        try {
            spawner.getSpawns().add(spawn);
            state.rules.dropZoneRadius = 10 * tilesize;
            String area = "x:42,y:48,radius:40";
            for (int y = 56; y < 64; y++) {
                var t = world.tile(65, y);
                t.setBlock(Blocks.arc, player.team());
                t.build.power.status = 1;
            }
            var inland = plan(area + ",action:audit");
            check(inland.get("turrets").size == 8 && covered(inland, "current", "naval") == 0, "inland arc row");
            check(plan(area).getBoolean("stock_limited"), "empty stock");
            for (var item : content.items()) core.items.set(item, 1000);
            var reserved = new BuildPlan(43, 24, 0, Blocks.copperWallLarge);
            player.unit().addBuild(reserved);
            var r = plan(area + ",max_turrets:8,dry_run:false");
            check(r.getBoolean("ok") && r.getBoolean("requires_ammo") && !r.getBoolean("continuous_supply"), r.toString());
            check(r.get("contacts").size == 1 && r.get("contacts").get(0).getString("domain").equals("naval"), "visible ship");
            check(r.get("contacts").get(0).getInt("new_covering_after_loading") > 0, "uncovered ship");
            check(covered(r, "current", "naval") == 0 && covered(r, "after_loading", "naval") > 300
                && covered(r, "after_loading", "air") > 150, r.toString());
            boolean north = false, south = false;
            for (var p : r.get("plans")) {
                var t = world.tile(p.getInt("x"), p.getInt("y"));
                var b = content.block(p.getString("block"));
                t.getLinkedTilesAs(b, tile -> {
                    check(tile.block() == Blocks.air && tile.x >= 43 && !tile.within(spawn, 11 * tilesize), "unsafe footprint");
                    check(!BuildSafety.reservations(player.unit()).containsKey(tile), "queue collision");
                });
                if (b != Blocks.copperWall) {
                    north |= t.y > 57;
                    south |= t.y < 39;
                }
                t.setBlock(b, player.team(), 0);
            }
            check(north && south && player.unit().plans.first() == reserved, "coast spread and queue");
            var unloaded = plan(area + ",action:audit");
            check(unloaded.getBoolean("ok") && unloaded.get("plans").size == 0
                && covered(unloaded, "current", "naval") == 0 && covered(unloaded, "current", "air") == 0, "empty guns");
            for (var s : r.get("stations")) {
                var order = s.get("supply_items");
                var gun = (ItemTurretBuild)world.build(order.getInt("x"), order.getInt("y"));
                var item = content.item(order.getString("item"));
                check(gun.acceptStack(item, order.getInt("amount"), player.unit()) == order.getInt("amount"), "ammo compatibility");
                gun.handleStack(item, order.getInt("amount"), player.unit());
                var port = s.get("feed_tile");
                check(world.tile(port.getInt("x"), port.getInt("y")).block() == Blocks.air, "blocked supply port");
            }
            var after = plan(area + ",action:audit");
            for (String domain : new String[]{"naval", "air"}) {
                check(covered(after, "current", domain) == covered(r, "after_loading", domain), "projection " + domain);
            }
            System.out.println("CoastalDefenseTest OK turrets=" + r.get("stations").size + " samples=" + r.get("survey").getInt("water_samples")
                + " naval=" + covered(after, "current", "naval") + " air=" + covered(after, "current", "air"));
        } finally {
            state.rules.dropZoneRadius = old;
            spawner.getSpawns().remove(spawn);
            boat.remove();
            player.unit().plans.clear();
            player.team().cores().clear();
        }
    }
}
