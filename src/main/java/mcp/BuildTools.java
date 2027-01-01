package mcp;

import arc.math.geom.Point2;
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
final class BuildTools {
    static String queueBuild(JsonValue args) {
        String blockName = args.getString("block");
        int x = args.getInt("x");
        int y = args.getInt("y");
        int rot = BuildSafety.rotation(args);
        if (rot < 0) return "{\"ok\":false,\"error\":\"invalid or conflicting rotation\"}";
        boolean dryRun = args.getBoolean("dry_run", false);

        Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(blockName));
        if (block == null) return "{\"ok\":false,\"error\":" + quote("unknown block: " + blockName) + "}";

        boolean valid = Build.validPlace(block, player.team(), x, y, rot);
        if (valid) {
            BuildPlan plan = new BuildPlan(x, y, rot, block);
            var errors = BuildSafety.check(List.of(plan), args.getBoolean("allow_merge", false));
            if (!errors.isEmpty()) return "{\"ok\":false,\"queued\":false,\"error\":" + quote(errors.get(0)) + "}";
        }
        if (dryRun || !valid) {
            return "{\"ok\":" + valid + ",\"dry_run\":" + dryRun + ",\"valid_place\":" + valid + ",\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + "}";
        }
        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        u.addBuild(new BuildPlan(x, y, rot, block));
        return "{\"ok\":true,\"queued\":true,\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + ",\"plans_queued\":" + u.plans.size + "}";
    }

    static String queueDeconstruct(JsonValue args) {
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

    static String batchBuild(JsonValue args) {
        JsonValue plansArr = args.get("plans");
        boolean dryRun = args.getBoolean("dry_run", false);
        if (plansArr == null || !plansArr.isArray()) return "{\"ok\":false,\"error\":\"missing plans array\"}";

        Map<String, Integer> totalCost = new LinkedHashMap<>();
        List<BuildPlan> validPlans = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        int idx = 0;
        for (JsonValue p : plansArr) {
            String bname = p.getString("block", "");
            int x = p.getInt("x");
            int y = p.getInt("y");
            int rot = BuildSafety.rotation(p);
            if (rot < 0) {
                errors.add("plan[" + idx++ + "]: invalid or conflicting rotation");
                continue;
            }
            Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(bname));
            if (block == null) {
                errors.add("plan[" + idx + "]: unknown block " + bname);
                idx++;
                continue;
            }
            if (!Build.validPlace(block, player.team(), x, y, rot)) {
                errors.add("plan[" + idx + "]: invalid place " + bname + " at (" + x + "," + y + ")");
                idx++;
                continue;
            }
            Object config = null;
            if (p.has("bridge_to")) {
                JsonValue bt = p.get("bridge_to");
                if (bt != null && bt.isArray() && bt.size >= 2) {
                    int tx = bt.getInt(0);
                    int ty = bt.getInt(1);
                    config = new Point2(tx - x, ty - y);
                }
            } else if (p.has("config_item")) {
                String itemName = p.getString("config_item", "");
                if (!itemName.isBlank()) {
                    config = content.items().find(i -> i.name.equalsIgnoreCase(itemName.trim()));
                }
            }
            for (ItemStack req : block.requirements) {
                totalCost.merge(req.item.name, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
            }
            validPlans.add(config != null ? new BuildPlan(x, y, rot, block, config) : new BuildPlan(x, y, rot, block));
            idx++;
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
        boolean allValid = errors.isEmpty();
        int queued = 0;
        if (!dryRun && allValid) {
            Unit u = player.unit();
            if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
            for (BuildPlan bp : validPlans) {
                u.addBuild(bp);
                queued++;
            }
        }

        return "{\"ok\":" + allValid + ",\"dry_run\":" + dryRun
            + ",\"valid_count\":" + validPlans.size() + ",\"queued\":" + queued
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
