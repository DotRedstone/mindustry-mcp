package mcp.defense;

import arc.util.serialization.Jval;
import mindustry.type.Category;
import mindustry.world.Tile;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mcp.defense.EnemyRoutes.xy;
import static mindustry.Vars.*;

/** 按路径顺序为防区内每次经过编号。重合段保留各条来路的首次入射位置。 */
final class GroundRoutes {
    private record Lane(int start, int end, Jval row) {}
    private record Visit(Tile tile, double travel) {}

    final Jval prediction;
    final Set<Tile> path = new HashSet<>();
    private final Tile core;
    private final List<Lane> lanes = new ArrayList<>();
    private final List<Visit> visits = new ArrayList<>();
    private final BitSet nearCore = new BitSet(), nearLine = new BitSet(), covered = new BitSet();
    private final BitSet scratch = new BitSet();

    GroundRoutes(int x, int y, int radius, Tile core, TurretCoverage coverage) {
        this.core = core;
        var flow = new EnemyRoutes(false, null, null);
        prediction = flow.report(false);
        Map<Tile, Boolean> transport = new HashMap<>();
        int index = 0;
        for (var route : flow.routes) {
            var row = prediction.get("routes").asArray().get(index++);
            if (route.stop().equals("unreachable")) {
                row.put("zone_visits", 0);
                continue;
            }
            int start = visits.size();
            Tile prev = route.tiles().get(0);
            double distance = 0;
            for (Tile t : route.tiles()) {
                distance += Math.hypot(t.x - prev.x, t.y - prev.y);
                prev = t;
                if (Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius) continue;
                int i = visits.size();
                path.add(t);
                visits.add(new Visit(t, distance));
                if (t.within(core, 12 * tilesize)) nearCore.set(i);
                if (transport.computeIfAbsent(t, GroundRoutes::nearTransport)) nearLine.set(i);
                if (coverage.ready(t, false) > 0) covered.set(i);
            }
            row.put("zone_visits", visits.size() - start);
            if (start < visits.size()) lanes.add(new Lane(start, visits.size(), row));
        }
    }

    private static boolean nearTransport(Tile t) {
        for (int dy = -8; dy <= 8; dy++) {
            for (int dx = -8; dx <= 8; dx++) {
                if (dx * dx + dy * dy > 64) continue;
                Tile n = world.tile(t.x + dx, t.y + dy);
                if (n != null && n.build != null && n.team() == player.team()
                    && n.block().category == Category.distribution) return true;
            }
        }
        return false;
    }

    BitSet hits(Tile anchor, float offset, float min, float max) {
        var hits = new BitSet(visits.size());
        for (int i = 0; i < visits.size(); i++) {
            var t = visits.get(i).tile;
            float dx = t.worldx() - anchor.worldx() - offset, dy = t.worldy() - anchor.worldy() - offset;
            float d2 = dx * dx + dy * dy;
            if (d2 >= min * min && d2 <= max * max) hits.set(i);
        }
        return hits;
    }

    private int count(BitSet hits, BitSet mask) {
        scratch.clear();
        scratch.or(hits);
        scratch.and(mask);
        return scratch.cardinality();
    }

    private int first(BitSet hits, Lane lane) {
        int i = hits.nextSetBit(lane.start);
        return i < 0 || i >= lane.end ? lane.end : i;
    }

    // 已选炮位只会增加覆盖。候选位可永久剔除已覆盖的经过点，避免每轮复制位图。
    long gain(BitSet hits) {
        hits.andNot(covered);
        if (hits.isEmpty()) return 0;
        int closed = 0, earlier = 0;
        for (var lane : lanes) {
            int current = first(covered, lane), next = first(hits, lane);
            if (next >= current) continue;
            if (current == lane.end) closed++;
            earlier += current - next;
        }
        // 先填整条漏防路线，再兼顾提前接敌、核心及物流附近的空白。
        return closed * (10L * visits.size()) + earlier + hits.cardinality()
            + 4L * count(hits, nearCore) + 3L * count(hits, nearLine);
    }

    void add(BitSet hits) {
        covered.or(hits);
    }

    Jval snapshot(String phase) {
        int missed = 0;
        for (var lane : lanes) {
            int i = first(covered, lane);
            var row = newObject().put("covered", covered.get(lane.start, lane.end).cardinality());
            if (i == lane.end) {
                missed++;
                row.put("first_in_range", NULL).put("first_distance_tiles", NULL).put("first_core_distance_tiles", NULL);
            } else {
                var hit = visits.get(i);
                row.put("first_in_range", xy(hit.tile)).put("first_distance_tiles", hit.travel)
                    .put("first_core_distance_tiles", Math.hypot(hit.tile.x - core.x, hit.tile.y - core.y));
            }
            lane.row.put(phase, row);
        }
        return newObject().put("routes", lanes.size()).put("uncovered_routes", missed)
            .put("visits", visits.size()).put("covered", covered.cardinality())
            .put("core_visits", nearCore.cardinality()).put("core_covered", count(covered, nearCore))
            .put("transport_visits", nearLine.cardinality()).put("transport_covered", count(covered, nearLine));
    }
}
