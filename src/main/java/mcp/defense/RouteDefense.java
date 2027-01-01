package mcp.defense;

import mcp.world.CoastSurvey;

import arc.util.serialization.Jval;
import mindustry.world.Tile;

import java.util.*;

import static arc.util.serialization.Jval.*;

/** 单独计算经过防区的航线火力。共线段按经过它的路线数加权，不能当作实际舰艇数量。 */
final class RouteDefense {
    private static final class Point {
        final Tile tile;
        int guns, visits;

        Point(Tile tile, TurretCoverage coverage) {
            this.tile = tile;
            guns = coverage.ready(tile, false);
        }
    }

    private record Visit(Point point, int step, double travel) {}

    private static final class Lane {
        final List<Visit> path = new ArrayList<>();
        int first;

        // 前置奖励要求连续覆盖五格。离开选区后再进入的两段不能拼接。
        int effectiveFirst(CoastalBattery site) {
            int run = 0;
            for (int i = 0; i < path.size(); i++) {
                var v = path.get(i);
                if (i > 0 && v.step != path.get(i - 1).step + 1) run = 0;
                if (v.point.guns > 0 || (site != null && site.covers(v.point.tile))) {
                    if (++run == 5) return i - run + 1;
                } else {
                    run = 0;
                }
            }
            return path.size();
        }
    }

    private final boolean forward;
    private final List<Lane> segments = new ArrayList<>();
    private final List<Point> points;
    private final Jval prediction;
    private int visits;

    RouteDefense(int x, int y, int radius, TurretCoverage coverage, boolean forward) {
        this.forward = forward;
        var routes = new EnemyRoutes(true, null, null);
        prediction = routes.zoneReport(x, y, radius);
        Map<Tile, Point> grid = new LinkedHashMap<>();
        for (var route : routes.routes) {
            var segment = new Lane();
            segments.add(segment);
            if (route.stop().equals("unreachable")) continue;
            Tile previous = route.tiles().get(0);
            double travel = 0;
            int step = 0;
            for (Tile t : route.tiles()) {
                travel += Math.hypot(t.x - previous.x, t.y - previous.y);
                previous = t;
                step++;
                if (Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius || !CoastSurvey.water(t)) continue;
                var p = grid.computeIfAbsent(t, key -> new Point(key, coverage));
                segment.path.add(new Visit(p, step, travel));
                p.visits++;
                visits++;
            }
            if (forward) segment.first = segment.effectiveFirst(null);
        }
        points = List.copyOf(grid.values());
        prediction.put("zone_tiles", points.size()).put("zone_visits", visits);
        annotate("current");
    }

    int gain(CoastalBattery site) {
        if (visits == 0 || !site.gun().block().targetGround) return 0;
        int score = 0;
        for (var p : points) {
            if (p.guns < 2 && site.covers(p.tile)) score += p.visits * (p.guns == 0 ? 4 : 1);
        }
        // 归一化到固定量级，使近岸短航道不会被大面积空水面淹没。保留对空和全区覆盖评分。
        int gain = (int)(2048L * score / visits);
        if (!forward || score == 0) return gain;
        int closed = 0, earlier = 0;
        for (var lane : segments) {
            if (lane.first == 0) continue;
            int next = lane.effectiveFirst(site);
            if (next >= lane.first) continue;
            if (lane.first == lane.path.size()) closed++;
            earlier += lane.first - next;
        }
        // 一条新增有效拦截优先于提前量、航道、水面和可见目标的合计上限。
        return closed * 100_000 + (int)(16_384L * earlier / visits) + gain;
    }

    void add(CoastalBattery site) {
        if (!site.gun().block().targetGround) return;
        for (var p : points) if (site.covers(p.tile)) p.guns++;
        if (forward) for (var lane : segments) lane.first = lane.effectiveFirst(null);
    }

    private void annotate(String key) {
        int total = 0;
        for (int i = 0; i < segments.size(); i++) {
            var path = segments.get(i).path;
            int covered = 0, overlap = 0;
            Visit first = null;
            for (var v : path) {
                var p = v.point;
                if (p.guns > 0) {
                    if (first == null) first = v;
                    covered++;
                }
                if (p.guns >= 2) overlap++;
            }
            total += covered;
            prediction.get("routes").asArray().get(i).put(key, newObject().put("zone_steps", path.size())
                .put("covered", covered).put("overlap", overlap).put("first_in_range", first == null ? NULL : EnemyRoutes.xy(first.point.tile))
                .put("first_distance_tiles", first == null ? NULL : valueOf(first.travel)));
        }
        prediction.put(key + "_covered_visits", total);
    }

    Jval report(boolean planned) {
        if (planned) annotate("after_loading");
        return prediction;
    }
}
