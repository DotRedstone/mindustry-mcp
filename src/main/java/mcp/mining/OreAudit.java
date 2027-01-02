package mcp.mining;

import mcp.core.DrillOre;
import mcp.core.Plans;

import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.type.Item;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.Drill.DrillBuild;

import java.util.*;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 从己方钻头下的主矿格出发，按四邻域统计已开发矿脉。沙地不适用矿脉覆盖率。 */
public final class OreAudit {
    private static final int MAX_TILES = 4096, MAX_PATCHES = 32;
    private final Set<Tile> seen = new HashSet<>();
    private final Set<Tile> reserved = Plans.reservations(player.unit()).keySet();
    private final List<String> notices = new ArrayList<>();
    private final StringJoiner patches = new StringJoiner(",", "[", "]");
    private int probes = 4096, count;
    private boolean truncated;

    public void add(DrillBuild db) {
        Item item = db.dominantItem;
        if (truncated || item == null || item == Items.sand || db.team != player.team()) return;
        if (db.tile == null || world.build(db.tileX(), db.tileY()) != db) return;
        db.tile.getLinkedTiles(t -> {
            if (truncated || t.drop() != item || seen.contains(t)) return;
            if (count >= MAX_PATCHES || seen.size() >= MAX_TILES) {
                truncated = true;
                return;
            }
            scan(t, item);
        });
    }

    public String report(List<String> warnings) {
        warnings.addAll(notices);
        if (truncated) warnings.add("ore patch audit truncated by scan limit");
        return patches.toString();
    }

    private void scan(Tile seed, Item item) {
        List<Tile> tiles = new ArrayList<>();
        tiles.add(seed);
        seen.add(seed);
        Set<DrillBuild> drills = new HashSet<>();
        int covered = 0, free = 0;
        int left = seed.x, right = seed.x, bottom = seed.y, top = seed.y;
        for (int i = 0; i < tiles.size(); i++) {
            Tile t = tiles.get(i);
            left = Math.min(left, t.x);
            right = Math.max(right, t.x);
            bottom = Math.min(bottom, t.y);
            top = Math.max(top, t.y);
            if (t.build instanceof DrillBuild db && db.team == player.team() && db.dominantItem == item) {
                drills.add(db);
                covered++;
            } else if (empty(t)) free++;
            // 输送带等已有建筑占用的矿格仍连接两侧矿脉，但不计作空矿。
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || n.drop() != item || !seen.add(n)) continue;
                if (seen.size() > MAX_TILES) {
                    truncated = true;
                    return;
                }
                tiles.add(n);
            }
        }
        Drill drill = (Drill) drills.stream().min(Comparator.comparingInt((DrillBuild b) -> b.block.size)
            .thenComparingInt(b -> b.block.id)).orElseThrow().block;
        int cx = (left + right) / 2, cy = (bottom + top) / 2;
        int radius = Math.max(right - cx, top - cy) + drill.size;
        Tile candidate = free >= 4 && 4 * covered < 3 * tiles.size() ? findSite(tiles, drill, item) : null;
        if (truncated) return;
        if (radius > 35 && candidate != null) {
            cx = candidate.x;
            cy = candidate.y;
        }
        radius = Math.min(35, radius);
        if (candidate != null) {
            boolean supported = switch (item.name) {
                case "copper", "lead", "coal", "titanium", "thorium", "scrap" ->
                    drill == Blocks.mechanicalDrill || drill == Blocks.pneumaticDrill || drill == Blocks.laserDrill;
                default -> false;
            };
            String tool = supported ? "plan_production without target_per_sec, product=" : "pack_drills item=";
            notices.add("underdeveloped " + item.name + " patch (" + covered + "/" + tiles.size()
                + " tiles covered). Preview " + tool + item.name + " drill=" + drill.name
                + " x=" + cx + " y=" + cy + " radius=" + radius + " and check belt capacity");
        }
        patches.add("{\"item\":" + quote(item.name) + ",\"x\":" + cx + ",\"y\":" + cy + ",\"radius\":" + radius
            + ",\"drill\":" + quote(drill.name) + ",\"drills\":" + drills.size()
            + ",\"ore_tiles\":" + tiles.size() + ",\"covered_ore_tiles\":" + covered + ",\"free_ore_tiles\":" + free
            + ",\"coverage_pct\":" + Math.round(10000f * covered / tiles.size()) / 100f
            + ",\"underdeveloped\":" + (candidate != null)
            + ",\"candidate\":" + (candidate == null ? "null" : "{\"x\":" + candidate.x + ",\"y\":" + candidate.y + "}") + "}");
        count++;
    }

    private boolean empty(Tile t) {
        return t != null && t.block() == Blocks.air && !reserved.contains(t);
    }

    // 一个同型钻位和相邻可铺带格足以提示扩建，实际路径、库存和运力交给规划器核验。
    private Tile findSite(List<Tile> tiles, Drill drill, Item item) {
        Set<Tile> tried = new HashSet<>();
        for (Tile t : tiles) {
            if (!empty(t)) continue;
            for (int dx = 0; dx < drill.size; dx++) {
                for (int dy = 0; dy < drill.size; dy++) {
                    Tile anchor = world.tile(t.x - drill.sizeOffset - dx, t.y - drill.sizeOffset - dy);
                    if (anchor == null || !tried.add(anchor)) continue;
                    if (--probes < 0) {
                        truncated = true;
                        return null;
                    }
                    if (usable(anchor, drill, item)) return anchor;
                }
            }
        }
        return null;
    }

    private boolean usable(Tile anchor, Drill drill, Item item) {
        int x = anchor.x + drill.sizeOffset, y = anchor.y + drill.sizeOffset;
        for (int i = 0; i < drill.size; i++) {
            for (int j = 0; j < drill.size; j++) {
                if (!empty(world.tile(x + i, y + j))) return false;
            }
        }
        if (DrillOre.count(drill, anchor, item) < 2 || !Build.validPlace(drill, player.team(), anchor.x, anchor.y, 0)) return false;
        for (int i = 0; i < drill.size; i++) {
            if (exit(x - 1, y + i) || exit(x + drill.size, y + i)
                || exit(x + i, y - 1) || exit(x + i, y + drill.size)) return true;
        }
        return false;
    }

    private boolean exit(int x, int y) {
        return empty(world.tile(x, y)) && Build.validPlace(Blocks.conveyor, player.team(), x, y, 0);
    }
}
