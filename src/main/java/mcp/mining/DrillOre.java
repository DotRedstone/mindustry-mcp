package mcp.mining;

import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;

import static mindustry.Vars.world;

/** 与 v160.9 Drill.countOre 一致，先比较普通矿优先级，再比较格数和物品 ID。 */
public final class DrillOre {
    private DrillOre() {}

    public record Deposit(Item item, int tiles) {}

    public static int count(Drill drill, Tile anchor, Item target) {
        Deposit ore = scan(drill, anchor);
        return ore != null && ore.item == target ? ore.tiles : 0;
    }

    public static Deposit scan(Drill drill, Tile anchor) {
        if (anchor == null) return null;
        int left = anchor.x + drill.sizeOffset, bottom = anchor.y + drill.sizeOffset;
        Item first = null;
        int total = 0;
        // 大部分钻位只有一种矿，遇到混矿再分配计数表。
        java.util.Map<Item, Integer> counts = null;
        for (int dx = 0; dx < drill.size; dx++) {
            for (int dy = 0; dy < drill.size; dy++) {
                Tile t = world.tile(left + dx, bottom + dy);
                if (t == null) return null;
                if (!drill.canMine(t)) continue;
                Item item = drill.getDrop(t);
                if (first == null) first = item;
                if (counts == null && first != item) {
                    counts = new java.util.HashMap<>();
                    counts.put(first, total);
                }
                if (counts != null) counts.merge(item, 1, Integer::sum);
                total++;
            }
        }
        if (first == null) return null;
        if (counts == null) return new Deposit(first, total);
        Item best = first;
        for (Item item : counts.keySet()) {
            int diff = counts.get(item) - counts.get(best);
            if (item.lowPriority != best.lowPriority ? !item.lowPriority
                : diff != 0 ? diff > 0 : item.id > best.id) best = item;
        }
        return new Deposit(best, counts.get(best));
    }
}
