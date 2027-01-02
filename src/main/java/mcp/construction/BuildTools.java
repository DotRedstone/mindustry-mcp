package mcp.construction;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.type.ItemStack;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;
import static mcp.core.JsonText.*;

/** 单格、批量建造与拆除共用同一套队列和物流校验。 */
public final class BuildTools {
    private BuildTools() {}

    private static final String invalidPreview = "{\"ok\":false,\"error\":\"dry_run must be a boolean\"}";

    /** [BatchResult] 批量校验与入队的强类型结果，避免内部调用反复解析 JSON。 */
    public record BatchResult(
        boolean ok, boolean dryRun, int validCount, int queued,
        Integer unitId, int queueBefore, int queueAfter,
        Map<String, Integer> totalCost, Map<String, Integer> missingCost,
        List<String> errors, String error
    ) {
        public Jval toJval() {
            Jval out = Jval.newObject().put("ok", ok).put("dry_run", dryRun);
            if (error != null) out.put("error", error);
            out.put("valid_count", validCount).put("queued", queued);
            if (unitId == null) out.put("unit_id", Jval.NULL);
            else out.put("unit_id", unitId.intValue());
            out.put("queue_before", queueBefore).put("queue_after", queueAfter);
            Jval total = Jval.newObject();
            totalCost.forEach(total::put);
            Jval missing = Jval.newObject();
            missingCost.forEach(missing::put);
            Jval errArr = Jval.newArray();
            errors.forEach(errArr::add);
            return out.put("total_cost", total).put("missing_cost", missing).put("errors", errArr);
        }

        public String toJson() {
            return Plans.toJson(toJval());
        }
    }

    private static String planError(JsonValue plan) {
        if (plan == null || !plan.isObject() || !plan.has("block") || !plan.get("block").isString()) {
            return "expected a plan with a block name";
        }
        if (!Args.isInt(plan.get("x")) || !Args.isInt(plan.get("y"))) {
            return "x and y must be integer coordinates";
        }
        if ((plan.has("rotation") && !Args.isInt(plan.get("rotation")))
            || (plan.has("rot") && !Args.isInt(plan.get("rot")))
            || Plans.rotation(plan) < 0) return "invalid or conflicting rotation";
        return null;
    }

    public static String queueBuild(JsonValue args) {
        String error = planError(args);
        if (error != null) return "{\"ok\":false,\"error\":" + quote(error) + "}";
        if (args.has("dry_run") && !args.get("dry_run").isBoolean()) return invalidPreview;
        String blockName = args.getString("block");
        int x = args.getInt("x");
        int y = args.getInt("y");
        int rot = Plans.rotation(args);
        boolean dryRun = args.getBoolean("dry_run", false);

        Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(blockName));
        if (block == null) return "{\"ok\":false,\"error\":" + quote("unknown block: " + blockName) + "}";

