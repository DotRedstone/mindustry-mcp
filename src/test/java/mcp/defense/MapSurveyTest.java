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
            check(info.get("recommended_fronts").size >= 1, "expected recommended_fronts: " + info);
            var rf0 = info.get("recommended_fronts").get(0);
            check(rf0.has("facing") && rf0.has("width") && rf0.has("recommended_turret") && rf0.has("seal_segment"),
                "incomplete recommended_front: " + rf0);
            check(info.get("ore_clusters").get("copper").size >= 1
                && info.get("ore_clusters").get("coal").size >= 1, info.toString());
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
            System.out.println("MapSurveyTest OK");
        } finally {
            state.rules.dropZoneRadius = oldDrop;
            player.team().cores().clear();
        }
    }
}
