package mcp.production;

import arc.math.geom.Geometry;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.JsonWriter;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mindustry.content.Blocks;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.List;
import java.util.Set;

import static arc.util.serialization.JsonValue.ValueType.*;
import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 仅生成加工区。各排独立接料、收料，所有端口沿同一方向延伸。 */
public final class FactoryArray {
    private static final Set<String> FIELDS = Set.of("x", "y", "product", "count", "rotation", "belt", "dry_run");
    private final int x, y, rotation, count, dx, dy;
    private final String product;
    private final CapacityAnalysis.Recipe recipe;
    private final Block factory;
    private final Conveyor belt;
    private final List<String> inputs;
    private final JsonValue plans = new JsonValue(array), groups = new JsonValue(array);

    public static String plan(JsonValue args) {
        try {
            if (!state.isGame() || player == null) throw new IllegalArgumentException("not in game");
            if (player.unit() != null && player.unit().plans.size > 512) throw new IllegalArgumentException("builder queue too large");
            var core = player.bestCore();
            if (core != null && world.build(core.tileX(), core.tileY()) != core) throw new IllegalArgumentException("stale core reference");
            return new FactoryArray(args).solve();
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"dry_run\":true,\"queued\":0,\"batch_ready\":false,\"executable\":false,\"plans\":[],\"error\":"
                + quote(e.getMessage()) + "}";
        }
    }

    private static int integer(JsonValue args, String key) {
        var v = args.get(key);
        if (v == null || !v.isNumber() || v.asDouble() != v.asInt()) throw new IllegalArgumentException("invalid " + key);
        return v.asInt();
    }

    private FactoryArray(JsonValue args) {
        if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments object");
        for (var field : args) {
            if (!FIELDS.contains(field.name) || args.get(field.name) != field) throw new IllegalArgumentException("unexpected or duplicate field");
        }
        if (args.has("dry_run") && !args.get("dry_run").isBoolean()) throw new IllegalArgumentException("expected boolean dry_run");
        x = integer(args, "x");
        y = integer(args, "y");
        if (world.tile(x, y) == null) throw new IllegalArgumentException("invalid origin");
        count = integer(args, "count");
        if (count < 1 || count > 32) throw new IllegalArgumentException("count must be 1..32");
        rotation = args.has("rotation") ? integer(args, "rotation") : 0;
        if (rotation < 0 || rotation > 3) throw new IllegalArgumentException("rotation must be 0..3");
        dx = Geometry.d4x(rotation);
        dy = Geometry.d4y(rotation);
        product = args.has("product") && args.get("product").isString() ? args.getString("product") : "";
        inputs = switch (product) {
            case "silicon" -> List.of("sand", "coal");
            case "metaglass" -> List.of("sand", "lead");
            case "graphite" -> List.of("coal");
            default -> throw new IllegalArgumentException("unsupported product");
        };
        recipe = CapacityAnalysis.recipe(product);
        factory = content.block(recipe.block());
        if (factory.size != 2 || !recipe.inputsPerSec().keySet().equals(Set.copyOf(inputs))) {
            throw new IllegalArgumentException("unsupported factory geometry or recipe");
        }
        if (args.has("belt") && !args.get("belt").isString()) throw new IllegalArgumentException("expected belt name");
        belt = (Conveyor)switch (args.getString("belt", "conveyor")) {
            case "conveyor" -> Blocks.conveyor;
            case "titanium-conveyor" -> Blocks.titaniumConveyor;
            default -> throw new IllegalArgumentException("unsupported belt");
        };
    }

    // u 沿主干，v 向左。原点是首排外侧原料入口。
    private Tile tile(int u, int v) {
        Tile t = world.tile(x + dx * u - dy * v, y + dy * u + dx * v);
        if (t == null) throw new IllegalArgumentException("array or clearance outside map");
        return t;
    }

    private static JsonValue position(Tile t) {
        var value = new JsonValue(object);
        value.addChild("x", new JsonValue(t.x));
        value.addChild("y", new JsonValue(t.y));
        return value;
    }

    private Tile add(Block block, int u, int v, int direction) {
        Tile t = tile(u, v);
        if (block == factory) {
            // 旋转后的 2×2 仍用世界坐标中最西南的一格作锚点。
            Tile opposite = tile(u + 1, v + 1);
            t = world.tile(Math.min(t.x, opposite.x), Math.min(t.y, opposite.y));
        }
        if (state.rules.isBanned(block)) throw new IllegalArgumentException("banned block " + block.name);
        var p = position(t);
        p.addChild("block", new JsonValue(block.name));
        p.addChild("rotation", new JsonValue(direction));
        plans.addChild(p);
        return t;
    }

    private JsonValue port(String item, double rate, int u, int v, int step) {
        Tile extension = tile(u + step, v);
        if (!Build.validPlace(belt, player.team(), extension.x, extension.y, rotation)) {
            throw new IllegalArgumentException("invalid port extension at " + extension.x + "," + extension.y);
        }
        var p = position(add(belt, u, v, rotation));
        p.addChild("item", new JsonValue(item));
        p.addChild("rotation", new JsonValue(rotation));
        p.addChild("required_per_sec", new JsonValue(rate));
        p.addChild("belt_per_sec", new JsonValue(belt.displayedSpeed));
        p.addChild("extension", position(extension));
        return p;
    }

