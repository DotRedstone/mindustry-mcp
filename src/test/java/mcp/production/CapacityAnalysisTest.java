package mcp.production;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.world.blocks.production.Drill;

public final class CapacityAnalysisTest {
    public static void run() {
        var silicon = analyze("{product:silicon,target_per_sec:1.5,supply:{coal:1.2,sand:3}}");
        expect(silicon, "required_factory_count", 1);
        expect(silicon, "sustainable_per_sec", 1.2);
        expect(silicon, "efficiency_pct", 80);
        expect(silicon, "shortfall_per_sec", 0.3);
        expect(silicon.get("inputs_per_sec"), "coal", 1.5);
        expect(silicon.get("inputs_per_sec"), "sand", 3);
        expect(silicon.get("used_per_sec"), "sand", 2.4);
        expect(silicon.get("shortage_per_sec"), "coal", 0.3);
        expect(silicon.get("backlog_per_sec"), "sand", 0.6);
        expect(silicon, "power_needed_per_sec", 30);
        expect(silicon, "power_used_per_sec", 24);
        check(silicon.get("power_shortage_per_sec").isNull(), "unknown power");
        names(silicon, "unknown_supply", "power");
        names(silicon, "bottlenecks", "coal");

        var two = analyze("{product:silicon,target_per_sec:2,supply:{coal:3,sand:6},power_available_per_sec:60}");
        expect(two, "required_factory_count", 2);
        expect(two, "factory_count", 2);
        expect(two, "capacity_per_sec", 3);
        expect(two, "sustainable_per_sec", 3);
        expect(two, "efficiency_pct", 100);
        expect(two.get("inputs_per_sec"), "sand", 6);
        expect(two.get("target_inputs_per_sec"), "sand", 4);
        expect(two, "target_power_per_sec", 40);
        expect(two, "power_needed_per_sec", 60);
        names(two, "unknown_supply");
        names(two, "bottlenecks", "factory_count", "coal", "sand", "power");

        var partial = analyze("{product:silicon,target_per_sec:3,factory_count:1,supply:{coal:2}}");
        expect(partial, "required_factory_count", 2);
        expect(partial, "factory_count", 1);
        expect(partial, "shortfall_per_sec", 1.5);
        expect(partial.get("shortage_per_sec"), "coal", 1);
        expect(partial.get("backlog_per_sec"), "coal", 0.5);
        check(partial.get("shortage_per_sec").get("sand").isNull(), "unknown sand shortage");
        check(partial.get("backlog_per_sec").get("sand").isNull(), "unknown sand backlog");
        names(partial, "unknown_supply", "sand", "power");
        names(partial, "bottlenecks", "factory_count");

        var low = analyze("{product:silicon,target_per_sec:3,factory_count:2,power_available_per_sec:15}");
        expect(low, "sustainable_per_sec", 0.75);
        expect(low, "efficiency_pct", 25);
        expect(low, "power_shortage_per_sec", 45);
        names(low, "bottlenecks", "power");
        names(low, "unknown_supply", "coal", "sand");
        var zero = analyze("{product:silicon,target_per_sec:1,supply:{coal:0},power_available_per_sec:0}");
        expect(zero, "sustainable_per_sec", 0);
        names(zero, "bottlenecks", "coal", "power");

        var glass = analyze("{product:metaglass,target_per_sec:2,supply:{lead:2,sand:1}}");
        expect(glass, "power_needed_per_sec", 36);
        expect(glass.get("inputs_per_sec"), "lead", 2);
        expect(glass, "sustainable_per_sec", 1);
        names(glass, "bottlenecks", "sand");
        var graphite = analyze("{product:graphite,target_per_sec:2,power_available_per_sec:0,supply:{coal:3}}");
        expect(graphite, "factory_count", 3);
        expect(graphite.get("inputs_per_sec"), "coal", 4);
        expect(graphite, "power_needed_per_sec", 0);
        expect(graphite, "sustainable_per_sec", 1.5);
        names(graphite, "unknown_supply");
        var one = analyze("{product:graphite,target_per_sec:0.5}");
        var repeated = analyze("{product:graphite,target_per_sec:" + one.getDouble("capacity_per_sec") + "}");
        expect(repeated, "required_factory_count", 1);

        for (String product : new String[]{"copper", "lead"}) {
            var ore = analyze("{product:" + product + ",target_per_sec:1}");
            check(ore.getString("block").equals("mechanical-drill"), "drill");
            expect(ore, "ore_tiles_per_drill", 4);
            expect(ore, "per_tile_per_sec", 60d / 650);
            expect(ore, "factory_count", 3);
            expect(ore, "sustainable_per_sec", 12 * 60d / 650);
            expect(ore, "power_needed_per_sec", 0);
            check(ore.get("inputs_per_sec").size == 0, "ore inputs");
        }
        check(CapacityAnalysis.drillPerTile((Drill)Blocks.mechanicalDrill, Items.titanium) == 0, "tier");
        check(CapacityAnalysis.drillPerTile("coal") == 60d / 700, "coal drill speed");
        var recipe = CapacityAnalysis.recipe("silicon");
        check(recipe.factoriesFor(Math.nextUp(1.5)) == 2, "ceil");
        try {
            recipe.inputsPerSec().clear();
            throw new AssertionError("mutable recipe");
        } catch (UnsupportedOperationException expected) {
            // 规划器不能更改配方。
        }
        invalid(null);
        for (String args : new String[]{"[]", "{}", "{product:coal,target_per_sec:1}", "{product:silicon}",
            "{product:silicon,target_per_sec:0}", "{product:silicon,target_per_sec:-1}",
            "{product:silicon,target_per_sec:1e20}", "{product:silicon,target_per_sec:\"1\"}"}) {
            invalid(new JsonReader().parse(args));
        }
        for (String extra : new String[]{"factory_count:0", "factory_count:1.5", "factory_count:2147483648",
            "power_available_per_sec:-1", "power_available_per_sec:null", "supply:[]", "supply:{coal:false}",
            "supply:{sand:-1}", "supply:{caol:1}", "supply:{coal:1,coal:2}", "factory_counts:2"}) {
            invalid(new JsonReader().parse("{product:silicon,target_per_sec:1," + extra + "}"));
        }
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY}) {
            var args = new JsonReader().parse("{product:silicon,target_per_sec:1}");
            args.addChild("power_available_per_sec", new JsonValue(bad));
            invalid(args);
        }
        System.out.println("CapacityAnalysisTest OK");
    }

    private static JsonValue analyze(String args) {
        String raw = CapacityAnalysis.analyze(new JsonReader().parse(args));
        var result = new JsonReader().parse(raw);
        check(result.getBoolean("ok"), raw);
        return result;
    }

    private static void invalid(JsonValue args) {
        var result = new JsonReader().parse(CapacityAnalysis.analyze(args));
        check(!result.getBoolean("ok") && result.has("error"), "expected rejection of " + args);
    }

    private static void expect(JsonValue result, String key, double expected) {
        check(Math.abs(result.getDouble(key) - expected) < 1e-10, key + " expected " + expected + " in " + result);
    }

    private static void names(JsonValue result, String key, String... expected) {
        var list = result.get(key);
        check(list.size == expected.length, key + " in " + result);
        for (int i = 0; i < expected.length; i++) check(list.getString(i).equals(expected[i]), list.toString());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
