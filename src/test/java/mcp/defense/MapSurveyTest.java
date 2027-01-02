package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.Team;

import static mindustry.Vars.*;

/** 全图情报包与侧路封墙 BFS 漏口检测回归测试。 */
public final class MapSurveyTest {
    private static JsonValue parse(String s) {
        return new JsonReader().parse(s);
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    public static void run() {
        float oldDrop = state.rules.dropZoneRadius;
        try {
            if (!player.dead()) player.unit().remove();
            player.team().cores().clear();
            state.rules.dropZoneRadius = 5f * tilesize;
            world.loadGenerator(48, 40, tiles -> {
                tiles.fill();
                for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
            });
            // 中央山脊在 y=18..22 留一条狭口，在 y=32..33 留一条 2 格暗缝
            for (int y = 0; y < 40; y++) {
                if ((y >= 18 && y <= 22) || y == 32 || y == 33) continue;
                world.tile(24, y).setBlock(Blocks.stoneWall);
            }
            for (int x = 30; x <= 33; x++) {
                for (int y = 10; y <= 13; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
            }
            for (int x = 10; x <= 13; x++) {
                for (int y = 6; y <= 9; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
            }
            for (int x = 10; x <= 14; x++) {
                for (int y = 12; y <= 14; y++) world.tile(x, y).setFloor(Blocks.water.asFloor());
            }
            world.tile(34, 24).setBlock(Blocks.scatter, Team.derelict, 0);
            world.tile(4, 20).setOverlay(Blocks.spawn);
            world.tile(42, 20).setBlock(Blocks.coreShard, player.team(), 0);
            spawner.reset();
            player.unit(UnitTypes.alpha.create(player.team()));
            player.unit().add();

            var info = parse(MapSurvey.survey(parse("{}")));
            check(info.getBoolean("ok") && info.getBoolean("dry_run"), info.toString());
            check(!info.getBoolean("has_titanium") && !info.getBoolean("has_thorium"), info.toString());
            check(info.get("ascii_map").size > 10, info.toString());
            check(info.get("chokepoints").size >= 1, "expected chokepoint: " + info);
            var cp0 = info.get("chokepoints").get(0);
            check(cp0.has("facing") && cp0.has("seal_segment") && cp0.get("seal_segment").has("x1"), cp0.toString());
            check(info.getBoolean("forward_seals_verified"), "expected forward_seals_verified: " + info);
            check(info.get("recommended_fronts").size >= 1, "expected recommended_fronts: " + info);
            var rf0 = info.get("recommended_fronts").get(0);
            check(rf0.has("facing") && rf0.has("width") && rf0.has("recommended_turret")
                && rf0.has("seal_segment") && rf0.has("wing_seals"),
                "incomplete recommended_front: " + rf0);
            check(rf0.getInt("x") == 24, "expected forward cut at x=24: " + rf0);
            check(info.get("recommended_seals").size >= 1, "expected bypass seal for y=32..33: " + info);
            for (var seg : info.get("recommended_seals")) {
                check(seg.size == 4 && seg.has("x1") && seg.has("y1") && seg.has("x2") && seg.has("y2"),
                    "strict {x1,y1,x2,y2} required for recommended_seals: " + seg);
            }
            check(info.get("ore_clusters").get("copper").size >= 1
                && info.get("ore_clusters").get("coal").size >= 1, info.toString());
            check(info.get("ore_clusters").get("copper").get(0).has("safe_zone")
                && info.get("ore_clusters").get("copper").get(0).getBoolean("safe_zone"),
                "expected safe_zone on core-side copper: " + info.get("ore_clusters"));
            var info64 = parse(MapSurvey.survey(parse("{include_ascii:false,ore_limit:64}")));
            check(info64.getBoolean("ok") && info64.get("ore_clusters").get("copper").size >= 1,
                "ore_limit:64 failed: " + info64);
            check(info.has("recommended_power_sites"), "expected recommended_power_sites: " + info);
            check(info.get("shallow_water").size >= 1, info.toString());
            check(info.get("derelicts").getInt("useful_count") == 1, info.toString());

            // 只堵主口 (y=18..22) 时，y=32..33 的 2 格山脚缝应被检出漏口并给出 suggested_snap
            var leaky = parse(MapSurvey.survey(parse(
                "{verify_seals:[{x1:24,y1:18,x2:24,y2:22},{x1:24,y1:32,x2:24,y2:32}]}")));
            check(leaky.getBoolean("ok") && !leaky.getBoolean("sealed_completely"), leaky.toString());
            var sp0 = leaky.get("per_spawn").get(0);
            check(sp0.getBoolean("reachable") && sp0.has("leak_hint") && !sp0.get("leak_hint").isNull(),
                "expected leak hint: " + leaky);
            var seg1 = leaky.get("seal_segments").get(1);
            check(seg1.get("suggested_snap").size == 4, seg1.toString());

            // 补齐 2 格漏口后应 100% 闭合
            var sealed = parse(MapSurvey.survey(parse(
                "{verify_seals:[{x1:24,y1:17,x2:24,y2:23},{x1:24,y1:31,x2:24,y2:34}]}")));
            check(sealed.getBoolean("ok") && sealed.getBoolean("sealed_completely"), sealed.toString());

            verifyForwardMinCut();
            verifyCoastalAndAirFronts();
            verifyForwardAirPerimeter();
            verifyForwardCapturesResourceIsland();
            System.out.println("MapSurveyTest OK");
        } finally {
            state.rules.dropZoneRadius = oldDrop;
            player.team().cores().clear();
        }
    }

    private static void verifyForwardMinCut() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        state.rules.dropZoneRadius = 8f * tilesize;
        world.loadGenerator(120, 60, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        // 前沿 x=36：宽 18 格主口 (y=21..38) + 窄 3 格绕行暗口 (y=52..54)
        for (int y = 0; y < 60; y++) {
            if ((y >= 21 && y <= 38) || (y >= 52 && y <= 54)) continue;
            world.tile(36, y).setBlock(Blocks.stoneWall);
        }
        // 核旁 x=92：6 格伪狭口 (y=27..32)，dist_core=14 必须被排除
        for (int y = 0; y < 60; y++) {
            if (y >= 27 && y <= 32) continue;
            world.tile(92, y).setBlock(Blocks.stoneWall);
        }
        for (int x = 46; x <= 50; x++) {
            for (int y = 28; y <= 32; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        for (int x = 58; x <= 62; x++) {
            for (int y = 20; y <= 24; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        for (int x = 66; x <= 70; x++) {
            for (int y = 20; y <= 24; y++) world.tile(x, y).setFloor(Blocks.water.asFloor());
        }
        world.tile(8, 30).setOverlay(Blocks.spawn);
        world.tile(106, 30).setBlock(Blocks.coreShard, player.team(), 0);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();

        var info = parse(MapSurvey.survey(parse("{include_ascii:false}")));
        check(info.getBoolean("ok") && info.getBoolean("forward_seals_verified"), "min-cut unverified: " + info);
        check(info.get("recommended_fronts").size == 1, "expected 1 front: " + info);
        var rf = info.get("recommended_fronts").get(0);
        check(rf.getInt("x") == 36 && rf.getFloat("dist_core") >= 40f, "must reject near-core pseudo choke: " + rf);
        check(rf.get("wing_seals").size >= 1, "expected wing seals for 18-tile opening: " + rf);
        var allSeals = new arc.util.serialization.JsonValue(arc.util.serialization.JsonValue.ValueType.array);
        var rfSeg = rf.get("seal_segment");
        allSeals.addChild(parse("{x1:" + rfSeg.getInt("x1") + ",y1:" + rfSeg.getInt("y1")
            + ",x2:" + rfSeg.getInt("x2") + ",y2:" + rfSeg.getInt("y2") + "}"));
        boolean sawFlank = false;
        for (var seg : info.get("recommended_seals")) {
            check(seg.size == 4 && seg.has("x1") && seg.has("y1") && seg.has("x2") && seg.has("y2"),
                "extra field in recommended_seals: " + seg);
            if (seg.getInt("y1") >= 50 || seg.getInt("y2") >= 50) sawFlank = true;
            allSeals.addChild(parse("{x1:" + seg.getInt("x1") + ",y1:" + seg.getInt("y1")
                + ",x2:" + seg.getInt("x2") + ",y2:" + seg.getInt("y2") + "}"));
        }
        check(sawFlank, "expected bypass seal for y=52..54: " + info.get("recommended_seals"));
        var verify = parse(MapSurvey.survey(parse(
            "{verify_seals:" + allSeals.toJson(arc.util.serialization.JsonWriter.OutputType.json) + "}")));
        check(verify.getBoolean("ok") && verify.getBoolean("sealed_completely"), "verify_seals failed: " + verify);
        check(info.get("recommended_power_sites").size >= 1
            && info.get("recommended_power_sites").get(0).getBoolean("safe_zone"),
            "expected safe recommended_power_sites: " + info.get("recommended_power_sites"));
    }

    private static void verifyCoastalAndAirFronts() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        state.rules.dropZoneRadius = 6f * tilesize;
        world.loadGenerator(120, 100, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        // 南侧深海海峡 (y=26..42) 隔断南北，仅东端 x=105..114 留浅水陆桥逼陆军远道绕东。
        for (int y = 26; y <= 42; y++) {
            for (int x = 0; x <= 104; x++) world.tile(x, y).setFloor(Blocks.deepwater.asFloor());
            for (int x = 105; x <= 114; x++) world.tile(x, y).setFloor(Blocks.water.asFloor());
            for (int x = 115; x < 120; x++) world.tile(x, y).setBlock(Blocks.stoneWall);
        }
        // 南出生点附近连入海峡的可航水湾
        for (int y = 18; y <= 25; y++) {
            for (int x = 16; x <= 28; x++) world.tile(x, y).setFloor(Blocks.water.asFloor());
        }
        // 安全区煤、铅与铜矿
        for (int y = 72; y <= 76; y++) {
            for (int x = 56; x <= 60; x++) world.tile(x, y).setOverlay(Blocks.oreCoal);
            for (int x = 38; x <= 42; x++) world.tile(x, y).setOverlay(Blocks.oreLead);
        }
        for (int y = 66; y <= 70; y++) {
            for (int x = 90; x <= 94; x++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        world.tile(20, 12).setOverlay(Blocks.spawn);
        world.tile(55, 58).setBlock(Blocks.coreShard, player.team(), 0);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();

        var info = parse(MapSurvey.survey(parse("{include_ascii:false}")));
        check(info.getBoolean("ok") && info.getBoolean("forward_seals_verified"), "coastal/air survey unverified: " + info);
        var coastal = info.get("recommended_coastal_fronts");
        var air = info.get("recommended_air_fronts");
        check(coastal != null && coastal.size >= 1, "expected recommended_coastal_fronts: " + info);
        check(air != null && air.size >= 1, "expected recommended_air_fronts: " + info);
        var c0 = coastal.get(0);
        check(c0.getInt("facing") == 3 && "hail".equals(c0.getString("recommended_turret", "")),
            "expected south-facing hail coastal front: " + c0);
        var a0 = air.get(0);
        check(a0.getInt("facing") == 3 && "scatter".equals(a0.getString("recommended_turret", "")),
            "expected south-facing scatter air front: " + a0);
        for (var c : coastal) {
            double d = Math.hypot(a0.getInt("x") - c.getInt("x"), a0.getInt("y") - c.getInt("y"));
            check(d >= 12.0, "air front overlaps coastal front: dist=" + d + " air=" + a0 + " coastal=" + c);
        }
    }

    private static void verifyForwardCapturesResourceIsland() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        state.rules.dropZoneRadius = 5f * tilesize;
        world.loadGenerator(140, 60, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        // 前压狭口 x=28 宽 14 格（y=23..36, d_sp≈20），远端狭口 x=103 宽 10 格（y=25..34, d_sp≈95）；
        // 中间大资源岛含大片煤矿（x=58..66, y=26..34），前压加权最小割必须选前压狭口并把煤岛划入安全区。
        for (int y = 0; y < 60; y++) {
            if (y < 23 || y > 36) world.tile(28, y).setBlock(Blocks.stoneWall);
            if (y < 25 || y > 34) world.tile(103, y).setBlock(Blocks.stoneWall);
        }
        for (int y = 26; y <= 34; y++) {
            for (int x = 58; x <= 66; x++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        world.tile(8, 30).setOverlay(Blocks.spawn);
        world.tile(125, 30).setBlock(Blocks.coreShard, player.team(), 0);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();

        var info = parse(MapSurvey.survey(parse("{include_ascii:false}")));
        check(info.getBoolean("ok") && info.getBoolean("forward_seals_verified"), "resource island unverified: " + info);
        var rf = info.get("recommended_fronts").get(0);
        check(rf.getInt("x") <= 40, "expected forward cut near x=28 to capture island: " + rf);
        var coals = info.get("ore_clusters").get("coal");
        check(coals.size >= 1 && coals.get(0).getBoolean("safe_zone"),
            "expected middle coal island marked safe_zone=true: " + coals);
    }

    private static void verifyForwardAirPerimeter() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        state.rules.dropZoneRadius = 6f * tilesize;
        world.loadGenerator(160, 120, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        // 宽安全区：出生点在西侧 (10,60)，前线山脊在 x=38 留主口 (y=50..70)；边缘矿区分散在北 (85,100)、南 (85,20)、东 (135,60)
        for (int y = 0; y < 120; y++) {
            if (y >= 50 && y <= 70) continue;
            world.tile(38, y).setBlock(Blocks.stoneWall);
        }
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                world.tile(85 + dx, 100 + dy).setOverlay(Blocks.oreCopper);
                world.tile(85 + dx, 20 + dy).setOverlay(Blocks.oreCoal);
                world.tile(65 + dx, 60 + dy).setOverlay(Blocks.oreLead);
                world.tile(135 + dx, 60 + dy).setOverlay(Blocks.oreCopper);
            }
        }
        world.tile(10, 60).setOverlay(Blocks.spawn);
        world.tile(125, 60).setBlock(Blocks.coreShard, player.team(), 0);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();

        var info = parse(MapSurvey.survey(parse("{include_ascii:false}")));
        check(info.getBoolean("ok"), "air perimeter survey failed: " + info);
        var air = info.get("recommended_air_fronts");
        check(air != null && air.size >= 1, "expected forward air fronts: " + info);
        check(info.getFloat("air_perimeter_coverage_pct", 0f) >= 99.9f,
            "expected full perimeter ray coverage: " + info.getFloat("air_perimeter_coverage_pct", 0f) + " air=" + air);
        int coreX = 125, coreY = 60, spX = 10, spY = 60;
        for (var af : air) {
            check(af.getInt("wall_layers", -1) == 0, "expected wall_layers=0 on perimeter air front: " + af);
            double dSpawn = Math.hypot(af.getInt("x") - spX, af.getInt("y") - spY);
            double dCore = Math.hypot(af.getInt("x") - coreX, af.getInt("y") - coreY);
            check(dSpawn < dCore, "expected air front pushed forward toward spawn rather than hugging core: " + af);
        }
        int[][] edgeAssets = {{85, 100}, {85, 20}, {65, 60}, {135, 60}, {125, 60}};
        for (int[] a : edgeAssets) {
            boolean hit = false;
            for (var af : air) {
                double d = MapSurvey.pointToSegDistPublic(af.getInt("x"), af.getInt("y"), spX, spY, a[0], a[1]);
                if (d <= 27.5) { hit = true; break; }
            }
            check(hit, "edge asset (" + a[0] + "," + a[1] + ") not intercepted by recommended_air_fronts: " + air);
        }
    }
}
