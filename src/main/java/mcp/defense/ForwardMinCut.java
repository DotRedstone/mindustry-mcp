package mcp.defense;

import arc.math.geom.Geometry;
import mcp.core.GameGuards;
import mindustry.content.Blocks;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;

/** 基于 8 邻接防穿岩 Dinic 单位容量最小点割的前沿守口与封墙求解器。 */
final class ForwardMinCut {
    private static final int INF = 1_000_000;
    private static final int MAX_FLOW = 4096;
    private static final int[] DX4 = {1, -1, 0, 0};
    private static final int[] DY4 = {0, 0, 1, -1};
    private static final int[] DXD = {1, 1, -1, -1};
    private static final int[] DYD = {1, -1, 1, -1};

    record FrontRec(
        Tile spawn, int x, int y, int facing, int width,
        MapSurvey.SealSeg sealSegment, List<MapSurvey.SealSeg> wingSeals,
        MapSurvey.Cluster copper, double copperDist,
        MapSurvey.Cluster coal, double coalDist,
        double distSpawn, double distCore
    ) {}

    record Result(
        boolean verified,
        int cutTiles,
        boolean[] safeMask,
        List<FrontRec> fronts,
        List<MapSurvey.SealSeg> seals
    ) {}

    private record SegInfo(
        Tile spawn, boolean horiz, int axisCoord, int spanMin, int spanMax,
        int facing, MapSurvey.Cluster copper, double copperDist,
        MapSurvey.Cluster coal, double coalDist, double distSpawn, double distCore
    ) {
        int len() { return spanMax - spanMin + 1; }
        int ax() { return horiz ? spanMin : axisCoord; }
        int ay() { return horiz ? axisCoord : spanMin; }
        int bx() { return horiz ? spanMax : axisCoord; }
        int by() { return horiz ? axisCoord : spanMax; }
        MapSurvey.SealSeg toSeal() { return new MapSurvey.SealSeg(ax(), ay(), bx(), by()); }
    }

    private record FrontFit(SegInfo seg, int fx, int fy, int frontWidth, int frontMin, int frontMax,
                            int backClear, double holdScore) {}

    private ForwardMinCut() {}

