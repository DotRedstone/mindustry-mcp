package mcp.production;

import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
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
        System.out.println("GeneratorAuditTest OK");
    }
}
