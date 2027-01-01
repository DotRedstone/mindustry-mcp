package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import java.util.BitSet;
import java.util.List;

import static mindustry.Vars.*;

public final class GroundDefenseTest {
    private static final String AREA = "radius:40";
    private static final String AUDIT = AREA + ",action:audit";

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static JsonValue query(String fields) {
        var reader = new JsonReader();
        var queue = player.unit().plans;
        var head = queue.isEmpty() ? null : queue.first();
        int size = queue.size;
        var r = reader.parse(GroundDefense.plan(reader.parse("{" + fields + "}")));
        check(r.getBoolean("dry_run") && r.getInt("queued") == 0, "preview only");
        if (r.getBoolean("batch_ready")) {
            check(r.getBoolean("ok") && r.getBoolean("requires_ammo") && !r.getBoolean("continuous_supply"), "flags");
            check(reader.parse(BuildTools.batchBuild(r)).getBoolean("ok"), "batch");
            check(reader.parse(ConstructionTask.validate(r)).getBoolean("ok"), "validate");
        } else {
            check(r.get("plans").size == 0 && r.get("supply_items").size == 0, "unexpected orders");
        }
        check(queue.size == size && (head == null || head == queue.first()), "queue changed");
        return r;
    }

    private static void place(JsonValue r) {
        check(r.getBoolean("batch_ready"), r.toString());
        var reserved = BuildSafety.reservations(player.unit());
        for (var p : r.get("plans")) {
            Tile anchor = world.tile(p.getInt("x"), p.getInt("y"));
            var block = content.block(p.getString("block"));
            anchor.getLinkedTilesAs(block, t -> {
                check(t.block() == Blocks.air && !reserved.containsKey(t), "overlap");
                for (Tile spawn : spawner.getSpawns()) {
                    check(!t.within(spawn, state.rules.dropZoneRadius + tilesize), "drop zone");
                }
                for (int d = 0; d < 4; d++) {
                    Tile n = t.nearby(d);
                    check(n == null || n.block() != Blocks.conveyor, "belt interception");
                }
            });
            anchor.setBlock(block, player.team(), 0);
        }
    }

    private static void load(JsonValue r) {
        check(r.get("supply_items").size == r.get("plans").size, "one order per gun");
        for (var order : r.get("supply_items")) {
            var gun = (ItemTurretBuild)world.build(order.getInt("x"), order.getInt("y"));
            var item = content.item(order.getString("item"));
            int n = order.getInt("amount");
            check(order.getString("action").equals("preview") && gun.allowDeposit()
                && gun.acceptStack(item, n, player.unit()) == n, "ammo acceptance");
            gun.handleStack(item, n, player.unit());
        }
    }

    // 直接按原版炮台当前射程走一次重算的路线，独立核对首次入射坐标和两种距离。
    private static double firstDistance(JsonValue audit) {
        var routes = new EnemyRoutes(false, null, null).routes;
        var core = player.bestCore().tile;
        double total = 0;
        int index = 0;
        for (var route : routes) {
            var row = audit.get("ground_routes").get("routes").get(index++).get("current");
            Tile previous = route.tiles().get(0);
            double distance = 0;
            boolean found = false;
            for (Tile t : route.tiles()) {
                distance += Math.hypot(t.x - previous.x, t.y - previous.y);
                previous = t;
                for (var build : mindustry.gen.Groups.build) {
                    if (!(build instanceof ItemTurretBuild b) || b.team != player.team() || b.ammo.isEmpty()
                        || world.build(b.tileX(), b.tileY()) != b || b.dst(t) < b.minRange() || b.dst(t) > b.range()) continue;
                    var first = row.get("first_in_range");
                    check(first.getInt(0) == t.x && first.getInt(1) == t.y
                        && Math.abs(row.getDouble("first_distance_tiles") - distance) < 0.001
                        && Math.abs(row.getDouble("first_core_distance_tiles") - Math.hypot(t.x - core.x, t.y - core.y)) < 0.001,
                        "wrong first intercept");
                    found = true;
                    total += distance;
                    break;
                }
                if (found) break;
            }
            check(found, "missed route");
        }
        return total / routes.size();
    }

