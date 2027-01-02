package mcp.world;

import arc.util.serialization.Jval;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.entities.EntityCollisions;
import mindustry.world.Tile;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static mindustry.Vars.world;

/** 选区内的海岸与潜在目标水面。只判单格通行，不推断舰体尺寸、出生点和航线。 */
public final class CoastSurvey {
    private static final int MIN_BODY = 16, LIMIT = 512;
    private final int x, y, radius, left, right, bottom, top;
    private final List<Tile> shore, water;
    private int tiles, ignored, bodies;

    public CoastSurvey(int x, int y, int radius) {
        if (world.tile(x, y) == null || radius < 6 || radius > 40) {
            throw new IllegalArgumentException("invalid coast center or radius (6-40)");
        }
        this.x = x;
        this.y = y;
        this.radius = radius;
        left = Math.max(0, x - radius);
        right = Math.min(world.width() - 1, x + radius);
        bottom = Math.max(0, y - radius);
        top = Math.min(world.height() - 1, y + radius);

        boolean[] seen = new boolean[(right - left + 1) * (top - bottom + 1)];
        List<List<Tile>> regions = new ArrayList<>();
        Set<Tile> edges = new LinkedHashSet<>();
        for (int ty = bottom; ty <= top; ty++) {
            for (int tx = left; tx <= right; tx++) {
                Tile start = world.tile(tx, ty);
                if (!visit(start, seen)) continue;
                List<Tile> body = new ArrayList<>();
                body.add(start);
                for (int i = 0; i < body.size(); i++) {
                    Tile t = body.get(i);
                    for (int d = 0; d < 4; d++) {
                        Tile n = t.nearby(d);
                        if (inside(n) && visit(n, seen)) body.add(n);
                    }
                }
                if (body.size() < MIN_BODY) {
                    ignored += body.size();
                    continue;
                }
                regions.add(body);
                tiles += body.size();
                // 岸线需要完整保留，不能仅从抽样后的水格反推。
                for (Tile t : body) {
                    for (int d = 0; d < 4; d++) {
                        Tile n = t.nearby(d);
                        if (inside(n) && n.floor() != Blocks.air && n.floor().hasSurface()
                            && (n.build != null || !n.solid())) edges.add(n);
                    }
                }
            }
        }
        bodies = regions.size();
        shore = List.copyOf(edges);
        water = samples(regions);
    }

    private boolean inside(Tile t) {
        return t != null && t.x >= left && t.x <= right && t.y >= bottom && t.y <= top;
    }

    private boolean visit(Tile t, boolean[] seen) {
        int i = (t.y - bottom) * (right - left + 1) + t.x - left;
        if (seen[i]) return false;
        seen[i] = true;
        return water(t);
    }

    public static boolean water(Tile t) {
        // v160.9 海军的碰撞规则也允许部分非水液体。这里仅评估可通行的水和污染水。
        return t != null && t.floor().liquidDrop == Liquids.water && !EntityCollisions.waterSolid(t.x, t.y);
    }

    private List<Tile> samples(List<List<Tile>> regions) {
        int count = Math.min(tiles, LIMIT), cumulative = 0;
        List<Tile> points = new ArrayList<>(count);
        for (var body : regions) {
            // 按累计面积分配配额。选区最多 81×81，每个保留水域至少分到一个样本。
            cumulative += body.size();
            int quota = (cumulative * count + tiles / 2) / tiles - points.size();
            // 按四邻广度优先的遍历顺序分层，在每段的中点取样。
            for (int i = 0; i < quota; i++) {
                points.add(body.get((2 * i + 1) * body.size() / (2 * quota)));
            }
        }
        return List.copyOf(points);
    }

    public List<Tile> shore() {
        return shore;
    }

    public List<Tile> water() {
        return water;
    }

    public Jval reportJval() {
        return Jval.newObject()
            .put("x", x).put("y", y).put("radius", radius)
            .put("min_x", left).put("max_x", right).put("min_y", bottom).put("max_y", top)
            .put("water_tiles", tiles).put("water_samples", water.size()).put("water_bodies", bodies)
            .put("shore_tiles", shore.size()).put("ignored_water_tiles", ignored)
            .put("min_body_tiles", MIN_BODY).put("sample_limit", LIMIT).put("sampled", tiles > LIMIT)
            .put("scope", "local_4_neighbor_water_tiles_only_no_ship_size_or_path_check");
    }

    public String report() {
        return Plans.toJson(reportJval());
    }
}
