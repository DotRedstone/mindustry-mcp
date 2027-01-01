package mcp;

import arc.struct.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.entities.units.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.power.PowerGenerator.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.production.Drill.*;
import mindustry.world.blocks.production.GenericCrafter.*;
import mindustry.world.blocks.storage.CoreBlock.*;
import mindustry.world.consumers.*;

import java.util.*;

import static mindustry.Vars.*;

/**
 * Quantitative engineering & telemetry tools for Mindustry v160.9:
 * - get_recipes: exact runtime block rates, power, and costs from Vars.content
 * - audit_production: live drill/crafter/generator efficiency, bottlenecks, and leak detection
 * - batch_build: atomic multi-block dry_run validation, overlap check, and cost audit
 * - pack_drills: greedy max-coverage ore packing solver with throughput estimation
 */
public final class ProductionTools {

    public static String getRecipes(JsonValue args) {
        String filter = args != null ? args.getString("filter", "") : "";
        String f = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder("{\"blocks\":[");
        boolean first = true;

        for (Block b : content.blocks()) {
            boolean interesting = (b instanceof Drill) || (b instanceof GenericCrafter)
                || (b instanceof PowerGenerator) || (b instanceof Conveyor) || (b instanceof PowerNode);
            if (!interesting) continue;
            if (!f.isEmpty() && !b.name.toLowerCase(Locale.ROOT).contains(f)) continue;
            if (!b.isVisible() && f.isEmpty()) continue;
            // Focus on Serpulo core logistics by default when unfiltered
            if (f.isEmpty() && !isCoreSerpuloBlock(b.name)) continue;

            if (!first) sb.append(",");
            first = false;
            sb.append("{\"name\":").append(q(b.name))
              .append(",\"size\":").append(b.size)
              .append(",\"cost\":{");
            for (int i = 0; i < b.requirements.length; i++) {
                if (i > 0) sb.append(",");
                sb.append(q(b.requirements[i].item.name)).append(":").append(b.requirements[i].amount);
            }
            sb.append("}");

            if (b instanceof Drill d) {
                sb.append(",\"kind\":\"drill\",\"tier\":").append(d.tier)
                  .append(",\"per_tile_items_per_sec\":{");
                Item[] sample = {Items.copper, Items.lead, Items.coal, Items.sand, Items.titanium};
                boolean sf = true;
                for (Item it : sample) {
                    if (it.hardness <= d.tier) {
                        if (!sf) sb.append(",");
                        sf = false;
                        float rate = 60f / d.getDrillTime(it);
                        sb.append(q(it.name)).append(":").append(round2(rate));
                    }
                }
                sb.append("}");
            } else if (b instanceof GenericCrafter c) {
                float sec = c.craftTime / 60f;
                sb.append(",\"kind\":\"crafter\",\"craft_sec\":").append(round2(sec));
                sb.append(",\"inputs_per_sec\":{");
                boolean inf = true;
                for (Consume cons : c.consumers) {
                    if (cons instanceof ConsumeItems ci) {
                        for (ItemStack is : ci.items) {
                            if (!inf) sb.append(",");
                            inf = false;
                            sb.append(q(is.item.name)).append(":").append(round2(is.amount / sec));
                        }
                    }
                }
                sb.append("},\"outputs_per_sec\":{");
                if (c.outputItem != null) {
                    sb.append(q(c.outputItem.item.name)).append(":").append(round2(c.outputItem.amount / sec));
                } else if (c.outputItems != null) {
                    for (int i = 0; i < c.outputItems.length; i++) {
                        if (i > 0) sb.append(",");
                        sb.append(q(c.outputItems[i].item.name)).append(":").append(round2(c.outputItems[i].amount / sec));
                    }
                }
                sb.append("}");
                if (c.consPower != null) {
                    sb.append(",\"power_needed_per_sec\":").append(round2(c.consPower.usage * 60f));
                }
            } else if (b instanceof PowerGenerator g) {
                sb.append(",\"kind\":\"generator\",\"power_produced_per_sec\":").append(round2(g.powerProduction * 60f));
                if (g instanceof ConsumeGenerator cg) {
                    sb.append(",\"item_duration_sec\":").append(round2(cg.itemDuration / 60f));
                }
            } else if (b instanceof Conveyor cv) {
                sb.append(",\"kind\":\"conveyor\",\"items_per_sec\":").append(round2(cv.displayedSpeed));
            } else if (b instanceof PowerNode pn) {
                sb.append(",\"kind\":\"power_node\",\"range_tiles\":").append(round2(pn.laserRange))
                  .append(",\"max_nodes\":").append(pn.maxNodes);
            }
            sb.append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String auditProduction(JsonValue args) {
        StringBuilder drills = new StringBuilder("[");
        StringBuilder crafters = new StringBuilder("[");
        StringBuilder gens = new StringBuilder("[");
        List<String> warnings = new ArrayList<>();
        boolean fd = true, fc = true, fg = true;

        for (Building b : Groups.build) {
            if (b.team != player.team()) continue;

            if (b instanceof DrillBuild db) {
                Drill d = (Drill) db.block;
                String oreName = db.dominantItem != null ? db.dominantItem.name : "none";
                float estRate = db.dominantItem != null ? (60f / d.getDrillTime(db.dominantItem)) * db.dominantItems : 0f;
                boolean blocked = db.items != null && db.items.total() >= d.itemCapacity;
                boolean touchingCore = isAdjacentToCore(db);
                if (!fd) drills.append(",");
                fd = false;
                drills.append("{\"block\":").append(q(d.name))
                      .append(",\"x\":").append(db.tileX()).append(",\"y\":").append(db.tileY())
                      .append(",\"ore\":").append(q(oreName))
                      .append(",\"ore_tiles\":").append(db.dominantItems)
                      .append(",\"max_tiles\":").append(d.size * d.size)
                      .append(",\"est_items_per_sec\":").append(round2(estRate))
                      .append(",\"efficiency_pct\":").append(Math.round(db.efficiency * 100f))
                      .append(",\"output_blocked\":").append(blocked)
                      .append(",\"touching_core\":").append(touchingCore).append("}");

                if (blocked) {
                    warnings.add("drill(" + db.tileX() + "," + db.tileY() + ") " + oreName + " output is FULL/BLOCKED");
                }
                if (touchingCore && ("coal".equals(oreName) || "sand".equals(oreName))) {
                    warnings.add("drill(" + db.tileX() + "," + db.tileY() + ") is leaking intermediate ore (" + oreName + ") directly into Core");
                }
            } else if (b instanceof GenericCrafterBuild cb) {
                GenericCrafter c = (GenericCrafter) cb.block;
                List<String> missing = new ArrayList<>();
                for (Consume cons : c.consumers) {
                    if (cons instanceof ConsumeItems ci && cb.items != null) {
                        for (ItemStack is : ci.items) {
                            if (cb.items.get(is.item) < is.amount) missing.add(is.item.name);
                        }
                    }
                }
                boolean outBlocked = c.outputItem != null && cb.items != null && cb.items.get(c.outputItem.item) >= c.itemCapacity;
                float pwrStatus = cb.power != null ? cb.power.status : 1f;
                int effPct = Math.round(cb.efficiency * 100f);

                if (!fc) crafters.append(",");
                fc = false;
                crafters.append("{\"block\":").append(q(c.name))
                        .append(",\"x\":").append(cb.tileX()).append(",\"y\":").append(cb.tileY())
                        .append(",\"efficiency_pct\":").append(effPct)
                        .append(",\"power_pct\":").append(Math.round(pwrStatus * 100f))
                        .append(",\"missing_inputs\":").append(strArray(missing))
                        .append(",\"output_blocked\":").append(outBlocked).append("}");

                if (effPct < 80) {
                    warnings.add(c.name + "(" + cb.tileX() + "," + cb.tileY() + ") efficiency=" + effPct + "%, power=" + Math.round(pwrStatus * 100f) + "%, missing=" + missing + ", out_blocked=" + outBlocked);
                }
            } else if (b instanceof GeneratorBuild gb) {
                PowerGenerator g = (PowerGenerator) gb.block;
                int effPct = Math.round(gb.productionEfficiency * 100f);
                float out = g.powerProduction * gb.productionEfficiency * 60f;
                if (!fg) gens.append(",");
                fg = false;
                gens.append("{\"block\":").append(q(g.name))
                    .append(",\"x\":").append(gb.tileX()).append(",\"y\":").append(gb.tileY())
                    .append(",\"efficiency_pct\":").append(effPct)
                    .append(",\"power_out_per_sec\":").append(round2(out)).append("}");
                if (effPct < 80) {
                    warnings.add(g.name + "(" + gb.tileX() + "," + gb.tileY() + ") generator efficiency=" + effPct + "% (likely starving for fuel)");
                }
            }
        }
        drills.append("]");
        crafters.append("]");
        gens.append("]");

        return "{\"drills\":" + drills + ",\"crafters\":" + crafters + ",\"generators\":" + gens + ",\"warnings\":" + strArray(warnings) + "}";
    }

    public static String batchBuild(JsonValue args) {
        JsonValue plansArr = args.get("plans");
        boolean dryRun = args.getBoolean("dry_run", false);
        if (plansArr == null || !plansArr.isArray()) return "{\"ok\":false,\"error\":\"missing plans array\"}";

        Map<String, Integer> totalCost = new LinkedHashMap<>();
        Set<Long> occupiedInBatch = new HashSet<>();
        List<BuildPlan> validPlans = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        int idx = 0;
        for (JsonValue p : plansArr) {
            String bname = p.getString("block", "");
            int x = p.getInt("x");
            int y = p.getInt("y");
            int rot = p.getInt("rotation", 0);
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
            // Check overlap against earlier plans in the same batch
            int offset = -(block.size - 1) / 2;
            boolean overlap = false;
            for (int dx = 0; dx < block.size; dx++) {
                for (int dy = 0; dy < block.size; dy++) {
                    long key = (((long) (x + offset + dx)) << 32) | ((y + offset + dy) & 0xFFFFFFFFL);
                    if (occupiedInBatch.contains(key)) overlap = true;
                }
            }
            if (overlap) {
                errors.add("plan[" + idx + "]: overlaps another plan in batch at (" + x + "," + y + ")");
                idx++;
                continue;
            }
            for (int dx = 0; dx < block.size; dx++) {
                for (int dy = 0; dy < block.size; dy++) {
                    long key = (((long) (x + offset + dx)) << 32) | ((y + offset + dy) & 0xFFFFFFFFL);
                    occupiedInBatch.add(key);
                }
            }
            for (ItemStack req : block.requirements) {
                totalCost.merge(req.item.name, req.amount, Integer::sum);
            }
            validPlans.add(new BuildPlan(x, y, rot, block));
            idx++;
        }

        // Check resource sufficiency against Core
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

    public static String packDrills(JsonValue args) {
        String itemName = args.getString("item", "copper");
        String drillName = args.getString("drill", "mechanical-drill");
        int maxDrills = args.getInt("max_drills", 6);
        boolean avoidCore = args.getBoolean("avoid_core", "coal".equalsIgnoreCase(itemName) || "sand".equalsIgnoreCase(itemName));
        boolean autoBuild = args.getBoolean("auto_build", false);

        Item target = content.items().find(i -> i.name.equalsIgnoreCase(itemName));
        Block b = content.blocks().find(bl -> bl.name.equalsIgnoreCase(drillName));
        if (target == null || !(b instanceof Drill drill)) {
            return "{\"ok\":false,\"error\":\"invalid item or drill block\"}";
        }

        CoreBuild core = player.bestCore();
        int cx = args.has("x") ? args.getInt("x") : (core != null ? core.tileX() : world.width() / 2);
        int cy = args.has("y") ? args.getInt("y") : (core != null ? core.tileY() : world.height() / 2);
        int radius = Math.min(args.getInt("radius", 18), 35);

        int offset = -(drill.size - 1) / 2;
        int minX = Math.max(0, cx - radius), maxX = Math.min(world.width() - 1, cx + radius);
        int minY = Math.max(0, cy - radius), maxY = Math.min(world.height() - 1, cy + radius);

        // Score all candidate placements by (oreTiles desc, distToCore asc)
        List<int[]> candidates = new ArrayList<>(); // [x, y, oreTiles, dist2]
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                if (!Build.validPlace(drill, player.team(), x, y, 0)) continue;
                int oreCnt = 0;
                boolean touchesCore = false;
                for (int dx = 0; dx < drill.size; dx++) {
                    for (int dy = 0; dy < drill.size; dy++) {
                        Tile t = world.tile(x + offset + dx, y + offset + dy);
                        if (t != null && t.drop() == target) oreCnt++;
                        if (avoidCore && tileAdjacentToCore(x + offset + dx, y + offset + dy)) touchesCore = true;
                    }
                }
                if (oreCnt >= 2 && !touchesCore) {
                    int dist2 = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                    candidates.add(new int[]{x, y, oreCnt, dist2});
                }
            }
        }
        candidates.sort((a, c) -> a[2] != c[2] ? Integer.compare(c[2], a[2]) : Integer.compare(a[3], c[3]));

        Set<Long> used = new HashSet<>();
        List<int[]> chosen = new ArrayList<>();
        float ratePerTile = 60f / drill.getDrillTime(target);
        float totalRate = 0f;

        for (int[] cand : candidates) {
            if (chosen.size() >= maxDrills) break;
            int x = cand[0], y = cand[1];
            boolean overlap = false;
            for (int dx = 0; dx < drill.size; dx++) {
                for (int dy = 0; dy < drill.size; dy++) {
                    long key = (((long) (x + offset + dx)) << 32) | ((y + offset + dy) & 0xFFFFFFFFL);
                    if (used.contains(key)) overlap = true;
                }
            }
            if (overlap) continue;
            for (int dx = 0; dx < drill.size; dx++) {
                for (int dy = 0; dy < drill.size; dy++) {
                    long key = (((long) (x + offset + dx)) << 32) | ((y + offset + dy) & 0xFFFFFFFFL);
                    used.add(key);
                }
            }
            chosen.add(cand);
            totalRate += cand[2] * ratePerTile;
            if (autoBuild && player.unit() != null && player.unit().canBuild()) {
                player.unit().addBuild(new BuildPlan(x, y, 0, drill));
            }
        }

        StringBuilder sb = new StringBuilder("{\"ok\":true,\"item\":").append(q(target.name))
            .append(",\"drill\":").append(q(drill.name))
            .append(",\"count\":").append(chosen.size())
            .append(",\"total_est_items_per_sec\":").append(round2(totalRate))
            .append(",\"auto_built\":").append(autoBuild)
            .append(",\"placements\":[");
        for (int i = 0; i < chosen.size(); i++) {
            int[] c = chosen.get(i);
            if (i > 0) sb.append(",");
            sb.append("{\"x\":").append(c[0]).append(",\"y\":").append(c[1])
              .append(",\"ore_tiles\":").append(c[2])
              .append(",\"est_items_per_sec\":").append(round2(c[2] * ratePerTile)).append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static boolean isAdjacentToCore(Building b) {
        int s = b.block.size;
        int off = -(s - 1) / 2;
        for (int dx = 0; dx < s; dx++) {
            for (int dy = 0; dy < s; dy++) {
                if (tileAdjacentToCore(b.tileX() + off + dx, b.tileY() + off + dy)) return true;
            }
        }
        return false;
    }

    private static boolean tileAdjacentToCore(int tx, int ty) {
        int[] dxs = {1, -1, 0, 0}, dys = {0, 0, 1, -1};
        for (int d = 0; d < 4; d++) {
            Tile nt = world.tile(tx + dxs[d], ty + dys[d]);
            if (nt != null && nt.build instanceof CoreBuild) return true;
        }
        return false;
    }

    private static boolean isCoreSerpuloBlock(String n) {
        return n.equals("mechanical-drill") || n.equals("pneumatic-drill") || n.equals("laser-drill")
            || n.equals("conveyor") || n.equals("titanium-conveyor")
            || n.equals("graphite-press") || n.equals("silicon-smelter") || n.equals("kiln")
            || n.equals("combustion-generator") || n.equals("steam-generator") || n.equals("power-node");
    }

    private static float round2(float v) { return Math.round(v * 100f) / 100f; }
    private static String q(String s) { return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")) + "\""; }
    private static String strArray(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(q(list.get(i)));
        }
        return sb.append("]").toString();
    }
    private static String mapToJson(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean f = true;
        for (var e : map.entrySet()) {
            if (!f) sb.append(",");
            f = false;
            sb.append(q(e.getKey())).append(":").append(e.getValue());
        }
        return sb.append("}").toString();
    }
}
