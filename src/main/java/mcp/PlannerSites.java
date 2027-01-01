package mcp;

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

    PlannerSites(PlannerLayout layout, int x, int y, int radius, Set<Item> inputs, GenericCrafter factory) {
        this.layout = layout;
        int left = Math.max(0, x - radius), right = Math.min(world.width() - 1, x + radius);
        int bottom = Math.max(0, y - radius), top = Math.min(world.height() - 1, y + radius);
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
                if (inputs.contains(t.drop())) ore.get(t.drop()).add(t);
                for (Drill d : drills) {
                    if (i + d.size - 1 > right || j + d.size - 1 > top) continue;
                    scan(d, i, j);
                }
            }
        }
        // 不因沙地面积大而淹没稀少的煤或铅。每种原料与交货点各取一个权重。
        int cx = layout.destination.x, cy = layout.destination.y;
        for (Item item : inputs) {
            if (mines.get(item).isEmpty()) throw new PlannerLayout.NoPlan("no mineable footprint for " + item.name);
            List<Tile> patch = ore.get(item);
            cx += patch.stream().mapToInt(t -> t.x).sum() / patch.size();
            cy += patch.stream().mapToInt(t -> t.y).sum() / patch.size();
        }
        if (factory == null) return;
        cx = Math.max(left, Math.min(right, cx / (inputs.size() + 1)));
        cy = Math.max(bottom, Math.min(top, cy / (inputs.size() + 1)));
        for (int i = left; i + factory.size - 1 <= right; i++) {
            layout.checkTime();
            for (int j = bottom; j + factory.size - 1 <= top; j++) {
                int score = Math.abs(i - cx) + Math.abs(j - cy);
                boolean free = true;
                for (int dx = 0; dx < factory.size; dx++) {
                    for (int dy = 0; dy < factory.size; dy++) {
                        Tile t = world.tile(i + dx, j + dy);
                        if (!layout.free(t)) free = false;
                        if (inputs.contains(t.drop())) score += 6;
                    }
                }
                if (free) sites.add(new Site(world.tile(i - factory.sizeOffset, j - factory.sizeOffset), score));
            }
        }
        sites.sort(Comparator.comparingInt(Site::score));
    }

    // v160.9 Drill.countOre 依次比较普通矿优先、格数、物品 ID，取最大者。
    private final Item[] items = new Item[9];
    private final int[] counts = new int[9];

    private void scan(Drill drill, int x, int y) {
        int kinds = 0;
        for (int dx = 0; dx < drill.size; dx++) {
            for (int dy = 0; dy < drill.size; dy++) {
                Tile t = world.tile(x + dx, y + dy);
                if (!layout.free(t)) return;
                if (!drill.canMine(t)) continue;
                Item item = drill.getDrop(t);
                int k = 0;
                while (k < kinds && items[k] != item) k++;
                if (k == kinds) {
                    items[k] = item;
                    counts[k] = 0;
                    kinds++;
                }
                counts[k]++;
            }
        }
        if (kinds == 0) return;
        int best = 0;
        for (int k = 1; k < kinds; k++) {
            if (items[k].lowPriority != items[best].lowPriority ? !items[k].lowPriority
                : counts[k] != counts[best] ? counts[k] > counts[best] : items[k].id > items[best].id) best = k;
        }
        Item item = items[best];
        if (!mines.containsKey(item)) return;
        Tile anchor = world.tile(x - drill.sizeOffset, y - drill.sizeOffset);
        mines.get(item).add(new Mine(drill, anchor, counts[best], counts[best] * CapacityAnalysis.drillPerTile(drill, item)));
    }

    List<Tile> factories() {
        return sites.stream().limit(256).map(Site::tile).toList();
    }

    List<Mine> ranked(Item item, BuildPlan sink, double need) {
        // 单台够用时优先低级钻头，否则优先高产率。库存只做排序，最终按整批复核。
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
        Comparator<Mine> order = Comparator.<Mine>comparingInt(m -> costly.contains(m.drill) ? 1 : 0)
            .thenComparingInt(m -> m.rate >= need ? m.drill.tier : Integer.MAX_VALUE)
            .thenComparingDouble(m -> -m.rate)
            .thenComparingInt(m -> Math.abs(m.tile.x - sink.x) + Math.abs(m.tile.y - sink.y));
        var best = new PriorityQueue<>(512, order.reversed());
        int scanned = 0;
        for (Mine m : mines.get(item)) {
            if ((scanned++ & 127) == 0) layout.checkTime();
            if (!layout.free(m.tile)) continue;
            if (best.size() == 512) {
                if (order.compare(m, best.peek()) >= 0) continue;
                best.remove();
            }
            best.add(m);
        }
        List<Mine> result = new ArrayList<>(best);
        result.sort(order);
        return result;
    }
}
