package mcp.defense;

import arc.math.geom.Geometry;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;
import java.util.function.Predicate;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 只读全图情报包与侧路封墙 BFS 漏口验证。不修改世界状态或建造队列。 */
public final class MapSurvey {
    private static final Set<String> FIELDS = Set.of("include_ascii", "ore_limit", "verify_seals");
    private static final Set<String> SEAL_FIELDS = Set.of("x1", "y1", "x2", "y2");
    private static final int MAX_CELLS = 160_000;

    private MapSurvey() {}

    public static String survey(JsonValue args) {
        try {
            if (!GameGuards.inGame()) throw new IllegalArgumentException("not in game");
            if (args != null) Args.checkFields(args, FIELDS);
            boolean includeAscii = Args.optBool(args, "include_ascii", true);
            int oreLimit = Args.optInt(args, "ore_limit", 12, 1, 24);
            int w = world.width(), h = world.height();
            if ((long) w * h > MAX_CELLS) throw new IllegalArgumentException("map_too_large");

            CoreBuild core = GameGuards.activeCore();
            List<Tile> spawns = new ArrayList<>();
            if (spawner != null) {
                for (Tile t : spawner.getSpawns()) if (t != null) spawns.add(t);
            }
            int dropR = Math.round(state.rules.dropZoneRadius / tilesize);

            if (args != null && args.has("verify_seals")) {
                return verifySeals(args.get("verify_seals"), core, spawns, dropR, w, h).toString(Jformat.plain);
            }
            return fullReport(core, spawns, dropR, w, h, includeAscii, oreLimit).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return newObject().put("ok", false).put("dry_run", true).put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private record Cluster(int cx, int cy, int minX, int minY, int maxX, int maxY, int tiles) {}

    private static List<Cluster> findClusters(int w, int h, Predicate<Tile> pred, int minTiles) {
        boolean[] seen = new boolean[w * h];
        List<Cluster> out = new ArrayList<>();
        int[] dx = {1, -1, 0, 0}, dy = {0, 0, 1, -1};
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                if (seen[idx]) continue;
                Tile start = world.tile(x, y);
                if (start == null || !pred.test(start)) continue;
                seen[idx] = true;
                ArrayDeque<Tile> q = new ArrayDeque<>();
                q.add(start);
                long sx = 0, sy = 0;
                int cnt = 0, minX = x, minY = y, maxX = x, maxY = y;
                while (!q.isEmpty()) {
                    Tile cur = q.remove();
                    cnt++;
                    sx += cur.x;
                    sy += cur.y;
                    minX = Math.min(minX, cur.x);
                    minY = Math.min(minY, cur.y);
                    maxX = Math.max(maxX, cur.x);
                    maxY = Math.max(maxY, cur.y);
                    for (int d = 0; d < 4; d++) {
                        int nx = cur.x + dx[d], ny = cur.y + dy[d];
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                        int nidx = ny * w + nx;
                        if (seen[nidx]) continue;
                        Tile nt = world.tile(nx, ny);
                        if (nt != null && pred.test(nt)) {
                            seen[nidx] = true;
                            q.add(nt);
                        }
                    }
                }
                if (cnt >= minTiles) {
                    out.add(new Cluster(
                        (int) Math.round((double) sx / cnt),
                        (int) Math.round((double) sy / cnt),
                        minX, minY, maxX, maxY, cnt
                    ));
                }
            }
        }
        return out;
    }

    private static boolean barrier(int x, int y) {
        Tile t = world.tile(x, y);
        return t == null || t.solid() || (t.block() != Blocks.air && t.build == null) || t.floor().isDeep();
    }

    private static boolean groundPassable(int x, int y) {
        return !barrier(x, y);
    }

    private static boolean inDropZone(Tile t, List<Tile> spawns, float marginTiles) {
        if (t == null) return false;
        float limit = state.rules.dropZoneRadius + tilesize * marginTiles;
        for (Tile sp : spawns) {
            if (sp != null && t.within(sp, limit)) return true;
        }
        return false;
    }

    private static char oreChar(Tile t) {
        if (t.overlay() == Blocks.oreCopper) return 'C';
        if (t.overlay() == Blocks.oreLead) return 'L';
        if (t.overlay() == Blocks.oreCoal) return 'K';
        if (t.overlay() == Blocks.oreTitanium) return 'T';
        if (t.overlay() == Blocks.oreThorium) return 'H';
        if (t.overlay() == Blocks.oreScrap) return 'X';
        return 0;
    }

