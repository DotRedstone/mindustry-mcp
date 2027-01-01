package mcp.defense;

import arc.util.serialization.Jval;
import mcp.construction.BuildSafety;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 直送首批弹药。每次选点都同时扣减炮台和弹药的可用预算。 */
final class GroundBattery {
    private static final int MAX_SITES = 512;
    private record Gun(ItemTurret block, Item ammo, int amount, float min, float max, Map<Item, Long> cost) {
        static Gun of(Block block, Item ammo) {
            var turret = (ItemTurret)block;
            var bullet = turret.ammoTypes.get(ammo);
            int amount = Math.min(8, (int)(turret.maxAmmo / bullet.ammoMultiplier));
            var cost = new LinkedHashMap<Item, Long>();
            if (!state.rules.infiniteResources) {
                for (var req : block.requirements) {
                    cost.merge(req.item, (long)Math.round(req.amount * state.rules.buildCostMultiplier), Long::sum);
                }
            }
            cost.merge(ammo, (long)amount, Long::sum);
            return new Gun(turret, ammo, amount, Math.max(0, turret.minRange + bullet.minRangeChange),
                turret.range + bullet.rangeChange, cost);
        }

        boolean affordable(Map<Item, Long> spent) {
            var stock = player.bestCore().items;
            for (var e : cost.entrySet()) {
                if (stock.get(e.getKey()) < spent.getOrDefault(e.getKey(), 0L) + e.getValue()) return false;
            }
            return true;
        }
    }

    private record Site(Gun gun, Tile anchor, List<Tile> footprint, BitSet hits) {
        void describe(Jval result) {
            var turret = newObject().put("x", anchor.x).put("y", anchor.y)
                .put("block", gun.block.name).put("rotation", 0);
            var order = newObject().put("action", "preview").put("item", gun.ammo.name)
                .put("amount", gun.amount).put("x", anchor.x).put("y", anchor.y);
            result.get("plans").add(turret);
            result.get("supply_items").add(order);
            result.get("stations").add(newObject().put("turret", turret).put("supply_items", order)
                .put("range_tiles", gun.max / tilesize).put("min_range_tiles", gun.min / tilesize));
        }
    }

    private final GroundRoutes routes;
    private final Set<Tile> queued = BuildSafety.reservations(player.unit()).keySet();
    private final List<Site> sites = new ArrayList<>();
    private final Map<Item, Long> spent = new LinkedHashMap<>();
    private boolean limited, sampled, affordable;

    GroundBattery(GroundRoutes routes, int x, int y, int radius) {
        this.routes = routes;
        Set<Tile> free = new LinkedHashSet<>();
        for (int ty = y - radius; ty <= y + radius; ty++) {
            for (int tx = x - radius; tx <= x + radius; tx++) {
                Tile t = world.tile(tx, ty);
                if (safe(t)) free.add(t);
            }
        }
        for (var gun : List.of(Gun.of(Blocks.duo, Items.copper), Gun.of(Blocks.hail, Items.graphite),
            Gun.of(Blocks.ripple, Items.graphite))) {
            if (!gun.affordable(spent)) {
                limited = true;
                continue;
            }
            affordable = true;
            candidates(gun, free);
        }
    }

    static boolean insideLimits(Tile t) {
        var r = state.rules;
        return !r.limitMapArea || t.x >= r.limitX && t.y >= r.limitY
            && t.x < r.limitX + r.limitWidth && t.y < r.limitY + r.limitHeight;
    }

    private boolean safe(Tile t) {
        if (t == null || !insideLimits(t) || t.block() != Blocks.air || t.floor().isLiquid
            || !t.floor().hasSurface() || queued.contains(t) || routes.path.contains(t)) return false;
        for (Tile spawn : spawner.getSpawns()) {
            if (t.within(spawn, state.rules.dropZoneRadius + tilesize)) return false;
        }
        // 留开路线正交邻格，减少新实心建筑改变地面流场或截走旧线物品的机会。
        for (int d = 0; d < 4; d++) {
            Tile n = t.nearby(d);
            if (n != null && (routes.path.contains(n) || queued.contains(n) || n.block().outputsItems())) return false;
        }
        return true;
    }

    private void candidates(Gun gun, Set<Tile> free) {
        var anchors = new ArrayList<Tile>();
        int offset = gun.block.sizeOffset;
        outer: for (Tile t : free) {
            for (int dx = 0; dx < gun.block.size; dx++) {
                for (int dy = 0; dy < gun.block.size; dy++) {
                    if (!free.contains(world.tile(t.x + offset + dx, t.y + offset + dy))) continue outer;
                }
            }
            anchors.add(t);
        }
        int count = Math.min(MAX_SITES, anchors.size());
        sampled |= count < anchors.size();
        for (int i = 0; i < count; i++) {
            Tile anchor = anchors.get(i * anchors.size() / count);
            if (!Build.validPlace(gun.block, player.team(), anchor.x, anchor.y, 0)) continue;
            var hits = routes.hits(anchor, gun.block.offset, gun.min, gun.max);
            if (hits.isEmpty()) continue;
            var footprint = new ArrayList<Tile>();
            anchor.getLinkedTilesAs(gun.block, footprint::add);
            sites.add(new Site(gun, anchor, footprint, hits));
        }
    }

    String choose(Jval result, int limit, boolean forward) {
        Set<Tile> occupied = new HashSet<>();
        for (int step = 0; step < limit; step++) {
            Site best = null;
            long score = 0;
            for (var site : sites) {
                if (!Collections.disjoint(site.footprint, occupied)) continue;
                long gain = routes.gain(site.hits, forward);
                if (gain <= score) continue;
                if (!site.gun.affordable(spent)) {
                    limited = true;
                    continue;
                }
                best = site;
                score = gain;
            }
            if (best == null) break;
            best.describe(result);
            occupied.addAll(best.footprint);
            best.gun.cost.forEach((item, count) -> spent.merge(item, count, Long::sum));
            routes.add(best.hits);
        }
        var budget = newObject();
        spent.forEach((item, count) -> budget.put(item.name, count.longValue()));
        result.put("stock_limited", limited).put("sites_sampled", sampled).put("budget_with_ammo", budget);
        if (!affordable) return "insufficient_materials_or_ammo";
        return occupied.isEmpty() ? "no_safe_site_with_gain" : null;
    }
}
