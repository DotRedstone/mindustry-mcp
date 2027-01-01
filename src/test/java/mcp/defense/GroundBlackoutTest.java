package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import java.util.List;

import static mindustry.Vars.*;

public final class GroundBlackoutTest {
    private static final String PLAN = "blackout:true,radius:40";
    private static final String AUDIT = PLAN + ",action:audit";

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static JsonValue query(String fields) {
        var queue = player.unit().plans;
        var head = queue.first();
        var stock = player.bestCore().items;
        int copper = stock.get(Items.copper), graphite = stock.get(Items.graphite);
        var reader = new JsonReader();
        var r = reader.parse(GroundDefense.plan(reader.parse("{" + fields + "}")));
        check(r.getBoolean("dry_run") && r.getInt("queued") == 0 && queue.size == 1 && queue.first() == head,
            "queue changed");
        check(stock.get(Items.copper) == copper && stock.get(Items.graphite) == graphite, "stock changed");
        return r;
    }

    private static void powered() {
        var arc = world.tile(52, 56);
        arc.setBlock(Blocks.arc, player.team(), 0);
        arc.build.power.status = 1;
        var stock = player.bestCore().items;
        for (var item : content.items()) stock.set(item, 500);
        var normal = query("radius:6");
        check(!normal.getBoolean("blackout") && normal.getString("error").equals("already_covered"), "normal arc");
        var plan = query("radius:6,blackout:true,dry_run:false");
        var live = plan.get("current");
        var dark = plan.get("without_power");
        check(arc.build.power.status == 1 && live.getInt("covered") == live.getInt("visits")
            && live.getInt("covered") > 0 && dark.getInt("covered") == 0, "arc survived blackout");
        check(plan.getBoolean("batch_ready") && plan.get("plans").size == 1
            && plan.get("plans").get(0).getString("block").equals("duo")
            && plan.get("stations").get(0).getDouble("first_load_weight_ticks") > 0
            && plan.getString("stop_reason").equals("covered") && !plan.getBoolean("stock_limited"), "quick first load");
        arc.build.power.status = 0;
        var off = query("radius:6,action:audit");
        check(off.get("current").getInt("covered") == 0 && off.get("without_power").toString().equals(dark.toString()),
            "actual power loss");
        var site = plan.get("plans").get(0);
        Tile t = world.tile(site.getInt("x"), site.getInt("y"));
        t.setBlock(Blocks.duo, player.team(), 0);
        check(query("radius:6,action:audit").get("without_power").getInt("covered") == 0, "empty gun");
        ((ItemTurretBuild)t.build).handleItem(null, Items.copper);
        var loaded = query("radius:6,blackout:true");
        check(loaded.getString("stop_reason").equals("already_covered")
            && loaded.get("without_power").getInt("covered") == plan.get("after_loading").getInt("covered"),
            "recheck after loading");
        System.out.println("GroundBlackoutTest arc=" + live.getInt("covered") + " -> " + dark.getInt("covered")
            + " -> " + loaded.get("without_power").getInt("covered") + " with duo");
        t.setAir();
        arc.setAir();
        stock.clear();
    }

    private static void flanks() {
        var west = world.tile(26, 56);
        west.setBlock(Blocks.duo, player.team(), 0);
        var gun = (ItemTurretBuild)west.build;
        gun.handleItem(null, Items.copper);
        var audit = query(AUDIT);
        var dark = audit.get("without_power");
        check(dark.getInt("routes") == 8 && dark.getInt("uncovered_routes") == 4
            && dark.getInt("entry_uncovered_routes") == 4 && dark.getInt("core_uncovered_routes") == 8, "two flanks");
        int missing = 0;
        for (var row : audit.get("ground_routes").get("routes")) {
            boolean east = row.get("start").getInt(0) > 52;
            var lane = row.get("without_power");
            var gap = lane.get("nearest_core_gap");
            check(row.get("zone_entry").getInt(0) == row.get("start").getInt(0)
                && row.get("zone_entry").getInt(1) == row.get("start").getInt(1)
                && lane.getBoolean("entry_covered") != east && (lane.getInt("covered") == 0) == east,
                "wrong flank");
            check(!lane.get("first_uncovered").isNull() && !gap.isNull() && (gap.getInt(0) > 52) == east
                && Math.hypot(gap.getInt(0) - 52, gap.getInt(1) - 52) <= 3, "nearest core gap");
            missing += lane.getInt("core_uncovered");
        }
        check(missing > 0 && missing == dark.getInt("core_uncovered"), "core count");
        var arc = world.tile(78, 56);
        arc.setBlock(Blocks.arc, player.team(), 0);
        arc.build.power.status = 1;
        var mixed = query(AUDIT);
        check(mixed.get("current").getInt("uncovered_routes") == 0
            && mixed.get("without_power").toString().equals(dark.toString()), "power hid uncovered flank");
        player.bestCore().items.set(Items.copper, 500);
        var patch = query(PLAN + ",max_turrets:1");
        check(patch.getBoolean("batch_ready") && patch.get("after_loading").getInt("uncovered_routes") == 0
            && patch.get("after_loading").getInt("core_uncovered") == 0, "flank not protected");
        player.bestCore().items.clear();
        arc.setAir();
        var flank = query("x:78,y:52,radius:9,action:audit");
        check(flank.get("without_power").getInt("outside_routes") == 4
            && flank.get("without_power").getInt("core_visits") == 0, "outside zone");
        gun.handleItem(null, Items.graphite);
        check(query(AUDIT).get("without_power").getInt("covered") > dark.getInt("covered"), "ammo range");
        var top = gun.ammo.peek();
        top.amount = 0;
        check(query(AUDIT).get("without_power").toString().equals(dark.toString()) && gun.ammo.peek() == top,
            "next ammo or magazine order");
        gun.enabled = false;
        check(query(AUDIT).get("without_power").getInt("covered") == 0, "disabled gun");
        west.setAir();
    }

