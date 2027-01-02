package mcp.combat;

import arc.util.serialization.Jval;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.PointDefenseTurret.PointDefenseBuild;
import mindustry.world.blocks.defense.turrets.TractorBeamTurret;
import mindustry.world.blocks.defense.turrets.TractorBeamTurret.TractorBeamBuild;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.defense.turrets.Turret.TurretBuild;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerGenerator.GeneratorBuild;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.units.Reconstructor.ReconstructorBuild;
import mindustry.world.blocks.units.UnitFactory.UnitFactoryBuild;

import java.util.*;

import static mindustry.Vars.*;

/** [Recon] 进攻图只读侦察：敌方核心八方位火力缺口、发电节点与兵厂分布。 */
final class AttackRecon {
    private AttackRecon() {}

    private static final String[] BEARINGS = {"E", "NE", "N", "NW", "W", "SW", "S", "SE"};
    private static final int MAX_CORES = 8, MAX_POWER = 16, MAX_FACTORIES = 12;

    private record EnemyTurret(Building build, float range, boolean targetAir, boolean targetGround) {}

    static Jval analyze() {
        List<CoreBuild> enemyCores = new ArrayList<>();
        List<GeneratorBuild> enemyPower = new ArrayList<>();
        List<EnemyTurret> enemyTurrets = new ArrayList<>();
        List<Building> enemyFactories = new ArrayList<>();
        int pointDefenseCount = 0;

        for (Building b : Groups.build) {
            if (!CombatTools.visible(b)) continue;
            if (b instanceof CoreBuild cb) enemyCores.add(cb);
            else if (b instanceof GeneratorBuild gb) enemyPower.add(gb);
            else if (b instanceof TurretBuild tb && tb.block instanceof Turret t) {
                enemyTurrets.add(new EnemyTurret(tb, t.range, t.targetAir, t.targetGround));
            } else if (b instanceof TractorBeamBuild tb && tb.block instanceof TractorBeamTurret t) {
                enemyTurrets.add(new EnemyTurret(tb, t.range, t.targetAir, t.targetGround));
            } else if (b instanceof PointDefenseBuild) {
                pointDefenseCount++;
            } else if (b instanceof UnitFactoryBuild || b instanceof ReconstructorBuild) enemyFactories.add(b);
        }

        int aaCount = 0, agCount = 0, bothCount = 0;
        float maxAirRange = 0f, maxGroundRange = 0f;
        for (EnemyTurret t : enemyTurrets) {
            if (t.targetAir) {
                aaCount++;
                maxAirRange = Math.max(maxAirRange, t.range / tilesize);
            }
            if (t.targetGround) {
                agCount++;
                maxGroundRange = Math.max(maxGroundRange, t.range / tilesize);
            }
            if (t.targetAir && t.targetGround) bothCount++;
        }

        Jval coresArr = Jval.newArray();
        for (int i = 0; i < Math.min(MAX_CORES, enemyCores.size()); i++) {
            coresArr.add(analyzeCore(enemyCores.get(i), enemyTurrets));
        }

        enemyPower.sort(Comparator.comparingDouble((GeneratorBuild g) ->
            ((PowerGenerator) g.block).powerProduction * g.productionEfficiency)
            .thenComparingDouble(g -> ((PowerGenerator) g.block).powerProduction)
            .reversed());
        Jval powerArr = Jval.newArray();
        for (int i = 0; i < Math.min(MAX_POWER, enemyPower.size()); i++) {
            GeneratorBuild gb = enemyPower.get(i);
            float maxRate = ((PowerGenerator) gb.block).powerProduction * 60f;
            float liveRate = maxRate * gb.productionEfficiency;
            int airCov = coveringCount(gb.x, gb.y, enemyTurrets, true);
            int gndCov = coveringCount(gb.x, gb.y, enemyTurrets, false);
            powerArr.add(Jval.newObject()
                .put("x", gb.tileX())
                .put("y", gb.tileY())
                .put("team", gb.team.name)
                .put("block", gb.block.name)
                .put("power_per_sec", Math.round(liveRate))
                .put("max_power_per_sec", Math.round(maxRate))
                .put("efficiency", Math.round(gb.productionEfficiency * 100f) / 100f)
                .put("health", Math.round(gb.health))
                .put("max_health", Math.round(gb.maxHealth))
                .put("air_turrets_covering", airCov)
                .put("ground_turrets_covering", gndCov));
        }

        Jval factoriesArr = Jval.newArray();
        for (int i = 0; i < Math.min(MAX_FACTORIES, enemyFactories.size()); i++) {
            Building fb = enemyFactories.get(i);
            factoriesArr.add(Jval.newObject()
                .put("x", fb.tileX())
                .put("y", fb.tileY())
                .put("team", fb.team.name)
                .put("block", fb.block.name));
        }

        Jval turretsSummary = Jval.newObject()
            .put("total", enemyTurrets.size())
            .put("anti_air", aaCount)
            .put("anti_ground", agCount)
            .put("both", bothCount)
            .put("point_defense", pointDefenseCount)
            .put("max_air_range_tiles", Math.round(maxAirRange * 10f) / 10f)
            .put("max_ground_range_tiles", Math.round(maxGroundRange * 10f) / 10f);

        return Jval.newObject()
            .put("attack_mode", !enemyCores.isEmpty())
            .put("enemy_core_count", enemyCores.size())
            .put("enemy_cores", coresArr)
            .put("enemy_power_count", enemyPower.size())
            .put("enemy_power", powerArr)
            .put("enemy_factory_count", enemyFactories.size())
            .put("enemy_factories", factoriesArr)
            .put("turrets_summary", turretsSummary);
    }

