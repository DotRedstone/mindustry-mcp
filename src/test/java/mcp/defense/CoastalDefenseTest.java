package mcp.defense;

import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.world.WorldTools;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.content.Items;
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

    private static double measure(String area, JsonValue result, java.util.List<EnemyRoutes.Route> routes) {
        check(result.getBoolean("ok") && result.get("stations").size == 1, "single battery");
        var order = result.get("stations").get(0).get("supply_items");
        var anchor = world.tile(order.getInt("x"), order.getInt("y"));
        for (var p : result.get("plans")) {
            world.tile(p.getInt("x"), p.getInt("y")).setBlock(content.block(p.getString("block")), player.team());
        }
        try {
            var gun = (ItemTurretBuild)anchor.build;
            var empty = plan(area + ",action:audit").get("naval_routes");
            check(empty.getInt("current_covered_visits") == 0, "unloaded battery");
            gun.handleStack(content.item(order.getString("item")), order.getInt("amount"), player.unit());
            var loaded = plan(area + ",action:audit").get("naval_routes");
            var coverage = new TurretCoverage(55, 40, 40);
            double sum = 0;
            for (int i = 0; i < routes.size(); i++) {
                var path = routes.get(i).tiles();
                var previous = path.get(0);
                double travel = 0, first = -1;
                int hits = 0;
                for (var t : path) {
                    travel += Math.hypot(t.x - previous.x, t.y - previous.y);
                    previous = t;
                    if (Math.abs(t.x - 55) > 40 || coverage.ready(t, false) == 0) continue;
                    if (hits++ == 0) first = travel;
                }
                var projected = result.get("naval_routes").get("routes").get(i).get("after_loading");
                var actual = loaded.get("routes").get(i).get("current");
                check(empty.get("routes").get(i).get("current").get("first_distance_tiles").isNull(), "empty first");
                check(hits >= 5 && first > 0 && hits == projected.getInt("covered")
                    && Math.abs(projected.getDouble("first_distance_tiles") - first) < 0.001
                    && Math.abs(actual.getDouble("first_distance_tiles") - first) < 0.001, projected.toString());
                sum += first;
            }
            return sum / routes.size();
        } finally {
            for (var p : result.get("plans")) world.tile(p.getInt("x"), p.getInt("y")).setAir();
        }
    }

    private static void channel() {
        world.loadGenerator(112, 84, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor((Math.abs(t.y - 40) <= 5 ? Blocks.deepwater : Blocks.stone).asFloor());
        });
        world.tile(6, 40).setBlock(Blocks.coreShard, player.team());
        var core = player.bestCore();
        core.items.set(Items.copper, 1000);
        String area = "x:55,y:40,radius:40,max_turrets:1";
        var spawn = world.tile(105, 40);
        float zone = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 6 * tilesize;
            var fallback = plan(area);
            check(fallback.getBoolean("ok") && fallback.get("naval_routes").getInt("zone_visits") == 0
                && fallback.get("plans").toString().equals(plan(area + ",use_routes:false").get("plans").toString()), "no routes");
            spawner.getSpawns().add(spawn);
            var routes = new EnemyRoutes(true, null, null).routes;
            check(routes.size() == 4, "channel origins");
            var old = plan(area + ",forward:false");
            var front = plan(area);
            check(front.get("plans").toString().equals(plan(area + ",forward:true").get("plans").toString()), "default");
            check(plan(area + ",use_routes:false").get("plans").toString().equals(
                plan(area + ",use_routes:false,forward:false").get("plans").toString()), "disabled routes");
            for (String invalid : new String[]{"1", "null", "[]", "\"true\"", "true,forward:false"}) {
                check(!plan(area + ",forward:" + invalid).getBoolean("ok"), "accepted " + invalid);
            }
            check(core.items.get(Items.copper) == 1000 && plan(area + ",action:audit").get("turrets").size == 0, "preview changed map or stock");
            double before = measure(area, old, routes), after = measure(area, front, routes);
            System.out.println("CoastalDefenseTest channel first=" + before + " -> " + after);
            check(after + 20 < before, "late interception");
        } finally {
            spawner.getSpawns().remove(spawn);
            state.rules.dropZoneRadius = zone;
            player.team().cores().clear();
        }
    }

    private static void landApproach() {
        var spawn = world.tile(45, 12);
        spawner.getSpawns().add(spawn);
        try {
            var ground = new EnemyRoutes(false, null, null);
            check(ground.routes.size() == 4, "mixed coast missing land samples");
            for (boolean routes : new boolean[]{false, true}) {
                var r = plan("x:42,y:48,radius:40,max_turrets:8,use_routes:" + routes);
                check(r.getBoolean("ok") && r.get("ground_current").getInt("routes") == 4
                    && r.get("ground_current").getInt("uncovered_routes") > 0, "ground warning");
                for (var route : ground.routes) {
                    for (var tile : route.tiles()) {
                        for (var p : r.get("plans")) {
                            var t = world.tile(p.getInt("x"), p.getInt("y"));
                            t.getLinkedTilesAs(content.block(p.getString("block")), part ->
                                check(Math.abs(part.x - tile.x) + Math.abs(part.y - tile.y) > 1, "blocked ground corridor"));
                        }
                        for (var s : r.get("stations")) {
                            var port = s.get("feed_tile");
                            check(Math.abs(port.getInt("x") - tile.x) + Math.abs(port.getInt("y") - tile.y) > 1, "feed on path");
                        }
                    }
                }
            }
        } finally {
            spawner.getSpawns().remove(spawn);
        }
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
        var sites = new CoastalBattery.Sites(65, 48, 20, null);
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
            landApproach();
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
        channel();
    }
}
