package mcp.production;

import mcp.construction.BuildTools;
import mcp.core.Args;
import mcp.core.Plans;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.StorageBlock;

import java.util.*;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 只读规划原版 Serpulo 的单步产线。按产量配料，或以矿区覆盖为目标规划同矿共线。 */
public final class ProductionPlanner {
    record Feed(Item item, PlannerSites.Mine mine, BuildPlan sink) {}
    private record Machine(BuildPlan plan, double target, double capacity) {}

    private final PlannerLayout layout;
    private final OreField field;
    private final PlannerSites sites;
    private final SiliconGroup group;
    private final CapacityAnalysis.Recipe recipe;
    private final GenericCrafter factory;
    private final double beltRate = ((Conveyor) Blocks.conveyor).displayedSpeed;
    private final Item product;
    private final double target;
    private final int count;
    private final Map<Item, Double> needs = new LinkedHashMap<>();
    private final List<Feed> feeds = new ArrayList<>();
    private final List<Machine> machines = new ArrayList<>();
    private String shortage;

    public static String plan(JsonValue args) {
        try {
            if (args == null || !args.isObject()) return error("expected arguments object");
            if (!state.isGame()) return error("not in game");
            if (player.unit() != null && player.unit().plans.size > 512) return error("builder queue too large");
            return new ProductionPlanner(args).solve();
        } catch (PlannerLayout.NoPlan | IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    private static int integer(JsonValue args, String key) {
        try {
            return Args.reqInt(args, key);
        } catch (IllegalArgumentException e) {
            throw new PlannerLayout.NoPlan("invalid " + key);
        }
    }

    private ProductionPlanner(JsonValue args) {
        int x = integer(args, "x"), y = integer(args, "y");
        int radius = args.has("radius") ? integer(args, "radius") : 18;
        if (world.tile(x, y) == null || radius < 1 || radius > 40) throw new PlannerLayout.NoPlan("invalid center or radius (1-40)");
        String name = args.get("product") != null && args.get("product").isString() ? args.getString("product") : "";
        product = content.item(name);
        boolean whole = !args.has("target_per_sec") && Set.of("copper", "lead", "coal", "titanium", "thorium", "scrap", "sand").contains(name);
        if (!whole && (args.has("max_drills") || args.has("drill"))) {
            throw new PlannerLayout.NoPlan("drill and max_drills require ore field mode without target_per_sec");
        }
        JsonValue rate = args.get("target_per_sec");
        if (!whole && (rate == null || !rate.isNumber() || !Double.isFinite(rate.asDouble()) || rate.asDouble() <= 0 || rate.asDouble() > 24)) {
            throw new PlannerLayout.NoPlan("target_per_sec must be in (0,24]");
        }
        target = whole ? 0 : rate.asDouble();
        recipe = whole ? null : CapacityAnalysis.recipe(name);
        factory = whole || recipe.oreTiles() > 0 ? null : (GenericCrafter) content.block(recipe.block());
        count = factory == null ? 1 : recipe.factoriesFor(target);
        if (count > 6) throw new PlannerLayout.NoPlan("factory count limit");
        if (!Double.isFinite(beltRate) || beltRate <= 0 || factory != null && target / count > beltRate) {
            throw new PlannerLayout.NoPlan("insufficient output belt bandwidth");
        }
        if (!whole) {
            if (factory == null) needs.put(product, target);
            else recipe.inputsPerSec().forEach((item, amount) ->
                needs.put(content.item(item), target * (amount / recipe.outputPerSec())));
        }

        var core = player.bestCore();
        if (core != null && world.build(core.tileX(), core.tileY()) != core) {
            throw new PlannerLayout.NoPlan("stale core reference");
        }
        Building receiver = core;
        if (args.has("to_x") || args.has("to_y")) {
            Tile t = world.tile(integer(args, "to_x"), integer(args, "to_y"));
            receiver = t == null ? null : t.build;
        }
        if (receiver == null || receiver.team != player.team() || !(receiver.block instanceof StorageBlock
            || receiver.block instanceof GenericCrafter && receiver.block.consumesItem(product))) {
            throw new PlannerLayout.NoPlan("expected allied core, storage or compatible factory destination");
        }
        if (receiver.items.get(product) >= receiver.getMaximumAccepted(product)) throw new PlannerLayout.NoPlan("destination full");
        layout = new PlannerLayout(receiver);
        if (whole && !(receiver.block instanceof StorageBlock)) throw new PlannerLayout.NoPlan("ore field requires core or storage");
        field = whole ? new OreField(layout, product, args, x, y, radius) : null;
        sites = whole ? null : new PlannerSites(layout, x, y, radius, needs.keySet(), factory);
        group = factory == Blocks.siliconSmelter && count == 4 && target == count * recipe.outputPerSec()
            ? new SiliconGroup(layout, recipe, x, y, radius) : null;
    }

    private String solve() {
        if (field != null) {
            for (var mine : field.solve()) feeds.add(new Feed(product, mine, layout.destination));
            return report();
        }
        if (factory == null) {
            if (supply(layout.destination) < target) return error(shortage);
        } else if (!placeGroup()) {
            var candidates = sites.factories();
            for (int i = 0; i < count; i++) {
                try {
                    shortage = "no isolated factory site with a deliverable output";
                    if (!placeFactory(candidates)) return incomplete(shortage);
                } catch (PlannerLayout.NoPlan exhausted) {
                    return incomplete(exhausted.getMessage());
                }
            }
        }
        layout.checkTime();
        return report();
    }

    private boolean placeGroup() {
        if (group == null || !group.place()) return false;
        feeds.addAll(group.feeds);
        for (var p : group.factories) machines.add(new Machine(p, target / count, recipe.outputPerSec()));
        return true;
    }

    private String incomplete(String reason) {
        return error("connected " + machines.size() + "/" + count + " factories, " + reason);
    }

    private boolean placeFactory(List<Tile> candidates) {
        int tries = 0;
        // 按满载产量预留共用成品带，避免分摊目标低于实际进料能力时超订。
        var output = new PlannerLanes.Cargo(product, layout.destination, Math.min(recipe.outputPerSec(), beltRate));
        // 单原料产线优先沿首台工厂的出货侧排开。保留同组内的原选址顺序及未对齐的候选。
        if (needs.size() == 1 && !machines.isEmpty()) {
            var first = machines.get(0).plan;
            boolean horizontal = Math.abs(first.x - layout.destination.x) >= Math.abs(first.y - layout.destination.y);
            candidates = candidates.stream().sorted(Comparator.comparing(
                t -> horizontal ? t.x != first.x : t.y != first.y)).toList();
        }
        for (Tile t : candidates) {
            int mark = layout.plans.size(), n = feeds.size();
            BuildPlan p = new BuildPlan(t.x, t.y, 0, factory);
            if (!layout.connect(p, output)) continue;
            double capacity = supply(p);
            if (capacity >= target / count) {
                machines.add(new Machine(p, target / count, capacity));
                return true;
            }
            layout.undo(mark);
            feeds.subList(n, feeds.size()).clear();
            if (++tries >= 16) break;
        }
        return false;
    }

    private double supply(BuildPlan sink) {
        double capacity = factory == null ? Double.POSITIVE_INFINITY : Math.min(recipe.outputPerSec(), beltRate);
        for (var entry : needs.entrySet()) {
            Item item = entry.getKey();
            double needed = entry.getValue() / count, supplied = 0;
            while (supplied < needed) {
                if (feeds.size() >= 24) {
                    shortage = "drill limit while supplying " + item.name;
                    return 0;
                }
                PlannerSites.Mine chosen = null;
                for (var m : sites.ranked(item, sink, needed - supplied)) {
                    BuildPlan p = new BuildPlan(m.tile().x, m.tile().y, 0, m.drill());
                    if (layout.connect(p, new PlannerLanes.Cargo(item, sink, Math.min(m.rate(), beltRate)))) {
                        chosen = m;
                        break;
                    }
                }
                if (chosen == null) {
                    shortage = "no further isolated " + item.name + " supply, connected " + supplied + " of " + needed + "/s";
                    return 0;
                }
                feeds.add(new Feed(item, chosen, sink));
                supplied += Math.min(chosen.rate(), beltRate);
            }
            capacity = Math.min(capacity, supplied * (target / entry.getValue()));
        }
        return capacity;
    }

    private String report() {
        StringJoiner plans = new StringJoiner(",", "[", "]");
        double power = field != null ? 0 : recipe.powerPerSec() * machines.size();
        for (BuildPlan p : layout.plans) {
            plans.add("{\"block\":" + quote(p.block.name) + ",\"x\":" + p.x + ",\"y\":" + p.y + ",\"rotation\":" + p.rotation + "}");
            if (p.block != factory && p.block.consPower != null) power += 60f * p.block.consPower.usage;
        }
        // 与 batch_build 共享最终放置、相邻带、资源倍率和库存语义。永不转发调用者的执行参数。
        boolean merge = layout.lanes.requiresMerge();
        Jval preview = BuildTools.previewPlans(layout.plans, merge).toJval();
        if (!preview.has("missing_cost")) return error(preview.getString("error", "batch validation failed"));
        Jval missing = preview.get("missing_cost");
        if (!preview.getBool("ok", false) && (missing.asObject().size == 0 || preview.get("errors").asArray().size != 1)) {
            return error("batch validation failed");
        }
        boolean stocked = state.rules.infiniteResources || player.bestCore() != null && missing.asObject().size == 0;
        boolean ready = stocked && !player.dead() && player.unit() != null && player.unit().canBuild();
        StringJoiner drills = new StringJoiner(",", "[", "]"), factories = new StringJoiner(",", "[", "]");
        Map<Item, Double> supply = new LinkedHashMap<>();
        for (Feed f : feeds) {
            var m = f.mine;
            supply.merge(f.item, Math.min(m.rate(), beltRate), Double::sum);
            drills.add("{\"block\":" + quote(m.drill().name) + ",\"x\":" + m.tile().x + ",\"y\":" + m.tile().y
                + ",\"item\":" + quote(f.item.name) + ",\"ore_tiles\":" + m.count() + ",\"items_per_sec\":" + m.rate()
                + (field == null ? "" : ",\"lane\":" + layout.lanes.lane(m.tile()))
                + ",\"to_x\":" + f.sink.x + ",\"to_y\":" + f.sink.y + "}");
        }
        if (field != null) {
            for (var link : layout.existingLinks) {
                supply.merge(link.item(), Math.min(link.rate(), beltRate), Double::sum);
            }
        }
        for (Machine m : machines) {
            factories.add("{\"block\":" + quote(m.plan.block.name) + ",\"x\":" + m.plan.x + ",\"y\":" + m.plan.y
                + ",\"target_per_sec\":" + m.target + ",\"estimated_per_sec\":" + m.capacity + "}");
        }
        double estimate = factory == null ? supply.getOrDefault(product, 0.0) : machines.stream().mapToDouble(Machine::capacity).sum();
        Map<Item, Double> full = new LinkedHashMap<>();
        if (field == null) recipe.inputsPerSec().forEach((item, rate) -> full.put(content.item(item), rate * count));
        boolean externalSink = layout.destination.block instanceof GenericCrafter;
        return "{\"ok\":" + ready + ",\"dry_run\":true,\"queued\":0,\"batch_ready\":" + ready
            + ",\"model\":\"steady_state_upper_bound\",\"requires_downstream_check\":" + externalSink
            + ",\"executable\":" + (ready && power == 0 && !externalSink) + ",\"product\":" + quote(product.name)
            + ",\"allow_merge\":" + merge
            + (field == null ? ",\"target_per_sec\":" + target : field.report())
            + ",\"estimated_per_sec\":" + estimate
            + ",\"to_x\":" + layout.destination.x + ",\"to_y\":" + layout.destination.y
            + ",\"belt_per_sec\":" + beltRate + ",\"inputs_per_sec\":" + rates(full)
            + ",\"target_inputs_per_sec\":" + rates(needs) + ",\"supply_per_sec\":" + rates(supply)
            + ",\"drills\":" + drills + ",\"factories\":" + factories + ",\"power_needed_per_sec\":" + power
            + ",\"requires_external_power\":" + (power > 0) + ",\"infinite_resources\":" + state.rules.infiniteResources
            + ",\"core_available\":" + (player.bestCore() != null)
            + ",\"total_cost\":" + Plans.toJson(preview.get("total_cost"))
            + ",\"missing_cost\":" + Plans.toJson(missing)
            + (ready ? "" : ",\"error\":" + quote(stocked ? "no active builder" : "insufficient core resources"))
            + ",\"plans\":" + plans + "}";
    }

    private static String rates(Map<Item, Double> rates) {
        StringJoiner json = new StringJoiner(",", "{", "}");
        rates.forEach((item, rate) -> json.add(quote(item.name) + ":" + rate));
        return json.toString();
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"dry_run\":true,\"queued\":0,\"batch_ready\":false,\"executable\":false,\"plans\":[],\"error\":" + quote(reason) + "}";
    }
}
