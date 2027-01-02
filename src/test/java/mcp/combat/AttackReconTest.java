package mcp.combat;

import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.game.Team;

import static mindustry.Vars.*;

/** [Test] 校验 get_enemies(attack_recon=true) 对敌核、暴露电源、防空/对地缺口方位的侦察。 */
public final class AttackReconTest {
    private static final JsonReader JSON = new JsonReader();

    private AttackReconTest() {}

    public static void run() {
        boolean oldFog = state.rules.fog;
        try {
            setupMap();
            world.tile(8, 8).setBlock(Blocks.coreShard, player.team(), 0);
            world.tile(48, 48).setBlock(Blocks.coreShard, Team.crux, 0);
            // 敌核西侧布置对空 scatter 与空地双打 duo（均不覆盖正北），西北远端放仅对空牵引 parallax（独占正北防空），外侧放反导弹 segment。
            world.tile(18, 48).setBlock(Blocks.scatter, Team.crux, 0);
            world.tile(26, 48).setBlock(Blocks.duo, Team.crux, 0);
            world.tile(20, 82).setBlock(Blocks.parallax, Team.crux, 0);
            world.tile(42, 46).setBlock(Blocks.segment, Team.crux, 0);
            // 东侧暴露发电设施（半效率运转，无任何防空或对地覆盖）。
            world.tile(80, 48).setBlock(Blocks.steamGenerator, Team.crux, 0);
            ((mindustry.world.blocks.power.PowerGenerator.GeneratorBuild) world.build(80, 48)).productionEfficiency = 0.5f;
            world.tile(40, 40).setBlock(Blocks.groundFactory, Team.crux, 0);

            // 默认不返回 attack_recon（向后兼容）。
            Jval plain = Jval.read(CombatTools.enemies(JSON.parse("{}")));
            check(plain.getBool("ok", false) && !plain.has("attack_recon"), "default enemies must omit attack_recon");

            // 显式传非布尔值应拒绝。
            Jval bad = Jval.read(CombatTools.enemies(JSON.parse("{\"attack_recon\":\"yes\"}")));
            check(!bad.getBool("ok", false), "non-boolean attack_recon must fail");

            Jval res = Jval.read(CombatTools.enemies(JSON.parse("{\"attack_recon\":true}")));
            check(res.getBool("ok", false) && res.has("attack_recon"), "missing attack_recon: " + res);
            Jval recon = res.get("attack_recon");
            check(recon.getBool("attack_mode", false), "attack_mode should be true: " + recon);
            check(recon.getInt("enemy_core_count", -1) == 1, "expected 1 enemy core: " + recon);
            check(recon.getInt("enemy_power_count", -1) == 1, "expected 1 enemy power: " + recon);
            check(recon.getInt("enemy_factory_count", -1) == 1, "expected 1 enemy factory: " + recon);

            Jval summary = recon.get("turrets_summary");
            check(summary.getInt("total", -1) == 3 && summary.getInt("anti_air", -1) == 3
                && summary.getInt("anti_ground", -1) == 1 && summary.getInt("both", -1) == 1
                && summary.getInt("point_defense", -1) == 1,
                "bad turrets_summary: " + summary);

            Jval core = recon.get("enemy_cores").asArray().get(0);
            boolean eastAirGap = contains(core.get("air_gap_bearings"), "E");
            boolean westAirGap = contains(core.get("air_gap_bearings"), "W");
            boolean northAirGap = contains(core.get("air_gap_bearings"), "N");
            boolean eastGroundGap = contains(core.get("ground_gap_bearings"), "E");
            boolean westGroundGap = contains(core.get("ground_gap_bearings"), "W");
            boolean northGroundGap = contains(core.get("ground_gap_bearings"), "N");
            check(eastAirGap && !westAirGap && !northAirGap, "air gap detection wrong: " + core);
            check(eastGroundGap && !westGroundGap && northGroundGap, "ground gap detection wrong: " + core);

            Jval pwr = recon.get("enemy_power").asArray().get(0);
            int maxPwr = pwr.getInt("max_power_per_sec", -1);
            int livePwr = pwr.getInt("power_per_sec", -1);
            check("steam-generator".equals(pwr.getString("block", ""))
                && pwr.getInt("air_turrets_covering", -1) == 0
                && pwr.getInt("ground_turrets_covering", -1) == 0
                && maxPwr > 0 && livePwr == Math.round(maxPwr * 0.5f)
                && Math.abs(pwr.getFloat("efficiency", -1f) - 0.5f) < 0.01f,
                "exposed enemy power mismatch: " + pwr);
        } finally {
            Team.crux.cores().clear();
            player.team().cores().clear();
            state.rules.fog = oldFog;
        }

        System.out.println("AttackReconTest OK");
    }

    private static void setupMap() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(96, 96, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        state.set(GameState.State.playing);
        state.rules.fog = false;
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private static boolean contains(Jval arr, String value) {
        for (Jval item : arr.asArray()) {
            if (value.equals(item.asString())) return true;
        }
        return false;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
