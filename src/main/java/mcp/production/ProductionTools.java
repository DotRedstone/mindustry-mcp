package mcp.production;

import mcp.core.Args;
import mcp.core.BaselineGhosts;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mcp.logistics.Logistics;
import mcp.core.DrillOre;
import mcp.mining.OreAudit;

import arc.struct.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.game.Team;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.turrets.Turret;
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
import static mcp.core.JsonText.*;

/**
 * Quantitative engineering & telemetry tools for Mindustry v160.9:
 * - get_recipes: exact runtime block rates, power, and costs from Vars.content
 * - audit_production: live drill/crafter/generator efficiency, bottlenecks, and leak detection
 */
public final class ProductionTools {

    public static void reset() {
        BaselineGhosts.reset();
    }

    // 捕获重开或战役地图自带的历史残骸幽灵，避免误报为本局战损。
    public static void captureBaselineGhosts() {
        BaselineGhosts.captureIfMatchStart();
    }

    public static String getRecipes(JsonValue args) {
        String filter;
        try {
            if (args != null) Args.requireObject(args);
            filter = Args.optString(args, "filter", "");
        } catch (IllegalArgumentException e) {
            return Plans.errorJson(e.getMessage());
        }
        String f = filter.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder("{\"blocks\":[");
        boolean first = true;

        for (Block b : content.blocks()) {
            var part = Logistics.part(b.name);
            boolean interesting = part != null || (b instanceof Drill) || (b instanceof GenericCrafter)
                || (b instanceof PowerGenerator) || (b instanceof Conveyor) || (b instanceof PowerNode);
            // 精确查询也可核价未建模的方块，不把它们算作已有产率模型。
            if (!interesting && !b.name.equals(f)) continue;
            if (f.equals("logistics")) {
                if (part == null) continue;
            } else if (f.equals("crafters")) {
                if (!(b instanceof GenericCrafter)) continue;
            } else if (!f.isEmpty() && !b.name.toLowerCase(Locale.ROOT).contains(f)) continue;
            if (!b.isVisible() && f.isEmpty()) continue;
            // Focus on Serpulo core logistics by default when unfiltered
            if (f.isEmpty() && !isCoreSerpuloBlock(b.name)) continue;

            if (!first) sb.append(",");
            first = false;
            sb.append("{\"name\":").append(quote(b.name))
              .append(",\"size\":").append(b.size)
              .append(",\"cost\":{");
            for (int i = 0; i < b.requirements.length; i++) {
                if (i > 0) sb.append(",");
                sb.append(quote(b.requirements[i].item.name)).append(":").append(b.requirements[i].amount);
            }
            sb.append("}");

            if (part != null) {
                sb.append(",\"routing\":").append(quote(part.rule()))
                    .append(",\"instant_transfer\":").append(b.instantTransfer);
                if (!(b instanceof Conveyor)) sb.append(",\"kind\":\"logistics\"");
                if (b instanceof ItemBridge bridge) sb.append(",\"range_tiles\":").append(bridge.range);
                if (b instanceof MassDriver driver) sb.append(",\"range_tiles\":").append(driver.range / tilesize);
                if (b.consPower != null) sb.append(",\"power_needed_per_sec\":").append(round2(b.consPower.usage * 60f));
            }
            if (b instanceof Drill d) {
                sb.append(",\"kind\":\"drill\",\"tier\":").append(d.tier)
                  .append(",\"per_tile_items_per_sec\":{");
                Item[] sample = {Items.copper, Items.lead, Items.coal, Items.sand, Items.titanium};
                boolean sf = true;
                for (Item it : sample) {
                    if (it.hardness <= d.tier) {
                        if (!sf) sb.append(",");
                        sf = false;
                        float rate = (float)DrillOre.baseRate(d, it);
                        sb.append(quote(it.name)).append(":").append(round2(rate));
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
                            sb.append(quote(is.item.name)).append(":").append(round2(is.amount / sec));
                        }
                    }
                }
                sb.append("},\"outputs_per_sec\":{");
                if (c.outputItem != null) {
                    sb.append(quote(c.outputItem.item.name)).append(":").append(round2(c.outputItem.amount / sec));
                } else if (c.outputItems != null) {
                    for (int i = 0; i < c.outputItems.length; i++) {
                        if (i > 0) sb.append(",");
                        sb.append(quote(c.outputItems[i].item.name)).append(":").append(round2(c.outputItems[i].amount / sec));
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
            } else if (!interesting) {
                sb.append(",\"kind\":\"cost_only\"");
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
        OreAudit patches = new OreAudit();
        boolean fd = true, fc = true, fg = true;
        CoreBuild core = GameGuards.activeCore();
        int drillCount = 0, crafterCount = 0, genCount = 0, freeDerelictUseful = 0;
        int firstDeadEndX = -1, firstDeadEndY = -1, fullDownstreamDrills = 0;
        Map<String, List<int[]>> blockedDrills = new LinkedHashMap<>();

        for (Building b : Groups.build) {
            if (b.team == Team.derelict) {
                if (core != null && state.rules.derelictRepair && b.block.allowDerelictRepair
                    && !state.rules.isBanned(b.block)
                    && (b.block instanceof Drill || b.block instanceof Turret
                        || b.block instanceof PowerNode || b.block instanceof PowerGenerator)
                    && GameGuards.visible(b.tile)) {
                    long dx = (long) b.tileX() - core.tileX();
                    long dy = (long) b.tileY() - core.tileY();
                    if (dx * dx + dy * dy <= 40L * 40L) freeDerelictUseful++;
                }
                continue;
            }
            if (b.team != player.team()) continue;
            BaselineGhosts.clearAt(b.tileX(), b.tileY());

            if (b.block instanceof Conveyor && b.front() == null) {
                Tile end = b.tile.nearby(b.rotation);
                String destination = end == null ? "outside map" : "(" + end.x + "," + end.y + ")";
                if (firstDeadEndX < 0) {
                    firstDeadEndX = b.tileX();
                    firstDeadEndY = b.tileY();
                }
                warnings.add("belt(" + b.tileX() + "," + b.tileY() + ") has no receiver at " + destination);
            }
            if (b instanceof DrillBuild db) {
                drillCount++;
                patches.add(db);
                Drill d = (Drill) db.block;
                String oreName = db.dominantItem != null ? db.dominantItem.name : "none";
                float estRate = db.dominantItem != null ? (float)DrillOre.baseRate(d, db.dominantItem) * db.dominantItems : 0f;
                boolean blocked = db.items != null && db.items.total() >= d.itemCapacity;
                boolean touchingCore = isAdjacentToCore(db);
                if (!fd) drills.append(",");
                fd = false;
                drills.append("{\"block\":").append(quote(d.name))
                      .append(",\"x\":").append(db.tileX()).append(",\"y\":").append(db.tileY())
                      .append(",\"ore\":").append(quote(oreName))
                      .append(",\"ore_tiles\":").append(db.dominantItems)
                      .append(",\"max_tiles\":").append(d.size * d.size)
                      .append(",\"est_items_per_sec\":").append(round2(estRate))
                      .append(",\"efficiency_pct\":").append(Math.round(db.efficiency * 100f))
                      .append(",\"output_blocked\":").append(blocked)
                      .append(",\"touching_core\":").append(touchingCore).append("}");

                if (blocked) {
                    if (hasOutgoingConnection(db)) {
                        fullDownstreamDrills++;
                    } else {
                        warnings.add("drill(" + db.tileX() + "," + db.tileY() + ") " + oreName + " output is FULL/BLOCKED");
                        if (!"none".equals(oreName)) {
                            blockedDrills.computeIfAbsent(oreName, k -> new ArrayList<>())
                                .add(new int[]{db.tileX(), db.tileY()});
                        }
                    }
                }
                if (touchingCore && ("coal".equals(oreName) || "sand".equals(oreName))) {
                    warnings.add("drill(" + db.tileX() + "," + db.tileY() + ") is leaking intermediate ore (" + oreName + ") directly into Core");
                }
            } else if (b instanceof GenericCrafterBuild cb) {
                crafterCount++;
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
                crafters.append("{\"block\":").append(quote(c.name))
                        .append(",\"x\":").append(cb.tileX()).append(",\"y\":").append(cb.tileY())
                        .append(",\"efficiency_pct\":").append(effPct)
                        .append(",\"power_pct\":").append(Math.round(pwrStatus * 100f))
                        .append(",\"missing_inputs\":").append(strArray(missing))
                        .append(",\"output_blocked\":").append(outBlocked).append("}");

                if (effPct < 80) {
                    warnings.add(c.name + "(" + cb.tileX() + "," + cb.tileY() + ") efficiency=" + effPct + "%, power=" + Math.round(pwrStatus * 100f) + "%, missing=" + missing + ", out_blocked=" + outBlocked);
                }
            } else if (b instanceof GeneratorBuild gb) {
                genCount++;
                PowerGenerator g = (PowerGenerator) gb.block;
                int effPct = Math.round(gb.productionEfficiency * 100f);
                float out = g.powerProduction * gb.productionEfficiency * 60f;
                List<String> missing = new ArrayList<>();
                for (Consume c : g.consumers) {
                    if (c.optional) continue;
                    // 已点燃的燃料不再占用库存。停机时 edelta 可为零，只报告当前空罐。
                    if (c instanceof ConsumeItemFilter fuel && fuel.efficiency(gb) <= 0f) missing.add("fuel");
                    if (c instanceof ConsumeLiquid liquid && gb.liquids.get(liquid.liquid) <= 0f) {
                        missing.add(liquid.liquid.name);
                    }
                }
                if (!fg) gens.append(",");
                fg = false;
                gens.append("{\"block\":").append(quote(g.name))
                    .append(",\"x\":").append(gb.tileX()).append(",\"y\":").append(gb.tileY())
                    .append(",\"efficiency_pct\":").append(effPct)
                    .append(",\"enabled\":").append(gb.enabled)
                    .append(",\"missing_inputs\":").append(strArray(missing))
                    .append(",\"power_out_per_sec\":").append(round2(out)).append("}");
                if (effPct < 80) {
                    warnings.add(g.name + "(" + gb.tileX() + "," + gb.tileY() + ") generator efficiency=" + effPct + "%"
                        + (!gb.enabled ? ", disabled" : missing.isEmpty() ? "" : ", missing=" + missing));
                }
            }
        }
        drills.append("]");
        crafters.append("]");
        gens.append("]");

        if (core != null) {
            int ghostCount = 0;
            long sumGhostX = 0, sumGhostY = 0;
            List<int[]> ghostPts = new ArrayList<>();
            var teamPlans = player.team().data().plans;
            if (teamPlans != null) {
                Set<Long> seenGhostTiles = new HashSet<>();
                for (var bp : teamPlans) {
                    if (bp == null || bp.block == null || bp.removed) continue;
                    Tile gt = world.tile(bp.x, bp.y);
                    if (gt == null || !GameGuards.visible(gt) || gt.block() != Blocks.air) continue;
                    long key = ((long) bp.y << 16) | bp.x;
                    if (!seenGhostTiles.add(key) || BaselineGhosts.isBaseline(bp.x, bp.y)) continue;
                    double dx = bp.x - core.tileX(), dy = bp.y - core.tileY();
                    double d2 = dx * dx + dy * dy;
                    if (d2 > 120.0 * 120.0) continue;
                    ghostCount++;
                    sumGhostX += bp.x;
                    sumGhostY += bp.y;
                    ghostPts.add(new int[]{bp.x, bp.y});
                }
            }
            if (ghostCount > 0) {
                int avgGhostX = Math.round((float) sumGhostX / ghostCount);
                int avgGhostY = Math.round((float) sumGhostY / ghostCount);
                double maxGhostDist = 0;
                for (int[] pt : ghostPts) {
                    maxGhostDist = Math.max(maxGhostDist, Math.hypot(pt[0] - avgGhostX, pt[1] - avgGhostY));
                }
                int suggestR = Math.max(40, Math.min(96, (int) Math.ceil(maxGhostDist) + 8));
                warnings.add(0, "BATTLE DAMAGE: " + ghostCount
                    + " destroyed friendly building(s) have rebuild ghosts near (" + avgGhostX + "," + avgGhostY
                    + ") — restore immediately via plan_repairs(x=" + avgGhostX + ",y=" + avgGhostY
                    + ",radius=" + suggestR + ",include_derelict=false,execute=true)");
            }
            int leadStock = core.items.get(Items.lead);
            if (leadStock < 50) {
                warnings.add("CRITICAL: core lead stock is " + leadStock
                    + " (<50) — power, scatter AA, underflow-gates and crafters need lead; belt lead drills to core first (or briefly use set_auto_mine for lead)");
            }
            if (firstDeadEndX >= 0) {
                warnings.add("dead-end belt detected — connect with route_conveyor(from_x=" + firstDeadEndX
                    + ",from_y=" + firstDeadEndY + ",to_x=" + core.tileX() + ",to_y=" + core.tileY()
                    + ",allow_bridges=true,dry_run=true)");
            }
            for (var entry : blockedDrills.entrySet()) {
                List<int[]> pts = entry.getValue();
                int sumX = 0, sumY = 0;
                for (int[] p : pts) {
                    sumX += p[0];
                    sumY += p[1];
                }
                int avgX = Math.round((float) sumX / pts.size());
                int avgY = Math.round((float) sumY / pts.size());
                int[] first = pts.get(0);
                warnings.add(pts.size() + " blocked " + entry.getKey()
                    + " drill(s) — connect via plan_production(product=" + entry.getKey()
                    + ",x=" + avgX + ",y=" + avgY + ",radius=14) or route_conveyor(from_x="
                    + first[0] + ",from_y=" + first[1] + ",to_x=" + core.tileX() + ",to_y=" + core.tileY()
                    + ",allow_bridges=true,dry_run=true)");
            }
            if (fullDownstreamDrills > 0) {
                warnings.add(fullDownstreamDrills + " connected drill(s) paused because downstream (turrets/storage/crafters) is full");
            }
            if (freeDerelictUseful > 0) {
                warnings.add(freeDerelictUseful + " useful Team.derelict ruin(s) (drills/turrets/power) near core can be reclaimed for 0 resources via plan_repairs(x="
                    + core.tileX() + ",y=" + core.tileY() + ",radius=40,include_team=false)");
            }
            if (drillCount == 0) {
                warnings.add("0 friendly drills running — ores never deplete and drills are cheap; call survey_map or find_ores + plan_production (omit target_per_sec) to saturate nearby copper, lead and coal patches immediately");
            }
            if (crafterCount == 0 && state.wave >= 2) {
                warnings.add("0 friendly crafters running — build graphite/silicon/metaglass production via blueprint or plan_factory_array");
            }
            if (genCount == 0 && state.wave >= 2) {
                warnings.add("0 friendly generators running — establish power (e.g. blueprint steam_coal_2) before mid-game waves");
            }
        }
        String orePatches = patches.report(warnings);
        return "{\"drills\":" + drills + ",\"crafters\":" + crafters + ",\"generators\":" + gens
            + ",\"ore_patches\":" + orePatches + ",\"warnings\":" + strArray(warnings) + "}";
    }

    private static boolean hasOutgoingConnection(DrillBuild db) {
        boolean[] connected = {false};
        db.tile.getLinkedTilesAs(db.block, t -> {
            if (connected[0]) return;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || n.build == null || n.build == db || n.team() != player.team()) continue;
                if (n.build instanceof DrillBuild) continue;
                if (n.block() instanceof mindustry.world.blocks.distribution.Conveyor) {
                    if (n.build.rotation != (d + 2) % 4) { connected[0] = true; return; }
                } else if (n.block().acceptsItems || n.block() instanceof mindustry.world.blocks.storage.StorageBlock
                    || n.block() instanceof mindustry.world.blocks.production.GenericCrafter) {
                    connected[0] = true;
                    return;
                }
            }
        });
        return connected[0];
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
}