    private void row(int base, int machines) {
        var group = new JsonValue(object);
        var ports = new JsonValue(array);
        var factories = new JsonValue(array);
        int branch = base + inputs.size();
        for (int i = 0; i < inputs.size(); i++) {
            String item = inputs.get(i);
            ports.addChild(port(item, machines * recipe.inputsPerSec().get(item), 0, base + i, -1));
        }
        for (int i = 0; i < machines; i++) {
            int u = 1 + i * 2;
            // 外侧门借内侧交叉器上送。外侧交叉器背面必须留空，避免内侧门反向卸料。
            add(Blocks.underflowGate, u, branch - 1, 0);
            if (inputs.size() == 2) {
                add(Blocks.junction, u, base, 0);
                add(Blocks.underflowGate, u + 1, base, 0);
                add(belt, u + 1, branch, (rotation + 1) % 4);
            }
            if (inputs.size() == 2 || i + 1 < machines) add(Blocks.junction, u + 1, branch - 1, 0);
            add(belt, u, branch, (rotation + 1) % 4);
            factories.addChild(position(add(factory, u, branch + 1, 0)));
            add(belt, u, branch + 3, rotation);
            add(belt, u + 1, branch + 3, rotation);
        }
        group.addChild("inputs", ports);
        group.addChild("factories", factories);
        group.addChild("output", port(product, machines * recipe.outputPerSec(), 2 * machines + 1, branch + 3, 1));
        groups.addChild(group);
    }

    private String solve() {
        double peak = recipe.outputPerSec();
        for (double rate : recipe.inputsPerSec().values()) peak = Math.max(peak, rate);
        // 贴满标称速度时，更新顺序会让末台缺料。钛带五座窑炉在反序测试中仅交付九成。
        int limit = (int)Math.ceil(belt.displayedSpeed / peak) - 1;
        if (limit < 1 || !Float.isFinite(belt.displayedSpeed)) throw new IllegalArgumentException("insufficient belt bandwidth");
        int pitch = inputs.size() + 5;
        int width = 2 * Math.min(count, limit) + 2, height = ((count - 1) / limit + 1) * pitch - 1;
        // 连同排间空隙及外围一圈一起检查。端口留一格直带，后续路线由调用方复查。
        var queued = BuildSafety.reservations(player.unit());
        for (int v = -1; v <= height; v++) {
            for (int u = -1; u <= width; u++) {
                Tile t = tile(u, v);
                if (t.block() != Blocks.air || queued.containsKey(t)) {
                    throw new IllegalArgumentException("occupied or reserved at " + t.x + "," + t.y);
                }
            }
        }
        for (int i = 0; i < count; i += limit) row(i / limit * pitch, Math.min(count - i, limit));

        var batch = new JsonValue(object);
        batch.addChild("plans", plans);
        var result = new JsonReader().parse(BuildTools.previewLayout(batch));
        if (!result.has("missing_cost")) throw new IllegalArgumentException(result.getString("error", "invalid layout"));
        if (!result.getBoolean("ok") && (result.get("missing_cost").size == 0 || result.get("errors").size != 1)) {
            throw new IllegalArgumentException(result.get("errors").getString(0));
        }
        boolean stocked = state.rules.infiniteResources || player.bestCore() != null && result.get("missing_cost").size == 0;
        boolean ready = stocked && !player.dead() && player.unit() != null && player.unit().canBuild();
        result.get("ok").set(ready);
        result.addChild("allow_merge", new JsonValue(false));
        result.addChild("plans", plans);
        result.addChild("batch_ready", new JsonValue(ready));
        result.addChild("executable", new JsonValue(false));
        result.addChild("requires_external_connections", new JsonValue(true));
        result.addChild("core_available", new JsonValue(player.bestCore() != null));
        result.addChild("infinite_resources", new JsonValue(state.rules.infiniteResources));
        result.addChild("requires_external_power", new JsonValue(recipe.powerPerSec() > 0));
        result.addChild("power_needed_per_sec", new JsonValue(count * recipe.powerPerSec()));
        if (!ready) result.addChild("error", new JsonValue(stocked ? "no active builder" : "insufficient core resources"));
        result.addChild("product", new JsonValue(product));
        result.addChild("count", new JsonValue(count));
        result.addChild("rotation", new JsonValue(rotation));
        result.addChild("belt", new JsonValue(belt.name));
        result.addChild("max_per_group", new JsonValue(limit));
        result.addChild("model", new JsonValue("steady_state_upper_bound"));
        result.addChild("capacity_per_sec", new JsonValue(count * recipe.outputPerSec()));
        var demand = new JsonValue(object);
        recipe.inputsPerSec().forEach((item, rate) -> demand.addChild(item, new JsonValue(count * rate)));
        result.addChild("inputs_per_sec", demand);
        Tile end = tile(width - 1, height - 1);
        var bounds = new JsonValue(object);
        bounds.addChild("min_x", new JsonValue(Math.min(end.x, x)));
        bounds.addChild("min_y", new JsonValue(Math.min(end.y, y)));
        bounds.addChild("max_x", new JsonValue(Math.max(end.x, x)));
        bounds.addChild("max_y", new JsonValue(Math.max(end.y, y)));
        bounds.addChild("clearance", new JsonValue(1));
        result.addChild("bounds", bounds);
        result.addChild("groups", groups);
        return result.toJson(JsonWriter.OutputType.json);
    }
}
