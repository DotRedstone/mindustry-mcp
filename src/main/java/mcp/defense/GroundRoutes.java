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
    private static final int MIN_RUN = 6, FULL_RUN = 16;
    private record Lane(int start, int end, Jval row) {}
    private record Visit(Tile tile, double travel) {}

    final Jval prediction;
    final Set<Tile> path = new HashSet<>();
    private final Tile core;
    private final List<Lane> lanes = new ArrayList<>();
    private final List<Visit> visits = new ArrayList<>();
    private final BitSet nearCore = new BitSet(), nearLine = new BitSet(), covered = new BitSet();
    private final BitSet reentry = new BitSet(), scratch = new BitSet();

    GroundRoutes(int x, int y, int radius, Tile core, TurretCoverage coverage) {
        this.core = core;
        var flow = new EnemyRoutes(false, null, null);
        prediction = flow.zoneReport(x, y, radius);
        Map<Tile, Boolean> transport = new HashMap<>();
        int index = 0;
        for (var route : flow.routes) {
            var row = prediction.get("routes").asArray().get(index++);
            if (row.getInt("zone_visits", 0) == 0) continue;
            int start = visits.size();
            Tile prev = route.tiles().get(0);
            double distance = 0;
            boolean outside = false;
            for (Tile t : route.tiles()) {
                distance += Math.hypot(t.x - prev.x, t.y - prev.y);
                prev = t;
                if (Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius) {
                    outside = true;
                    continue;
                }
                int i = visits.size();
                if (outside && i > start) reentry.set(i);
                outside = false;
                path.add(t);
                visits.add(new Visit(t, distance));
                if (t.within(core, 12 * tilesize)) nearCore.set(i);
                if (transport.computeIfAbsent(t, GroundRoutes::nearTransport)) nearLine.set(i);
                if (coverage.ready(t, false) > 0) covered.set(i);
            }
            lanes.add(new Lane(start, visits.size(), row));
        }
    }

    boolean inCorridor(Tile tile) {
        if (path.contains(tile)) return true;
        for (int d = 0; d < 4; d++) {
            if (path.contains(tile.nearby(d))) return true;
        }
        return false;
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

    // 按真实行进顺序评价连续火力。只取最有效的一段，绕出防区后不能拼接两段短覆盖。
    private int intercept(BitSet fire, Lane lane, int start) {
        int best = 0;
        while (start >= 0 && start < lane.end) {
            int end = Math.min(lane.end, fire.nextClearBit(start));
            int split = reentry.nextSetBit(start + 1);
            if (split >= 0) end = Math.min(end, split);
            int length = end - start;
            if (length >= MIN_RUN) best = Math.max(best, (lane.end - start) * Math.min(length, FULL_RUN));
            if (end == lane.end || length >= FULL_RUN) break;
            start = fire.nextSetBit(end);
        }
        return best;
    }

    // 已选炮位只会增加覆盖。候选位可永久剔除已覆盖的经过点，避免每轮复制位图。
    long gain(BitSet hits, boolean forward) {
        hits.andNot(covered);
        if (hits.isEmpty()) return 0;
        if (forward) {
            scratch.clear();
            scratch.or(covered);
            scratch.or(hits);
        }
        int closed = 0, earlier = 0;
        for (var lane : lanes) {
            int current = first(covered, lane), next = first(hits, lane);
            if (next == lane.end) continue;
            if (current == lane.end) closed++;
            if (forward) {
                earlier += intercept(scratch, lane, Math.min(current, next)) - intercept(covered, lane, current);
            } else {
                earlier += Math.max(0, current - next);
            }
        }
        int coverage = hits.cardinality() + 4 * count(hits, nearCore) + 3 * count(hits, nearLine);
        if (!forward) return closed * (10L * visits.size()) + earlier + coverage;
        // 每格的连续拦截收益至多 FULL_RUN，双倍覆盖收益至多 16，整条漏防始终优先。
        return closed * ((FULL_RUN + 17L) * visits.size()) + earlier + 2L * coverage;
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
            .put("outside_routes", prediction.getInt("outside_routes", 0))
            .put("visits", visits.size()).put("covered", covered.cardinality())
            .put("core_visits", nearCore.cardinality()).put("core_covered", count(covered, nearCore))
            .put("transport_visits", nearLine.cardinality()).put("transport_covered", count(covered, nearLine));
    }
}