    private static Jval analyzeCore(CoreBuild core, List<EnemyTurret> turrets) {
        Jval airGaps = Jval.newArray();
        Jval groundGaps = Jval.newArray();
        Jval bestAir = null, bestGround = null;
        int bestAirCov = Integer.MAX_VALUE, bestGroundCov = Integer.MAX_VALUE;

        for (int i = 0; i < 8; i++) {
            double rad = Math.toRadians(i * 45.0);
            double dx = Math.cos(rad), dy = Math.sin(rad);
            Set<Integer> airHit = new HashSet<>();
            Set<Integer> groundHit = new HashSet<>();
            int samples = 0, walkable = 0;

            for (int dist = 6; dist <= 28; dist += 2) {
                int tx = (int) Math.round(core.tileX() + dx * dist);
                int ty = (int) Math.round(core.tileY() + dy * dist);
                Tile t = world.tile(tx, ty);
                if (t == null) continue;
                samples++;
                if (!t.floor().isDeep() && !t.solid()) walkable++;
                float wx = t.worldx(), wy = t.worldy();
                for (EnemyTurret tr : turrets) {
                    float range = tr.range + tilesize;
                    if (tr.build.within(wx, wy, range)) {
                        if (tr.targetAir) airHit.add(tr.build.id);
                        if (tr.targetGround) groundHit.add(tr.build.id);
                    }
                }
            }
            if (samples == 0) continue;
            boolean passable = walkable * 2 >= samples;
            int rx = Math.max(0, Math.min(world.width() - 1, (int) Math.round(core.tileX() + dx * 18)));
            int ry = Math.max(0, Math.min(world.height() - 1, (int) Math.round(core.tileY() + dy * 18)));

            if (airHit.isEmpty()) airGaps.add(Jval.valueOf(BEARINGS[i]));
            if (groundHit.isEmpty() && passable) groundGaps.add(Jval.valueOf(BEARINGS[i]));

            if (airHit.size() < bestAirCov) {
                bestAirCov = airHit.size();
                bestAir = Jval.newObject()
                    .put("bearing", BEARINGS[i])
                    .put("tile_x", rx)
                    .put("tile_y", ry)
                    .put("turrets_covering", bestAirCov);
            }
            if (passable && groundHit.size() < bestGroundCov) {
                bestGroundCov = groundHit.size();
                bestGround = Jval.newObject()
                    .put("bearing", BEARINGS[i])
                    .put("tile_x", rx)
                    .put("tile_y", ry)
                    .put("turrets_covering", bestGroundCov);
            }
        }

        return Jval.newObject()
            .put("x", core.tileX())
            .put("y", core.tileY())
            .put("team", core.team.name)
            .put("block", core.block.name)
            .put("health", Math.round(core.health))
            .put("max_health", Math.round(core.maxHealth))
            .put("air_gap_bearings", airGaps)
            .put("ground_gap_bearings", groundGaps)
            .put("weakest_air_approach", bestAir == null ? Jval.NULL : bestAir)
            .put("weakest_ground_approach", bestGround == null ? Jval.NULL : bestGround);
    }

    private static int coveringCount(float wx, float wy, List<EnemyTurret> turrets, boolean air) {
        int count = 0;
        for (EnemyTurret tr : turrets) {
            if ((air ? tr.targetAir : tr.targetGround) && tr.build.within(wx, wy, tr.range + tilesize)) {
                count++;
            }
        }
        return count;
    }
}
