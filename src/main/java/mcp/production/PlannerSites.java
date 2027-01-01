package mcp.production;

import mcp.mining.DrillOre;

import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;

import java.util.*;

import static mindustry.Vars.*;

/** 只扫描选区内完整占地。候选按主矿种分组，落位时再做原版放置校验。 */
final class PlannerSites {
    record Mine(Drill drill, Tile tile, int count, double rate) {}
    private record Site(Tile tile, int score) {}
    private final Map<Item, List<Mine>> mines = new LinkedHashMap<>();
    private final List<Site> sites = new ArrayList<>();
    private final PlannerLayout layout;
    private final FactoryZone zone;
    private final int left, right, bottom, top;

    PlannerSites(PlannerLayout layout, int x, int y, int radius, Set<Item> inputs, GenericCrafter factory) {
        this.layout = layout;
        left = Math.max(0, x - radius);
        right = Math.min(world.width() - 1, x + radius);
        bottom = Math.max(0, y - radius);
        top = Math.min(world.height() - 1, y + radius);
        Drill[] drills = {(Drill) Blocks.mechanicalDrill, (Drill) Blocks.pneumaticDrill, (Drill) Blocks.laserDrill};
        Map<Item, List<Tile>> ore = new LinkedHashMap<>();
        for (Item item : inputs) {
            mines.put(item, new ArrayList<>());
            ore.put(item, new ArrayList<>());
        }
        for (int i = left; i <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j <= top; j++) {
                Tile t = world.tile(i, j);
                if (!layout.free(t)) continue;
                var patch = ore.get(t.drop());
                if (patch != null) patch.add(t);
                for (Drill d : drills) {
                    if (i + d.size - 1 > right || j + d.size - 1 > top) continue;
                    scan(d, i, j);
                }
            }
        }
        for (Item item : inputs) {
            if (mines.get(item).isEmpty()) throw new PlannerLayout.NoPlan("no mineable footprint for " + item.name);
        }
        zone = factory == null ? null : new FactoryZone(ore, layout.destination, factory, left, bottom, right, top);
        if (factory == null) return;
        for (int i = left; i + factory.size - 1 <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j + factory.size - 1 <= top; j++) {
                boolean free = true;
                for (int dx = 0; dx < factory.size; dx++) {
                    for (int dy = 0; dy < factory.size; dy++) {
                        Tile t = world.tile(i + dx, j + dy);
                        if (!layout.free(t)) free = false;
                    }
                }
                if (free) {
                    Tile anchor = world.tile(i - factory.sizeOffset, j - factory.sizeOffset);
                    sites.add(new Site(anchor, zone.score(i, j, factory.size)));
                }
            }
        }
        sites.sort(Comparator.comparingInt(Site::score));
    }

    private void scan(Drill drill, int x, int y) {
        for (int dx = 0; dx < drill.size; dx++) {
            for (int dy = 0; dy < drill.size; dy++) {
                if (!layout.free(world.tile(x + dx, y + dy))) return;
            }
        }
        Tile anchor = world.tile(x - drill.sizeOffset, y - drill.sizeOffset);
        var ore = DrillOre.scan(drill, anchor);
        if (ore == null || ore.tiles() * 2 < drill.size * drill.size || !mines.containsKey(ore.item())) return;
        mines.get(ore.item()).add(new Mine(drill, anchor, ore.tiles(),
            ore.tiles() * DrillOre.drillPerTile(drill, ore.item())));
    }

    List<Tile> factories() {
        return sites.stream().limit(256).map(Site::tile).toList();
    }

    // 库存只做排序，最终按整批复核。
    private Set<Drill> costlyDrills() {
        var core = player.bestCore();
        Set<Drill> costly = new HashSet<>();
        if (core != null && !state.rules.infiniteResources) {
            Map<Item, Integer> used = new HashMap<>();
            for (var p : layout.plans) {
                for (var req : p.block.requirements) {
                    used.merge(req.item, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
                }
            }
            for (var block : List.of(Blocks.mechanicalDrill, Blocks.pneumaticDrill, Blocks.laserDrill)) {
                for (var req : block.requirements) {
                    if (core.items.get(req.item) - used.getOrDefault(req.item, 0) < Math.round(req.amount * state.rules.buildCostMultiplier)) {
                        costly.add((Drill) block);
                    }
                }
            }
        }
        return costly;
    }

    List<Mine> ranked(Item item, BuildPlan sink, double need) {
        Set<Drill> costly = costlyDrills();
        int factories = 0, partial = 0;
        BuildPlan firstDrill = null;
        for (var p : layout.plans) {
            if (p.block instanceof GenericCrafter) factories++;
            if (p.block instanceof Drill d) {
                if (firstDrill == null) firstDrill = p;
                if (DrillOre.scan(d, p.tile()).tiles() < d.size * d.size) partial++;
            }
        }
        boolean align = factories == 1 && mines.size() > 1;
        var paths = zone == null ? null : new FeedDistance(layout, sink, left, bottom, right, top);
        record Rank(Mine mine, int distance, int direct) {}
        Comparator<Rank> order = Comparator.<Rank>comparingInt(r -> costly.contains(r.mine.drill) ? 1 : 0)
            .thenComparingDouble(r -> -r.mine.count / (double) (r.mine.drill.size * r.mine.drill.size))
            .thenComparingInt(r -> r.mine.rate >= need ? r.mine.drill.tier : Integer.MAX_VALUE)
            .thenComparingDouble(r -> -r.mine.rate)
            .thenComparingInt(Rank::distance)
            .thenComparingInt(Rank::direct)
            .thenComparingInt(r -> r.mine.tile.pos());
        var best = new PriorityQueue<>(512, order.reversed());
        int scanned = 0;
        for (Mine m : mines.get(item)) {
            if ((scanned++ & 127) == 0) layout.checkTime();
            int direct = Math.abs(m.tile.x - sink.x) + Math.abs(m.tile.y - sink.y);
            // 低覆盖钻只用于短距离收尾，避免为零散矿格再开长线。
            if (m.count < m.drill.size * m.drill.size && (partial >= 2 || m.rate < need || direct > 8)) continue;
            int distance = distance(m, paths);
            if (distance < 0) continue;
            // 至少保留两格用于原料带和扩建，狭窄地形允许退回贴厂钻。
            if (paths != null && distance <= 3) distance += 24;
            if (align) distance += 3 * zone.alignment(m.tile);
            if (zone == null && firstDrill != null) {
                // 原矿按需直采时沿首钻面对交货点的一侧排开。
                boolean horizontal = Math.abs(firstDrill.x - sink.x) >= Math.abs(firstDrill.y - sink.y);
                distance = direct + 2 * Math.abs(horizontal ? m.tile.x - firstDrill.x : m.tile.y - firstDrill.y);
            }
            Rank rank = new Rank(m, distance, direct);
            if (best.size() == 512) {
                if (order.compare(rank, best.peek()) >= 0) continue;
                best.remove();
            }
            best.add(rank);
        }
        return best.stream().sorted(order).map(Rank::mine).toList();
    }

    private int distance(Mine m, FeedDistance paths) {
        int distance = paths == null ? 0 : Integer.MAX_VALUE;
        int x = m.tile.x + m.drill.sizeOffset, y = m.tile.y + m.drill.sizeOffset;
        for (int i = x; i < x + m.drill.size; i++) {
            for (int j = y; j < y + m.drill.size; j++) {
                if (!layout.free(world.tile(i, j))) return -1;
                if (paths != null) distance = Math.min(distance, paths.get(i, j));
            }
        }
        return distance;
    }
}
