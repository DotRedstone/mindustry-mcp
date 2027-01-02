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
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:" + turret + ",wall_layers:1,menders:true,auto_supply_ammo:false}")));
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

    private static void verifyZeroLeadLongRangeDuo() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(76, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(70, 42).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        core.items.set(Items.lead, 0);
        // 铜矿距 front_line inlet 约 42 格（大于旧半径 36，位于新半径 56 内）
        for (int x = 60; x <= 64; x++) {
            for (int y = 24; y <= 30; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(18 * tilesize, 24 * tilesize);
        player.unit().add();

        // lead=0 时 underflow-gate 缺 6 铅，应明确报 insufficient_core_resources 而非误报找不到矿路
        var zero = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:18,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(!zero.getBoolean("ok")
            && "insufficient_core_resources".equals(zero.getString("ammo_supply_reason", "")),
            "expected insufficient_core_resources at 0 lead: " + zero);

        // lead=10 (<25)：足够建 3 个 underflow-gate，但不够 mender，应跳过 mender 并接入 42 格远铜矿
        core.items.set(Items.lead, 10);
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:18,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready"), "low-lead long-range duo failed: " + r);
        check(r.getInt("mender_count") == 0, "expected menders skipped at 0 lead: " + r);
        check(r.getBoolean("ammo_supplied") && r.getInt("ammo_drills") >= 1, "expected long-range copper supplied: " + r);
        boolean warned = false;
        for (var w : r.get("warnings")) {
            if (w.asString().contains("menders skipped")) warned = true;
        }
        check(warned, "expected mender skip warning: " + r);
        placePlans(r.get("plans"));
        step(16000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.duo) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "zero-lead long-range duo loaded=" + loaded + "/" + total);
    }

    private static void verifySealWallTenSegments() {
        setup();
        StringBuilder segs = new StringBuilder("[");
        for (int i = 0; i < 10; i++) {
            if (i > 0) segs.append(',');
            int y = 10 + i * 2;
            segs.append("{x1:24,y1:").append(y).append(",x2:24,y2:").append(y).append('}');
        }
        segs.append(']');
        var seal = parse(BeltedDefense.plan(parse("{mode:seal_wall,segments:" + segs + ",snap_to_barrier:false}")));
        check(seal.getBoolean("ok") && seal.getBoolean("batch_ready") && seal.getInt("wall_count") == 10,
            "seal_wall 10 segments failed: " + seal);
    }

    private static void verifyExecuteFlag() {
        setup();
        var res = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:false,execute:true}")));
        check(res.getBoolean("ok") && !res.getBoolean("dry_run") && res.getBoolean("executed")
            && res.getLong("task_id") > 0 && res.get("plans").size == 0 && res.getInt("plans_count") > 0,
            "front_line execute=true failed: " + res);
        mcp.construction.ConstructionTask.reset();
        player.unit().plans.clear();
    }

    private static void verifyFailClosedEmptyFront() {
        setup();
        var res = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true,execute:true}")));
        check(!res.getBoolean("ok") && !res.getBoolean("batch_ready") && !res.getBoolean("ammo_supplied")
            && res.getString("error", "").startsWith("ammo_supply_failed:")
            && player.unit().plans.isEmpty(),
            "empty front_line with auto_supply_ammo=true must fail closed: " + res);
    }

    private static void verifyBridgedLongRangeDuo() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(78, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(72, 42).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        // 铜矿距 front_line 约 44 格，并在 x=40..41 放整列 2 格宽岩石沟壑，必须架桥跨障。
        for (int y = 0; y < 48; y++) {
            world.tile(40, y).setBlock(Blocks.stoneWall);
            world.tile(41, y).setBlock(Blocks.stoneWall);
        }
        for (int x = 62; x <= 66; x++) {
            for (int y = 22; y <= 28; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(18 * tilesize, 24 * tilesize);
        player.unit().add();

        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:18,y:24,facing:2,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready") && r.getBoolean("ammo_supplied"),
            "bridged long-range duo failed: " + r);
        int bridges = 0;
        for (var p : r.get("plans")) {
            if ("bridge-conveyor".equals(p.getString("block"))) bridges++;
        }
        check(bridges >= 2, "expected bridge-conveyor pair across rock trench: " + r);
        placePlans(r.get("plans"));
        // 放置后同步 bridge_to 配置以驱动原版跨桥传输。
        for (var p : r.get("plans")) {
            if (p.has("bridge_to")) {
                var arr = p.get("bridge_to");
                world.build(p.getInt("x"), p.getInt("y"))
                    .configureAny(arc.math.geom.Point2.pack(arr.get(0).asInt(), arr.get(1).asInt()));
            }
        }
        step(16000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.duo) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "bridged long-range duo loaded=" + loaded + "/" + total);
    }

    private static void verifyReverseZipper() {
        setup();
        // facing=3 的默认入口位于西侧 x=20；用深水封死左侧，迫使拉链翻转到东侧入口并接通东侧铜矿。
        for (int y = 0; y < 48; y++) {
            for (int x = 0; x <= 20; x++) world.tile(x, y).setFloor(Blocks.deepwater.asFloor());
        }
        for (int x = 30; x <= 34; x++) {
            for (int y = 22; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:3,width:6,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready") && r.getBoolean("ammo_supplied")
            && r.get("ammo_inlet").get(0).asInt() > 24,
            "reverse zipper failed: " + r);
    }

    private static void verifyIntegratedScatter() {
        setup();
        for (int x = 30; x <= 34; x++) {
            for (int y = 20; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreLead);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:8,turret:scatter,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready")
            && r.getBoolean("ammo_supplied") && r.getInt("ammo_drills") >= 1
            && "lead".equals(r.getString("ammo_item", "")),
            "integrated scatter failed: " + r);
        placePlans(r.get("plans"));
        step(12000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.scatter) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "integrated scatter loaded=" + loaded + "/" + total + " plan=" + r);
    }

    private static void verifyScatterBeltNudge() {
        setup();
        // 在 (24,24) facing=3 背后 y=25 横铺友军传送带挡住 scatter 首排，应自动小幅后退避开并接入北侧铅矿。
        for (int x = 16; x <= 32; x++) {
            world.tile(x, 25).setBlock(Blocks.conveyor, player.team(), 0);
        }
        for (int x = 22; x <= 26; x++) {
            for (int y = 32; y <= 36; y++) world.tile(x, y).setOverlay(Blocks.oreLead);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:3,width:8,turret:scatter,wall_layers:1,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready") && r.getBoolean("ammo_supplied")
            && r.getInt("turret_count") >= 3,
            "scatter belt nudge failed: " + r);
    }

    private static void verifyWalllessScatter() {
        setup();
        for (int x = 30; x <= 34; x++) {
            for (int y = 20; y <= 26; y++) world.tile(x, y).setOverlay(Blocks.oreLead);
        }
        var r = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:2,width:8,turret:scatter,wall_layers:0,menders:true,auto_supply_ammo:true}")));
        check(r.getBoolean("ok") && r.getBoolean("batch_ready")
            && r.getBoolean("ammo_supplied") && r.getInt("wall_count") == 0 && r.getInt("turret_count") >= 3,
            "wall-less scatter failed: " + r);
        placePlans(r.get("plans"));
        step(12000);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.scatter) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == r.getInt("turret_count") && loaded == total,
            "wall-less scatter loaded=" + loaded + "/" + total + " plan=" + r);
    }

    private static void verifySpreadBeltAa() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(88, 64, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(80, 32).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 2000);
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(40 * tilesize, 32 * tilesize);
        player.unit().add();
        world.tile(6, 32).setOverlay(Blocks.spawn);
        spawner.reset();

        // 两条相距 32 格的独立铅带（南北各一条）+ 南北两处工厂与发电机
        world.tile(18, 12).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(18, 12).configureAny(Items.lead);
        for (int x = 19; x <= 70; x++) world.tile(x, 12).setBlock(Blocks.conveyor, player.team(), 0);

        world.tile(18, 48).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(18, 48).configureAny(Items.lead);
        for (int x = 19; x <= 70; x++) world.tile(x, 48).setBlock(Blocks.conveyor, player.team(), 0);

        world.tile(52, 8).setBlock(Blocks.graphitePress, player.team(), 0);
        world.tile(52, 54).setBlock(Blocks.siliconSmelter, player.team(), 0);
        world.tile(68, 22).setBlock(Blocks.solarPanel, player.team(), 0);

        // 先测 spread=true 应自动分散挂到南北两条铅带上
        var spread = parse(BeltedDefense.plan(parse("{mode:belt_aa,spread:true,count:4}")));
        check(spread.getBoolean("ok") && spread.getBoolean("batch_ready") && spread.getBoolean("spread")
            && spread.getInt("belts_used") >= 2 && spread.getInt("scatter_count") >= 2,
            "spread belt_aa failed: " + spread);

        // 把南带挂好 1 座并装弹后，无坐标 spread=false 应优先转去北带
        var northSouth = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:40,y:12,count:1}")));
        check(northSouth.getBoolean("ok"), "south anchor failed: " + northSouth);
        placePlans(northSouth.get("plans"));
        step(1200);
        var next = parse(BeltedDefense.plan(parse("{mode:belt_aa,count:1}")));
        check(next.getBoolean("ok") && next.get("belt_anchor").getInt(1) >= 40,
            "auto belt_aa should shift away from already covered south belt: " + next);

        // 重置并实放 spread 计划，确认全部 scatter 满弹且铅带仍可把铅送到最右端
        world.tile(71, 12).setBlock(Blocks.vault, player.team(), 0);
        world.tile(71, 48).setBlock(Blocks.vault, player.team(), 0);
        // 干净场景实放 spread
        player.team().cores().clear();
        world.loadGenerator(88, 64, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        world.tile(72, 12).setBlock(Blocks.coreShard, player.team(), 0);
        core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 2000);
        world.tile(18, 12).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(18, 12).configureAny(Items.lead);
        for (int x = 19; x <= 70; x++) world.tile(x, 12).setBlock(Blocks.conveyor, player.team(), 0);
        world.tile(18, 48).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(18, 48).configureAny(Items.lead);
        for (int x = 19; x <= 70; x++) world.tile(x, 48).setBlock(Blocks.conveyor, player.team(), 0);
        world.tile(52, 8).setBlock(Blocks.graphitePress, player.team(), 0);
        world.tile(52, 54).setBlock(Blocks.siliconSmelter, player.team(), 0);
        world.tile(6, 32).setOverlay(Blocks.spawn);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(40 * tilesize, 32 * tilesize);
        player.unit().add();
        spread = parse(BeltedDefense.plan(parse("{mode:belt_aa,spread:true,count:4}")));
        check(spread.getBoolean("ok") && spread.getBoolean("batch_ready") && spread.getInt("belts_used") >= 2,
            "spread sim plan failed: " + spread);
        placePlans(spread.get("plans"));
        core.items.set(Items.lead, 0);
        step(2400);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.scatter) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == spread.getInt("scatter_count") && loaded == total && core.items.get(Items.lead) > 0,
            "spread belt_aa sim failed: loaded=" + loaded + "/" + total + " lead=" + core.items.get(Items.lead));
    }

    private static void verifyBeltAaNoCrossLeak() {
        setup();
        player.team().cores().clear();
        world.tile(42, 24).setAir();
        world.tile(36, 24).setBlock(Blocks.coreShard, player.team(), 0);
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var it : content.items()) core.items.set(it, 1000);
        // 铅带 y=24 紧邻铜带 y=23（南侧），belt_aa 只能向北（无对侧泄漏）放置 underflow-gate！
        world.tile(9, 24).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 24).configureAny(Items.lead);
        world.tile(9, 23).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 23).configureAny(Items.copper);
        for (int x = 10; x <= 34; x++) {
            world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);
            world.tile(x, 23).setBlock(Blocks.conveyor, player.team(), 0);
        }
        var res = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:20,y:24,count:3,side:auto}")));
        check(!res.getBoolean("ok"), "underflow-gate adjacent to parallel copper belt must be rejected: " + res);
        // 在 y=25 紧贴北侧无铜带时允许，且侧向接矿转角处不得挂 underflow-gate。
        setup();
        world.tile(9, 24).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(9, 24).configureAny(Items.lead);
        for (int x = 10; x <= 30; x++) world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);
        // 把 x=12 改成从 y=23 转上来的拐角，确保 (12,24) 不会被选中放置 underflow-gate。
        world.tile(9, 24).setAir();
        world.tile(10, 24).setAir();
        world.tile(11, 24).setAir();
        world.tile(12, 23).setBlock(Blocks.conveyor, player.team(), 1);
        world.tile(12, 22).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(12, 22).configureAny(Items.lead);
        var corner = parse(BeltedDefense.plan(parse("{mode:belt_aa,x:15,y:24,count:3,side:auto}")));
        check(corner.getBoolean("ok"), "straight tail after corner should still succeed: " + corner);
        for (var p : corner.get("plans")) {
            if ("underflow-gate".equals(p.getString("block"))) {
                check(p.getInt("x") != 12, "underflow-gate must not sit on a 90-degree corner: " + p);
            }
        }
    }

    private static void verifyFrontLineContiguousAndInternalNodes() {
        setup();
        // 在 width=12 facing=3 的南向 duo 阵列中间 (x=21, y=22) 放石头墙隔断左侧单列
        world.tile(21, 22).setBlock(Blocks.stoneWall);
        var res = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:3,width:12,turret:duo,wall_layers:1,menders:true,auto_supply_ammo:false}")));
        check(res.getBoolean("ok") && res.getBoolean("batch_ready"), "contiguous duo failed: " + res);
        int gates = 0, nodes = 0, menders = 0;
        for (var p : res.get("plans")) {
            if ("underflow-gate".equals(p.getString("block"))) gates++;
            if ("power-node".equals(p.getString("block"))) nodes++;
            if ("mender".equals(p.getString("block"))) menders++;
        }
        check(gates >= 2 && menders >= 2 && nodes >= 1,
            "expected internal power-node linking menders: gates=" + gates + " menders=" + menders + " nodes=" + nodes + " " + res);
        placePlans(res.get("plans"));
        int ix = res.get("ammo_inlet").get(0).asInt(), iy = res.get("ammo_inlet").get(1).asInt();
        world.tile(ix, iy + 1).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(ix, iy + 1).configureAny(Items.copper);
        step(3600);
        int total = 0, loaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team() && tb.block == Blocks.duo) {
                total++;
                if (tb.totalAmmo > 0) loaded++;
            }
        }
        check(total == res.getInt("turret_count") && loaded == total,
            "no orphan duo allowed: loaded=" + loaded + "/" + total);
        // 核实 scatter 无死头尾带且含内部 power-node
        setup();
        var sc = parse(BeltedDefense.plan(parse(
            "{mode:front_line,x:24,y:24,facing:3,width:8,turret:scatter,wall_layers:0,menders:true,auto_supply_ammo:false}")));
        check(sc.getBoolean("ok") && sc.getBoolean("batch_ready"), "scatter contiguous failed: " + sc);
        int scNodes = 0, scMenders = 0;
        for (var p : sc.get("plans")) {
            if ("power-node".equals(p.getString("block"))) scNodes++;
            if ("mender".equals(p.getString("block"))) scMenders++;
        }
        check(scMenders >= 2 && scNodes >= 1, "expected internal power-node on scatter line: " + sc);
        placePlans(sc.get("plans"));
        for (var p : sc.get("plans")) {
            if ("conveyor".equals(p.getString("block"))) {
                var b = world.build(p.getInt("x"), p.getInt("y"));
                check(b != null && b.front() != null, "dead-end conveyor in scatter front_line at " + p);
            }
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
            verifyIntegratedScatter();
            verifyScatterBeltNudge();
            verifyWalllessScatter();
            verifySpreadBeltAa();
            verifyBeltAaNoCrossLeak();
            verifyFrontLineContiguousAndInternalNodes();
            verifyAutoBeltAa();
            verifySealWall();
            verifyZeroLeadLongRangeDuo();
            verifySealWallTenSegments();
            verifyExecuteFlag();
            verifyFailClosedEmptyFront();
            verifyBridgedLongRangeDuo();
            verifyReverseZipper();
            System.out.println("BeltedDefenseTest OK");
        } finally {
            player.team().cores().clear();
            Time.delta = delta;
            Time.time = time;
            state.tick = tick;
        }
    }
}
