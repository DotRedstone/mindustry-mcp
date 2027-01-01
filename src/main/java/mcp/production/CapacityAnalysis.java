package mcp.production;

import mcp.JsonText;

import arc.util.serialization.JsonValue;
import arc.util.serialization.JsonWriter;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.type.Item;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.consumers.ConsumeItems;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static arc.util.serialization.JsonValue.ValueType.*;

/** 只读原版内容定义。供给由调用方指定，不从库存快照推算流量。 */
public final class CapacityAnalysis {
    private static final Set<String> FIELDS = Set.of("product", "target_per_sec", "supply",
        "power_available_per_sec", "factory_count");
    private static final MathContext DISPLAY = new MathContext(15);

    private CapacityAnalysis() {}

    /** 单台满载速率。机械钻按全覆盖计算，生产设备的 oreTiles 为零。 */
    record Recipe(String block, double outputPerSec, Map<String, Double> inputsPerSec,
                  double powerPerSec, int oreTiles) {
        Recipe {
            inputsPerSec = Collections.unmodifiableMap(new LinkedHashMap<>(inputsPerSec));
        }

        int factoriesFor(double target) {
            if (!Double.isFinite(target) || target <= 0 || target > Integer.MAX_VALUE * outputPerSec) {
                throw new IllegalArgumentException("target_per_sec must require 1..2147483647 machines");
            }
            int whole = (int)(target / outputPerSec);
            // 比较整机产量，避免相除后略超整数时多算一台。
            return whole * outputPerSec >= target ? whole : whole + 1;
        }
    }

    public static double drillPerTile(Drill drill, Item item) {
        if (item == null || item.hardness > drill.tier ||
            (drill.blockedItems != null && drill.blockedItems.contains(item))) return 0;
        return 60d / drill.getDrillTime(item);
    }

    static double drillPerTile(String item) {
        return drillPerTile((Drill)Blocks.mechanicalDrill, Vars.content.item(item));
    }

    static Recipe recipe(String product) {
        if ("copper".equals(product) || "lead".equals(product)) {
            var drill = (Drill)Blocks.mechanicalDrill;
            int tiles = drill.size * drill.size;
            return new Recipe(drill.name, tiles * drillPerTile(product), Map.of(), 0, tiles);
        }
        var crafter = (GenericCrafter)switch (product) {
            case "silicon" -> Blocks.siliconSmelter;
            case "graphite" -> Blocks.graphitePress;
            case "metaglass" -> Blocks.kiln;
            default -> throw new IllegalArgumentException("unsupported product");
        };
        double crafts = 60d / crafter.craftTime;
        var inputs = new LinkedHashMap<String, Double>();
        for (var consumer : crafter.consumers) {
            if (consumer instanceof ConsumeItems items) {
                for (var stack : items.items) inputs.merge(stack.item.name, stack.amount * crafts, Double::sum);
            }
        }
        // 与原版 ConsumePower.display 的 powerSecond 一致，按 float 乘 60 后再转 double。
        double power = crafter.consPower == null ? 0 : crafter.consPower.usage * 60f;
        return new Recipe(crafter.name, crafter.outputItem.amount * crafts, inputs, power, 0);
    }

    public static String analyze(JsonValue args) {
        try {
            checkFields(args, FIELDS, "arguments");
            var product = args.get("product");
            if (product == null || !product.isString()) throw new IllegalArgumentException("product required");
            var recipe = recipe(product.asString());
            double target = rate(args.get("target_per_sec"), "target_per_sec");
            int required = recipe.factoriesFor(target);
            double count = args.has("factory_count") ? rate(args.get("factory_count"), "factory_count") : required;
            if (count < 1 || count != (int)count) {
                throw new IllegalArgumentException("factory_count must be an integer in 1..2147483647");
            }
            var supplied = new LinkedHashMap<String, Double>();
            if (args.has("supply")) {
                var supply = args.get("supply");
                checkFields(supply, recipe.inputsPerSec.keySet(), "supply");
                for (var entry : supply) supplied.put(entry.name, rate(entry, "supply." + entry.name));
            }
            if (args.has("power_available_per_sec")) {
                supplied.put("power", rate(args.get("power_available_per_sec"), "power_available_per_sec"));
            }
            return calculate(product.asString(), recipe, target, required, (int)count, supplied);
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"error\":" + JsonText.quote(e.getMessage()) + "}";
        }
    }

    private static void checkFields(JsonValue value, Set<String> allowed, String field) {
        if (value == null || !value.isObject()) throw new IllegalArgumentException(field + " must be an object");
        for (var child : value) {
            if (!allowed.contains(child.name) || value.get(child.name) != child) {
                throw new IllegalArgumentException("unexpected or duplicate field in " + field);
            }
        }
    }

