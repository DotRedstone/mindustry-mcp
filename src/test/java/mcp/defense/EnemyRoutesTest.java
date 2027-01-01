package mcp.defense;

import mcp.world.CoastSurvey;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import java.util.List;

import static mindustry.Vars.*;

/** 在同一组原版路线格上比较开关，实放炮台、装弹后独立核对首次入射和覆盖。 */
public final class EnemyRoutesTest {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static JsonValue predict(String args) {
        var reader = new JsonReader();
        return reader.parse(EnemyRoutes.predict(reader.parse("{" + args + "}")));
    }

    private static JsonValue defense(String args) {
        var reader = new JsonReader();
        var res = reader.parse(CoastalDefense.plan(reader.parse("{x:42,y:48,radius:40,max_turrets:1" + args + "}")));
        check(res.getBoolean("dry_run") && res.getInt("queued") == 0, res.toString());
        return res;
    }

    private static boolean at(JsonValue point, int x, int y) {
        return point.getInt(0) == x && point.getInt(1) == y;
    }

    private record Stats(int covered, double firstDistance) {}

    private static Stats measure(JsonValue plan, List<EnemyRoutes.Route> sameRoutes) {
        var station = plan.get("stations").get(0);
        var order = station.get("supply_items");
        var anchor = world.tile(order.getInt("x"), order.getInt("y"));
        anchor.setBlock(content.block(station.get("turret").getString("block")), player.team(), 0);
        try {
            var gun = (ItemTurretBuild)anchor.build;
            var ammo = content.item(order.getString("item"));
            check(gun.acceptStack(ammo, order.getInt("amount"), player.unit()) == order.getInt("amount"), "ammo");
            gun.handleStack(ammo, order.getInt("amount"), player.unit());
            var coverage = new TurretCoverage(42, 48, 40);
            int covered = 0;
            double firstDistance = 0;
            for (int i = 0; i < sameRoutes.size(); i++) {
                var path = sameRoutes.get(i).tiles();
                Tile first = null, previous = path.get(0);
                int hits = 0;
                for (Tile t : path) {
                    if (first == null) firstDistance += Math.hypot(t.x - previous.x, t.y - previous.y);
                    if (coverage.ready(t, false) > 0) {
                        if (first == null) first = t;
                        hits++;
                    }
                    previous = t;
                }
                check(first != null, "first distance undefined on an uncovered route");
                if (plan.has("naval_routes")) {
                    var row = plan.get("naval_routes").get("routes").get(i).get("after_loading");
                    check(hits == row.getInt("covered") && row.getInt("zone_steps") == path.size()
                        && at(row.get("first_in_range"), first.x, first.y), row.toString());
                }
                covered += hits;
            }
            return new Stats(covered, firstDistance / sameRoutes.size());
        } finally {
            anchor.setAir();
        }
    }

    private static void sea() {
        player.team().cores().clear();
        world.loadGenerator(96, 96, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor((t.x < 41 ? Blocks.deepwater : t.x < 43 ? Blocks.water : Blocks.stone).asFloor());
        });
        world.tile(79, 80).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 1000);
        var spawn = world.tile(7, 80);
        spawner.getSpawns().add(spawn);
        var reserved = new BuildPlan(85, 85, 0, Blocks.copperWall);
        player.unit().addBuild(reserved);
        float zone = state.rules.dropZoneRadius;
        state.rules.dropZoneRadius = 6 * tilesize;
        try {
            var r = predict("");
            check(r.getBoolean("ok") && r.getInt("target_count") == 1
                && at(r.get("targets").get(0), 79, 80) && r.get("routes").size == 4, r.toString());
            var direct = predict("from_x:7,from_y:80,to_x:36,to_y:80").get("routes").get(0);
            check(direct.getString("stop").equals("target") && at(direct.get("end"), 36, 80)
                && direct.get("waypoints").size == 2 && !direct.getBoolean("waypoints_truncated"), direct.toString());
            var routes = new EnemyRoutes(true, null, null).routes;
            for (var route : routes) {
                check(route.source().equals("spawn_sample") && route.tiles().size() > 30, route.toString());
                for (var t : route.tiles()) check(CoastSurvey.water(t), "naval route left water");
            }
            var plain = defense(",use_routes:false");
            var guided = defense("");
            check(plain.getBoolean("ok") && guided.getBoolean("ok") && !plain.has("naval_routes"), "route switch");
            var summary = guided.get("naval_routes");
            check(summary.getInt("outside_routes") == 0, "missing ship in zone");
            var south = new JsonReader().parse(CoastalDefense.plan(new JsonReader().parse(
                "{action:audit,x:42,y:14,radius:10}"))).get("naval_routes");
            check(south.getInt("outside_routes") == 4 && south.getInt("zone_visits") == 0, "bypassed coast");
            for (var row : south.get("routes")) {
                check(row.get("nearest_to_zone").getInt(1) > 24 && row.getString("zone_relation").equals("outside"),
                    "wrong outside route");
            }
            check(summary.getInt("current_covered_visits") == 0, "empty coast");
            check(!defense(",use_routes:1").getBoolean("ok"), "invalid switch");
            for (String invalid : List.of("domain:air", "domain:null", "domain:[]", "from_x:1", "to_y:3",
                "from_x:1.5,from_y:2", "to_x:96,to_y:6", "from_x:60,from_y:5")) {
                check(!predict(invalid).getBoolean("ok"), "accepted " + invalid);
            }
            check(player.unit().plans.size == 1 && player.unit().plans.first() == reserved, "changed queue");
            var before = measure(plain, routes);
            var after = measure(guided, routes);
            System.out.println("EnemyRoutesTest before=" + before + " after=" + after + " visits=" + summary.getInt("zone_visits"));
            check(before.covered < after.covered && before.firstDistance > after.firstDistance, "route improvement");
            check(after.covered == summary.getInt("after_loading_covered_visits"), "projection mismatch");
        } finally {
            player.unit().plans.clear();
            spawner.getSpawns().remove(spawn);
            state.rules.dropZoneRadius = zone;
            player.team().cores().clear();
        }
    }

    private static void ground() {
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x == 16 && t.y != 24) t.setBlock(Blocks.stoneWall);
            }
        });
        check(!predict("").getBoolean("ok"), "stale spawn");
        String request = "domain:ground,from_x:4,from_y:10,to_x:27,to_y:10";
        var route = predict(request).get("routes").get(0);
        check(route.getString("source").equals("explicit") && route.getString("stop").equals("target")
            && at(route.get("end"), 27, 10) && route.getInt("steps") > 23, route.toString());
        world.tile(16, 24).setBlock(Blocks.stoneWall);
        check(predict(request).get("routes").get(0).getString("stop").equals("unreachable"), "closed passage");
        world.tile(16, 10).setBlock(Blocks.copperWall, player.team(), 0);
        var hit = predict(request).get("routes").get(0);
        check(hit.getString("stop").equals("collision") && at(hit.get("blocked_at"), 16, 10), hit.toString());
    }

    public static void run() {
        sea();
        ground();
        System.out.println("EnemyRoutesTest OK");
    }
}
