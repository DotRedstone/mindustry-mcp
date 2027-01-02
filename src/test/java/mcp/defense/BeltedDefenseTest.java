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

    public static void run() {
        float delta = Time.delta, time = Time.time;
        double tick = state.tick;
        try {
            verifyFrontLine("duo", Items.copper);
            verifyFrontLine("hail", Items.graphite);
            verifyFrontLine("scatter", Items.lead);
            verifyFrontLine("arc", null);
            verifyBeltAa();
            System.out.println("BeltedDefenseTest OK");
        } finally {
            player.team().cores().clear();
            Time.delta = delta;
            Time.time = time;
            state.tick = tick;
        }
    }
}
