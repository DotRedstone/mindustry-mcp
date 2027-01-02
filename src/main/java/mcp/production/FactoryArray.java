package mcp.production;

import arc.math.geom.Geometry;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildTools;
import mcp.core.Args;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static mcp.core.JsonText.quote;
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
    private final List<BuildPlan> goalPlans = new ArrayList<>();
    private final Jval plans = Jval.newArray(), groups = Jval.newArray();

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
        try {
            return Args.reqInt(args, key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid " + key);
        }
    }

    private FactoryArray(JsonValue args) {
        Args.checkFields(args, FIELDS);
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

    private Tile add(Block block, int u, int v, int direction) {
        Tile t = tile(u, v);
        if (block == factory) {
            // 旋转后的 2×2 仍用世界坐标中最西南的一格作锚点。
            Tile opposite = tile(u + 1, v + 1);
            t = world.tile(Math.min(t.x, opposite.x), Math.min(t.y, opposite.y));
        }
        if (state.rules.isBanned(block)) throw new IllegalArgumentException("banned block " + block.name);
        goalPlans.add(new BuildPlan(t.x, t.y, direction, block));
        plans.add(Plans.xy(t).put("block", block.name).put("rotation", direction));
        return t;
    }

    private Jval port(String item, double rate, int u, int v, int step) {
        Tile extension = tile(u + step, v);
        if (!Build.validPlace(belt, player.team(), extension.x, extension.y, rotation)) {
            throw new IllegalArgumentException("invalid port extension at " + extension.x + "," + extension.y);
        }
        return Plans.xy(add(belt, u, v, rotation))
            .put("item", item).put("rotation", rotation)
            .put("required_per_sec", rate).put("belt_per_sec", belt.displayedSpeed)
            .put("extension", Plans.xy(extension));
    }

    private void row(int base, int machines) {
        var group = Jval.newObject();
        var ports = Jval.newArray();
        var factories = Jval.newArray();
        int branch = base + inputs.size();
        for (int i = 0; i < inputs.size(); i++) {
            String item = inputs.get(i);
            ports.add(port(item, machines * recipe.inputsPerSec().get(item), 0, base + i, -1));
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
            factories.add(Plans.xy(add(factory, u, branch + 1, 0)));
            add(belt, u, branch + 3, rotation);
            add(belt, u + 1, branch + 3, rotation);
        }
        group.put("inputs", ports).put("factories", factories)
            .put("output", port(product, machines * recipe.outputPerSec(), 2 * machines + 1, branch + 3, 1));
        groups.add(group);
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
        var queued = Plans.reservations(player.unit());
        for (int v = -1; v <= height; v++) {
            for (int u = -1; u <= width; u++) {
                Tile t = tile(u, v);
                if (t.block() != Blocks.air || queued.containsKey(t)) {
                    throw new IllegalArgumentException("occupied or reserved at " + t.x + "," + t.y);
                }
            }
        }
        for (int i = 0; i < count; i += limit) row(i / limit * pitch, Math.min(count - i, limit));

        var result = BuildTools.previewPlans(goalPlans, false).toJval();
        if (!result.has("missing_cost")) throw new IllegalArgumentException(result.getString("error", "invalid layout"));
        if (!result.getBool("ok", false) && (result.get("missing_cost").asObject().size == 0 || result.get("errors").asArray().size != 1)) {
            throw new IllegalArgumentException(result.get("errors").asArray().get(0).asString());
        }
        boolean stocked = state.rules.infiniteResources || player.bestCore() != null && result.get("missing_cost").asObject().size == 0;
        boolean ready = stocked && !player.dead() && player.unit() != null && player.unit().canBuild();
        result.put("ok", ready).put("allow_merge", false).put("plans", plans)
            .put("batch_ready", ready).put("executable", false).put("requires_external_connections", true)
            .put("core_available", player.bestCore() != null).put("infinite_resources", state.rules.infiniteResources)
            .put("requires_external_power", recipe.powerPerSec() > 0)
            .put("power_needed_per_sec", count * recipe.powerPerSec());
        if (!ready) result.put("error", stocked ? "no active builder" : "insufficient core resources");
        result.put("product", product).put("count", count).put("rotation", rotation)
            .put("belt", belt.name).put("max_per_group", limit)
            .put("model", "steady_state_upper_bound").put("capacity_per_sec", count * recipe.outputPerSec());
        var demand = Jval.newObject();
        recipe.inputsPerSec().forEach((item, rate) -> demand.put(item, count * rate));
        result.put("inputs_per_sec", demand);
        Tile end = tile(width - 1, height - 1);
        var bounds = Jval.newObject()
            .put("min_x", Math.min(end.x, x)).put("min_y", Math.min(end.y, y))
            .put("max_x", Math.max(end.x, x)).put("max_y", Math.max(end.y, y))
            .put("clearance", 1);
        return Plans.toJson(result.put("bounds", bounds).put("groups", groups));
    }
}
