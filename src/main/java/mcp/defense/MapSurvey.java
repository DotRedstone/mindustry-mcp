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
            int oreLimit = Args.optInt(args, "ore_limit", 32, 1, 64);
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

    record Cluster(int cx, int cy, int minX, int minY, int maxX, int maxY, int tiles) {}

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

    static boolean barrier(int x, int y) {
        Tile t = world.tile(x, y);
        return t == null || t.solid() || (t.block() != Blocks.air && t.build == null) || t.floor().isDeep();
    }

    private static boolean groundPassable(int x, int y) {
        return !barrier(x, y);
    }

    static boolean inDropZone(Tile t, List<Tile> spawns, float marginTiles) {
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

        // 矿脉与资源概览（先收集矿簇供最小割评估，再回填 safe_zone）
        var tiClusters = findClusters(w, h, t -> t.overlay() == Blocks.oreTitanium && !t.solid(), 6);
        var thClusters = findClusters(w, h, t -> t.overlay() == Blocks.oreThorium && !t.solid(), 6);
        List<Map.Entry<String, List<Cluster>>> oreEntries = new ArrayList<>();
        List<Cluster> copperClusters = List.of();
        List<Cluster> leadClusters = List.of();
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
            if (entry.getKey().equals("lead")) leadClusters = list;
            if (entry.getKey().equals("coal")) coalClusters = list;
            oreEntries.add(Map.entry(entry.getKey(), list));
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

        // 原版流场路线、沿线天然狭口与 8 邻接 Dinic 全局最小点割
        Jval groundArr = newArray(), navalArr = newArray(), chokesArr = newArray(), frontsArr = newArray();
        Set<Long> routePixels = new HashSet<>();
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

        ForwardMinCut.Result minCut = ForwardMinCut.solve(core, spawns, dropR, copperClusters, coalClusters, w, h);
        boolean forwardSealsVerified = minCut.verified();
        boolean[] safeMask = minCut.safeMask();
        for (var fr : minCut.fronts()) {
            Jval wingArr = newArray();
            for (SealSeg ws : fr.wingSeals()) wingArr.add(sealJval(ws));
            frontsArr.add(newObject()
                .put("spawn", EnemyRoutes.xy(fr.spawn()))
                .put("x", fr.x()).put("y", fr.y())
                .put("facing", fr.facing())
                .put("width", fr.width())
                .put("recommended_turret", fr.copper() != null ? "duo" : (fr.coal() != null ? "hail" : "duo"))
                .put("seal_segment", sealJval(fr.sealSegment()))
                .put("wing_seals", wingArr)
                .put("nearest_copper", fr.copper() == null ? NULL : newObject().put("x", fr.copper().cx).put("y", fr.copper().cy).put("dist", round1(fr.copperDist())))
                .put("nearest_coal", fr.coal() == null ? NULL : newObject().put("x", fr.coal().cx).put("y", fr.coal().cy).put("dist", round1(fr.coalDist())))
                .put("dist_spawn", round1(fr.distSpawn()))
                .put("dist_core", round1(fr.distCore())));
        }
        Jval recSealsArr = newArray();
        for (SealSeg seg : minCut.seals()) recSealsArr.add(sealJval(seg));

        var oreObj = newObject();
        for (var entry : oreEntries) {
            List<Cluster> list = entry.getValue();
            Jval arr = newArray();
            for (int i = 0; i < Math.min(oreLimit, list.size()); i++) {
                Cluster c = list.get(i);
                arr.add(newObject()
                    .put("cx", c.cx).put("cy", c.cy)
                    .put("bbox", newArray().add(c.minX).add(c.minY).add(c.maxX).add(c.maxY))
                    .put("tiles", c.tiles)
                    .put("dist_core", Math.round(Math.hypot(c.cx - refX, c.cy - refY) * 10.0) / 10.0)
                    .put("dist_nearest_spawn", nearestDist(c.cx, c.cy, spawns))
                    .put("safe_zone", safeMask[c.cy * w + c.cx]));
            }
            oreObj.put(entry.getKey(), arr);
        }
        Jval recPowerArr = findRecommendedPowerSites(coalClusters, safeMask, spawns, refX, refY, w, h);
        List<int[]> coastalCenters = new ArrayList<>();
        Jval recCoastalArr = findRecommendedCoastalFronts(
            core, spawns, dropR, safeMask, copperClusters, coalClusters, w, h, coastalCenters);
        Jval recAirArr = findRecommendedAirFronts(
            core, spawns, dropR, safeMask, minCut.fronts(),
            copperClusters, leadClusters, coalClusters, tiClusters, thClusters,
            sandList, recPowerArr, coastalCenters, w, h);
        double airCovPct = recAirArr.getFloat("_cov_pct", 100.0f);
        Jval recAirClean = newArray();
        for (var e : recAirArr.get("fronts").asArray()) recAirClean.add(e);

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
            .put("recommended_coastal_fronts", recCoastalArr)
            .put("recommended_air_fronts", recAirClean)
            .put("air_perimeter_coverage_pct", airCovPct)
            .put("forward_seals_verified", forwardSealsVerified)
            .put("recommended_power_sites", recPowerArr)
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

    record SealSeg(int x1, int y1, int x2, int y2) {}

    private static Jval sealJval(SealSeg seg) {
        return newObject().put("x1", seg.x1).put("y1", seg.y1).put("x2", seg.x2).put("y2", seg.y2);
    }

    private static Jval findRecommendedCoastalFronts(
        CoreBuild core, List<Tile> spawns, int dropR, boolean[] safeMask,
        List<Cluster> copperClusters, List<Cluster> coalClusters, int w, int h,
        List<int[]> outCenters
    ) {
        Jval arr = newArray();
        if (core == null || spawns.isEmpty()) return arr;
        int refX = core.tileX(), refY = core.tileY();

        // 纯水域 4 邻接 BFS（陆地出生点用 EnemyRoutes(naval) 会报 invalid_start_terrain）。
        boolean[] navalWater = new boolean[w * h];
        int[] q = new int[w * h];
        int head = 0, tail = 0;
        int seedR = Math.max(12, dropR);
        int seedR2 = seedR * seedR;
        for (Tile sp : spawns) {
            int minX = Math.max(0, sp.x - seedR), maxX = Math.min(w - 1, sp.x + seedR);
            int minY = Math.max(0, sp.y - seedR), maxY = Math.min(h - 1, sp.y + seedR);
            for (int y = minY; y <= maxY; y++) {
                for (int x = minX; x <= maxX; x++) {
                    if ((x - sp.x) * (x - sp.x) + (y - sp.y) * (y - sp.y) > seedR2) continue;
                    int pos = y * w + x;
                    if (navalWater[pos]) continue;
                    Tile t = world.tile(x, y);
                    if (t != null && !t.solid() && t.floor().isLiquid) {
                        navalWater[pos] = true;
                        q[tail++] = pos;
                    }
                }
            }
        }
        int[] dx4 = {1, 0, -1, 0}, dy4 = {0, 1, 0, -1};
        while (head < tail) {
            int cur = q[head++];
            int cx = cur % w, cy = cur / w;
            for (int d = 0; d < 4; d++) {
                int nx = cx + dx4[d], ny = cy + dy4[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int np = ny * w + nx;
                if (navalWater[np]) continue;
                Tile nt = world.tile(nx, ny);
                if (nt != null && !nt.solid() && nt.floor().isLiquid) {
                    navalWater[np] = true;
                    q[tail++] = np;
                }
            }
        }

        int nwx = -1, nwy = -1;
        double bestWaterDist = Double.POSITIVE_INFINITY;
        for (int y = Math.max(0, refY - 36); y <= Math.min(h - 1, refY + 36); y++) {
            for (int x = Math.max(0, refX - 36); x <= Math.min(w - 1, refX + 36); x++) {
                if (!navalWater[y * w + x]) continue;
                double d = Math.hypot(x - refX, y - refY);
                if (d < bestWaterDist) {
                    bestWaterDist = d;
                    nwx = x; nwy = y;
                }
            }
        }
        if (nwx < 0 || bestWaterDist > 36.0) return arr;

        record Cand(int x, int y, int facing, int ex, int ey, double distCore,
                    Cluster coal, double dCoal, Cluster copper, double dCopper, double score) {}
        List<Cand> cands = new ArrayList<>();
        int minX = Math.max(0, refX - 32), maxX = Math.min(w - 1, refX + 32);
        int minY = Math.max(0, refY - 32), maxY = Math.min(h - 1, refY + 32);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                double dc = Math.hypot(x - refX, y - refY);
                if (dc < 8.0 || dc > 32.0) continue;
                int pos = y * w + x;
                if (!safeMask[pos] || barrier(x, y)) continue;
                Tile t = world.tile(x, y);
                if (t == null || t.floor().isLiquid || t.block() != Blocks.air || inDropZone(t, spawns, 2f)) continue;

                for (int facing = 0; facing < 4; facing++) {
                    int fx = dx4[facing], fy = dy4[facing];
                    int bx = -fx, by = -fy;
                    int lx = dx4[(facing + 1) % 4], ly = dy4[(facing + 1) % 4];
                    int ex = -1, ey = -1;
                    for (int dist = 1; dist <= 3; dist++) {
                        int wx = x + fx * dist, wy = y + fy * dist;
                        if (wx < 0 || wy < 0 || wx >= w || wy >= h) break;
                        if (navalWater[wy * w + wx]) { ex = wx; ey = wy; break; }
                    }
                    if (ex < 0) continue;

                    int clearTiles = 0, dryTiles = 0;
                    for (int r = 0; r < 4; r++) {
                        for (int k = -4; k <= 3; k++) {
                            int tx = x + bx * r + lx * k, ty = y + by * r + ly * k;
                            if (tx < 0 || ty < 0 || tx >= w || ty >= h) continue;
                            if (Math.hypot(tx - refX, ty - refY) < 4.0) continue;
                            Tile bt = world.tile(tx, ty);
                            if (bt != null && !barrier(tx, ty) && safeMask[ty * w + tx]
                                && bt.block() == Blocks.air && !inDropZone(bt, spawns, 1.5f)) {
                                clearTiles++;
                                if (!bt.floor().isLiquid) dryTiles++;
                            }
                        }
                    }
                    if (clearTiles < 26) continue;

                    int waterCov = 0;
                    for (int d = 1; d <= 16; d += 2) {
                        for (int k = -8; k <= 8; k += 2) {
                            int wx = x + fx * d + lx * k, wy = y + fy * d + ly * k;
                            if (wx >= 0 && wy >= 0 && wx < w && wy < h && navalWater[wy * w + wx]) waterCov++;
                        }
                    }
                    if (waterCov < 1) continue;

                    Cluster nearCo = nearestSafeMaskCluster(x, y, coalClusters, safeMask, spawns, w, 80.0);
                    Cluster nearCu = nearestSafeMaskCluster(x, y, copperClusters, safeMask, spawns, w, 80.0);
                    double dCo = nearCo == null ? -1 : Math.hypot(x - nearCo.cx, y - nearCo.cy);
                    double dCu = nearCu == null ? -1 : Math.hypot(x - nearCu.cx, y - nearCu.cy);
                    double score = Math.hypot(x - nwx, y - nwy) * 2.5 - waterCov * 1.2
                        - clearTiles * 0.8 - dryTiles * 0.25
                        + (nearCo != null ? dCo * 0.15 : 25.0);
                    cands.add(new Cand(x, y, facing, ex, ey, dc, nearCo, dCo, nearCu, dCu, score));
                }
            }
        }
        cands.sort(Comparator.comparingDouble(Cand::score));
        for (Cand c : cands) {
            if (outCenters.size() >= 2) break;
            boolean tooClose = false;
            for (int[] p : outCenters) {
                if (Math.hypot(c.x - p[0], c.y - p[1]) < 22.0) { tooClose = true; break; }
            }
            if (tooClose) continue;
            outCenters.add(new int[]{c.x, c.y});
            arr.add(newObject()
                .put("x", c.x).put("y", c.y)
                .put("facing", c.facing)
                .put("width", 8)
                .put("recommended_turret", c.coal != null ? "hail" : "duo")
                .put("naval_endpoint", newArray().add(c.ex).add(c.ey))
                .put("dist_core", round1(c.distCore))
                .put("nearest_coal", c.coal == null ? NULL : newObject().put("x", c.coal.cx).put("y", c.coal.cy).put("dist", round1(c.dCoal)))
                .put("nearest_copper", c.copper == null ? NULL : newObject().put("x", c.copper.cx).put("y", c.copper.cy).put("dist", round1(c.dCopper))));
        }
        return arr;
    }

    private static Jval findRecommendedAirFronts(
        CoreBuild core, List<Tile> spawns, int dropR, boolean[] safeMask,
        List<ForwardMinCut.FrontRec> groundFronts,
        List<Cluster> copperClusters, List<Cluster> leadClusters, List<Cluster> coalClusters,
        List<Cluster> tiClusters, List<Cluster> thClusters,
        List<Cluster> sandList, Jval recPowerArr,
        List<int[]> coastalCenters, int w, int h
    ) {
        Jval fronts = newArray();
        Jval wrap = newObject().put("fronts", fronts).put("_cov_pct", 100.0);
        if (core == null || spawns.isEmpty()) return wrap;

        boolean hasSafeLead = false;
        for (Cluster c : leadClusters) {
            if (safeMask[c.cy * w + c.cx] && !inDropZone(world.tile(c.cx, c.cy), spawns, 0f)) {
                hasSafeLead = true;
                break;
            }
        }
        if (!hasSafeLead) return wrap;

        // 1. 收集全部待保护产业点：核心 + 安全矿簇 + 安全沙坪 + 推荐电厂 + 陆防主口
        List<int[]> assets = new ArrayList<>();
        assets.add(new int[]{core.tileX(), core.tileY()});
        for (var list : List.of(copperClusters, leadClusters, coalClusters, tiClusters, thClusters, sandList)) {
            for (Cluster c : list) {
                if (safeMask[c.cy * w + c.cx]) assets.add(new int[]{c.cx, c.cy});
            }
        }
        if (recPowerArr != null && recPowerArr.isArray()) {
            for (Jval p : recPowerArr.asArray()) {
                int px = p.getInt("x", -1), py = p.getInt("y", -1);
                if (px >= 0 && py >= 0 && px < w && py < h && safeMask[py * w + px]) {
                    assets.add(new int[]{px, py});
                }
            }
        }
        for (var fr : groundFronts) assets.add(new int[]{fr.x(), fr.y()});

        // 2. 按出生点以 2° 扇区离散，每扇区保留距出生点最近的产业点作为拦截射线终点
        record Ray(Tile spawn, int ax, int ay) {}
        List<Ray> rays = new ArrayList<>();
        for (Tile sp : spawns) {
            Map<Integer, int[]> closestByAngle = new TreeMap<>();
            Map<Integer, Double> distByAngle = new HashMap<>();
            for (int[] a : assets) {
                double dx = a[0] - sp.x, dy = a[1] - sp.y;
                double dist = Math.hypot(dx, dy);
                if (dist < 1.0) continue;
                int ang = (int) Math.round(Math.toDegrees(Math.atan2(dy, dx)) / 2.0) * 2;
                Double prev = distByAngle.get(ang);
                if (prev == null || dist < prev) {
                    distByAngle.put(ang, dist);
                    closestByAngle.put(ang, a);
                }
            }
            for (int[] a : closestByAngle.values()) rays.add(new Ray(sp, a[0], a[1]));
        }
        if (rays.isEmpty()) return wrap;

        // 3. 构建安全区前移紧凑 scatter 阵位候选（wall_layers=0，占 4×8 陆地且避让出生点/岸防/陆防/核心）
        int[] dx4 = {1, 0, -1, 0}, dy4 = {0, 1, 0, -1};
        int step = Math.max(2, Math.min(3, Math.max(w, h) / 96));
        double minSpawnDist = dropR + Math.min(6.0, Math.max(3.0, dropR * 0.2));
        double minCoreDist = Math.min(w, h) <= 80 ? 8.0 : 10.0;
        int refX = core.tileX(), refY = core.tileY();

        record Cand(int x, int y, int facing, Tile spawn, double dSp, double dCore,
                    Cluster lead, double dLead, int clearTiles, int oreOverlap,
                    BitSet coverStrong, BitSet coverReal) {}
        List<Cand> cands = new ArrayList<>();
        double rEff = 22.0, rReal = 25.5;

        for (int y = 4; y < h - 4; y += step) {
            for (int x = 4; x < w - 4; x += step) {
                int pos = y * w + x;
                if (!safeMask[pos] || barrier(x, y)) continue;
                Tile t = world.tile(x, y);
                if (t == null || t.block() != Blocks.air || t.floor().isLiquid) continue;

                Tile nsp = null;
                double dSp = Double.POSITIVE_INFINITY;
                for (Tile sp : spawns) {
                    double d = Math.hypot(x - sp.x, y - sp.y);
                    if (d < dSp) { dSp = d; nsp = sp; }
                }
                if (nsp == null || dSp <= minSpawnDist) continue;
                double dCore = Math.hypot(x - refX, y - refY);
                if (dCore < minCoreDist) continue;

                boolean tooClose = false;
                for (int[] c : coastalCenters) {
                    if (Math.hypot(x - c[0], y - c[1]) < 12.0) { tooClose = true; break; }
                }
                if (!tooClose) {
                    for (var fr : groundFronts) {
                        if (Math.hypot(x - fr.x(), y - fr.y()) < 12.0) { tooClose = true; break; }
                    }
                }
                if (tooClose) continue;

                double vx = nsp.x - x, vy = nsp.y - y;
                int facing = Math.abs(vx) >= Math.abs(vy) ? (vx >= 0 ? 0 : 2) : (vy >= 0 ? 1 : 3);
                int fx = dx4[facing], fy = dy4[facing];
                int bx = -fx, by = -fy;
                int lx = dx4[(facing + 1) % 4], ly = dy4[(facing + 1) % 4];

                int clearTiles = 0, oreOverlap = 0;
                for (int r = 0; r < 4; r++) {
                    for (int k = -4; k <= 3; k++) {
                        int tx = x + bx * r + lx * k, ty = y + by * r + ly * k;
                        if (tx < 0 || ty < 0 || tx >= w || ty >= h) continue;
                        if (Math.hypot(tx - refX, ty - refY) < 4.0) continue;
                        Tile bt = world.tile(tx, ty);
                        if (bt != null && !barrier(tx, ty) && safeMask[ty * w + tx]
                            && bt.block() == Blocks.air && !bt.floor().isLiquid
                            && !inDropZone(bt, spawns, 1.5f)) {
                            clearTiles++;
                            var ov = bt.overlay();
                            if (ov == Blocks.oreCopper || ov == Blocks.oreLead || ov == Blocks.oreCoal) oreOverlap++;
                        }
                    }
                }
                if (clearTiles < 28) continue;

                Cluster nearLe = nearestSafeMaskCluster(x, y, leadClusters, safeMask, spawns, w, 72.0);
                if (nearLe == null) continue;
                double dLe = Math.hypot(x - nearLe.cx, y - nearLe.cy);

                BitSet coverStrong = new BitSet(rays.size());
                BitSet coverReal = new BitSet(rays.size());
                for (int ri = 0; ri < rays.size(); ri++) {
                    Ray ray = rays.get(ri);
                    double dist = pointToSegDist(x, y, ray.spawn.x, ray.spawn.y, ray.ax, ray.ay);
                    if (dist <= rReal) {
                        coverReal.set(ri);
                        if (dist <= rEff) coverStrong.set(ri);
                    }
                }
                if (coverReal.isEmpty()) continue;
                cands.add(new Cand(x, y, facing, nsp, dSp, dCore, nearLe, dLe, clearTiles, oreOverlap, coverStrong, coverReal));
            }
        }

        // 4. 贪心集合覆盖选取最多 6 座前移防空阵地（相邻间距 >= 26，仅在真实射程 25.5 有新增覆盖时继续补阵）
        BitSet coveredStrong = new BitSet(rays.size());
        BitSet coveredReal = new BitSet(rays.size());
        List<Cand> picked = new ArrayList<>();
        while (coveredReal.cardinality() < rays.size() && picked.size() < 6) {
            Cand best = null;
            boolean bestHasStrong = false;
            int bestGain = 0;
            double bestTie = Double.NEGATIVE_INFINITY;
            for (Cand c : cands) {
                boolean nearPicked = false;
                for (Cand p : picked) {
                    if (Math.hypot(c.x - p.x, c.y - p.y) < 26.0) { nearPicked = true; break; }
                }
                if (nearPicked) continue;
                int realGain = c.coverReal.cardinality();
                if (!coveredReal.isEmpty()) {
                    BitSet tmp = (BitSet) c.coverReal.clone();
                    tmp.andNot(coveredReal);
                    realGain = tmp.cardinality();
                }
                if (realGain == 0) continue;
                int strongGain = c.coverStrong.cardinality();
                if (!coveredStrong.isEmpty()) {
                    BitSet tmp = (BitSet) c.coverStrong.clone();
                    tmp.andNot(coveredStrong);
                    strongGain = tmp.cardinality();
                }
                boolean hasStrong = strongGain > 0;
                int gain = hasStrong ? strongGain : realGain;
                double tie = -0.25 * c.dSp - 0.15 * c.dLead - 0.8 * c.oreOverlap + 0.15 * c.clearTiles;
                boolean better = best == null
                    || (hasStrong && !bestHasStrong)
                    || (hasStrong == bestHasStrong && (gain > bestGain || (gain == bestGain && tie > bestTie)));
                if (better) {
                    best = c;
                    bestHasStrong = hasStrong;
                    bestGain = gain;
                    bestTie = tie;
                }
            }
            if (best == null) break;
            picked.add(best);
            int before = coveredReal.cardinality();
            coveredStrong.or(best.coverStrong);
            coveredReal.or(best.coverReal);
            int gained = coveredReal.cardinality() - before;
            fronts.add(newObject()
                .put("spawn", EnemyRoutes.xy(best.spawn))
                .put("x", best.x).put("y", best.y)
                .put("facing", best.facing)
                .put("width", 8)
                .put("wall_layers", 0)
                .put("recommended_turret", "scatter")
                .put("zone", "forward_perimeter")
                .put("covered_rays", gained)
                .put("nearest_lead", newObject().put("x", best.lead.cx).put("y", best.lead.cy).put("dist", round1(best.dLead)))
                .put("dist_spawn", round1(best.dSp))
                .put("dist_core", round1(best.dCore)));
        }

        double pct = round1(100.0 * coveredReal.cardinality() / rays.size());
        wrap.put("_cov_pct", pct);
        return wrap;
    }

    private static Cluster nearestSafeMaskCluster(
        int x, int y, List<Cluster> clusters, boolean[] safeMask, List<Tile> spawns, int w, double maxDist
    ) {
        Cluster best = null;
        double bestD = maxDist;
        for (Cluster c : clusters) {
            if (!safeMask[c.cy * w + c.cx]) continue;
            if (inDropZone(world.tile(c.cx, c.cy), spawns, 0f)) continue;
            double d = Math.hypot(c.cx - x, c.cy - y);
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }

    private static Jval findRecommendedPowerSites(
        List<Cluster> coalClusters, boolean[] safeMask, List<Tile> spawns,
        int refX, int refY, int w, int h
    ) {
        record Site(int x, int y, Cluster coal, double distCoal, double distCore, double score) {}
        List<Site> cands = new ArrayList<>();
        for (Cluster co : coalClusters) {
            if (co.tiles < 6 || !safeMask[co.cy * w + co.cx]) continue;
            int minX = Math.max(0, co.cx - 36), maxX = Math.min(w - 1, co.cx + 36);
            int minY = Math.max(0, co.cy - 36), maxY = Math.min(h - 1, co.cy + 36);
            for (int y = minY; y <= maxY; y += 2) {
                for (int x = minX; x <= maxX; x += 2) {
                    if (!safeMask[y * w + x]) continue;
                    Tile t = world.tile(x, y);
                    if (t == null || t.solid() || t.floor().isDeep() || t.floor().liquidDrop == null) continue;
                    if (inDropZone(t, spawns, 2f)) continue;
                    int adjShallow = 0;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            Tile nt = world.tile(x + dx, y + dy);
                            if (nt != null && !nt.solid() && !nt.floor().isDeep() && nt.floor().liquidDrop != null) adjShallow++;
                        }
                    }
                    if (adjShallow < 2) continue;
                    double dc = Math.hypot(x - co.cx, y - co.cy);
                    if (dc > 36.0) continue;
                    double dCore = Math.hypot(x - refX, y - refY);
                    cands.add(new Site(x, y, co, dc, dCore, dc * 2.0 + dCore * 0.5));
                }
            }
        }
        cands.sort(Comparator.comparingDouble(Site::score));
        List<Site> picked = new ArrayList<>();
        Jval arr = newArray();
        for (Site s : cands) {
            if (picked.size() >= 6) break;
            boolean tooClose = false;
            for (Site p : picked) {
                if (Math.hypot(s.x - p.x, s.y - p.y) < 10.0) { tooClose = true; break; }
            }
            if (tooClose) continue;
            picked.add(s);
            arr.add(newObject()
                .put("x", s.x).put("y", s.y)
                .put("dist_core", round1(s.distCore))
                .put("nearest_coal", newArray().add(s.coal.cx).add(s.coal.cy))
                .put("dist_coal", round1(s.distCoal))
                .put("safe_zone", true));
        }
        return arr;
    }

    private static Jval verifySeals(JsonValue arr, CoreBuild core, List<Tile> spawns, int dropR, int w, int h) {
        if (core == null) throw new IllegalArgumentException("no_core");
        if (arr == null || !arr.isArray() || arr.size < 1 || arr.size > 24) {
            throw new IllegalArgumentException("verify_seals must be an array of 1..24 segments");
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

    static void markThick(boolean[] blocked, int x0, int y0, int x1, int y1, int w, int h) {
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

    static List<Tile> bfsPath(int sx, int sy, int gx, int gy, boolean[] blocked, int w, int h) {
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

    static double pointToSegDistPublic(int px, int py, int x1, int y1, int x2, int y2) {
        return pointToSegDist(px, py, x1, y1, x2, y2);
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
