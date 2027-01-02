package mcp.production;

import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.game.Teams.BlockPlan;
import mindustry.world.blocks.power.PowerGenerator.GeneratorBuild;

import java.util.Arrays;
import java.util.Set;

import static mindustry.Vars.*;

public final class GeneratorAuditTest {
    private static void missing(String... inputs) {
        var report = new JsonReader().parse(ProductionTools.auditProduction(null));
        for (var g : report.get("generators")) {
            if (g.getInt("x") != 12 || g.getInt("y") != 12) continue;
            var actual = Set.copyOf(Arrays.asList(g.get("missing_inputs").asStringArray()));
            if (!actual.equals(Set.of(inputs))) throw new AssertionError(report);
            return;
        }
        throw new AssertionError(report);
    }

    private static void verifyBaselineGhosts() {
        int oldWave = state.wave;
        int oldEnemies = state.enemies;
        var plans = player.team().data().plans;
        boolean addedCore = player.bestCore() == null;
        try {
            ProductionTools.reset();
            plans.clear();
            if (addedCore) world.tile(20, 20).setBlock(Blocks.coreShard, player.team(), 0);
            world.tile(15, 15).setAir();
            world.tile(16, 15).setAir();
            world.tile(17, 15).setAir();
            world.tile(18, 15).setBlock(Blocks.copperWall, player.team());
            state.wave = 1;
            state.enemies = 0;

            plans.addFirst(new BlockPlan(15, 15, (short)0, Blocks.duo, null));
            ProductionTools.captureBaselineGhosts();
            var report0 = new JsonReader().parse(ProductionTools.auditProduction(null));
            for (var w : report0.get("warnings")) {
                if (w.asString().startsWith("BATTLE DAMAGE:")) {
                    throw new AssertionError("baseline ghost reported as battle damage: " + report0);
                }
            }

            // 新增真实战损应立即报出；removed=true 和已占用格不计入
            var removed = new BlockPlan(17, 15, (short)0, Blocks.duo, null);
            removed.removed = true;
            plans.addFirst(removed);
            plans.addFirst(new BlockPlan(18, 15, (short)0, Blocks.copperWall, null));
            plans.addFirst(new BlockPlan(16, 15, (short)0, Blocks.duo, null));
            var report1 = new JsonReader().parse(ProductionTools.auditProduction(null));
            String firstWarn = report1.get("warnings").get(0).asString();
            if (!firstWarn.startsWith("BATTLE DAMAGE: 1 destroyed")) {
                throw new AssertionError("expected 1 real damage ghost: " + firstWarn);
            }

            // 若在旧残骸位置实际建造后再次被毁，应解除基线过滤并计入战损
            world.tile(15, 15).setBlock(Blocks.duo, player.team());
            ProductionTools.auditProduction(null);
            world.tile(15, 15).setAir();
            var report2 = new JsonReader().parse(ProductionTools.auditProduction(null));
            String warn2 = report2.get("warnings").get(0).asString();
            if (!warn2.startsWith("BATTLE DAMAGE: 2 destroyed")) {
                throw new AssertionError("expected rebuilt-then-destroyed baseline ghost counted: " + warn2);
            }
        } finally {
            ProductionTools.reset();
            plans.clear();
            world.tile(15, 15).setAir();
            world.tile(16, 15).setAir();
            world.tile(17, 15).setAir();
            world.tile(18, 15).setAir();
            if (addedCore) {
                world.tile(20, 20).setAir();
                player.team().cores().clear();
            }
            state.wave = oldWave;
            state.enemies = oldEnemies;
        }
    }

    public static void run() {
        world.tile(12, 12).setBlock(Blocks.steamGenerator, player.team());
        var gen = (GeneratorBuild)world.build(12, 12);
        missing("fuel", "water");
        gen.items.add(Items.coal, 1);
        missing("water");
        gen.liquids.add(Liquids.water, 3);
        missing();
        gen.items.clear();
        missing("fuel");
        gen.generateTime = 0.5f;
        missing();
        if (gen.liquids.get(Liquids.water) != 3 || gen.generateTime != 0.5f) throw new AssertionError();
        verifyBaselineGhosts();
        System.out.println("GeneratorAuditTest OK");
    }
}
