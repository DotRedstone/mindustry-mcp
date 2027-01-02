package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.JsonWriter;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.defense.turrets.Turret.TurretBuild;

import java.util.*;

import static mindustry.Vars.*;

public final class AirDefenseTest {
    private static final String LINE = "from_x:9,from_y:18,to_x:151,to_y:38,inner_points:[[148,119]]";

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static JsonValue query(String fields) {
        var reader = new JsonReader();
        var queue = player.unit().plans;
        int size = queue.size;
        var first = queue.isEmpty() ? null : queue.first();
        var result = reader.parse(AirDefense.plan(reader.parse("{" + fields + "}")));
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0, "not a preview");
        if (result.getBoolean("batch_ready")) {
            check(result.getBoolean("ok") && result.getBoolean("requires_ammo") && !result.getBoolean("continuous_supply")
                && reader.parse(BuildTools.batchBuild(result)).getBoolean("ok")
                && reader.parse(ConstructionTask.validate(result)).getBoolean("ok"), "invalid preview");
        } else {
            check(result.get("plans").size == 0 && result.get("supply_items").size == 0, "unexpected orders");
        }
        check(queue.size == size && (size == 0 || queue.first() == first), "changed queue");
        return result;
    }

    private static ItemTurretBuild scatter(int x, int y) {
        world.tile(x, y).setBlock(Blocks.scatter, player.team(), 0);
        var gun = (ItemTurretBuild)world.build(x, y);
        gun.handleItem(null, Items.lead);
        return gun;
    }

    private static void seams() {
        var a = scatter(35, 75);
        var b = scatter(89, 75);
        String line = "from_x:0,from_y:70,to_x:130,to_y:70,action:audit";
        var current = query(line).get("current");
        var gaps = current.get("gaps");
        double half = Math.sqrt(Math.pow(a.range() / tilesize, 2) - 5.5 * 5.5);
        check(gaps.size == 3 && gaps.get(0).get("from").getInt(0) == 0 && gaps.get(2).get("to").getInt(0) == 130
            && Math.abs(gaps.get(1).get("from").getDouble(0) - (35.5 + half)) < 1e-5
            && Math.abs(gaps.get(1).get("to").getDouble(0) - (89.5 - half)) < 1e-5, "gap positions");
        var slit = query("from_x:63,from_y:70,to_x:62,to_y:70,action:audit").get("current");
        check(slit.getInt("covered") == 2 && !slit.getBoolean("continuous") && slit.get("gaps").size == 1
            && slit.get("gaps").get(0).get("from").getDouble(0) > 62.5, "reversed sub-tile seam");
        var plan = query("from_x:62,from_y:70,to_x:63,to_y:70,max_turrets:1");
        check(plan.get("after_loading").getBoolean("continuous") && plan.get("after_loading").getInt("overlap") > 0,
            plan.toString());
        b.tile.setAir();
        var c = scatter(74, 75);
        var overlap = query(line).get("current");
        check(overlap.getInt("overlap") > 0 && overlap.get("overlap_segments").size == 1
            && Math.abs(overlap.getDouble("overlap_tiles") - (2 * half - 39)) < 1e-5, "overlap");
        a.handleItem(null, Items.scrap);
        var top = a.ammo.peek();
        top.amount = 0;
        int ammo = a.totalAmmo;
        query(line);
        check(a.ammo.peek() == top && a.totalAmmo == ammo, "ammo reordered");
        a.tile.setAir();
        c.tile.setAir();

        var layer = new AirLine(world.tile(0, 70), world.tile(20, 70), List.of()).new Layer();
        layer.add(10, 70, 4, 10);
        var blind = layer.snapshot();
        check(blind.getInt("covered", 0) == 14 && blind.get("gaps").asArray().size == 1
            && blind.get("gaps").asArray().first().getInt("length_tiles", 0) == 8, "blind zone and limits");
        layer.add(10, 70, 0, 10);
        layer.add(10, 70, 0, 6);
        var joined = layer.snapshot();
        check(joined.get("overlap_segments").asArray().size == 1 && joined.getInt("overlap_tiles", 0) == 20,
            "fragmented triple coverage");
    }

    private static void power() {
        world.tile(82, 70).setBlock(Blocks.afflict, player.team(), 0);
        var gun = (TurretBuild)world.build(82, 70);
        gun.heatReq = 20;
        String fields = "action:audit,from_x:69,from_y:69,to_x:92,to_y:71";
        gun.power.status = 1;
        check(query(fields).get("current").getBoolean("continuous"), "powered turret");
        gun.power.status = 0;
        var off = query(fields);
        check(off.get("current").getInt("covered") == 0 && off.get("potential").getBoolean("continuous")
            && off.get("turrets").get(0).getString("reason").equals("no_power"), "power outage");
        gun.tile.setAir();
    }

    private static void limits() {
        var stock = player.bestCore().items;
        stock.set(Items.lead, 45);
        check(query(LINE).getString("error").equals("insufficient_materials_or_ammo"), "forgot initial load");
        stock.set(Items.lead, 52);
        var one = query(LINE);
        check(one.getBoolean("stock_limited") && one.get("plans").size == 1
            && one.get("budget_with_ammo").getInt("lead") == 52 && stock.get(Items.lead) == 52
            && one.get("after_loading").getInt("inner_uncovered") == 4, "shared lead budget");
        stock.set(Items.lead, 1000);
        var banned = state.rules.bannedBlocks;
        boolean added = banned.add(Blocks.scatter);
        try {
            check(query(LINE).getString("error").equals("no_safe_site_with_gain"), "banned scatter");
        } finally {
            if (added) banned.remove(Blocks.scatter);
        }
        float old = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 300 * tilesize;
            check(query(LINE).getString("error").equals("no_safe_site_with_gain"), "unsafe site");
        } finally {
            state.rules.dropZoneRadius = old;
        }
        player.unit().addItem(Items.copper, 1);
        check(query(LINE).getString("error").equals("cargo_not_empty"), "carrier");
        player.unit().clearItem();
        var local = query("action:audit,from_x:2,from_y:2,to_x:3,to_y:3,inner_x:58,inner_y:106,inner_radius:3");
        check(local.get("current").getInt("inner_uncovered") == 2, "core plus local generator");
    }

    private static void buildAndLoad() {
        var plan = query(LINE + ",dry_run:false");
        check(plan.getBoolean("batch_ready"), plan.toString());
        var predicted = plan.get("after_loading");
        int n = plan.get("plans").size;
        check(plan.get("current").getInt("inner_uncovered") == 4 && predicted.getInt("inner_uncovered") == 0
            && predicted.getBoolean("continuous") && predicted.getInt("samples") == 145
            && plan.get("supply_items").size == n && plan.get("stations").size == n, predicted.toString());
        var reserved = BuildSafety.reservations(player.unit());
        var path = new HashSet<Tile>();
        for (var route : new EnemyRoutes(false, null, null).routes) path.addAll(route.tiles());
        check(!path.isEmpty(), "missing ground corridor");
        for (var p : plan.get("plans")) {
            Tile t = world.tile(p.getInt("x"), p.getInt("y"));
            check(p.getString("block").equals("scatter"), "wrong gun");
            t.getLinkedTilesAs(Blocks.scatter, part -> {
                check(part.block() == Blocks.air && !part.floor().isLiquid && !reserved.containsKey(part)
                    && !path.contains(part), "occupied");
                for (var spawn : spawner.getSpawns()) {
                    check(!part.within(spawn, state.rules.dropZoneRadius + tilesize), "drop zone");
                }
                for (int d = 0; d < 4; d++) {
                    var adj = part.nearby(d);
                    check(adj == null || !path.contains(adj) && !reserved.containsKey(adj)
                        && !adj.block().outputsItems(), "corridor or output");
                }
            });
            t.setBlock(Blocks.scatter, player.team(), 0);
        }
        var empty = query(LINE + ",action:audit");
        check(empty.get("current").getInt("covered") == 0 && empty.get("potential").getBoolean("continuous")
            && empty.get("turrets").get(0).getString("reason").equals("no_ammo"), "empty counted");
        var guns = new ArrayList<ItemTurretBuild>();
        for (var order : plan.get("supply_items")) {
            var gun = (ItemTurretBuild)world.build(order.getInt("x"), order.getInt("y"));
            int count = order.getInt("amount");
            check(order.getString("action").equals("preview") && order.getString("item").equals("lead")
                && gun.allowDeposit() && gun.acceptStack(Items.lead, count, player.unit()) == count, "invalid order");
            gun.handleStack(Items.lead, count, player.unit());
            guns.add(gun);
        }
        var after = query(LINE + ",action:audit").get("current");
        check(after.toJson(JsonWriter.OutputType.json).equals(predicted.toJson(JsonWriter.OutputType.json)),
            "projection mismatch " + after);
        check(query(LINE).getString("error").equals("already_covered"), "redundant plan");
        // 独立按实放炮心和原版射程加密复核斜线，含两端、海面和山脊上方。
        for (int i = 0; i <= 4096; i++) {
            double x = (9 + 142.0 * i / 4096) * tilesize, y = (18 + 20.0 * i / 4096) * tilesize;
            check(guns.stream().anyMatch(g -> Math.hypot(g.x - x, g.y - y) <= g.range()), "gap at " + i);
        }
        System.out.println("AirDefenseTest guns=" + n + " covered=0 -> " + after.getInt("covered")
            + " overlap=" + after.getInt("overlap") + " inner_uncovered=4 -> 0");
        var rear = guns.get(n - 1);
        rear.ammo.clear();
        rear.totalAmmo = 0;
        var replacement = query(LINE + ",max_turrets:1");
        check(replacement.get("current").getBoolean("continuous")
            && replacement.get("current").getInt("inner_uncovered") > 0
            && replacement.get("after_loading").getInt("inner_uncovered") == 0, "rear-only gap");
        rear.handleItem(null, Items.lead);
        var front = guns.get(0);
        front.ammo.clear();
        front.totalAmmo = 0;
        var outage = query(LINE + ",action:audit");
        check(!outage.get("current").getBoolean("continuous") && outage.get("potential").getBoolean("continuous"),
            "ammunition outage");
        for (var gun : guns) gun.tile.setAir();
    }

    private static void industryPerimeterAudit() {
        var reader = new JsonReader();
        // 空防时调用无端点 action=audit 应返回暴露的核心/发电/工厂
        var before = reader.parse(AirDefense.plan(reader.parse("{action:audit}")));
        check(before.getBoolean("ok") && before.getBoolean("dry_run") && before.has("industry_perimeter"),
            "missing industry_perimeter: " + before);
        var bp = before.get("industry_perimeter");
        check(bp.getInt("assets_total") >= 3 && bp.getInt("exposed_total") >= 3
            && bp.getInt("intercepted_total") == 0, "expected exposed assets before AA: " + bp);

        // 在出生点 (8,17) 与 core(82,112)/solar(58,106)/smelter(102,106) 航线前移拦截处放 2 座满弹 scatter
        var g1 = scatter(30, 42);
        var g2 = scatter(48, 56);
        var after = reader.parse(AirDefense.plan(reader.parse("{action:audit}")));
        var ap = after.get("industry_perimeter");
        check(after.getBoolean("ok") && ap.getInt("exposed_total") == 0
            && ap.getInt("intercepted_total") == ap.getInt("assets_total")
            && ap.getFloat("min_fire_chord_tiles", 0f) > 10f,
            "expected all industry intercepted after forward AA: " + ap);

        // 仅传部分端点时依然必须报错且不返回 current
        var partial = reader.parse(AirDefense.plan(reader.parse("{action:audit,from_x:1}")));
        check(!partial.getBoolean("ok") && !partial.has("current"), "partial audit endpoints must fail: " + partial);

        g1.tile.setAir();
        g2.tile.setAir();
    }

    public static void run() {
        world.loadGenerator(164, 136, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor((t.y < 55 && t.x >= 50 && t.x <= 75 ? Blocks.deepwater : Blocks.stone).asFloor());
                if (t.y < 55 && t.x >= 100 && t.x <= 105) t.setBlock(Blocks.stoneWall);
            }
        });
        check(query(LINE).getString("error").equals("no_core"), "missing core");
        world.tile(82, 112).setBlock(Blocks.coreShard, player.team(), 0);
        world.tile(58, 106).setBlock(Blocks.solarPanel, player.team(), 0);
        world.tile(102, 106).setBlock(Blocks.siliconSmelter, player.team(), 0);
        world.tile(34, 21).setBlock(Blocks.conveyor, player.team(), 0);
        var stock = player.bestCore().items;
        stock.set(Items.copper, 1000);
        stock.set(Items.lead, 1000);
        var spawn = world.tile(8, 17);
        float radius = state.rules.dropZoneRadius;
        try {
            state.rules.dropZoneRadius = 9 * tilesize;
            player.unit().addBuild(new BuildPlan(32, 20, 0, Blocks.copperWallLarge));
            for (var bad : List.of("", "from_x:1", "from_x:1,from_y:1,to_x:1,to_y:1", LINE + ",unknown:false",
                LINE + ",action:start", LINE + ",dry_run:1", LINE + ",inner_x:3", LINE + ",max_turrets:13",
                LINE + ",from_x:1", LINE + ",inner_radius:1.5", "from_x:0,from_y:0,to_x:1,to_y:2,inner_points:[[3,-1]]")) {
                check(!query(bad).has("current"), bad);
            }
            seams();
            power();
            spawner.getSpawns().add(spawn);
            limits();
            buildAndLoad();
            industryPerimeterAudit();
            check(stock.get(Items.lead) == 1000 && stock.get(Items.copper) == 1000, "stock changed");
        } finally {
            state.rules.dropZoneRadius = radius;
            spawner.getSpawns().remove(spawn);
            player.unit().plans.clear();
            player.team().cores().clear();
        }
        System.out.println("AirDefenseTest OK");
    }
}
