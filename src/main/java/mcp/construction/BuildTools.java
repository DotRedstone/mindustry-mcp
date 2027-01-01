package mcp.construction;

import arc.util.serialization.JsonValue;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.type.ItemStack;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;
import static mcp.JsonText.*;

/** 单格、批量建造与拆除共用同一套队列和物流校验。 */
public final class BuildTools {
    private BuildTools() {}

    private static final String invalidPreview = "{\"ok\":false,\"error\":\"dry_run must be a boolean\"}";

    private static String planError(JsonValue plan) {
        if (plan == null || !plan.isObject() || !plan.has("block") || !plan.get("block").isString()) {
            return "expected a plan with a block name";
        }
        if (!BuildConfig.integer(plan.get("x")) || !BuildConfig.integer(plan.get("y"))) {
            return "x and y must be integer coordinates";
        }
        if ((plan.has("rotation") && !BuildConfig.integer(plan.get("rotation")))
            || (plan.has("rot") && !BuildConfig.integer(plan.get("rot")))
            || BuildSafety.rotation(plan) < 0) return "invalid or conflicting rotation";
        return null;
    }

    public static String queueBuild(JsonValue args) {
        String error = planError(args);
        if (error != null) return "{\"ok\":false,\"error\":" + quote(error) + "}";
        if (args.has("dry_run") && !args.get("dry_run").isBoolean()) return invalidPreview;
        String blockName = args.getString("block");
        int x = args.getInt("x");
        int y = args.getInt("y");
        int rot = BuildSafety.rotation(args);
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
        int x = args.getInt("x");
        int y = args.getInt("y");
        boolean valid = Build.validBreak(player.team(), x, y);
        if (!valid) return "{\"ok\":false,\"valid_break\":false}";
        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        if (BuildSafety.reservations(u).containsKey(world.tile(x, y))) {
            return "{\"ok\":false,\"error\":\"tile reserved by queued plan\"}";
        }
        u.addBuild(new BuildPlan(x, y));
        return "{\"ok\":true,\"queued\":true,\"x\":" + x + ",\"y\":" + y + "}";
    }

    public static String batchBuild(JsonValue args) {
        return checkBatch(args, false);
    }

    static boolean activeBuilder() {
        return state.isGame() && !state.gameOver && player != null && !player.dead()
            && player.unit().team == player.team() && player.unit().canBuild();
    }

    // 规划时即使当前单位无法施工，也要返回蓝图、造价与缺料情况。
    public static String previewLayout(JsonValue args) {
        return checkBatch(args, true);
    }

    private static String checkBatch(JsonValue args, boolean layoutOnly) {
        JsonValue plansArr = args == null ? null : args.get("plans");
        if (plansArr == null || !plansArr.isArray()) return "{\"ok\":false,\"error\":\"missing plans array\"}";
        if (args.has("dry_run") && !args.get("dry_run").isBoolean()) return invalidPreview;
        boolean dryRun = layoutOnly || args.getBoolean("dry_run", false);

        Map<String, Integer> totalCost = new LinkedHashMap<>();
        Map<Integer, BuildPlan> candidates = new LinkedHashMap<>();
        List<BuildPlan> validPlans = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (!dryRun && plansArr.size == 0) errors.add("expected at least one plan");
        if (args.has("bridge_to") || args.has("config_item")) {
            errors.add("bridge_to and config_item belong inside individual plans");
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
            int rot = BuildSafety.rotation(p);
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

        BuildConfig config = new BuildConfig(candidates.values());
        for (var entry : candidates.entrySet()) {
            BuildPlan plan = entry.getValue();
            String error = config.linkError(plan);
            if (error != null) {
                errors.add("plan[" + entry.getKey() + "]: " + error);
                continue;
            }
            for (ItemStack req : plan.block.requirements) {
                totalCost.merge(req.item.name, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
            }
            validPlans.add(plan);
        }

        errors.addAll(BuildSafety.check(validPlans, args.getBoolean("allow_merge", false)));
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
        return "{\"ok\":" + errors.isEmpty() + ",\"dry_run\":" + dryRun
            + (unavailable ? ",\"error\":\"bot unit cannot build\"" : "")
            + ",\"valid_count\":" + validPlans.size() + ",\"queued\":" + (errors.isEmpty() ? after - before : 0)
            + ",\"unit_id\":" + (u == null ? "null" : u.id)
            + ",\"queue_before\":" + before + ",\"queue_after\":" + after
            + ",\"total_cost\":" + mapToJson(totalCost)
            + ",\"missing_cost\":" + mapToJson(missingCost)
            + ",\"errors\":" + strArray(errors) + "}";
    }

    private static String mapToJson(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean f = true;
        for (var e : map.entrySet()) {
            if (!f) sb.append(",");
            f = false;
            sb.append(quote(e.getKey())).append(":").append(e.getValue());
        }
        return sb.append("}").toString();
    }
}
