package mcp.defense;

import arc.util.serialization.Jval;
import mindustry.world.Tile;

import java.util.*;

import static arc.util.serialization.Jval.*;

/** 以从起点沿线走过的格数为参数。射程与截线求交不依赖地形或陆路流场。 */
final class AirLine {
    static final double EPS = 1e-9;
    record Point(double x, double y, String kind) {
        double distance2(double cx, double cy) {
            return (x - cx) * (x - cx) + (y - cy) * (y - cy);
        }
    }

    record Span(double start, double end) {
        double overlap(Span other) {
            return Math.max(0, Math.min(end, other.end) - Math.max(start, other.start));
        }
    }

    final List<Point> inner;
    final double length;
    private final Tile from;
    private final double dx, dy;
    private final int steps;

    AirLine(Tile from, Tile to, List<Point> inner) {
        this.inner = inner;
        this.from = from;
        length = Math.hypot(to.x - from.x, to.y - from.y);
        dx = (to.x - from.x) / length;
        dy = (to.y - from.y) / length;
        steps = (int)Math.ceil(length);
    }

    private Jval position(double d) {
        return newArray().add(from.x + dx * d).add(from.y + dy * d);
    }

    Span disk(double x, double y, double radius) {
        double across = (x - from.x) * dy - (y - from.y) * dx;
        double square = radius * radius - across * across;
        if (square < -EPS) return null;
        double along = (x - from.x) * dx + (y - from.y) * dy;
        double half = Math.sqrt(Math.max(0, square));
        return new Span(along - half, along + half);
    }

    boolean relevant(double x, double y, double max) {
        var span = disk(x, y, max);
        if (span != null && span.end >= -EPS && span.start <= length + EPS) return true;
        for (var p : inner) if (p.distance2(x, y) <= max * max) return true;
        return false;
    }

    final class Layer {
        private final TreeMap<Double, Integer> events = new TreeMap<>();
        private final int[] samples = new int[steps + 2], hits = new int[inner.size()];

        void add(double x, double y, double min, double max) {
            for (int i = 0; i < hits.length; i++) {
                double d2 = inner.get(i).distance2(x, y);
                if (d2 >= min * min && d2 <= max * max) hits[i]++;
            }
            var outer = disk(x, y, max);
            if (outer == null) return;
            var blind = min > 0 ? disk(x, y, min) : null;
            if (blind == null || blind.end - blind.start < EPS) {
                mark(outer.start, outer.end);
            } else {
                mark(outer.start, blind.start);
                mark(blind.end, outer.end);
            }
        }

        private void mark(double a, double b) {
            double lo = Math.max(0, a), hi = Math.min(length, b);
            if (lo > hi + EPS) return;
            // 格点计数含两端。连续区段由交点单独扫描，避免格间窄缝被取整抹掉。
            int first = (int)Math.ceil((lo - EPS) * steps / length);
            int last = (int)Math.floor((hi + EPS) * steps / length);
            samples[first]++;
            samples[last + 1]--;
            if (hi < lo) return;
            events.merge(lo, 1, Integer::sum);
            events.merge(hi, -1, Integer::sum);
        }

        List<Span> gaps() {
            double prev = 0;
            int count = 0;
            var result = new ArrayList<Span>();
            for (var e : events.entrySet()) {
                if (count == 0 && e.getKey() - prev > EPS) result.add(new Span(prev, e.getKey()));
                count += e.getValue();
                prev = e.getKey();
            }
            if (length - prev > EPS) result.add(new Span(prev, length));
            return result;
        }

        private List<Span> overlaps() {
            double start = 0;
            int count = 0;
            var result = new ArrayList<Span>();
            for (var e : events.entrySet()) {
                int before = count;
                count += e.getValue();
                // 交叉火力从两座变为三座时仍是同一段。
                if (before < 2 && count >= 2) start = e.getKey();
                if (before >= 2 && count < 2 && e.getKey() - start > EPS) {
                    result.add(new Span(start, e.getKey()));
                }
            }
            return result;
        }

        private Jval describe(List<Span> spans) {
            var rows = newArray();
            for (var span : spans) {
                rows.add(newObject().put("from", position(span.start)).put("to", position(span.end))
                    .put("length_tiles", span.end - span.start));
            }
            return rows;
        }

        BitSet missing() {
            var missing = new BitSet();
            for (int i = 0; i < hits.length; i++) if (hits[i] == 0) missing.set(i);
            return missing;
        }

        Jval snapshot() {
            int covered = 0, overlap = 0, count = 0;
            for (int i = 0; i <= steps; i++) {
                count += samples[i];
                if (count > 0) covered++;
                if (count > 1) overlap++;
            }
            var gaps = gaps();
            var overlaps = overlaps();
            var targets = newArray();
            int empty = 0;
            for (int i = 0; i < hits.length; i++) {
                var p = inner.get(i);
                if (hits[i] == 0) empty++;
                targets.add(newObject().put("x", p.x).put("y", p.y).put("kind", p.kind).put("covering", hits[i]));
            }
            return newObject().put("samples", steps + 1).put("covered", covered).put("overlap", overlap)
                .put("from_covering", samples[0]).put("to_covering", count).put("gaps", describe(gaps))
                .put("uncovered_tiles", gaps.stream().mapToDouble(s -> s.end - s.start).sum()).put("continuous", gaps.isEmpty())
                .put("overlap_segments", describe(overlaps))
                .put("overlap_tiles", overlaps.stream().mapToDouble(s -> s.end - s.start).sum())
                .put("inner_uncovered", empty).put("inner", targets);
        }
    }
}