    private static void budget() {
        var stock = player.bestCore().items;
        int price = Blocks.duo.requirements[0].amount;
        stock.set(Items.copper, price);
        check(query(PLAN).getString("stop_reason").equals("insufficient_materials_or_ammo"), "missing first shot");
        stock.set(Items.copper, 2 * (price + 1));
        var pair = query(PLAN);
        check(pair.getBoolean("batch_ready") && pair.get("plans").size == 2
            && pair.getString("stop_reason").equals("insufficient_materials_or_ammo")
            && pair.get("budget_with_ammo").getInt("copper") == 2 * (price + 1), "reserve two shots");
        for (var order : pair.get("supply_items")) check(order.getInt("amount") == 1, "short first batch");
        stock.set(Items.copper, 500);
        stock.set(Items.lead, 1);
        stock.set(Items.graphite, 100);
        var plan = query(PLAN + ",max_turrets:1");
        check(plan.getBoolean("batch_ready") && plan.getBoolean("stock_limited")
            && plan.get("stock_limited_blocks").size == 1 && plan.get("stock_limited_blocks").getString(0).equals("ripple")
            && plan.get("affordable_blocks").size == 2
            && plan.getString("stop_reason").equals("max_turrets") && plan.get("after_loading").getInt("core_uncovered") == 0,
            "partial stock limit");
        check(query("radius:40").toString().equals(query("radius:40,blackout:false").toString()), "default changed");
        var original = state.rules.bannedBlocks;
        var banned = original.copy();
        try {
            state.rules.bannedBlocks = banned;
            banned.add(Blocks.duo);
            var hail = query(PLAN + ",max_turrets:1");
            check(hail.getBoolean("batch_ready") && hail.get("plans").get(0).getString("block").equals("hail")
                && hail.get("banned_blocks").getString(0).equals("duo"), "affordable hail");
            banned.add(Blocks.hail);
            var limited = query("radius:40");
            check(limited.getString("error").equals("no_safe_site_with_gain")
                && limited.getString("stop_reason").equals("insufficient_materials_or_ammo")
                && limited.get("affordable_blocks").size == 0, "only banned guns affordable");
            stock.set(Items.titanium, 100);
            stock.set(Items.graphite, 500);
            var heavy = query(PLAN + ",max_turrets:1");
            var station = heavy.get("stations").get(0);
            Tile anchor = world.tile(station.get("turret").getInt("x"), station.get("turret").getInt("y"));
            anchor.setBlock(Blocks.ripple, player.team(), 0);
            var gun = (ItemTurretBuild)anchor.build;
            gun.handleStack(Items.graphite, station.getInt("minimum_items"), player.unit());
            check(query(AUDIT).get("without_power").getInt("covered") == heavy.get("after_loading").getInt("covered"),
                "minimum artillery load");
            anchor.setAir();
            stock.set(Items.titanium, 0);
            banned.add(Blocks.ripple);
            var none = query(PLAN);
            check(none.getString("stop_reason").equals("all_turrets_banned") && !none.getBoolean("stock_limited")
                && none.get("plans").size == 0, "ban reported as shortage");
        } finally {
            state.rules.bannedBlocks = original;
        }
        float drop = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 200 * tilesize;
            var none = query(PLAN);
            check(none.getString("stop_reason").equals("no_safe_site_with_gain") && none.getBoolean("stock_limited"),
                "partial shortage masked site failure");
        } finally {
            state.rules.dropZoneRadius = drop;
        }
    }

    private static void artillery() {
        var t = world.tile(42, 56);
        t.setBlock(Blocks.ripple, player.team(), 0);
        var gun = (ItemTurretBuild)t.build;
        gun.handleStack(Items.graphite, 4, player.unit());
        int hits = 0, blind = 0;
        for (var route : new EnemyRoutes(false, null, null).routes) {
            for (var tile : route.tiles()) {
                if (gun.dst(tile) < gun.minRange()) blind++;
                else if (gun.dst(tile) <= gun.range()) hits++;
            }
        }
        var audit = query(AUDIT).get("without_power");
        check(blind > 0 && hits > 0 && audit.getInt("covered") == hits && audit.getInt("core_uncovered") > 0,
            "artillery blind zone");
        gun.ammo.peek().amount = 1;
        check(query(AUDIT).get("without_power").getInt("covered") == 0, "partial round");
        t.setAir();
    }

    public static void run() {
        world.loadGenerator(104, 104, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(52, 52).setBlock(Blocks.coreShard, player.team(), 0);
        world.tile(71, 55).setBlock(Blocks.copperWall, player.team(), 0);
        world.tile(70, 55).setBlock(Blocks.mender, player.team(), 0);
        var west = world.tile(16, 52);
        var east = world.tile(88, 52);
        float drop = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 8 * tilesize;
            spawner.getSpawns().add(west);
            spawner.getSpawns().add(east);
            player.unit().addBuild(new BuildPlan(51, 48, 0, Blocks.copperWallLarge));
            for (var bad : List.of("blackout:1", "blackout:null", "blackout:\"true\"", "blackout:true,blackout:false")) {
                check(!query(bad).has("current"), bad);
            }
            powered();
            flanks();
            budget();
            artillery();
        } finally {
            player.unit().plans.clear();
            spawner.getSpawns().remove(west);
            spawner.getSpawns().remove(east);
            state.rules.dropZoneRadius = drop;
            player.team().cores().clear();
        }
        System.out.println("GroundBlackoutTest OK");
    }
}