    private static boolean isUsefulDerelict(Building b) {
        return b.block.allowDerelictRepair && !state.rules.isBanned(b.block)
            && (b.block instanceof Drill || b.block instanceof Turret
                || b.block instanceof PowerNode || b.block instanceof PowerGenerator
                || b.block == Blocks.graphitePress || b.block == Blocks.mender);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static Cluster nearestSafeCluster(int x, int y, List<Cluster> clusters, List<Tile> spawns, int dropR, double maxDist) {
        Cluster best = null;
        double bestD = maxDist;
        for (Cluster c : clusters) {
            double d = Math.hypot(c.cx - x, c.cy - y);
            if (d > bestD) continue;
            double dSp = nearestDist(c.cx, c.cy, spawns);
            if (dSp >= 0 && dSp <= dropR) continue;
            bestD = d;
            best = c;
        }
        return best;
    }

    private static double nearestDist(int x, int y, List<Tile> pts) {
        double best = Double.POSITIVE_INFINITY;
        for (Tile p : pts) best = Math.min(best, Math.hypot(x - p.x, y - p.y));
        return Double.isFinite(best) ? Math.round(best * 10.0) / 10.0 : -1;
    }

    private static int[] measureCrossWidth(int cx, int cy, int dx, int dy) {
        int px = -dy, py = dx;
        if (px == 0 && py == 0) { px = 0; py = 1; }
        double len = Math.hypot(px, py);
        double ux = px / len, uy = py / len;
        int ax = cx, ay = cy, bx = cx, by = cy, stepsA = 0, stepsB = 0;
        for (int s = 1; s <= 40; s++) {
            int nx = (int) Math.round(cx + ux * s), ny = (int) Math.round(cy + uy * s);
            if (!groundPassable(nx, ny)) break;
            ax = nx; ay = ny; stepsA = s;
        }
        for (int s = 1; s <= 40; s++) {
            int nx = (int) Math.round(cx - ux * s), ny = (int) Math.round(cy - uy * s);
            if (!groundPassable(nx, ny)) break;
            bx = nx; by = ny; stepsB = s;
        }
        return new int[]{stepsA + stepsB + 1, bx, by, ax, ay};
    }

    private static Jval simplifyTiles(List<Tile> path, int maxPts) {
        Jval arr = newArray();
        if (path.isEmpty()) return arr;
        arr.add(EnemyRoutes.xy(path.get(0)));
        int last = path.size() - 1;
        for (int i = 1; i < last && arr.asArray().size < maxPts - 1; i++) {
            Tile a = path.get(i - 1), b = path.get(i), c = path.get(i + 1);
            if (a.x + c.x == 2 * b.x && a.y + c.y == 2 * b.y) continue;
            arr.add(EnemyRoutes.xy(b));
        }
        if (last > 0) arr.add(EnemyRoutes.xy(path.get(last)));
        return arr;
    }

    private static Jval fullReport(CoreBuild core, List<Tile> spawns, int dropR, int w, int h,
                                   boolean includeAscii, int oreLimit) {
        int refX = core != null ? core.tileX() : w / 2;
        int refY = core != null ? core.tileY() : h / 2;

        // 矿脉与资源概览
        var tiClusters = findClusters(w, h, t -> t.overlay() == Blocks.oreTitanium && !t.solid(), 6);
        var thClusters = findClusters(w, h, t -> t.overlay() == Blocks.oreThorium && !t.solid(), 6);
        var oreObj = newObject();
        List<Cluster> copperClusters = List.of();
        List<Cluster> coalClusters = List.of();
        for (var entry : List.of(
            Map.entry("copper", findClusters(w, h, t -> t.overlay() == Blocks.oreCopper && !t.solid(), 6)),
            Map.entry("lead", findClusters(w, h, t -> t.overlay() == Blocks.oreLead && !t.solid(), 6)),
            Map.entry("coal", findClusters(w, h, t -> t.overlay() == Blocks.oreCoal && !t.solid(), 6)),
            Map.entry("titanium", tiClusters),
            Map.entry("thorium", thClusters),
            Map.entry("scrap", findClusters(w, h, t -> t.overlay() == Blocks.oreScrap && !t.solid(), 6))
        )) {
            var list = new ArrayList<>(entry.getValue());
            list.sort(Comparator.comparingDouble(c -> Math.hypot(c.cx - refX, c.cy - refY)));
            if (entry.getKey().equals("copper")) copperClusters = list;
            if (entry.getKey().equals("coal")) coalClusters = list;
            Jval arr = newArray();
            for (int i = 0; i < Math.min(oreLimit, list.size()); i++) {
                Cluster c = list.get(i);
                arr.add(newObject()
                    .put("cx", c.cx).put("cy", c.cy)
                    .put("bbox", newArray().add(c.minX).add(c.minY).add(c.maxX).add(c.maxY))
                    .put("tiles", c.tiles)
                    .put("dist_core", Math.round(Math.hypot(c.cx - refX, c.cy - refY) * 10.0) / 10.0)
                    .put("dist_nearest_spawn", nearestDist(c.cx, c.cy, spawns)));
            }
            oreObj.put(entry.getKey(), arr);
        }

        var sandList = findClusters(w, h, t -> !t.solid() && !t.floor().isDeep() && t.floor().itemDrop == Items.sand, 25);
        sandList.sort(Comparator.comparingDouble(c -> Math.hypot(c.cx - refX, c.cy - refY)));
        Jval sandArr = newArray();
        for (int i = 0; i < Math.min(8, sandList.size()); i++) {
            Cluster c = sandList.get(i);
            sandArr.add(newObject()
                .put("cx", c.cx).put("cy", c.cy)
                .put("bbox", newArray().add(c.minX).add(c.minY).add(c.maxX).add(c.maxY))
                .put("tiles", c.tiles)
                .put("dist_core", Math.round(Math.hypot(c.cx - refX, c.cy - refY) * 10.0) / 10.0));
        }

        var waterList = findClusters(w, h, t -> !t.floor().isDeep() && t.floor().liquidDrop != null && !t.solid(), 10);
        waterList.sort(Comparator.comparingDouble(c -> Math.hypot(c.cx - refX, c.cy - refY)));
        Jval waterArr = newArray();
        for (int i = 0; i < Math.min(8, waterList.size()); i++) {
            Cluster c = waterList.get(i);
            double bestCoal = Double.POSITIVE_INFINITY;
            Jval coalAt = NULL;
            for (Cluster co : coalClusters) {
                double d = Math.hypot(c.cx - co.cx, c.cy - co.cy);
                if (d < bestCoal) {
                    bestCoal = d;
                    coalAt = newArray().add(co.cx).add(co.cy);
                }
            }
            waterArr.add(newObject()
                .put("cx", c.cx).put("cy", c.cy)
                .put("bbox", newArray().add(c.minX).add(c.minY).add(c.maxX).add(c.maxY))
                .put("tiles", c.tiles)
                .put("dist_core", Math.round(Math.hypot(c.cx - refX, c.cy - refY) * 10.0) / 10.0)
                .put("nearest_coal", coalAt)
                .put("dist_coal", Double.isFinite(bestCoal) ? Math.round(bestCoal * 10.0) / 10.0 : -1));
        }

        // 废墟汇总
        int derelictTotal = 0, usefulCount = 0;
        Map<String, Integer> usefulCounts = new TreeMap<>();
        Jval usefulSamples = newArray();
        Set<Long> derelictTiles = new HashSet<>();
        for (Building b : Groups.build) {
            if (b.team != Team.derelict || !GameGuards.visible(b.tile)) continue;
            derelictTotal++;
            b.tile.getLinkedTiles(t -> derelictTiles.add(((long) t.y << 16) | t.x));
            if (isUsefulDerelict(b)) {
                usefulCount++;
                usefulCounts.merge(b.block.name, 1, Integer::sum);
                if (usefulSamples.asArray().size < 24) {
                    usefulSamples.add(newObject()
                        .put("x", b.tileX()).put("y", b.tileY()).put("block", b.block.name));
                }
            }
        }
        Jval usefulByBlock = newObject();
        usefulCounts.forEach(usefulByBlock::put);

        // 原版流场路线、沿线天然狭口与迭代前沿最小割
        Jval groundArr = newArray(), navalArr = newArray(), chokesArr = newArray(), frontsArr = newArray();
        Set<Long> routePixels = new HashSet<>();
        boolean[] cutBlocked = new boolean[w * h];
        List<List<Cut>> allSpawnCuts = new ArrayList<>();
        if (core != null) {
            for (Tile sp : spawns) {
                double spawnToCore = Math.hypot(sp.x - core.tileX(), sp.y - core.tileY());
                double minCoreDist = Math.min(40.0, spawnToCore * 0.35);
                var gRoutes = new EnemyRoutes(false, sp, core.tile);
                if (!gRoutes.routes.isEmpty()) {
                    var r = gRoutes.routes.get(0);
                    groundArr.add(newObject()
                        .put("start", EnemyRoutes.xy(sp))
                        .put("steps", Math.max(0, r.tiles().size() - 1))
                        .put("stop", r.stop())
                        .put("waypoints", simplifyTiles(r.tiles(), 64)));
                    int lastX = -999, lastY = -999;
                    for (int i = 0; i < r.tiles().size(); i++) {
                        Tile cur = r.tiles().get(i);
                        routePixels.add(((long) cur.y << 16) | cur.x);
                        if (i % 4 != 0 || i + 1 >= r.tiles().size()) continue;
                        double distSpawn = Math.hypot(cur.x - sp.x, cur.y - sp.y);
                        double distCore = Math.hypot(cur.x - core.tileX(), cur.y - core.tileY());
                        if (distSpawn <= dropR + 4 || Math.hypot(cur.x - lastX, cur.y - lastY) < 7) continue;
                        if (spawnToCore > 50 && distCore < minCoreDist) continue;
                        Tile nxt = r.tiles().get(Math.min(r.tiles().size() - 1, i + 2));
                        int[] cw = measureCrossWidth(cur.x, cur.y, nxt.x - cur.x, nxt.y - cur.y);
                        if (cw[0] <= 24) {
                            Tile prev = r.tiles().get(Math.max(0, i - 3));
                            int fx = prev.x - cur.x, fy = prev.y - cur.y;
                            int facing = Math.abs(fx) >= Math.abs(fy) ? (fx >= 0 ? 0 : 2) : (fy >= 0 ? 1 : 3);
                            int recW = Math.max(4, Math.min(12, cw[0]));
                            Cluster nearCu = nearestSafeCluster(cur.x, cur.y, copperClusters, spawns, dropR, 56);
                            Cluster nearCo = nearestSafeCluster(cur.x, cur.y, coalClusters, spawns, dropR, 56);
                            double dCu = nearCu == null ? -1 : round1(Math.hypot(cur.x - nearCu.cx, cur.y - nearCu.cy));
                            double dCo = nearCo == null ? -1 : round1(Math.hypot(cur.x - nearCo.cx, cur.y - nearCo.cy));
                            double dSp = round1(distSpawn);
                            double dCore = round1(distCore);
                            Jval sealSeg = newObject().put("x1", cw[1]).put("y1", cw[2]).put("x2", cw[3]).put("y2", cw[4]);
                            Jval cuJval = nearCu == null ? NULL : newObject().put("x", nearCu.cx).put("y", nearCu.cy).put("dist", dCu);
                            Jval coJval = nearCo == null ? NULL : newObject().put("x", nearCo.cx).put("y", nearCo.cy).put("dist", dCo);
                            chokesArr.add(newObject()
                                .put("x", cur.x).put("y", cur.y)
                                .put("width", cw[0])
                                .put("recommended_width", recW)
                                .put("facing", facing)
                                .put("seal_segment", sealSeg)
                                .put("nearest_copper", cuJval)
                                .put("nearest_coal", coJval)
                                .put("end_a", newArray().add(cw[1]).add(cw[2]))
                                .put("end_b", newArray().add(cw[3]).add(cw[4]))
                                .put("dist_spawn", dSp)
                                .put("dist_core", dCore));
                            lastX = cur.x;
                            lastY = cur.y;
                        }
                    }
                }
                allSpawnCuts.add(computeSpawnCuts(sp, core, spawns, dropR, cutBlocked,
                    copperClusters, coalClusters, w, h, minCoreDist));
                var nRoutes = new EnemyRoutes(true, sp, core.tile);
                if (!nRoutes.routes.isEmpty()) {
                    var r = nRoutes.routes.get(0);
                    navalArr.add(newObject()
                        .put("start", EnemyRoutes.xy(sp))
                        .put("steps", Math.max(0, r.tiles().size() - 1))
                        .put("stop", r.stop())
                        .put("waypoints", simplifyTiles(r.tiles(), 48)));
                }
            }
        }

        boolean forwardSealsVerified = core != null && !spawns.isEmpty();
        if (forwardSealsVerified) {
            for (Tile sp : spawns) {
                if (bfsPath(sp.x, sp.y, core.tileX(), core.tileY(), cutBlocked, w, h) != null) {
                    forwardSealsVerified = false;
                    break;
                }
            }
        }
        Set<SealSeg> recSealsSet = new LinkedHashSet<>();
        for (List<Cut> spawnCuts : allSpawnCuts) {
            if (spawnCuts.isEmpty()) continue;
            FrontFit hold = pickHoldFront(spawnCuts, spawns);
            Jval wingArr = newArray();
            for (SealSeg ws : wingSeals(hold)) {
                wingArr.add(sealJval(ws));
                recSealsSet.add(ws);
            }
            Cut hc = hold.cut();
            frontsArr.add(newObject()
                .put("spawn", EnemyRoutes.xy(hc.spawn()))
                .put("x", hold.fx()).put("y", hold.fy())
                .put("facing", hc.facing())
                .put("width", hold.frontWidth())
                .put("recommended_turret", hc.copper() != null ? "duo" : (hc.coal() != null ? "hail" : "duo"))
                .put("seal_segment", sealJval(new SealSeg(hc.ax(), hc.ay(), hc.bx(), hc.by())))
                .put("wing_seals", wingArr)
                .put("nearest_copper", hc.copper() == null ? NULL : newObject().put("x", hc.copper().cx).put("y", hc.copper().cy).put("dist", round1(hc.copperDist())))
                .put("nearest_coal", hc.coal() == null ? NULL : newObject().put("x", hc.coal().cx).put("y", hc.coal().cy).put("dist", round1(hc.coalDist())))
                .put("dist_spawn", round1(hc.distSpawn()))
                .put("dist_core", round1(hc.distCore())));
            for (Cut c : spawnCuts) {
                if (c != hc) recSealsSet.add(new SealSeg(c.ax(), c.ay(), c.bx(), c.by()));
            }
        }
        Jval recSealsArr = newArray();
        for (SealSeg seg : recSealsSet) recSealsArr.add(sealJval(seg));

        // 波次节奏摘要
        int winWave = state.rules.winWave > 0 ? state.rules.winWave : 30;
        int maxW = Math.min(winWave, 50);
        int firstAir = -1, firstNaval = -1;
        boolean hasNaval = false;
        Jval keyWaves = newArray();
        for (int wave = 1; wave <= maxW; wave++) {
            int g = 0, n = 0, a = 0;
            Map<String, Integer> types = new TreeMap<>();
            if (state.rules.spawns != null) {
                for (var grp : state.rules.spawns) {
                    if (grp == null || grp.type == null) continue;
                    int cnt = grp.copy().getSpawned(wave - 1);
                    if (cnt <= 0) continue;
                    int k = grp.spawn == -1 ? Math.max(1, spawns.size()) : 1;
                    if (grp.type.flying) a += cnt * k;
                    else if (grp.type.naval) n += cnt * k;
                    else g += cnt * k;
                    types.merge(grp.type.name, cnt * k, Integer::sum);
                }
            }
            if (a > 0 && firstAir < 0) firstAir = wave;
            if (n > 0) {
                hasNaval = true;
                if (firstNaval < 0) firstNaval = wave;
            }
            if (wave <= 10 || wave % 5 == 0 || wave == maxW) {
                Jval uObj = newObject();
                types.forEach(uObj::put);
                keyWaves.add(newObject().put("wave", wave).put("ground", g).put("naval", n).put("air", a).put("units", uObj));
            }
        }
        Jval wavesSummary = newObject()
            .put("win_wave", winWave)
            .put("has_naval_waves", hasNaval)
            .put("first_air_wave", firstAir < 0 ? NULL : valueOf(firstAir))
            .put("first_naval_wave", firstNaval < 0 ? NULL : valueOf(firstNaval))
            .put("key_waves", keyWaves);

        Jval spArr = newArray();
        for (Tile sp : spawns) spArr.add(EnemyRoutes.xy(sp));

        Jval out = newObject()
            .put("ok", true)
            .put("dry_run", true)
            .put("map_size", newArray().add(w).add(h))
            .put("core", core == null ? NULL : EnemyRoutes.xy(core.tile))
            .put("spawns", spArr)
            .put("drop_zone_radius_tiles", dropR)
            .put("win_wave", winWave)
            .put("has_titanium", !tiClusters.isEmpty())
            .put("has_thorium", !thClusters.isEmpty())
            .put("waves_summary", wavesSummary)
            .put("ground_routes", groundArr)
            .put("naval_routes", navalArr)
            .put("chokepoints", chokesArr)
            .put("recommended_fronts", frontsArr)
            .put("recommended_seals", recSealsArr)
            .put("forward_seals_verified", forwardSealsVerified)
            .put("ore_clusters", oreObj)
            .put("sand_flats", sandArr)
            .put("shallow_water", waterArr)
            .put("derelicts", newObject()
                .put("total", derelictTotal)
                .put("useful_count", usefulCount)
                .put("useful_by_block", usefulByBlock)
                .put("useful_samples", usefulSamples));

        if (includeAscii) {
            out.put("ascii_legend", "@=core S=spawn *=ground_route #=solid ~=deep w=shallow C=copper L=lead K=coal T=titanium H=thorium X=scrap R=ruin s=sand .=land");
            out.put("ascii_map", buildAscii(w, h, core, spawns, routePixels, derelictTiles));
        }
        return out;
    }

    private static Jval buildAscii(int w, int h, CoreBuild core, List<Tile> spawns,
                                   Set<Long> routePixels, Set<Long> derelictTiles) {
        int step = Math.max(1, (int) Math.ceil(Math.max(w, h) / 60.0));
        int cols = (w + step - 1) / step;
        int rows = (h + step - 1) / step;
        int half = step * step / 2 + 1;
        Jval lines = newArray();

        StringBuilder hdr = new StringBuilder("    ");
        for (int cx = 0; cx < cols; cx++) {
            int x = cx * step;
            hdr.append(x % 50 == 0 ? String.valueOf((x / 10) % 10) : (x % 10 == 0 ? '+' : ' '));
        }
        lines.add(hdr.toString());

        for (int ry = rows - 1; ry >= 0; ry--) {
            int y0 = ry * step;
            StringBuilder row = new StringBuilder(String.format("%3d|", y0));
            for (int cx = 0; cx < cols; cx++) {
                int x0 = cx * step;
                boolean hasCore = false, hasSpawn = false, hasRoute = false;
                int solid = 0, deep = 0, water = 0, sand = 0, ru = 0;
                int cu = 0, le = 0, co = 0, ti = 0, th = 0, sc = 0;
                for (int y = y0; y < Math.min(h, y0 + step); y++) {
                    for (int x = x0; x < Math.min(w, x0 + step); x++) {
                        if (core != null && x == core.tileX() && y == core.tileY()) hasCore = true;
                        for (Tile sp : spawns) if (Math.abs(x - sp.x) <= step / 2 && Math.abs(y - sp.y) <= step / 2) hasSpawn = true;
                        long key = ((long) y << 16) | x;
                        if (routePixels.contains(key)) hasRoute = true;
                        if (derelictTiles.contains(key)) ru++;
                        Tile t = world.tile(x, y);
                        char oc = oreChar(t);
                        switch (oc) {
                            case 'C' -> cu++;
                            case 'L' -> le++;
                            case 'K' -> co++;
                            case 'T' -> ti++;
                            case 'H' -> th++;
                            case 'X' -> sc++;
                            default -> {}
                        }
                        if (t.solid() || (t.block() != Blocks.air && t.build == null)) solid++;
                        else if (t.floor().isDeep()) deep++;
                        else if (t.floor().liquidDrop != null) water++;
                        else if (t.floor().itemDrop == Items.sand) sand++;
                    }
                }
                char ch = '.';
                if (hasCore) ch = '@';
                else if (hasSpawn) ch = 'S';
                else if (hasRoute) ch = '*';
                else if (solid >= half) ch = '#';
                else if (deep >= half) ch = '~';
                else if (water >= Math.max(2, half / 2)) ch = 'w';
                else if (cu >= Math.max(1, step)) ch = 'C';
                else if (le >= Math.max(1, step)) ch = 'L';
                else if (co >= Math.max(1, step)) ch = 'K';
                else if (ti >= Math.max(1, step)) ch = 'T';
                else if (th >= Math.max(1, step)) ch = 'H';
                else if (sc >= Math.max(1, step)) ch = 'X';
                else if (ru >= 2) ch = 'R';
                else if (sand >= half) ch = 's';
                row.append(ch);
            }
            lines.add(row.toString());
        }
        return lines;
    }

    private record SealSeg(int x1, int y1, int x2, int y2) {}
    private record Cut(Tile spawn, boolean horiz, int axisCoord, int spanMin, int spanMax, int spanWidth,
                       int ax, int ay, int bx, int by, int mx, int my, int facing,
                       Cluster copper, double copperDist, Cluster coal, double coalDist,
                       double distSpawn, double distCore, double score) {}
    private record FrontFit(Cut cut, int fx, int fy, int frontWidth, int frontMin, int frontMax,
                            int backClear, double holdScore) {}

    private static Jval sealJval(SealSeg seg) {
        return newObject().put("x1", seg.x1).put("y1", seg.y1).put("x2", seg.x2).put("y2", seg.y2);
    }

    // 迭代沿 BFS 最短路切正交前沿狭口并标记阻塞，自动发现绕行侧路。
    private static List<Cut> computeSpawnCuts(Tile sp, CoreBuild core, List<Tile> spawns, int dropR,
                                              boolean[] cutBlocked, List<Cluster> copperClusters,
                                              List<Cluster> coalClusters, int w, int h, double minCoreDist) {
        List<Cut> cuts = new ArrayList<>();
        for (int iter = 0; iter < 4; iter++) {
            List<Tile> path = bfsPath(sp.x, sp.y, core.tileX(), core.tileY(), cutBlocked, w, h);
            if (path == null) break;
            Cut cut = findBestCut(sp, core, spawns, dropR, path, cutBlocked, copperClusters, coalClusters, w, h, minCoreDist);
            if (cut == null && minCoreDist > 8.0) {
                cut = findBestCut(sp, core, spawns, dropR, path, cutBlocked, copperClusters, coalClusters, w, h, 8.0);
            }
            if (cut == null) break;
            cuts.add(cut);
            markThick(cutBlocked, cut.ax, cut.ay, cut.bx, cut.by, w, h);
        }
        return cuts;
    }

    private static Cut findBestCut(Tile sp, CoreBuild core, List<Tile> spawns, int dropR, List<Tile> path,
                                   boolean[] cutBlocked, List<Cluster> copperClusters, List<Cluster> coalClusters,
                                   int w, int h, double coreFloor) {
        Cut bestNarrow = null, bestWide = null;
        for (int i = 0; i < path.size(); i += 2) {
            Tile cur = path.get(i);
            if (inDropZone(cur, spawns, 2f)) continue;
            if (Math.hypot(cur.x - core.tileX(), cur.y - core.tileY()) < coreFloor) continue;
            Tile prev = path.get(Math.max(0, i - 3));
            Tile next = path.get(Math.min(path.size() - 1, i + 3));
            for (boolean horiz : new boolean[]{true, false}) {
                int[] neg = walkAxis(cur.x, cur.y, horiz ? -1 : 0, horiz ? 0 : -1, cutBlocked, spawns, w, h, 36);
                int[] pos = walkAxis(cur.x, cur.y, horiz ? 1 : 0, horiz ? 0 : 1, cutBlocked, spawns, w, h, 36);
                if (neg[3] != 1 || pos[3] != 1) continue;
                int spanWidth = neg[2] + pos[2] + 1;
                int ax = horiz ? neg[0] : cur.x;
                int ay = horiz ? cur.y : neg[1];
                int bx = horiz ? pos[0] : cur.x;
                int by = horiz ? cur.y : pos[1];
                int spanMin = horiz ? ax : ay;
                int spanMax = horiz ? bx : by;
                int axisCoord = horiz ? cur.y : cur.x;
                int mx = (ax + bx) / 2;
                int my = (ay + by) / 2;
                int facing;
                if (horiz) {
                    int dy = prev.y - next.y;
                    if (dy == 0) dy = sp.y - core.tileY();
                    facing = dy >= 0 ? 1 : 3;
                } else {
                    int dx = prev.x - next.x;
                    if (dx == 0) dx = sp.x - core.tileX();
                    facing = dx >= 0 ? 0 : 2;
                }
                Cluster nearCu = nearestSafeCluster(mx, my, copperClusters, spawns, dropR, 56);
                Cluster nearCo = nearestSafeCluster(mx, my, coalClusters, spawns, dropR, 56);
                double dCu = nearCu == null ? -1 : Math.hypot(mx - nearCu.cx, my - nearCu.cy);
                double dCo = nearCo == null ? -1 : Math.hypot(mx - nearCo.cx, my - nearCo.cy);
                boolean hasOre = nearCu != null || nearCo != null;
                double dSp = Math.hypot(mx - sp.x, my - sp.y);
                double dCore = Math.hypot(mx - core.tileX(), my - core.tileY());
                double score = spanWidth * 3.5 + dSp * 0.65 - (spanWidth <= 14 ? 10.0 : 0.0) - (hasOre ? 8.0 : 0.0);
                Cut cand = new Cut(sp, horiz, axisCoord, spanMin, spanMax, spanWidth,
                    ax, ay, bx, by, mx, my, facing, nearCu, dCu, nearCo, dCo, dSp, dCore, score);
                if (spanWidth <= 32) {
                    if (bestNarrow == null || cand.score < bestNarrow.score) bestNarrow = cand;
                } else {
                    if (bestWide == null || cand.score < bestWide.score) bestWide = cand;
                }
            }
        }
        return bestNarrow != null ? bestNarrow : bestWide;
    }

    private static int[] walkAxis(int cx, int cy, int dx, int dy, boolean[] cutBlocked,
                                  List<Tile> spawns, int w, int h, int maxSteps) {
        int lastX = cx, lastY = cy, steps = 0;
        for (int s = 1; s <= maxSteps; s++) {
            int nx = cx + dx * s, ny = cy + dy * s;
            if (nx < 0 || ny < 0 || nx >= w || ny >= h || barrier(nx, ny) || cutBlocked[ny * w + nx]) {
                return new int[]{lastX, lastY, steps, 1};
            }
            if (inDropZone(world.tile(nx, ny), spawns, 1.5f)) {
                return new int[]{lastX, lastY, steps, 0};
            }
            lastX = nx;
            lastY = ny;
            steps = s;
        }
        return new int[]{lastX, lastY, steps, 0};
    }

    private static FrontFit pickHoldFront(List<Cut> cuts, List<Tile> spawns) {
        FrontFit bestPreferred = null, bestAny = null;
        for (Cut cut : cuts) {
            FrontFit fit = fitFront(cut, spawns);
            boolean preferred = cut.spanWidth >= 4 && fit.backClear >= 16;
            if (preferred && (bestPreferred == null || fit.holdScore < bestPreferred.holdScore)) {
                bestPreferred = fit;
            }
            if (bestAny == null || fit.holdScore < bestAny.holdScore) {
                bestAny = fit;
            }
        }
        return bestPreferred != null ? bestPreferred : bestAny;
    }

    private static FrontFit fitFront(Cut cut, List<Tile> spawns) {
        int frontWidth = Math.max(4, Math.min(12, cut.spanWidth));
        int beltRot = (cut.facing + 1) % 4;
        int lx = Geometry.d4x(beltRot), ly = Geometry.d4y(beltRot);
        int bx = -Geometry.d4x(cut.facing), by = -Geometry.d4y(cut.facing);
        int startK = -(frontWidth / 2), endK = startK + frontWidth - 1;
        int bestFx = cut.mx, bestFy = cut.my, bestMin = cut.spanMin, bestMax = cut.spanMax, bestBack = -1;
        double bestCenterDiff = Double.POSITIVE_INFINITY;

        if (cut.spanWidth <= frontWidth) {
            int pA = cut.horiz ? cut.mx + lx * startK : cut.my + ly * startK;
            int pB = cut.horiz ? cut.mx + lx * endK : cut.my + ly * endK;
            bestMin = Math.min(pA, pB);
            bestMax = Math.max(pA, pB);
            bestBack = countBackClear(cut, bestMin, bestMax, bx, by, spawns);
        } else {
            double mid = (cut.spanMin + cut.spanMax) / 2.0;
            for (int wStart = cut.spanMin; wStart <= cut.spanMax - frontWidth + 1; wStart++) {
                int wEnd = wStart + frontWidth - 1;
                int fx = cut.horiz ? (lx > 0 ? wStart - startK : wStart + endK) : cut.axisCoord;
                int fy = cut.horiz ? cut.axisCoord : (ly > 0 ? wStart - startK : wStart + endK);
                int back = countBackClear(cut, wStart, wEnd, bx, by, spawns);
                double centerDiff = Math.abs(wStart + (frontWidth - 1) / 2.0 - mid);
                if (back > bestBack || (back == bestBack && centerDiff < bestCenterDiff)) {
                    bestBack = back;
                    bestCenterDiff = centerDiff;
                    bestFx = fx;
                    bestFy = fy;
                    bestMin = wStart;
                    bestMax = wEnd;
                }
            }
        }
        boolean hasOre = cut.copper != null || cut.coal != null;
        double holdScore = (hasOre ? 0.0 : 40.0) + cut.distSpawn * 0.3 + Math.abs(cut.spanWidth - 10) * 1.5;
        return new FrontFit(cut, bestFx, bestFy, frontWidth, bestMin, bestMax, bestBack, holdScore);
    }

    private static int countBackClear(Cut cut, int wStart, int wEnd, int bx, int by, List<Tile> spawns) {
        int clear = 0;
        for (int r = 0; r <= 4; r++) {
            for (int pos = wStart; pos <= wEnd; pos++) {
                int tx = cut.horiz ? pos + bx * r : cut.axisCoord + bx * r;
                int ty = cut.horiz ? cut.axisCoord + by * r : pos + by * r;
                Tile t = world.tile(tx, ty);
                if (t != null && !barrier(tx, ty) && t.block() == Blocks.air && !inDropZone(t, spawns, 1.5f)) {
                    clear++;
                }
            }
        }
        return clear;
    }

    private static List<SealSeg> wingSeals(FrontFit hold) {
        Cut c = hold.cut;
        List<SealSeg> out = new ArrayList<>();
        if (c.horiz) {
            if (c.spanMin < hold.frontMin) out.add(new SealSeg(c.spanMin, c.axisCoord, hold.frontMin - 1, c.axisCoord));
            if (hold.frontMax < c.spanMax) out.add(new SealSeg(hold.frontMax + 1, c.axisCoord, c.spanMax, c.axisCoord));
        } else {
            if (c.spanMin < hold.frontMin) out.add(new SealSeg(c.axisCoord, c.spanMin, c.axisCoord, hold.frontMin - 1));
            if (hold.frontMax < c.spanMax) out.add(new SealSeg(c.axisCoord, hold.frontMax + 1, c.axisCoord, c.spanMax));
        }
        return out;
    }

    private static Jval verifySeals(JsonValue arr, CoreBuild core, List<Tile> spawns, int dropR, int w, int h) {
        if (core == null) throw new IllegalArgumentException("no_core");
        if (arr == null || !arr.isArray() || arr.size < 1 || arr.size > 12) {
            throw new IllegalArgumentException("verify_seals must be an array of 1..12 segments");
        }
        List<SealSeg> segs = new ArrayList<>();
        boolean[] blocked = new boolean[w * h];
        Jval segReports = newArray();

        for (JsonValue item : arr) {
            Args.checkFields(item, SEAL_FIELDS);
            int x1 = Args.reqInt(item, "x1"), y1 = Args.reqInt(item, "y1");
            int x2 = Args.reqInt(item, "x2"), y2 = Args.reqInt(item, "y2");
            if (world.tile(x1, y1) == null || world.tile(x2, y2) == null) {
                throw new IllegalArgumentException("seal segment outside map");
            }
            segs.add(new SealSeg(x1, y1, x2, y2));
            markThick(blocked, x1, y1, x2, y2, w, h);

            boolean inDrop = false;
            for (Tile sp : spawns) {
                if (Math.hypot(x1 - sp.x, y1 - sp.y) <= dropR || Math.hypot(x2 - sp.x, y2 - sp.y) <= dropR) {
                    inDrop = true;
                }
            }
            boolean startHit = hitsBarrier(x1, y1);
            boolean endHit = hitsBarrier(x2, y2);
            int[] snapStart = startHit ? new int[]{x1, y1} : snapOut(x1, y1, x1 - x2, y1 - y2, w, h);
            int[] snapEnd = endHit ? new int[]{x2, y2} : snapOut(x2, y2, x2 - x1, y2 - y1, w, h);
            segReports.add(newObject()
                .put("from", newArray().add(x1).add(y1))
                .put("to", newArray().add(x2).add(y2))
                .put("in_drop_zone", inDrop)
                .put("start_hits_barrier", startHit)
                .put("end_hits_barrier", endHit)
                .put("suggested_snap", newArray().add(snapStart[0]).add(snapStart[1]).add(snapEnd[0]).add(snapEnd[1])));
        }

        boolean sealedAll = true;
        Jval perSpawn = newArray();
        for (Tile sp : spawns) {
            List<Tile> path = bfsPath(sp.x, sp.y, core.tileX(), core.tileY(), blocked, w, h);
            boolean reachable = path != null;
            if (reachable) sealedAll = false;
            Jval row = newObject()
                .put("spawn", EnemyRoutes.xy(sp))
                .put("reachable", reachable)
                .put("steps", reachable ? path.size() - 1 : 0);
            if (reachable) {
                row.put("leaked_waypoints", simplifyTiles(path, 40));
                int[] hint = nearestLeak(path, segs);
                row.put("leak_hint", hint == null ? NULL : newArray().add(hint[0]).add(hint[1]));
            } else {
                row.put("leaked_waypoints", newArray()).put("leak_hint", NULL);
            }
            perSpawn.add(row);
        }

        return newObject()
            .put("ok", true)
            .put("dry_run", true)
            .put("sealed_completely", sealedAll)
            .put("core", EnemyRoutes.xy(core.tile))
            .put("seal_segments", segReports)
            .put("per_spawn", perSpawn);
    }

    private static boolean hitsBarrier(int x, int y) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (barrier(x + dx, y + dy)) return true;
            }
        }
        return false;
    }

    private static int[] snapOut(int x, int y, int dirX, int dirY, int w, int h) {
        if (dirX == 0 && dirY == 0) return new int[]{x, y};
        double len = Math.hypot(dirX, dirY);
        double ux = dirX / len, uy = dirY / len;
        int bestX = x, bestY = y;
        for (int s = 1; s <= 8; s++) {
            int nx = Math.max(0, Math.min(w - 1, (int) Math.round(x + ux * s)));
            int ny = Math.max(0, Math.min(h - 1, (int) Math.round(y + uy * s)));
            bestX = nx;
            bestY = ny;
            if (hitsBarrier(nx, ny) || nx == 0 || ny == 0 || nx == w - 1 || ny == h - 1) break;
        }
        return new int[]{bestX, bestY};
    }

    private static void markThick(boolean[] blocked, int x0, int y0, int x1, int y1, int w, int h) {
        int dx = Math.abs(x1 - x0), dy = Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1, sy = y0 < y1 ? 1 : -1;
        int err = dx - dy, x = x0, y = y0;
        while (true) {
            if (x >= 0 && y >= 0 && x < w && y < h) blocked[y * w + x] = true;
            if (x == x1 && y == y1) break;
            int e2 = 2 * err;
            if (e2 > -dy) { err -= dy; x += sx; }
            if (e2 < dx) { err += dx; y += sy; }
        }
    }

    private static List<Tile> bfsPath(int sx, int sy, int gx, int gy, boolean[] blocked, int w, int h) {
        int[] prev = new int[w * h];
        Arrays.fill(prev, -1);
        int startIdx = sy * w + sx;
        prev[startIdx] = startIdx;
        ArrayDeque<Integer> q = new ArrayDeque<>();
        q.add(startIdx);
        int[] dxs = {1, -1, 0, 0, 1, -1, 1, -1};
        int[] dys = {0, 0, 1, -1, 1, 1, -1, -1};
        int found = -1;
        while (!q.isEmpty()) {
            int cur = q.remove();
            int cx = cur % w, cy = cur / w;
            if (Math.abs(cx - gx) <= 2 && Math.abs(cy - gy) <= 2) {
                found = cur;
                break;
            }
            for (int d = 0; d < 8; d++) {
                int dx = dxs[d], dy = dys[d];
                int nx = cx + dx, ny = cy + dy;
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int nidx = ny * w + nx;
                if (prev[nidx] != -1 || blocked[nidx] || barrier(nx, ny)) continue;
                if (dx != 0 && dy != 0) {
                    if (blocked[cy * w + (cx + dx)] || blocked[(cy + dy) * w + cx]
                        || barrier(cx + dx, cy) || barrier(cx, cy + dy)) continue;
                }
                prev[nidx] = cur;
                q.add(nidx);
            }
        }
        if (found < 0) return null;
        List<Tile> out = new ArrayList<>();
        int cur = found;
        while (cur != startIdx) {
            out.add(world.tile(cur % w, cur / w));
            cur = prev[cur];
        }
        out.add(world.tile(sx, sy));
        Collections.reverse(out);
        return out;
    }

    private static int[] nearestLeak(List<Tile> path, List<SealSeg> segs) {
        double best = Double.POSITIVE_INFINITY;
        int[] bestPt = null;
        for (Tile t : path) {
            for (SealSeg s : segs) {
                double d = pointToSegDist(t.x, t.y, s.x1, s.y1, s.x2, s.y2);
                if (d < best) {
                    best = d;
                    bestPt = new int[]{t.x, t.y};
                }
            }
        }
        return bestPt;
    }

    private static double pointToSegDist(int px, int py, int x1, int y1, int x2, int y2) {
        double vx = x2 - x1, vy = y2 - y1;
        double wx = px - x1, wy = py - y1;
        double c1 = vx * wx + vy * wy;
        if (c1 <= 0) return Math.hypot(px - x1, py - y1);
        double c2 = vx * vx + vy * vy;
        if (c2 <= c1) return Math.hypot(px - x2, py - y2);
        double t = c1 / c2;
        return Math.hypot(px - (x1 + t * vx), py - (y1 + t * vy));
    }
}
