package mcp.defense;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.gen.Groups;
import mindustry.type.Item;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import static mindustry.Vars.*;

/** 全传送带零回流防线与铅带顺挂防空无头实放仿真测试。 */
public final class BeltedDefenseTest {
    private static JsonValue parse(String s) {
        return new JsonReader().parse(s);
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void setup() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(48, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(42, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(24 * tilesize, 24 * tilesize);
        player.unit().add();
    }

    private static void placePlans(JsonValue plans) {
        for (var p : plans) {
            var block = content.blocks().find(b -> b.name.equals(p.getString("block")));
            world.tile(p.getInt("x"), p.getInt("y")).setBlock(block, player.team(), p.getInt("rotation", 0));
        }
    }

    private static void step(int ticks) {
        Time.delta = 1f;
        for (int t = 0; t < ticks; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
        }
    }

    private static void verifyFrontLine(String turret, Item ammo) {
        setup();
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:" + turret + ",wall_layers:1,menders:true}")));
        check(r.getBoolean("ok") && r.getBoolean("dry_run") && r.getBoolean("batch_ready"),
            turret + " plan failed: " + r);
        check(r.getInt("turret_count") >= 2, turret + " turret count: " + r);
        placePlans(r.get("plans"));
        if (ammo != null) {
            int ix = r.get("ammo_inlet").get(0).asInt();
            int iy = r.get("ammo_inlet").get(1).asInt();
            // 从 inlet 后方接 itemSource 供弹
            int sx = ix, sy = iy + 1;
            world.tile(sx, sy).setBlock(Blocks.itemSource, player.team(), 0);
            world.build(sx, sy).configureAny(ammo);
            step(900);
            int total = 0, loaded = 0;
            for (var b : Groups.build) {
                if (b instanceof ItemTurretBuild tb && b.team == player.team()) {
                    total++;
                    if (tb.totalAmmo > 0) loaded++;
                }
            }
            check(total == r.getInt("turret_count") && loaded == total,
                turret + " loaded=" + loaded + "/" + total + " plan=" + r);
        } else {
            check(r.getBoolean("requires_external_power"), "arc should require external power");
        }
    }

    private static void verifyBeltAa() {
        setup();
        // 从 (10,24) 向东铺铅传送带直连 (26,24) 核心前（在 (26,24) 放置另一核或改核心位置）
        player.team().cores().clear();
        world.tile(42, 24).setAir();
        world.tile(26, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        world.tile(9, 24).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 24).configureAny(Items.lead);
        for (int x = 10; x <= 24; x++) world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);

        var r = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:15,y:24,count:3,side:auto}")));
        check(r.getBoolean("ok") && r.getBoolean("dry_run") && r.getBoolean("batch_ready")
            && r.getInt("scatter_count") == 3
            && r.getString("belt_item", "").equals("lead")
            && r.get("warnings").size == 0, "belt_aa plan failed: " + r);
        placePlans(r.get("plans"));
        core.items.set(Items.lead, 0);
        step(1200);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.scatter) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == 3 && loaded == 3, "belt_aa scatter loaded=" + loaded + "/" + total);
        check(core.items.get(Items.lead) > 0, "core did not receive overflow lead: " + core.items.get(Items.lead));

        // 铜带调用 belt_aa 应明确拒绝；空带调用 belt_aa 应给出无弹药源预警。
        setup();
        world.tile(9, 24).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 24).configureAny(Items.copper);
        for (int x = 10; x <= 24; x++) world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);
        var bad = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:15,y:24,count:3,side:auto}")));
        check(!bad.getBoolean("ok") && bad.getString("error", "").contains("belt_carries_non_aa_ammo"),
            "copper belt should be rejected for belt_aa: " + bad);

        setup();
        for (int x = 10; x <= 24; x++) world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);
        var empty = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:15,y:24,count:3,side:auto}")));
        check(empty.getBoolean("ok") && empty.get("warnings").size > 0
            && empty.get("warnings").get(0).asString().contains("no detected"),
            "empty belt should warn for belt_aa: " + empty);
    }

    private static void verifyIntegratedDuo() {
        setup();
        for (int x = 28; x <= 32; x++) {
            for (int y = 20; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready")
            && r.getBoolean("ammo_supplied") && r.getInt("ammo_drills") >= 1,
            "integrated duo failed: " + r);
        placePlans(r.get("plans"));
        // 1 台机械铜钻约 0.37/s；underflow-gate 须先填满前两对 duo（每门 15 铜）才溢流到末对。
        step(12000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.duo) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "integrated duo loaded=" + loaded + "/" + total + " plan=" + r);
    }

    private static void verifyIntegratedHail() {
        setup();
        for (int x = 30; x <= 35; x++) {
            for (int y = 20; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:hail,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready")
            && r.getBoolean("ammo_supplied") && r.getInt("ammo_drills") >= 1 && r.getInt("ammo_crafters") >= 1,
            "integrated hail failed: " + r);
        placePlans(r.get("plans"));
        // 煤钻经石墨机 2:1 制弹，预留足够游戏时间让 underflow-gate 依次填满并溢流至末对 hail。
        step(24000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.hail) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "integrated hail loaded=" + loaded + "/" + total + " plan=" + r);
    }

    private static void verifyAutoBeltAa() {
        setup();
        player.team().cores().clear();
        world.tile(42, 24).setAir();
        world.tile(26, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        world.tile(9, 24).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 24).configureAny(Items.lead);
        for (int x = 10; x <= 24; x++) world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);

        // 省略 x,y 自动定位铅带主干。
        var auto = parse(BeltedDefense.plan(parse("{mode:belt_aa,count:3}")));
        check(auto.getBoolean("ok") && auto.getBoolean("auto_selected_belt")
            && auto.getString("belt_item", "").equals("lead") && auto.getInt("scatter_count") == 3,
            "auto belt_aa failed: " + auto);

        // 传入远离传送带的坐标也应回退自动搜索全图铅带。
        var fallback = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:40,y:40,count:3}")));
        check(fallback.getBoolean("ok") && fallback.getBoolean("auto_selected_belt")
            && fallback.getString("belt_item", "").equals("lead") && fallback.getInt("scatter_count") == 3,
            "fallback belt_aa failed: " + fallback);

        placePlans(auto.get("plans"));
        core.items.set(Items.lead, 0);
        step(1200);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.scatter) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == 3 && loaded == 3 && core.items.get(Items.lead) > 0,
            "auto belt_aa sim failed: loaded=" + loaded + "/" + total + " lead=" + core.items.get(Items.lead));
    }

    private static void verifySealWall() {
        float oldDrop = state.rules.dropZoneRadius;
        try {
            setup();
            state.rules.dropZoneRadius = 5f * tilesize;
            for (int y = 0; y < 48; y++) {
                if (y >= 17 && y <= 22) continue;
                world.tile(24, y).setBlock(Blocks.stoneWall);
            }
            world.tile(4, 20).setOverlay(Blocks.spawn);
            spawner.reset();
            var seal = parse(BeltedDefense.plan(parse(
                "{mode:seal_wall,segments:[{x1:24,y1:18,x2:24,y2:21}],snap_to_barrier:true}")));
            check(seal.getBoolean("ok") && seal.getBoolean("batch_ready") && seal.getInt("wall_count") == 6,
                "seal_wall failed: " + seal);
            var verify = parse(MapSurvey.survey(parse(
                "{verify_seals:" + seal.get("snapped_segments").toJson(arc.util.serialization.JsonWriter.OutputType.json) + "}")));
            check(verify.getBoolean("ok") && verify.getBoolean("sealed_completely"),
                "snapped seal_wall should close ridge: " + verify);
        } finally {
            state.rules.dropZoneRadius = oldDrop;
        }
    }

    public static void run() {
        float delta = Time.delta, time = Time.time;
        double tick = state.tick;
        try {
            verifyFrontLine("duo", Items.copper);
            verifyFrontLine("hail", Items.graphite);
            verifyFrontLine("scatter", Items.lead);
            verifyFrontLine("arc", null);
            verifyBeltAa();
            verifyIntegratedDuo();
            verifyIntegratedHail();
            verifyAutoBeltAa();
            verifySealWall();
            System.out.println("BeltedDefenseTest OK");
        } finally {
            player.team().cores().clear();
            Time.delta = delta;
            Time.time = time;
            state.tick = tick;
        }
    }
}