    private static void southwest() {
        var stock = player.bestCore().items;
        int price = Blocks.duo.requirements[0].amount;
        stock.set(Items.copper, price);
        check(query(AREA).getString("error").equals("insufficient_materials_or_ammo"), "shared stock");
        stock.set(Items.copper, price + 8);
        var guard = world.tile(54, 49);
        guard.setBlock(Blocks.duo, player.team(), 0);
        var empty = query(AUDIT);
        check(empty.get("current").getInt("uncovered_routes") == 4
            && empty.get("ground_routes").get("routes").get(0).get("current").get("first_distance_tiles").isNull()
            && empty.get("turrets").get(0).getString("reason").equals("no_ammo"), "empty guard");
        ((ItemTurretBuild)guard.build).handleItem(null, Items.copper);
        var before = query(AUDIT);
        double late = firstDistance(before);
        var r = query(AREA + ",dry_run:false");
        check(r.get("plans").size == 1 && r.get("budget_with_ammo").getInt("copper") == price + 8
            && stock.get(Items.copper) == price + 8, "exact shared budget");
        place(r);
        check(firstDistance(query(AUDIT)) == late, "unloaded gun counted");
        load(r);
        var after = query(AUDIT);
        double early = firstDistance(after);
        var current = after.get("current");
        check(early + 10 < late && current.getInt("transport_covered") > before.get("current").getInt("transport_covered")
            && current.getInt("core_visits") > 0 && current.getInt("core_covered") == current.getInt("core_visits")
            && current.getInt("covered") == r.get("after_loading").getInt("covered"), "interception gain");
        check(query(AREA).getString("error").equals("already_covered"), "redundant plan");
        System.out.println("GroundDefenseTest SW first=" + late + " -> " + early
            + " transport=" + before.get("current").getInt("transport_covered") + " -> " + current.getInt("transport_covered")
            + "/" + current.getInt("transport_visits") + " core=" + current.getInt("core_covered") + "/" + current.getInt("core_visits"));
        guard.setAir();
        for (var p : r.get("plans")) world.tile(p.getInt("x"), p.getInt("y")).setAir();
    }

