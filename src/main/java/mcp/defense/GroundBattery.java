package mcp.defense;

import arc.util.serialization.Jval;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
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
    private record Gun(ItemTurret block, Item ammo, int amount, int capacity, float min, float max, Map<Item, Long> cost) {
        static Gun of(Block block, Item ammo, boolean blackout) {
            var turret = (ItemTurret)block;
            var bullet = turret.ammoTypes.get(ammo);
            int capacity = Math.min(8, (int)(turret.maxAmmo / bullet.ammoMultiplier));
            int amount = blackout ? (int)Math.ceil(turret.ammoPerShot / bullet.ammoMultiplier) : capacity;
            var cost = new LinkedHashMap<Item, Long>();
            if (!state.rules.infiniteResources) {
                for (var req : block.requirements) {
                    cost.merge(req.item, (long)Math.round(req.amount * state.rules.buildCostMultiplier), Long::sum);
                }
            }
            cost.merge(ammo, (long)amount, Long::sum);
            return new Gun(turret, ammo, amount, capacity, Math.max(0, turret.minRange + bullet.minRangeChange),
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

    private record Site(Gun gun, Tile anchor, List<Tile> footprint, BitSet hits, double loadTicks) {
        void describe(Jval result, List<BuildPlan> goals, int amount) {
            goals.add(new BuildPlan(anchor.x, anchor.y, 0, gun.block));
            var turret = newObject().put("x", anchor.x).put("y", anchor.y)
                .put("block", gun.block.name).put("rotation", 0);
            var order = newObject().put("action", "preview").put("item", gun.ammo.name)
                .put("amount", amount).put("x", anchor.x).put("y", anchor.y);
            result.get("plans").add(turret);
            result.get("supply_items").add(order);
            var station = newObject().put("turret", turret).put("supply_items", order)
                .put("range_tiles", gun.max / tilesize).put("min_range_tiles", gun.min / tilesize);
            if (loadTicks > 0) station.put("first_load_weight_ticks", loadTicks).put("minimum_items", gun.amount);
            result.get("stations").add(station);
        }
    }

    private final GroundRoutes routes;
    private final boolean blackout;
    private final Set<Tile> queued = Plans.reservations(player.unit()).keySet();
    private final List<Site> sites = new ArrayList<>();
    private final Map<Item, Long> spent = new LinkedHashMap<>();
    private final List<Gun> guns = new ArrayList<>();
    private final Jval banned = newArray();
    private boolean sampled, initiallyAffordable;

    GroundBattery(GroundRoutes routes, int x, int y, int radius, boolean blackout) {
        this.routes = routes;
        this.blackout = blackout;
        Set<Tile> free = new LinkedHashSet<>();
        for (int ty = y - radius; ty <= y + radius; ty++) {
            for (int tx = x - radius; tx <= x + radius; tx++) {
                Tile t = world.tile(tx, ty);
                if (safe(t)) free.add(t);
            }
        }
        for (var gun : List.of(Gun.of(Blocks.duo, Items.copper, blackout), Gun.of(Blocks.hail, Items.graphite, blackout),
            Gun.of(Blocks.ripple, Items.graphite, blackout))) {
            boolean affordable = gun.affordable(spent);
            initiallyAffordable |= affordable;
            if (state.rules.isBanned(gun.block)) {
                banned.add(gun.block.name);
                continue;
            }
            guns.add(gun);
            if (affordable) candidates(gun, free);
        }
    }

    static boolean insideLimits(Tile t) {
        return GameGuards.insideLimits(t);
    }

    private boolean safe(Tile t) {
        if (t == null || !insideLimits(t) || t.block() != Blocks.air || t.floor().isLiquid
            || !t.floor().hasSurface() || queued.contains(t) || routes.inCorridor(t)) return false;
        for (Tile spawn : spawner.getSpawns()) {
            if (t.within(spawn, state.rules.dropZoneRadius + tilesize)) return false;
        }
        // 留开路线正交邻格，减少新实心建筑改变地面流场或截走旧线物品的机会。
        for (int d = 0; d < 4; d++) {
            Tile n = t.nearby(d);
            if (n != null && (queued.contains(n) || n.block().outputsItems())) return false;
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
        var unit = player.unit();
        var source = unit.closestCore();
        double buildRate = unit.type.buildSpeed * unit.buildSpeedMultiplier * state.rules.buildSpeed(unit.team);
        double buildTicks = gun.block.buildTime * state.rules.buildCostMultiplier / Math.max(0.001, buildRate);
        for (int i = 0; i < count; i++) {
            Tile anchor = anchors.get(i * anchors.size() / count);
            if (!Build.validPlace(gun.block, player.team(), anchor.x, anchor.y, 0)) continue;
            var hits = routes.hits(anchor, gun.block.offset, gun.min, gun.max);
            if (hits.isEmpty()) continue;
            var footprint = new ArrayList<Tile>();
            anchor.getLinkedTilesAs(gun.block, footprint::add);
            // 比较单炮施工与核心往返的相对开销，不包含排队、转向及实际装卸耗时。
            double trip = Math.hypot(anchor.worldx() + gun.block.offset - source.x,
                anchor.worldy() + gun.block.offset - source.y);
            double ticks = blackout ? Math.max(1, buildTicks + 2 * trip / Math.max(0.001, unit.type.speed)) : 0;
            sites.add(new Site(gun, anchor, footprint, hits, ticks));
        }
    }

    private boolean better(Site site, GroundRoutes.Gain gain, Site best, GroundRoutes.Gain previous) {
        if (best == null) return true;
        if (!blackout) return gain.score() > previous.score();
        if (gain.closed() != previous.closed()) return gain.closed() > previous.closed();
        if (gain.core() != previous.core()) return gain.core() > previous.core();
        return gain.improvement() / site.loadTicks > previous.improvement() / best.loadTicks;
    }

    String choose(Jval result, List<BuildPlan> goals, int limit, boolean forward) {
        Set<Tile> occupied = new HashSet<>();
        var selected = new ArrayList<Site>();
        var affordable = new ArrayList<Gun>();
        String stop = "max_turrets";
        while (selected.size() < limit) {
            affordable.clear();
            for (var gun : guns) if (gun.affordable(spent)) affordable.add(gun);
            if (affordable.isEmpty()) {
                stop = guns.isEmpty() ? "all_turrets_banned" : "insufficient_materials_or_ammo";
                break;
            }
            Site best = null;
            GroundRoutes.Gain previous = null;
            for (var site : sites) {
                if (!affordable.contains(site.gun) || !Collections.disjoint(site.footprint, occupied)) continue;
                var gain = routes.evaluate(site.hits, forward);
                if (gain.score() <= 0 || !better(site, gain, best, previous)) continue;
                best = site;
                previous = gain;
            }
            if (best == null) {
                stop = "no_safe_site_with_gain";
                break;
            }
            selected.add(best);
            occupied.addAll(best.footprint);
            best.gun.cost.forEach((item, count) -> spent.merge(item, count, Long::sum));
            routes.add(best.hits);
            if (routes.complete()) {
                stop = "covered";
                break;
            }
        }
        // 先保证后续每座炮也能开火，再按施工顺序用余量补足首批弹药。
        for (var site : selected) {
            var gun = site.gun;
            long remaining = player.bestCore().items.get(gun.ammo) - spent.get(gun.ammo);
            int extra = (int)Math.min(gun.capacity - gun.amount, remaining);
            spent.merge(gun.ammo, (long)extra, Long::sum);
            site.describe(result, goals, gun.amount + extra);
        }
        var limited = newArray();
        var available = newArray();
        for (var gun : guns) {
            (affordable.contains(gun) ? available : limited).add(gun.block.name);
        }
        var budget = newObject();
        spent.forEach((item, count) -> budget.put(item.name, count.longValue()));
        result.put("stock_limited", limited.asArray().size > 0).put("stock_limited_blocks", limited)
            .put("affordable_blocks", available).put("banned_blocks", banned).put("stop_reason", stop)
            .put("sites_sampled", sampled).put("budget_with_ammo", budget);
        if (!selected.isEmpty()) return null;
        // 原接口先检查三种炮的总预算，再校验放置。禁建与缺料并存时由 stop_reason 细分。
        return initiallyAffordable ? "no_safe_site_with_gain" : "insufficient_materials_or_ammo";
    }
}
