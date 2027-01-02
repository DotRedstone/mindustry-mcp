package mcp.defense;

import arc.util.serialization.Jval;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 铅弹分裂炮。先缩短截线空白，再保护内侧目标，直送首装物品。 */
final class AirBattery {
    private final ItemTurret gun = (ItemTurret)Blocks.scatter;
    private final AirLine line;
    private final CoreBuild core;
    private final int amount;
    private final double range;
    private final Map<Item, Long> cost = new LinkedHashMap<>();
    private final Set<Tile> reserved = Plans.reservations(player.unit()).keySet();
    private final Set<Tile> path = new HashSet<>(), occupied = new HashSet<>();

    AirBattery(AirLine line, CoreBuild core) {
        this.line = line;
        this.core = core;
        var bullet = gun.ammoTypes.get(Items.lead);
        amount = Math.min(8, (int)(gun.maxAmmo / bullet.ammoMultiplier));
        range = (gun.range + bullet.rangeChange) / tilesize;
        if (!state.rules.infiniteResources) {
            for (var req : gun.requirements) {
                cost.merge(req.item, (long)Math.round(req.amount * state.rules.buildCostMultiplier), Long::sum);
            }
        }
        cost.merge(Items.lead, (long)amount, Long::sum);
    }

    private boolean affordable(int n) {
        for (var entry : cost.entrySet()) if (entry.getValue() * n > core.items.get(entry.getKey())) return false;
        return true;
    }

    private boolean safe(Tile t) {
        if (t == null || t.block() != Blocks.air || t.floor().isLiquid || !t.floor().hasSurface()
            || !GameGuards.insideLimits(t) || reserved.contains(t) || occupied.contains(t) || path.contains(t)) return false;
        for (var spawn : spawner.getSpawns()) if (t.within(spawn, state.rules.dropZoneRadius + tilesize)) return false;
        for (int d = 0; d < 4; d++) {
            Tile n = t.nearby(d);
            if (n != null && (path.contains(n) || reserved.contains(n) || n.block().outputsItems())) return false;
        }
        return true;
    }

    private boolean valid(Tile anchor) {
        for (int i = 0; i < gun.size; i++) {
            for (int j = 0; j < gun.size; j++) {
                if (!safe(world.tile(anchor.x + gun.sizeOffset + i, anchor.y + gun.sizeOffset + j))) return false;
            }
        }
        return Build.validPlace(gun, player.team(), anchor.x, anchor.y, 0);
    }

    private record Site(Tile tile, double x, double y, AirLine.Span span, BitSet inner) {}

    // v160.9 铅弹 scatter 最小射程为零。只保留能覆盖截线或至少一个目标的候选。
    private List<Site> sites() {
        var sites = new ArrayList<Site>();
        for (Tile t : world.tiles) {
            if (t.block() != Blocks.air || t.floor().isLiquid) continue;
            double x = t.x + gun.offset / tilesize, y = t.y + gun.offset / tilesize;
            var span = line.disk(x, y, range);
            if (span != null && (span.end() <= 0 || span.start() >= line.length)) span = null;
            BitSet inner = null;
            for (int i = 0; i < line.inner.size(); i++) {
                if (line.inner.get(i).distance2(x, y) > range * range) continue;
                if (inner == null) inner = new BitSet();
                inner.set(i);
            }
            if (span != null || inner != null) sites.add(new Site(t, x, y, span, inner));
        }
        return sites;
    }

    private Site best(List<Site> sites, List<AirLine.Span> gaps, BitSet missing) {
        Site best = null;
        double score = 0;
        int protectedCount = 0;
        var scratch = new BitSet();
        for (var site : sites) {
            double gain = 0;
            boolean touches = false;
            if (site.span != null) {
                for (var gap : gaps) {
                    double additional = gap.overlap(site.span);
                    if (additional <= AirLine.EPS) continue;
                    gain += additional;
                    if (site.span.start() <= gap.start() || site.span.end() >= gap.end()) touches = true;
                }
            }
            // 允许让出至多一格以接上已有火力或端点，减少在接缝处留下短缺口。
            if (touches) gain++;
            if (gain < score - AirLine.EPS) continue;
            int count = 0;
            if (site.inner != null) {
                scratch.clear();
                scratch.or(site.inner);
                scratch.and(missing);
                count = scratch.cardinality();
            }
            if (gain <= score + AirLine.EPS && count <= protectedCount) continue;
            if (!valid(site.tile)) continue;
            score = gain;
            protectedCount = count;
            best = site;
        }
        return best;
    }

    void choose(Jval result, List<BuildPlan> goals, AirLine.Layer layer, int limit) {
        result.put("stock_limited", !affordable(1)).put("drop_zone_radius_tiles", state.rules.dropZoneRadius / tilesize);
        if (!affordable(1)) throw new IllegalArgumentException("insufficient_materials_or_ammo");
        var ground = new EnemyRoutes(false, null, null);
        var routes = ground.report(false);
        result.put("ground_routes", routes);
        if (!routes.getBool("ok", false) && !"no_matching_origins".equals(routes.getString("error"))) {
            throw new IllegalArgumentException("ground_routes_unavailable");
        }
        for (var route : ground.routes) path.addAll(route.tiles());
        var sites = sites();
        int n = 0;
        while (n < limit) {
            var gaps = layer.gaps();
            var missing = layer.missing();
            if (gaps.isEmpty() && missing.isEmpty()) break;
            if (!affordable(n + 1)) {
                result.put("stock_limited", true);
                break;
            }
            var site = best(sites, gaps, missing);
            if (site == null) break;
            site.tile.getLinkedTilesAs(gun, occupied::add);
            layer.add(site.x, site.y, 0, range);
            goals.add(new BuildPlan(site.tile.x, site.tile.y, 0, gun));
            var turret = newObject().put("x", site.tile.x).put("y", site.tile.y).put("block", gun.name).put("rotation", 0);
            var order = newObject().put("action", "preview").put("item", Items.lead.name)
                .put("amount", amount).put("x", site.tile.x).put("y", site.tile.y);
            result.get("plans").add(turret);
            result.get("supply_items").add(order);
            result.get("stations").add(newObject().put("turret", turret).put("supply_items", order)
                .put("range_tiles", range).put("min_range_tiles", 0));
            n++;
        }
        if (n == 0) throw new IllegalArgumentException("no_safe_site_with_gain");
        var budget = newObject();
        for (var entry : cost.entrySet()) budget.put(entry.getKey().name, entry.getValue() * n);
        result.put("budget_with_ammo", budget);
    }
}