    static Result solve(
        CoreBuild core,
        List<Tile> spawns,
        int dropR,
        List<MapSurvey.Cluster> copperClusters,
        List<MapSurvey.Cluster> coalClusters,
        int w,
        int h
    ) {
        boolean[] safeMask = new boolean[w * h];
        if (core == null || spawns.isEmpty()) {
            return new Result(false, 0, safeMask, List.of(), List.of());
        }
        double minSpawnCore = Double.POSITIVE_INFINITY;
        for (Tile sp : spawns) {
            minSpawnCore = Math.min(minSpawnCore, Math.hypot(sp.x - core.tileX(), sp.y - core.tileY()));
        }
        double minCoreDist = Math.min(42.0, minSpawnCore * 0.35);

        int[] tid = new int[w * h];
        Arrays.fill(tid, -1);
        int[] cx = new int[w * h];
        int[] cy = new int[w * h];
        int n = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (!MapSurvey.barrier(x, y)) {
                    tid[y * w + x] = n;
                    cx[n] = x;
                    cy[n] = y;
                    n++;
                }
            }
        }
        if (n == 0) return new Result(false, 0, safeMask, List.of(), List.of());

        int src = 2 * n;
        int sink = 2 * n + 1;
        int numV = 2 * n + 2;

        // 统计边数以分配紧凑原生前向星数组（每个有向边及其反向边成对存储）。
        int edgeEst = n + spawns.size() * 9 + 49 + n * 8;
        Graph g = new Graph(numV, Math.max(64, edgeEst * 2 + 64));

        for (int idx = 0; idx < n; idx++) {
            int x = cx[idx], y = cy[idx];
            Tile t = world.tile(x, y);
            boolean protectedTile = MapSurvey.inDropZone(t, spawns, 2f)
                || Math.hypot(x - core.tileX(), y - core.tileY()) < minCoreDist
                || !GameGuards.insideLimits(t)
                || !GameGuards.visible(t)
                || !t.floor().placeableOn;
            double minSpDist = Double.POSITIVE_INFINITY;
            for (Tile sp : spawns) {
                minSpDist = Math.min(minSpDist, Math.hypot(x - sp.x, y - sp.y));
            }
            int vCap = protectedTile ? INF : (4 + (int) (Math.min(200.0, minSpDist) / 16.0));
            g.addEdge(2 * idx, 2 * idx + 1, vCap);

            for (int d = 0; d < 4; d++) {
                int nx = x + DX4[d], ny = y + DY4[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int nidx = tid[ny * w + nx];
                if (nidx >= 0) g.addEdge(2 * idx + 1, 2 * nidx, INF);
            }
            for (int d = 0; d < 4; d++) {
                int dx = DXD[d], dy = DYD[d];
                int nx = x + dx, ny = y + dy;
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int nidx = tid[ny * w + nx];
                if (nidx < 0) continue;
                // 仅当两正交夹角均非自然障碍时允许斜向连边，防止穿斜岩并迫使墙割轴对齐。
                if (!MapSurvey.barrier(x + dx, y) && !MapSurvey.barrier(x, y + dy)) {
                    g.addEdge(2 * idx + 1, 2 * nidx, INF);
                }
            }
        }

        int linkedSrc = 0;
        for (Tile sp : spawns) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int sx = sp.x + dx, sy = sp.y + dy;
                    if (sx < 0 || sy < 0 || sx >= w || sy >= h) continue;
                    int idx = tid[sy * w + sx];
                    if (idx >= 0) {
                        g.addEdge(src, 2 * idx, INF);
                        linkedSrc++;
                    }
                }
            }
        }
        int linkedSink = 0;
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                int tx = core.tileX() + dx, ty = core.tileY() + dy;
                if (tx < 0 || ty < 0 || tx >= w || ty >= h) continue;
                int idx = tid[ty * w + tx];
                if (idx >= 0) {
                    g.addEdge(2 * idx + 1, sink, INF);
                    linkedSink++;
                }
            }
        }
        if (linkedSrc == 0 || linkedSink == 0) {
            return new Result(false, 0, safeMask, List.of(), List.of());
        }

        int flow = g.maxFlow(src, sink, MAX_FLOW);
        if (flow >= MAX_FLOW) {
            return new Result(false, 0, safeMask, List.of(), List.of());
        }

        boolean[] reachS = g.reachable(src);
        boolean[] isCut = new boolean[w * h];
        int cutCount = 0;
        for (int idx = 0; idx < n; idx++) {
            int pos = cy[idx] * w + cx[idx];
            if (reachS[2 * idx] && !reachS[2 * idx + 1]) {
                isCut[pos] = true;
                cutCount++;
            }
            if (!reachS[2 * idx]) safeMask[pos] = true;
        }
        if (cutCount == 0) {
            // 出生点与核心已被天然地形彻底隔断。
            return new Result(true, 0, safeMask, List.of(), List.of());
        }

        int[] nearestSpawn = computeNearestSpawns(spawns, tid, reachS, w, h);
        Assembly asm = assemble(isCut, tid, reachS, nearestSpawn, spawns,
            core, dropR, minCoreDist, copperClusters, coalClusters, safeMask, w, h, true);
        if (!asm.verified()) {
            asm = assemble(isCut, tid, reachS, nearestSpawn, spawns,
                core, dropR, minCoreDist, copperClusters, coalClusters, safeMask, w, h, false);
        }
        return new Result(asm.verified(), cutCount, asm.safeMask(), asm.fronts(), asm.seals());
    }

    private record Assembly(
        boolean verified, boolean[] safeMask, List<FrontRec> fronts, List<MapSurvey.SealSeg> seals
    ) {}

    private static Assembly assemble(
        boolean[] isCut, int[] tid, boolean[] reachS, int[] nearestSpawn, List<Tile> spawns,
        CoreBuild core, int dropR, double minCoreDist,
        List<MapSurvey.Cluster> copperClusters, List<MapSurvey.Cluster> coalClusters,
        boolean[] baseSafeMask, int w, int h, boolean allowShift
    ) {
        boolean[] safeMask = baseSafeMask.clone();
        List<SegInfo> rawSegs = extractSegments(isCut, tid, reachS, nearestSpawn, spawns,
            core, dropR, minCoreDist, copperClusters, coalClusters, safeMask, w, h, allowShift);

        Map<Integer, List<SegInfo>> bySpawn = new LinkedHashMap<>();
        for (SegInfo seg : rawSegs) {
            int sIdx = spawns.indexOf(seg.spawn);
            bySpawn.computeIfAbsent(Math.max(0, sIdx), ignored -> new ArrayList<>()).add(seg);
        }

        List<FrontRec> fronts = new ArrayList<>();
        List<MapSurvey.SealSeg> toMerge = new ArrayList<>();
        for (var entry : bySpawn.entrySet()) {
            List<SegInfo> list = entry.getValue();
            if (list.isEmpty()) continue;
            FrontFit hold = pickHoldFront(list, spawns);
            List<MapSurvey.SealSeg> wings = wingSeals(hold);
            SegInfo hc = hold.seg;
            fronts.add(new FrontRec(
                hc.spawn, hold.fx, hold.fy, hc.facing, hold.frontWidth,
                hc.toSeal(), wings, hc.copper, hc.copperDist, hc.coal, hc.coalDist,
                hc.distSpawn, hc.distCore
            ));
            toMerge.addAll(wings);
            for (SegInfo seg : list) {
                if (seg != hc) toMerge.add(seg.toSeal());
            }
        }

        List<MapSurvey.SealSeg> mergedSeals = mergeCollinear(toMerge, spawns, w, h);

        // 复跑 8 邻接 BFS 核验最终输出的封墙 + 主守口段是否 100% 封闭。
        boolean[] verifyBlocked = new boolean[w * h];
        for (FrontRec fr : fronts) {
            MapSurvey.SealSeg s = fr.sealSegment;
            MapSurvey.markThick(verifyBlocked, s.x1(), s.y1(), s.x2(), s.y2(), w, h);
        }
        for (MapSurvey.SealSeg s : mergedSeals) {
            MapSurvey.markThick(verifyBlocked, s.x1(), s.y1(), s.x2(), s.y2(), w, h);
        }
        boolean verified = true;
        for (Tile sp : spawns) {
            if (MapSurvey.bfsPath(sp.x, sp.y, core.tileX(), core.tileY(), verifyBlocked, w, h) != null) {
                verified = false;
                break;
            }
        }
        return new Assembly(verified, safeMask, fronts, mergedSeals);
    }

    private static int[] computeNearestSpawns(List<Tile> spawns, int[] tid, boolean[] reachS, int w, int h) {
        int[] owner = new int[w * h];
        Arrays.fill(owner, -1);
        int[] q = new int[w * h];
        int head = 0, tail = 0;
        for (int i = 0; i < spawns.size(); i++) {
            Tile sp = spawns.get(i);
            int p = sp.y * w + sp.x;
            if (owner[p] == -1) {
                owner[p] = i;
                q[tail++] = p;
            }
        }
        while (head < tail) {
            int cur = q[head++];
            int x = cur % w, y = cur / w;
            int sIdx = owner[cur];
            for (int d = 0; d < 4; d++) {
                int nx = x + DX4[d], ny = y + DY4[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int np = ny * w + nx;
                if (owner[np] != -1) continue;
                int idx = tid[np];
                if (idx >= 0 && reachS[2 * idx]) {
                    owner[np] = sIdx;
                    q[tail++] = np;
                }
            }
        }
        return owner;
    }

    private static List<SegInfo> extractSegments(
        boolean[] isCut, int[] tid, boolean[] reachS, int[] nearestSpawn, List<Tile> spawns,
        CoreBuild core, int dropR, double minCoreDist, List<MapSurvey.Cluster> copperClusters,
        List<MapSurvey.Cluster> coalClusters, boolean[] safeMask, int w, int h, boolean allowShift
    ) {
        boolean[] seen = new boolean[w * h];
        List<SegInfo> out = new ArrayList<>();
        int[] q = new int[w * h];

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int start = y * w + x;
                if (!isCut[start] || seen[start]) continue;
                // 8 连通聚类割集块
                List<Integer> comp = new ArrayList<>();
                int head = 0, tail = 0;
                seen[start] = true;
                q[tail++] = start;
                while (head < tail) {
                    int cur = q[head++];
                    comp.add(cur);
                    int ux = cur % w, uy = cur / w;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            int nx = ux + dx, ny = uy + dy;
                            if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                            int np = ny * w + nx;
                            if (isCut[np] && !seen[np]) {
                                seen[np] = true;
                                q[tail++] = np;
                            }
                        }
                    }
                }
                Set<Integer> remaining = new HashSet<>(comp);
                Set<Integer> compSet = new HashSet<>(comp);
                // 贪心重复提取最长连续水平或垂直线段，直至覆盖块内全部割格。
                while (!remaining.isEmpty()) {
                    boolean bestHoriz = true;
                    int bestAxis = 0, bestMin = 0, bestMax = 0, bestCov = -1, bestLen = -1;
                    for (int pos : remaining) {
                        int px = pos % w, py = pos / w;
                        for (boolean horiz : new boolean[]{true, false}) {
                            int lo = horiz ? px : py;
                            int hi = lo;
                            while (lo > 0 && compSet.contains(horiz ? py * w + (lo - 1) : (lo - 1) * w + px)) lo--;
                            while ((horiz ? hi + 1 < w : hi + 1 < h)
                                && compSet.contains(horiz ? py * w + (hi + 1) : (hi + 1) * w + px)) hi++;
                            int cov = 0;
                            for (int k = lo; k <= hi; k++) {
                                if (remaining.contains(horiz ? py * w + k : k * w + px)) cov++;
                            }
                            int len = hi - lo + 1;
                            if (cov > bestCov || (cov == bestCov && len > bestLen)) {
                                bestCov = cov;
                                bestLen = len;
                                bestHoriz = horiz;
                                bestAxis = horiz ? py : px;
                                bestMin = lo;
                                bestMax = hi;
                            }
                        }
                    }
                    for (int k = bestMin; k <= bestMax; k++) {
                        remaining.remove(bestHoriz ? bestAxis * w + k : k * w + bestAxis);
                    }
                    out.add(buildSegInfo(bestHoriz, bestAxis, bestMin, bestMax, tid, reachS, nearestSpawn,
                        spawns, core, dropR, minCoreDist, copperClusters, coalClusters, safeMask, w, h, allowShift));
                }
            }
        }
        return out;
    }

    private static SegInfo buildSegInfo(
        boolean horiz, int axis, int lo, int hi, int[] tid, boolean[] reachS, int[] nearestSpawn,
        List<Tile> spawns, CoreBuild core, int dropR, double minCoreDist,
        List<MapSurvey.Cluster> copperClusters, List<MapSurvey.Cluster> coalClusters,
        boolean[] safeMask, int w, int h, boolean allowShift
    ) {
        int posSide = 0, negSide = 0;
        Map<Integer, Integer> spawnVotes = new HashMap<>();
        for (int k = lo; k <= hi; k++) {
            int x = horiz ? k : axis;
            int y = horiz ? axis : k;
            int px = horiz ? x : x + 1;
            int py = horiz ? y + 1 : y;
            int nx = horiz ? x : x - 1;
            int ny = horiz ? y - 1 : y;
            if (px >= 0 && py >= 0 && px < w && py < h) {
                int p = py * w + px;
                int idx = tid[p];
                if (idx >= 0 && reachS[2 * idx]) {
                    posSide++;
                    if (nearestSpawn[p] >= 0) spawnVotes.merge(nearestSpawn[p], 1, Integer::sum);
                }
            }
            if (nx >= 0 && ny >= 0 && nx < w && ny < h) {
                int p = ny * w + nx;
                int idx = tid[p];
                if (idx >= 0 && reachS[2 * idx]) {
                    negSide++;
                    if (nearestSpawn[p] >= 0) spawnVotes.merge(nearestSpawn[p], 1, Integer::sum);
                }
            }
        }
        int mx = horiz ? (lo + hi) / 2 : axis;
        int my = horiz ? axis : (lo + hi) / 2;
        int sIdx = -1, bestVote = -1;
        for (var e : spawnVotes.entrySet()) {
            if (e.getValue() > bestVote) {
                bestVote = e.getValue();
                sIdx = e.getKey();
            }
        }
        if (sIdx < 0) {
            double bestD = Double.POSITIVE_INFINITY;
            for (int i = 0; i < spawns.size(); i++) {
                double d = Math.hypot(mx - spawns.get(i).x, my - spawns.get(i).y);
                if (d < bestD) { bestD = d; sIdx = i; }
            }
        }
        Tile sp = spawns.get(sIdx);
        int facing;
        if (horiz) {
            facing = posSide > negSide ? 1 : (negSide > posSide ? 3 : (sp.y >= my ? 1 : 3));
        } else {
            facing = posSide > negSide ? 0 : (negSide > posSide ? 2 : (sp.x >= mx ? 0 : 2));
        }
        // Dinic 的源侧割集可能停在山脊前 1 格；仅对长度>=2、单侧朝敌的直段尝试嵌回双端靠障且位于安全侧的狭口。
        int oldEnds = (barrierOrEdge(horiz ? lo - 1 : axis, horiz ? axis : lo - 1, w, h) ? 1 : 0)
            + (barrierOrEdge(horiz ? hi + 1 : axis, horiz ? axis : hi + 1, w, h) ? 1 : 0);
        if (allowShift && hi > lo && (posSide > 0) != (negSide > 0) && oldEnds < 2) {
            int shiftAxis = axis + (horiz ? -Geometry.d4y(facing) : -Geometry.d4x(facing));
            int limit = (horiz ? h : w) - 1;
            if (shiftAxis >= 0 && shiftAxis <= limit) {
                int newEnds = (barrierOrEdge(horiz ? lo - 1 : shiftAxis, horiz ? shiftAxis : lo - 1, w, h) ? 1 : 0)
                    + (barrierOrEdge(horiz ? hi + 1 : shiftAxis, horiz ? shiftAxis : hi + 1, w, h) ? 1 : 0);
                if (newEnds == 2 && canShiftSegment(horiz, shiftAxis, lo, hi, spawns, core, minCoreDist, tid, reachS, w)) {
                    axis = shiftAxis;
                    for (int k = lo; k <= hi; k++) {
                        int tx = horiz ? k : axis;
                        int ty = horiz ? axis : k;
                        safeMask[ty * w + tx] = false;
                    }
                    mx = horiz ? (lo + hi) / 2 : axis;
                    my = horiz ? axis : (lo + hi) / 2;
                }
            }
        }
        MapSurvey.Cluster nearCu = nearestOre(mx, my, copperClusters, spawns, dropR, safeMask, w, 80);
        MapSurvey.Cluster nearCo = nearestOre(mx, my, coalClusters, spawns, dropR, safeMask, w, 80);
        double dCu = nearCu == null ? -1 : Math.hypot(mx - nearCu.cx(), my - nearCu.cy());
        double dCo = nearCo == null ? -1 : Math.hypot(mx - nearCo.cx(), my - nearCo.cy());
        double dSp = Math.hypot(mx - sp.x, my - sp.y);
        double dCore = Math.hypot(mx - core.tileX(), my - core.tileY());
        return new SegInfo(sp, horiz, axis, lo, hi, facing, nearCu, dCu, nearCo, dCo, dSp, dCore);
    }

    private static boolean barrierOrEdge(int x, int y, int w, int h) {
        return x < 0 || y < 0 || x >= w || y >= h || MapSurvey.barrier(x, y);
    }

    private static boolean canShiftSegment(
        boolean horiz, int axis, int lo, int hi, List<Tile> spawns, CoreBuild core,
        double minCoreDist, int[] tid, boolean[] reachS, int w
    ) {
        for (int k = lo; k <= hi; k++) {
            int tx = horiz ? k : axis;
            int ty = horiz ? axis : k;
            if (MapSurvey.barrier(tx, ty)) return false;
            int nidx = tid[ty * w + tx];
            if (nidx < 0 || reachS[2 * nidx]) return false;
            Tile t = world.tile(tx, ty);
            if (t == null || !t.floor().placeableOn || !GameGuards.insideLimits(t) || !GameGuards.visible(t)) {
                return false;
            }
            if (MapSurvey.inDropZone(t, spawns, 2f)) return false;
            if (Math.hypot(tx - core.tileX(), ty - core.tileY()) < minCoreDist) return false;
        }
        return true;
    }

    private static MapSurvey.Cluster nearestOre(
        int mx, int my, List<MapSurvey.Cluster> clusters, List<Tile> spawns,
        int dropR, boolean[] safeMask, int w, double maxDist
    ) {
        MapSurvey.Cluster bestSafe = null, bestAny = null;
        double bestSafeD = maxDist, bestAnyD = maxDist;
        for (MapSurvey.Cluster c : clusters) {
            double d = Math.hypot(c.cx() - mx, c.cy() - my);
            if (d > maxDist) continue;
            if (MapSurvey.inDropZone(world.tile(c.cx(), c.cy()), spawns, 0f)) continue;
            boolean safe = safeMask[c.cy() * w + c.cx()];
            if (safe && d < bestSafeD) { bestSafeD = d; bestSafe = c; }
            if (d < bestAnyD) { bestAnyD = d; bestAny = c; }
        }
        return bestSafe != null ? bestSafe : bestAny;
    }

    private static FrontFit pickHoldFront(List<SegInfo> list, List<Tile> spawns) {
        FrontFit bestPref = null, bestAny = null;
        for (SegInfo seg : list) {
            FrontFit fit = fitFront(seg, spawns);
            boolean pref = seg.len() >= 4 && fit.backClear >= 16;
            if (pref && (bestPref == null || fit.holdScore < bestPref.holdScore)) bestPref = fit;
            if (bestAny == null || fit.holdScore < bestAny.holdScore) bestAny = fit;
        }
        return bestPref != null ? bestPref : bestAny;
    }

    private static FrontFit fitFront(SegInfo seg, List<Tile> spawns) {
        int frontWidth = Math.max(4, Math.min(12, seg.len()));
        int beltRot = (seg.facing + 1) % 4;
        int lx = Geometry.d4x(beltRot), ly = Geometry.d4y(beltRot);
        int bx = -Geometry.d4x(seg.facing), by = -Geometry.d4y(seg.facing);
        int startK = -(frontWidth / 2), endK = startK + frontWidth - 1;
        int mx = seg.horiz ? (seg.spanMin + seg.spanMax) / 2 : seg.axisCoord;
        int my = seg.horiz ? seg.axisCoord : (seg.spanMin + seg.spanMax) / 2;
        int bestFx = mx, bestFy = my, bestMin = seg.spanMin, bestMax = seg.spanMax, bestBack = -1;
        double bestCenterDiff = Double.POSITIVE_INFINITY;

        if (seg.len() <= frontWidth) {
            int pA = seg.horiz ? mx + lx * startK : my + ly * startK;
            int pB = seg.horiz ? mx + lx * endK : my + ly * endK;
            bestMin = Math.min(pA, pB);
            bestMax = Math.max(pA, pB);
            bestBack = countBackClear(seg, bestMin, bestMax, bx, by, spawns);
        } else {
            double mid = (seg.spanMin + seg.spanMax) / 2.0;
            for (int wStart = seg.spanMin; wStart <= seg.spanMax - frontWidth + 1; wStart++) {
                int wEnd = wStart + frontWidth - 1;
                int fx = seg.horiz ? (lx > 0 ? wStart - startK : wStart + endK) : seg.axisCoord;
                int fy = seg.horiz ? seg.axisCoord : (ly > 0 ? wStart - startK : wStart + endK);
                int back = countBackClear(seg, wStart, wEnd, bx, by, spawns);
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
        boolean hasOre = seg.copper != null || seg.coal != null;
        double idealDiff = seg.len() >= 6 && seg.len() <= 12 ? 0.0 : Math.min(Math.abs(seg.len() - 6), Math.abs(seg.len() - 12));
        double holdScore = (hasOre ? 0.0 : 35.0) + idealDiff * 2.5 - Math.min(12.0, seg.len()) * 1.2 + seg.distSpawn * 0.1;
        return new FrontFit(seg, bestFx, bestFy, frontWidth, bestMin, bestMax, bestBack, holdScore);
    }

    private static int countBackClear(SegInfo seg, int wStart, int wEnd, int bx, int by, List<Tile> spawns) {
        int clear = 0;
        for (int r = 0; r <= 4; r++) {
            for (int pos = wStart; pos <= wEnd; pos++) {
                int tx = seg.horiz ? pos + bx * r : seg.axisCoord + bx * r;
                int ty = seg.horiz ? seg.axisCoord + by * r : pos + by * r;
                Tile t = world.tile(tx, ty);
                if (t != null && !MapSurvey.barrier(tx, ty) && t.block() == Blocks.air && !MapSurvey.inDropZone(t, spawns, 1.5f)) {
                    clear++;
                }
            }
        }
        return clear;
    }

    private static List<MapSurvey.SealSeg> wingSeals(FrontFit hold) {
        SegInfo s = hold.seg;
        List<MapSurvey.SealSeg> out = new ArrayList<>();
        if (s.horiz) {
            if (s.spanMin < hold.frontMin) out.add(new MapSurvey.SealSeg(s.spanMin, s.axisCoord, hold.frontMin - 1, s.axisCoord));
            if (hold.frontMax < s.spanMax) out.add(new MapSurvey.SealSeg(hold.frontMax + 1, s.axisCoord, s.spanMax, s.axisCoord));
        } else {
            if (s.spanMin < hold.frontMin) out.add(new MapSurvey.SealSeg(s.axisCoord, s.spanMin, s.axisCoord, hold.frontMin - 1));
            if (hold.frontMax < s.spanMax) out.add(new MapSurvey.SealSeg(s.axisCoord, hold.frontMax + 1, s.axisCoord, s.spanMax));
        }
        return out;
    }

    // 合并同线且中间全是天然障碍（非 dropZone）的碎片封墙段。
    private static List<MapSurvey.SealSeg> mergeCollinear(List<MapSurvey.SealSeg> input, List<Tile> spawns, int w, int h) {
        Map<Integer, List<int[]>> horiz = new TreeMap<>();
        Map<Integer, List<int[]>> vert = new TreeMap<>();
        List<MapSurvey.SealSeg> out = new ArrayList<>();
        Set<MapSurvey.SealSeg> dedup = new LinkedHashSet<>(input);

        for (MapSurvey.SealSeg s : dedup) {
            if (s.y1() == s.y2()) {
                horiz.computeIfAbsent(s.y1(), ignored -> new ArrayList<>())
                    .add(new int[]{Math.min(s.x1(), s.x2()), Math.max(s.x1(), s.x2())});
            } else if (s.x1() == s.x2()) {
                vert.computeIfAbsent(s.x1(), ignored -> new ArrayList<>())
                    .add(new int[]{Math.min(s.y1(), s.y2()), Math.max(s.y1(), s.y2())});
            } else {
                out.add(s);
            }
        }
        for (var e : horiz.entrySet()) {
            int y = e.getKey();
            List<int[]> segs = e.getValue();
            segs.sort(Comparator.comparingInt(a -> a[0]));
            int[] cur = segs.get(0);
            for (int i = 1; i < segs.size(); i++) {
                int[] nxt = segs.get(i);
                if (nxt[0] <= cur[1] + 1 || allBarrierGap(true, y, cur[1] + 1, nxt[0] - 1, spawns)) {
                    cur[1] = Math.max(cur[1], nxt[1]);
                } else {
                    out.add(new MapSurvey.SealSeg(cur[0], y, cur[1], y));
                    cur = nxt;
                }
            }
            out.add(new MapSurvey.SealSeg(cur[0], y, cur[1], y));
        }
        for (var e : vert.entrySet()) {
            int x = e.getKey();
            List<int[]> segs = e.getValue();
            segs.sort(Comparator.comparingInt(a -> a[0]));
            int[] cur = segs.get(0);
            for (int i = 1; i < segs.size(); i++) {
                int[] nxt = segs.get(i);
                if (nxt[0] <= cur[1] + 1 || allBarrierGap(false, x, cur[1] + 1, nxt[0] - 1, spawns)) {
                    cur[1] = Math.max(cur[1], nxt[1]);
                } else {
                    out.add(new MapSurvey.SealSeg(x, cur[0], x, cur[1]));
                    cur = nxt;
                }
            }
            out.add(new MapSurvey.SealSeg(x, cur[0], x, cur[1]));
        }
        return out;
    }

    private static boolean allBarrierGap(boolean horiz, int axis, int lo, int hi, List<Tile> spawns) {
        if (hi < lo) return true;
        for (int k = lo; k <= hi; k++) {
            int x = horiz ? k : axis;
            int y = horiz ? axis : k;
            Tile t = world.tile(x, y);
            if (!MapSurvey.barrier(x, y) || MapSurvey.inDropZone(t, spawns, 0f)) return false;
        }
        return true;
    }

    /** 紧凑原生数组前向星 Dinic。 */
    private static final class Graph {
        private final int[] head;
        private final int[] level;
        private final int[] iter;
        private final int[] queue;
        private int[] to;
        private int[] cap;
        private int[] next;
        private int edges;

        Graph(int numV, int initialEdgeCap) {
            head = new int[numV];
            Arrays.fill(head, -1);
            level = new int[numV];
            iter = new int[numV];
            queue = new int[numV];
            to = new int[initialEdgeCap];
            cap = new int[initialEdgeCap];
            next = new int[initialEdgeCap];
        }

        void addEdge(int u, int v, int c) {
            if (edges + 2 > to.length) {
                int newCap = to.length * 2;
                to = Arrays.copyOf(to, newCap);
                cap = Arrays.copyOf(cap, newCap);
                next = Arrays.copyOf(next, newCap);
            }
            to[edges] = v;
            cap[edges] = c;
            next[edges] = head[u];
            head[u] = edges++;

            to[edges] = u;
            cap[edges] = 0;
            next[edges] = head[v];
            head[v] = edges++;
        }

        int maxFlow(int s, int t, int limit) {
            int flow = 0;
            while (flow < limit && bfs(s, t)) {
                System.arraycopy(head, 0, iter, 0, head.length);
                while (flow < limit) {
                    int pushed = dfs(s, t, limit - flow);
                    if (pushed == 0) break;
                    flow += pushed;
                }
            }
            return flow;
        }

        private boolean bfs(int s, int t) {
            Arrays.fill(level, -1);
            level[s] = 0;
            int qh = 0, qt = 0;
            queue[qt++] = s;
            while (qh < qt) {
                int u = queue[qh++];
                int lu = level[u] + 1;
                for (int e = head[u]; e != -1; e = next[e]) {
                    int v = to[e];
                    if (cap[e] > 0 && level[v] == -1) {
                        level[v] = lu;
                        queue[qt++] = v;
                    }
                }
            }
            return level[t] != -1;
        }

        private int dfs(int u, int t, int pushed) {
            if (u == t || pushed == 0) return pushed;
            int lu = level[u] + 1;
            for (; iter[u] != -1; iter[u] = next[iter[u]]) {
                int e = iter[u];
                int v = to[e];
                if (cap[e] > 0 && level[v] == lu) {
                    int tr = dfs(v, t, Math.min(pushed, cap[e]));
                    if (tr > 0) {
                        cap[e] -= tr;
                        cap[e ^ 1] += tr;
                        return tr;
                    }
                }
            }
            return 0;
        }

        boolean[] reachable(int s) {
            boolean[] reach = new boolean[head.length];
            reach[s] = true;
            int qh = 0, qt = 0;
            queue[qt++] = s;
            while (qh < qt) {
                int u = queue[qh++];
                for (int e = head[u]; e != -1; e = next[e]) {
                    int v = to[e];
                    if (cap[e] > 0 && !reach[v]) {
                        reach[v] = true;
                        queue[qt++] = v;
                    }
                }
            }
            return reach;
        }
    }
}
