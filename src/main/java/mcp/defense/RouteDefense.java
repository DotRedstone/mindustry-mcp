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

    private final List<List<Point>> segments = new ArrayList<>();
    private final List<Point> points;
    private final Jval prediction;
    private int visits;

    RouteDefense(int x, int y, int radius, TurretCoverage coverage) {
        var routes = new EnemyRoutes(true, null, null);
        prediction = routes.report(false);
        Map<Tile, Point> grid = new LinkedHashMap<>();
        for (var route : routes.routes) {
            var segment = new ArrayList<Point>();
            segments.add(segment);
            if (route.stop().equals("unreachable")) continue;
            for (Tile t : route.tiles()) {
                if (Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius || !CoastSurvey.water(t)) continue;
                var p = grid.computeIfAbsent(t, key -> new Point(key, coverage));
                segment.add(p);
                p.visits++;
                visits++;
            }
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
        return (int)(2048L * score / visits);
    }

    void add(CoastalBattery site) {
        if (!site.gun().block().targetGround) return;
        for (var p : points) if (site.covers(p.tile)) p.guns++;
    }

    private void annotate(String key) {
        int total = 0;
        for (int i = 0; i < segments.size(); i++) {
            var path = segments.get(i);
            int covered = 0, overlap = 0;
            Tile first = null;
            for (var p : path) {
                if (p.guns > 0) {
                    if (first == null) first = p.tile;
                    covered++;
                }
                if (p.guns >= 2) overlap++;
            }
            total += covered;
            prediction.get("routes").asArray().get(i).put(key, newObject().put("zone_steps", path.size())
                .put("covered", covered).put("overlap", overlap).put("first_in_range", first == null ? NULL : EnemyRoutes.xy(first)));
        }
        prediction.put(key + "_covered_visits", total);
    }

    Jval report(boolean planned) {
        if (planned) annotate("after_loading");
        return prediction;
    }
}