    private static double rate(JsonValue value, String field) {
        if (value == null || !value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0) {
            throw new IllegalArgumentException(field + " must be a finite nonnegative number");
        }
        return value.asDouble();
    }

    private static String calculate(String product, Recipe recipe, double target, int required, int count,
                                    Map<String, Double> supplied) {
        // 将各项约束折算为可持续的满载台数，保留并列瓶颈。未知项不参与取最小值。
        var demand = new LinkedHashMap<>(recipe.inputsPerSec);
        if (recipe.powerPerSec > 0) demand.put("power", recipe.powerPerSec);
        var limits = new LinkedHashMap<String, Double>();
        limits.put("factory_count", (double)count);
        var unknown = new JsonValue(array);
        for (var entry : demand.entrySet()) {
            String key = entry.getKey();
            if (supplied.containsKey(key)) limits.put(key, supplied.get(key) / entry.getValue());
            else unknown.addChild(new JsonValue(key));
        }
        double running = Collections.min(limits.values());
        var bottlenecks = new JsonValue(array);
        limits.forEach((name, limit) -> {
            if (equalRate(limit, running)) bottlenecks.addChild(new JsonValue(name));
        });
        double output = running * recipe.outputPerSec;
        double needed = target / recipe.outputPerSec;
        var result = new JsonValue(object);
        result.addChild("ok", new JsonValue(true));
        result.addChild("model", new JsonValue("steady_state_upper_bound"));
        result.addChild("product", new JsonValue(product));
        result.addChild("block", new JsonValue(recipe.block));
        result.addChild("target_per_sec", new JsonValue(target));
        result.addChild("required_factory_count", new JsonValue(required));
        result.addChild("factory_count", new JsonValue(count));
        result.addChild("per_factory_per_sec", new JsonValue(recipe.outputPerSec));
        if (recipe.oreTiles > 0) {
            result.addChild("ore_tiles_per_drill", new JsonValue(recipe.oreTiles));
            result.addChild("per_tile_per_sec", new JsonValue(recipe.outputPerSec / recipe.oreTiles));
        }
        // 产率可能被直接用作下次的目标，提前舍入 2/3 等数值会改变整机数。
        result.addChild("capacity_per_sec", new JsonValue(count * recipe.outputPerSec));
        result.addChild("sustainable_per_sec", new JsonValue(output));
        result.addChild("efficiency_pct", number(100 * running / count));
        result.addChild("shortfall_per_sec", gap(target, output));
        result.addChild("unknown_supply", unknown);
        result.addChild("bottlenecks", bottlenecks);

        var inputs = new JsonValue(object);
        var targetInputs = new JsonValue(object);
        var used = new JsonValue(object);
        var shortage = new JsonValue(object);
        var backlog = new JsonValue(object);
        recipe.inputsPerSec.forEach((item, rate) -> {
            inputs.addChild(item, number(rate * count));
            targetInputs.addChild(item, number(rate * needed));
            used.addChild(item, number(rate * running));
            Double available = supplied.get(item);
            shortage.addChild(item, available == null ? new JsonValue(nullValue) : gap(rate * needed, available));
            backlog.addChild(item, available == null ? new JsonValue(nullValue) : gap(available, rate * running));
        });
        result.addChild("inputs_per_sec", inputs);
        result.addChild("target_inputs_per_sec", targetInputs);
        result.addChild("used_per_sec", used);
        result.addChild("shortage_per_sec", shortage);
        result.addChild("backlog_per_sec", backlog);
        result.addChild("power_needed_per_sec", number(recipe.powerPerSec * count));
        result.addChild("target_power_per_sec", number(recipe.powerPerSec * needed));
        result.addChild("power_used_per_sec", number(recipe.powerPerSec * running));
        result.addChild("power_shortage_per_sec", recipe.powerPerSec > 0 && !supplied.containsKey("power")
            ? new JsonValue(nullValue) : gap(recipe.powerPerSec * needed, supplied.getOrDefault("power", 0d)));
        return result.toJson(JsonWriter.OutputType.json);
    }

    private static boolean equalRate(double a, double b) {
        return Math.abs(a - b) <= 4 * Math.ulp(Math.max(a, b));
    }

    private static JsonValue gap(double a, double b) {
        return number(a <= b || equalRate(a, b) ? 0 : a - b);
    }

    private static JsonValue number(double value) {
        double rounded = BigDecimal.valueOf(value).round(DISPLAY).doubleValue();
        return new JsonValue(Double.isFinite(rounded) ? rounded : value);
    }
}