        boolean valid = Build.validPlace(block, player.team(), x, y, rot);
        BuildPlan plan = new BuildPlan(x, y, rot, block);
        if (valid) {
            error = BuildConfig.apply(plan, args);
            if (error == null) error = new BuildConfig(List.of(plan)).linkError(plan);
            if (error != null) return "{\"ok\":false,\"queued\":false,\"error\":" + quote(error) + "}";
            var errors = BuildSafety.check(List.of(plan), args.getBoolean("allow_merge", false));
            if (!errors.isEmpty()) return "{\"ok\":false,\"queued\":false,\"error\":" + quote(errors.get(0)) + "}";
        }
        Unit u = player.unit();
        if (valid && (u == null || !u.canBuild())) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        if (dryRun || !valid) {
            return "{\"ok\":" + valid + ",\"dry_run\":" + dryRun + ",\"valid_place\":" + valid + ",\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + "}";
        }
        u.addBuild(plan);
        return "{\"ok\":true,\"queued\":true,\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + ",\"plans_queued\":" + u.plans.size + "}";
    }

    public static String queueDeconstruct(JsonValue args) {
        if (!GameGuards.inGame()) return Plans.errorJson("not in game");
        int x, y;
        try {
            x = Args.reqInt(args, "x");
            y = Args.reqInt(args, "y");
        } catch (IllegalArgumentException e) {
            return Plans.errorJson(e.getMessage());
        }
        if (world.tile(x, y) == null) return Plans.errorJson("coordinates out of bounds");
        boolean valid = Build.validBreak(player.team(), x, y);
        if (!valid) return "{\"ok\":false,\"valid_break\":false}";
        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        if (Plans.reservations(u).containsKey(world.tile(x, y))) {
            return "{\"ok\":false,\"error\":\"tile reserved by queued plan\"}";
        }
        u.addBuild(new BuildPlan(x, y));
        return "{\"ok\":true,\"queued\":true,\"x\":" + x + ",\"y\":" + y + "}";
    }

    public static String batchBuild(JsonValue args) {
        return checkBatch(args, false);
    }

    static boolean activeBuilder() {
        return GameGuards.activeBuilder();
    }

    // 规划时即使当前单位无法施工，也要返回蓝图、造价与缺料情况。
    public static String previewLayout(JsonValue args) {
        return checkBatch(args, true);
    }

    public static BatchResult previewPlans(List<BuildPlan> plans, boolean allowMerge) {
        return evaluatePlans(plans, allowMerge, true, true);
    }

    public static BatchResult submitPlans(List<BuildPlan> plans, boolean allowMerge, boolean preview) {
        return evaluatePlans(plans, allowMerge, preview, false);
    }

    private static BatchResult evaluatePlans(List<BuildPlan> plans, boolean allowMerge, boolean dryRun, boolean layoutOnly) {
        Map<Integer, BuildPlan> candidates = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (plans == null) {
            errors.add("missing plans array");
            return validateCandidates(candidates, errors, dryRun, layoutOnly, allowMerge);
        }
        if (!dryRun && plans.isEmpty()) errors.add("expected at least one plan");
        int idx = 0;
        for (BuildPlan raw : plans) {
            int index = idx++;
            String prefix = "plan[" + index + "]: ";
            if (raw == null || raw.block == null || world.tile(raw.x, raw.y) == null) {
                errors.add(prefix + "invalid place");
                continue;
            }
            if (!Build.validPlace(raw.block, player.team(), raw.x, raw.y, raw.rotation)) {
                errors.add(prefix + "invalid place " + raw.block.name + " at (" + raw.x + "," + raw.y + ")");
                continue;
            }
            BuildPlan plan = new BuildPlan(raw.x, raw.y, raw.rotation, raw.block);
            plan.config = raw.config;
            candidates.put(index, plan);
        }
        return validateCandidates(candidates, errors, dryRun, layoutOnly, allowMerge);
    }

    private static String checkBatch(JsonValue args, boolean layoutOnly) {
        JsonValue plansArr = args == null ? null : args.get("plans");
        if (plansArr == null || !plansArr.isArray()) return "{\"ok\":false,\"error\":\"missing plans array\"}";
        if (args.has("dry_run") && !args.get("dry_run").isBoolean()) return invalidPreview;
        boolean dryRun = layoutOnly || args.getBoolean("dry_run", false);

        Map<Integer, BuildPlan> candidates = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (!dryRun && plansArr.size == 0) errors.add("expected at least one plan");
        if (args.has("bridge_to") || args.has("config_item") || args.has("config_unit") || args.has("config_logic")) {
            errors.add("bridge_to, config_item, config_unit and config_logic belong inside individual plans");
        }

        int idx = 0;
        for (JsonValue p : plansArr) {
            int index = idx++;
            String prefix = "plan[" + index + "]: ";
            String error = planError(p);
            if (p.has("dry_run")) error = "dry_run belongs at the top level";
            if (error != null) {
                errors.add(prefix + error);
                continue;
            }
            String bname = p.getString("block");
            int x = p.getInt("x");
            int y = p.getInt("y");
            int rot = Plans.rotation(p);
            Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(bname));
            if (block == null) {
                errors.add(prefix + "unknown block " + bname);
                continue;
            }
            if (!Build.validPlace(block, player.team(), x, y, rot)) {
                errors.add(prefix + "invalid place " + bname + " at (" + x + "," + y + ")");
                continue;
            }
            BuildPlan plan = new BuildPlan(x, y, rot, block);
            error = BuildConfig.apply(plan, p);
            if (error != null) errors.add(prefix + error);
            else candidates.put(index, plan);
        }
        return validateCandidates(candidates, errors, dryRun, layoutOnly, args.getBoolean("allow_merge", false)).toJson();
    }

    private static BatchResult validateCandidates(
        Map<Integer, BuildPlan> candidates, List<String> errors,
        boolean dryRun, boolean layoutOnly, boolean allowMerge
    ) {
        Map<String, Integer> totalCost = new LinkedHashMap<>();
        List<BuildPlan> validPlans = new ArrayList<>();
        BuildConfig config = new BuildConfig(candidates.values());
        for (var entry : candidates.entrySet()) {
            BuildPlan plan = entry.getValue();
            String error = config.linkError(plan);
            if (error != null) {
                errors.add("plan[" + entry.getKey() + "]: " + error);
                continue;
            }
            if (!Plans.isFreeDerelictRepair(plan)) {
                for (ItemStack req : plan.block.requirements) {
                    totalCost.merge(req.item.name, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
                }
            }
            validPlans.add(plan);
        }

        errors.addAll(BuildSafety.check(validPlans, allowMerge));
        Map<String, Integer> missingCost = new LinkedHashMap<>();
        CoreBuild core = player.bestCore();
        if (core != null && !state.rules.infiniteResources) {
            for (var e : totalCost.entrySet()) {
                Item it = content.items().find(i -> i.name.equals(e.getKey()));
                int have = it != null ? core.items.get(it) : 0;
                if (have < e.getValue()) {
                    missingCost.put(e.getKey(), e.getValue() - have);
                }
            }
        }

        if (!missingCost.isEmpty()) errors.add("insufficient core resources");
        Unit u = player.unit();
        boolean unavailable = !layoutOnly && !activeBuilder();
        if (unavailable) errors.add("bot unit cannot build");
        int before = u == null ? 0 : u.plans.size;
        if (!dryRun && errors.isEmpty()) {
            // 原版 addBuild 无返回值，且同坐标会替换旧单。跟踪任务只认按顺序追加的原对象。
            for (BuildPlan plan : validPlans) u.addBuild(plan);
            boolean appended = u.plans.size == before + validPlans.size();
            for (int i = 0; appended && i < validPlans.size(); i++) {
                appended = u.plans.get(before + i) == validPlans.get(i);
            }
            if (!appended) {
                for (BuildPlan plan : validPlans) u.plans.remove(plan, true);
                errors.add("builder did not append the complete batch");
            }
        }
        int after = u == null ? 0 : u.plans.size;
        return new BatchResult(
            errors.isEmpty(), dryRun, validPlans.size(), errors.isEmpty() ? after - before : 0,
            u == null ? null : u.id, before, after, totalCost, missingCost, errors,
            unavailable ? "bot unit cannot build" : null
        );
    }
}