    private static void artillery() {
        var stock = player.bestCore().items;
        for (var item : content.items()) stock.set(item, 1000);
        float radius = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 200 * tilesize;
            var none = query(AREA);
            check(none.getString("error").equals("no_safe_site_with_gain") && !none.getBoolean("stock_limited"),
                "drop zone covers all sites");
        } finally {
            state.rules.dropZoneRadius = radius;
        }
        var banned = state.rules.bannedBlocks;
        boolean duo = banned.add(Blocks.duo), hail = banned.add(Blocks.hail);
        JsonValue r;
        try {
            r = query(AREA + ",max_turrets:1");
        } finally {
            if (duo) banned.remove(Blocks.duo);
            if (hail) banned.remove(Blocks.hail);
        }
        check(r.getBoolean("ok"), r.toString());
        var station = r.get("stations").get(0);
        var turret = station.get("turret");
        check(turret.getString("block").equals("ripple"), station.toString());
        place(r);
        load(r);
        Tile anchor = world.tile(turret.getInt("x"), turret.getInt("y"));
        var gun = (ItemTurretBuild)anchor.build;
        check(station.getFloat("min_range_tiles") * tilesize == gun.minRange()
            && station.getFloat("range_tiles") * tilesize == gun.range(), "artillery limits");
        // 把同型炮的射程圆移到路旁，保证样本包含内圈盲区，而非只核对最优炮位。
        var routes = new GroundRoutes(52, 52, 40, player.bestCore().tile, new TurretCoverage(52, 52, 40));
        var close = world.tile(32, 30);
        var disk = routes.hits(close, gun.block.offset, 0, gun.range());
        var ring = routes.hits(close, gun.block.offset, gun.minRange(), gun.range());
        check(!ring.isEmpty() && ring.cardinality() < disk.cardinality(), "artillery blind zone");
        var after = query(AUDIT);
        check(after.get("current").getInt("covered") == r.get("after_loading").getInt("covered"),
            "artillery projection");
        firstDistance(after);
        anchor.setAir();
        stock.clear();
    }

    private static void multiple() {
        var other = world.tile(88, 88);
        spawner.getSpawns().add(other);
        try {
            player.bestCore().items.set(Items.copper, 500);
            var r = query(AREA + ",max_turrets:3");
            int missed = r.get("current").getInt("uncovered_routes");
            check(missed == 8 && r.get("after_loading").getInt("uncovered_routes") == 0, "multiple origins");
            var flank = query("x:28,y:28,radius:10,max_turrets:2");
            var prediction = flank.get("ground_routes");
            check(prediction.getInt("outside_routes") == 4 && prediction.getInt("unreachable_routes") == 0
                && flank.get("after_loading").getInt("outside_routes") == 4
                && flank.get("after_loading").getInt("uncovered_routes") == 0, "local coverage hid a flank");
            for (var row : prediction.get("routes")) {
                if (row.get("start").getInt(0) > 52) {
                    check(row.getString("zone_relation").equals("outside") && row.getInt("zone_visits") == 0
                        && row.get("nearest_to_zone").getInt(0) > 38, "missing bypass coordinates");
                } else {
                    check(row.getString("zone_relation").equals("crosses") && row.getInt("zone_visits") > 0, "in zone");
                }
            }
            check(query(AREA + ",max_turrets:1").get("after_loading").getInt("uncovered_routes") == 0,
                "one gun must keep both flanks");
            place(r);
            check(query(AUDIT).get("current").getInt("uncovered_routes") == missed, "unloaded defense");
            load(r);
            var after = query(AUDIT);
            check(after.get("current").getInt("uncovered_routes") == 0, "leaking route");
            System.out.println("GroundDefenseTest two spawns uncovered=" + missed + " -> 0 guns="
                + r.get("plans").size + " first=" + firstDistance(after));
        } finally {
            spawner.getSpawns().remove(other);
        }
    }

    private static final String HALL = "x:47,y:48,radius:40";

    private record Result(double first, int covered, int core, int transport) {}

    private static Result measure(JsonValue plan) {
        check(plan.getInt("x") == 47 && plan.getInt("y") == 48 && plan.getInt("radius") == 40, "zone moved");
        place(plan);
        try {
            var empty = query(HALL + ",action:audit");
            check(empty.get("current").getInt("uncovered_routes") == 4, "empty corridor guns");
            load(plan);
            var audit = query(HALL + ",action:audit");
            var c = audit.get("current");
            check(c.getInt("uncovered_routes") == 0 && c.getInt("covered") == plan.get("after_loading").getInt("covered"),
                "corridor coverage");
            for (var lane : audit.get("ground_routes").get("routes")) {
                check(lane.get("current").getInt("covered") >= 24, "grazing corridor coverage");
            }
            return new Result(firstDistance(audit), c.getInt("covered"), c.getInt("core_covered"), c.getInt("transport_covered"));
        } finally {
            for (var p : plan.get("plans")) world.tile(p.getInt("x"), p.getInt("y")).setAir();
        }
    }

    private static void compare(boolean detour) {
        var legacy = query(HALL + ",max_turrets:1,forward:false");
        var front = query(HALL + ",max_turrets:1");
        var explicit = query(HALL + ",max_turrets:1,forward:true");
        check(!legacy.getBoolean("forward") && front.getBoolean("forward")
            && front.get("plans").toString().equals(explicit.get("plans").toString()), "forward default");
        check(legacy.get("current").toString().equals(front.get("current").toString()), "same visits");
        Result old = measure(legacy), early = measure(front), pair = measure(query(HALL + ",max_turrets:2"));
        System.out.println("GroundDefenseTest detour=" + detour + " legacy=" + old + " forward=" + early + " pair=" + pair);
        check(early.first + 15 < old.first && early.covered * 10 >= old.covered * 9, "earlier sustained fire");
        check(pair.first <= early.first && pair.core == front.get("current").getInt("core_visits")
            && pair.transport >= old.transport, "rear coverage");
    }

    private static void corridor() {
        world.loadGenerator(96, 96, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.y == 24 || t.y == 72) t.setBlock(Blocks.stoneWall);
            }
        });
        world.tile(84, 48).setBlock(Blocks.coreShard, player.team(), 0);
        for (int x = 55; x < 83; x++) world.tile(x, 49).setBlock(Blocks.conveyor, player.team(), 0);
        player.bestCore().items.set(Items.copper, 500);
        var spawn = world.tile(10, 48);
        var queued = new BuildPlan(27, 44, 0, Blocks.copperWallLarge);
        var radius = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 10 * tilesize;
            spawner.getSpawns().add(spawn);
            player.unit().addBuild(queued);
            compare(false);
            for (int y = 25; y <= 58; y++) world.tile(38, y).setBlock(Blocks.stoneWall);
            compare(true);
            // 防区北界截断绕墙段。相邻编号之间可能隔着多格区外行程。
            var lanes = new GroundRoutes(47, 17, 40, player.bestCore().tile, new TurretCoverage(47, 17, 40));
            var path = new EnemyRoutes(false, null, null).routes.get(0).tiles();
            int split = 0;
            while (split < path.size() && path.get(split).y <= 57) split++;
            int back = split;
            while (back < path.size() && path.get(back).y > 57) back++;
            check(split >= 6 && back > split && back + 9 <= path.size(), "route must leave and reenter");
            var splitRun = new BitSet();
            splitRun.set(split - 3, split + 3);
            var continuous = new BitSet();
            continuous.set(split + 3, split + 9);
            check(lanes.gain(splitRun, true) < lanes.gain(continuous, true), "joined across zone boundary");
            var graze = new BitSet();
            graze.set(0);
            check(lanes.gain(graze, true) < lanes.gain(continuous, true), "single point outranks sustained fire");
            check(player.unit().plans.size == 1 && player.unit().plans.first() == queued
                && player.bestCore().items.get(Items.copper) == 500, "reserved plan or stock changed");
        } finally {
            player.unit().plans.clear();
            spawner.getSpawns().remove(spawn);
            state.rules.dropZoneRadius = radius;
            player.team().cores().clear();
        }
    }

    public static void run() {
        check(!query("").getBoolean("ok"), "no core");
        world.loadGenerator(104, 104, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(52, 52).setBlock(Blocks.coreShard, player.team(), 0);
        for (int i = 21; i <= 50; i++) {
            world.tile(i, i).setBlock(Blocks.conveyor, player.team(), 0);
            world.tile(i + 1, i).setBlock(Blocks.conveyor, player.team(), 1);
        }
        check(query("").getString("error").equals("no_matching_origins"), "no spawn");
        var spawn = world.tile(16, 16);
        float old = state.rules.dropZoneRadius;
        boolean onlyCore = state.rules.onlyDepositCore;
        try {
            spawner.getSpawns().add(spawn);
            player.unit().addBuild(new BuildPlan(34, 29, 0, Blocks.copperWallLarge));
            state.rules.dropZoneRadius = 8 * tilesize;
            for (String bad : List.of("x:1", "y:2", "x:-1,y:3", "radius:41", "radius:6.5", "action:start",
                "max_turrets:13", "radius:16,radius:20", "dry_run:1", "unknown:true", "forward:1",
                "forward:null", "forward:\"false\"", "forward:[]", "forward:true,forward:false")) {
                check(!query(bad).has("current"), bad);
            }
            check(query("x:90,y:10,radius:6").getString("error").equals("no_ground_route_in_zone"), "outside");
            for (int y = 0; y < world.height(); y++) world.tile(19, y).setBlock(Blocks.stoneWall);
            var sealed = query(AREA);
            check(sealed.getString("error").equals("no_ground_route_in_zone")
                && sealed.get("ground_routes").getInt("unreachable_routes") == 4
                && sealed.get("ground_routes").getInt("outside_routes") == 0, "sealed");
            for (int y = 0; y < world.height(); y++) world.tile(19, y).setAir();
            check(query(AREA).getBoolean("stock_limited"), "empty stock");
            state.rules.onlyDepositCore = true;
            check(query(AREA).getString("error").equals("only_deposit_core"), "deposit forbidden");
            state.rules.onlyDepositCore = false;
            player.unit().addItem(Items.copper, 1);
            check(query(AREA).getString("error").equals("cargo_not_empty"), "loaded carrier");
            player.unit().clearItem();
            southwest();
            artillery();
            multiple();
        } finally {
            state.rules.onlyDepositCore = onlyCore;
            state.rules.dropZoneRadius = old;
            player.unit().plans.clear();
            player.unit().clearItem();
            spawner.getSpawns().remove(spawn);
            player.team().cores().clear();
        }
        corridor();
        System.out.println("GroundDefenseTest OK");
    }
}
