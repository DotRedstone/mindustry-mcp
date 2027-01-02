package mcp.production;

import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.Plans;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.distribution.Router;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.storage.StorageBlock;

import java.util.*;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 只读规划原版 Serpulo 的单步产线。按产量配料，或以矿区覆盖为目标规划同矿共线。 */
public final class ProductionPlanner {
    record Feed(Item item, PlannerSites.Mine mine, BuildPlan sink) {}
    private record Machine(BuildPlan plan, double target, double capacity) {}

    private record Outcome(boolean terminal, String json) {}
    private record PatchCluster(int cx, int cy, int rad, int totalOre, int freeOre, int coveredOre,
                                int walkRecv, int walkSpawn, boolean hasDrillSite) {}

    private final PlannerLayout layout;
    private final Building receiver;
    private final OreField field;
    private final PlannerSites sites;
    private final SiliconGroup group;
    private final CapacityAnalysis.Recipe recipe;
    private final GenericCrafter factory;
    private final double beltRate = ((Conveyor) Blocks.conveyor).displayedSpeed;
    private final Item product;
    private final double target;
    private final int count;
    private final int centerX, centerY, searchRadius;
    private final boolean autoSelectedPatch, autoSelectedSite, execute;
    private final Map<Item, Double> needs = new LinkedHashMap<>();
    private final List<Feed> feeds = new ArrayList<>();
    private final List<Machine> machines = new ArrayList<>();
    private String shortage;

    public static String plan(JsonValue args) {
        try {
            if (args == null || !args.isObject()) return error("expected arguments object");
            if (!state.isGame()) return error("not in game");
            if (player.unit() != null && player.unit().plans.size > 512) return error("builder queue too large");

            String name = args.get("product") != null && args.get("product").isString() ? args.getString("product") : "";
            Item product = content.item(name);
            boolean whole = !args.has("target_per_sec") && Set.of("copper", "lead", "coal", "titanium", "thorium", "scrap", "sand").contains(name);
            if (!whole && (args.has("max_drills") || args.has("drill"))) {
                return error("drill and max_drills require ore field mode without target_per_sec");
            }
            JsonValue rate = args.get("target_per_sec");
            if (!whole && (rate == null || !rate.isNumber() || !Double.isFinite(rate.asDouble()) || rate.asDouble() <= 0 || rate.asDouble() > 24)) {
                return error("target_per_sec must be in (0,24]");
            }
            if (args.has("x") != args.has("y")) {
                return error("expected both x and y");
            }
            if (args.has("execute") && !args.get("execute").isBoolean()) {
                return error("expected boolean execute");
            }
            boolean execute = args.getBoolean("execute", false);
            double beltRate = ((Conveyor) Blocks.conveyor).displayedSpeed;
            double target = whole ? 0 : rate.asDouble();
            CapacityAnalysis.Recipe recipe = whole ? null : CapacityAnalysis.recipe(name);
            GenericCrafter factory = whole || recipe.oreTiles() > 0 ? null : (GenericCrafter) content.block(recipe.block());
            int count = factory == null ? 1 : recipe.factoriesFor(target);
            if (count > 6) return error("factory count limit");
            if (!Double.isFinite(beltRate) || beltRate <= 0 || factory != null && target / count > beltRate) {
                return error("insufficient output belt bandwidth");
            }
            if (!whole && factory == null && !args.has("x")) {
                return error("invalid x");
            }
            Map<Item, Double> needs = new LinkedHashMap<>();
            if (!whole) {
                if (factory == null) needs.put(product, target);
                else recipe.inputsPerSec().forEach((item, amount) ->
                    needs.put(content.item(item), target * (amount / recipe.outputPerSec())));
            }

            var core = player.bestCore();
            if (core != null && world.build(core.tileX(), core.tileY()) != core) {
                return error("stale core reference");
            }
            Building receiver = core;
            if (args.has("to_x") || args.has("to_y")) {
                Tile t = world.tile(integer(args, "to_x"), integer(args, "to_y"));
                receiver = t == null ? null : t.build;
            }
            if (receiver == null || receiver.team != player.team() || !(receiver.block instanceof StorageBlock
                || receiver.block instanceof GenericCrafter && receiver.block.consumesItem(product))) {
                return error("expected allied core, storage or compatible factory destination");
            }
            if (receiver.items.get(product) >= receiver.getMaximumAccepted(product)) return error("destination full");
            if (whole && !(receiver.block instanceof StorageBlock)) return error("ore field requires core or storage");

            boolean autoPatch = whole && !args.has("x");
            boolean autoSite = !whole && factory != null && !args.has("x");
            int[] terrainWalk = (autoPatch || autoSite) ? terrainWalkDistances(receiver) : null;
            List<int[]> candidates;
            if (autoPatch) {
                candidates = autoSelectPatches(product, receiver, terrainWalk);
            } else if (autoSite) {
                candidates = autoSelectFactorySites(product, needs, receiver, terrainWalk);
            } else {
                candidates = List.of(new int[]{integer(args, "x"), integer(args, "y"), args.has("radius") ? integer(args, "radius") : 18});
            }
            int overrideRadius = args.has("radius") ? integer(args, "radius") : -1;
            long deadline = System.nanoTime() + 4_500_000_000L;
            String lastError = null;
            int tries = Math.min(candidates.size(), autoPatch ? 12 : (autoSite ? 10 : 1));
            for (int i = 0; i < tries; i++) {
                if (i > 0 && System.nanoTime() > deadline) break;
                int[] c = candidates.get(i);
                int rad = overrideRadius >= 0 ? overrideRadius : c[2];
                try {
                    ProductionPlanner planner = new ProductionPlanner(args, product, whole, target, recipe, factory,
                        count, needs, receiver, terrainWalk, execute, c[0], c[1], rad, autoPatch, autoSite);
                    Outcome outcome = planner.solve();
                    if (outcome.terminal || (!autoPatch && !autoSite)) return outcome.json;
                    lastError = "candidate (" + c[0] + "," + c[1] + ") incomplete";
                } catch (PlannerLayout.NoPlan | IllegalArgumentException e) {
                    lastError = e.getMessage();
                    if (!autoPatch && !autoSite) return error(lastError);
                }
            }
            return error(lastError != null ? lastError : "no viable auto-selected site for " + product.name);
        } catch (PlannerLayout.NoPlan | IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    private static int integer(JsonValue args, String key) {
        try {
            return Args.reqInt(args, key);
        } catch (IllegalArgumentException e) {
            throw new PlannerLayout.NoPlan("invalid " + key);
        }
    }

    private ProductionPlanner(JsonValue args, Item product, boolean whole, double target,
                              CapacityAnalysis.Recipe recipe, GenericCrafter factory, int count,
                              Map<Item, Double> needs, Building receiver, int[] terrainWalk, boolean execute,
                              int x, int y, int radius, boolean autoSelectedPatch, boolean autoSelectedSite) {
        if (world.tile(x, y) == null || radius < 1 || radius > 40) throw new PlannerLayout.NoPlan("invalid center or radius (1-40)");
        this.product = product;
        this.target = target;
        this.recipe = recipe;
        this.factory = factory;
        this.count = count;
        this.needs.putAll(needs);
        this.receiver = receiver;
        this.execute = execute;
        this.centerX = x;
        this.centerY = y;
        this.searchRadius = radius;
        this.autoSelectedPatch = autoSelectedPatch;
        this.autoSelectedSite = autoSelectedSite;

        layout = new PlannerLayout(receiver, terrainWalk, autoSelectedPatch || autoSelectedSite);
        field = whole ? new OreField(layout, product, args, x, y, radius, autoSelectedPatch) : null;
        sites = whole ? null : new PlannerSites(layout, x, y, radius, this.needs.keySet(), factory);
        group = factory == Blocks.siliconSmelter && count == 4 && target == count * recipe.outputPerSec()
            ? new SiliconGroup(layout, recipe, x, y, radius) : null;
    }

    private static int[] terrainWalkDistances(Building receiver) {
        int w = world.width(), h = world.height();
        int[] dist = new int[w * h];
        Arrays.fill(dist, -1);
        ArrayDeque<Tile> q = new ArrayDeque<>();
        List<Building> seeds = new ArrayList<>();
        seeds.add(receiver);
        if (receiver instanceof CoreBuild core) {
            core.tile.getLinkedTilesAs(core.block, ct -> {
                for (int d = 0; d < 4; d++) {
                    Tile n = ct.nearby(d);
                    if (n == null || n.build == null || n.build == core || n.team() != player.team()) continue;
                    if (n.block() instanceof StorageBlock || n.block() instanceof Router) seeds.add(n.build);
                }
            });
        }
        for (Building b : seeds) {
            b.tile.getLinkedTilesAs(b.block, t -> {
                int idx = t.y * w + t.x;
                if (dist[idx] == -1) {
                    dist[idx] = 0;
                    q.add(t);
                }
            });
        }
        int[] dx = {1, -1, 0, 0}, dy = {0, 0, 1, -1};
        while (!q.isEmpty()) {
            Tile cur = q.remove();
            int nd = dist[cur.y * w + cur.x] + 1;
            for (int d = 0; d < 4; d++) {
                int nx = cur.x + dx[d], ny = cur.y + dy[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int nidx = ny * w + nx;
                if (dist[nidx] != -1) continue;
                Tile nt = world.tile(nx, ny);
                if (nt == null || nt.floor().isDeep() || (nt.solid() && nt.build == null)) continue;
                dist[nidx] = nd;
                q.add(nt);
            }
        }
        return dist;
    }

    private static boolean inSafeZone(Tile t) {
        if (t == null) return false;
        if (spawner == null) return true;
        float limit = state.rules.dropZoneRadius + 6f * tilesize;
        for (Tile sp : spawner.getSpawns()) {
            if (sp != null && t.within(sp, limit)) return false;
        }
        return true;
    }

    private static int[] walkDistances(List<Tile> starts, Building receiver) {
        int w = world.width(), h = world.height();
        int[] dist = new int[w * h];
        Arrays.fill(dist, -1);
        ArrayDeque<Tile> q = new ArrayDeque<>();
        for (Tile s : starts) {
            if (s == null) continue;
            int idx = s.y * w + s.x;
            if (dist[idx] != -1) continue;
            dist[idx] = 0;
            q.add(s);
        }
        int[] dx = {1, -1, 0, 0}, dy = {0, 0, 1, -1};
        while (!q.isEmpty()) {
            Tile cur = q.remove();
            int nd = dist[cur.y * w + cur.x] + 1;
            for (int d = 0; d < 4; d++) {
                int nx = cur.x + dx[d], ny = cur.y + dy[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int nidx = ny * w + nx;
                if (dist[nidx] != -1) continue;
                Tile nt = world.tile(nx, ny);
                if (nt == null || nt.floor().isDeep()) continue;
                boolean pass = nt.build == receiver
                    || nt.block() == Blocks.air
                    || nt.block() instanceof Conveyor
                    || nt.block() instanceof Junction
                    || (nt.build != null && nt.team() == player.team() && nt.block() instanceof Drill)
                    || !nt.block().solid;
                if (!pass) continue;
                dist[nidx] = nd;
                q.add(nt);
            }
        }
        return dist;
    }

    private static List<Tile> spawnTiles() {
        List<Tile> out = new ArrayList<>();
        if (spawner != null) {
            for (Tile sp : spawner.getSpawns()) {
                if (sp != null) out.add(sp);
            }
        }
        return out;
    }

    private static boolean isSameOreFriendlyDrill(Tile t, Item item) {
        return t.build instanceof Drill.DrillBuild db && db.team == player.team() && db.dominantItem == item;
    }

    private static boolean hasFreeDrillFootprint(int minX, int maxX, int minY, int maxY, Item item,
                                                 Map<Tile, BuildPlan> queued) {
        int size = item == Items.thorium ? 3 : 2;
        int minOre = (size * size + 1) / 2;
        for (int x = minX; x + size - 1 <= maxX; x++) {
            for (int y = minY; y + size - 1 <= maxY; y++) {
                boolean ok = true;
                int ore = 0;
                for (int dx = 0; dx < size && ok; dx++) {
                    for (int dy = 0; dy < size; dy++) {
                        Tile t = world.tile(x + dx, y + dy);
                        if (t == null || t.block() != Blocks.air || queued.containsKey(t)) {
                            ok = false;
                            break;
                        }
                        if (t.drop() == item) ore++;
                    }
                }
                if (ok && ore >= minOre) return true;
            }
        }
        return false;
    }

    private static List<PatchCluster> scanClusters(Item item, int[] walkRecv, int[] walkSpawn,
                                                   Map<Tile, BuildPlan> queued, int minFreeOre) {
        int w = world.width(), h = world.height();
        boolean[] seen = new boolean[w * h];
        int[] dx = {1, -1, 0, 0}, dy = {0, 0, 1, -1};
        List<PatchCluster> clusters = new ArrayList<>();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                if (seen[idx]) continue;
                Tile start = world.tile(x, y);
                if (start == null || start.drop() != item || !inSafeZone(start)) continue;
                if (start.block() != Blocks.air && !isSameOreFriendlyDrill(start, item)) continue;
                seen[idx] = true;
                ArrayDeque<Tile> q = new ArrayDeque<>();
                q.add(start);
                long sx = 0, sy = 0, fsx = 0, fsy = 0;
                int total = 0, freeCnt = 0, covered = 0;
                int minX = x, maxX = x, minY = y, maxY = y;
                int bestRecv = Integer.MAX_VALUE, bestSpawn = Integer.MAX_VALUE;
                while (!q.isEmpty()) {
                    Tile cur = q.remove();
                    total++;
                    sx += cur.x;
                    sy += cur.y;
                    minX = Math.min(minX, cur.x);
                    maxX = Math.max(maxX, cur.x);
                    minY = Math.min(minY, cur.y);
                    maxY = Math.max(maxY, cur.y);
                    int cidx = cur.y * w + cur.x;
                    if (walkSpawn[cidx] >= 0 && walkSpawn[cidx] < bestSpawn) bestSpawn = walkSpawn[cidx];
                    if (isSameOreFriendlyDrill(cur, item)) {
                        covered++;
                    } else if (cur.block() == Blocks.air && !queued.containsKey(cur)) {
                        freeCnt++;
                        fsx += cur.x;
                        fsy += cur.y;
                        if (walkRecv[cidx] >= 0 && walkRecv[cidx] < bestRecv) bestRecv = walkRecv[cidx];
                    }
                    for (int d = 0; d < 4; d++) {
                        int nx = cur.x + dx[d], ny = cur.y + dy[d];
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                        int nidx = ny * w + nx;
                        if (seen[nidx]) continue;
                        Tile nt = world.tile(nx, ny);
                        if (nt != null && nt.drop() == item && inSafeZone(nt)
                            && (nt.block() == Blocks.air || isSameOreFriendlyDrill(nt, item))) {
                            seen[nidx] = true;
                            q.add(nt);
                        }
                    }
                }
                if (freeCnt < minFreeOre || bestRecv == Integer.MAX_VALUE || bestRecv > PlannerLayout.MAX_LENGTH - 12) continue;
                boolean hasSite = hasFreeDrillFootprint(minX - 1, maxX + 1, minY - 1, maxY + 1, item, queued);
                int cx = (int) Math.round((double) fsx / freeCnt);
                int cy = (int) Math.round((double) fsy / freeCnt);
                int half = Math.max((maxX - minX + 1) / 2, (maxY - minY + 1) / 2);
                int rad = Math.max(8, Math.min(28, half + 4));
                clusters.add(new PatchCluster(cx, cy, rad, total, freeCnt, covered, bestRecv,
                    bestSpawn == Integer.MAX_VALUE ? -1 : bestSpawn, hasSite));
            }
        }
        return clusters;
    }

    private static List<int[]> autoSelectPatches(Item item, Building receiver, int[] terrainWalk) {
        int[] walkRecv = terrainWalk != null ? terrainWalk : walkDistances(List.of(receiver.tile), receiver);
        int[] walkSpawn = walkDistances(spawnTiles(), receiver);
        int w = world.width();
        Map<Tile, BuildPlan> queued = Plans.reservations(player.unit());
        List<int[]> result = new ArrayList<>();

        // 1. 优先接通距收料端最近且安全的未接线同矿己方钻头。
        record ExistingCand(int x, int y, int dist) {}
        List<ExistingCand> existing = new ArrayList<>();
        for (var b : mindustry.gen.Groups.build) {
            if (!(b instanceof Drill.DrillBuild db)) continue;
            if (db.dominantItem != item || !PlannerLayout.isUnconnectedDrill(db) || !inSafeZone(db.tile)) continue;
            int d = walkRecv[db.tileY() * w + db.tileX()];
            if (d >= 0 && d <= PlannerLayout.MAX_LENGTH - 12) existing.add(new ExistingCand(db.tileX(), db.tileY(), d));
        }
        existing.sort(Comparator.comparingInt(ExistingCand::dist));
        for (ExistingCand ec : existing) {
            if (result.size() >= 4) break;
            boolean dup = false;
            for (int[] prev : result) {
                if (Math.hypot(prev[0] - ec.x, prev[1] - ec.y) < 10) {
                    dup = true;
                    break;
                }
            }
            if (!dup) result.add(new int[]{ec.x, ec.y, 14});
        }

        // 2. 按步行可达距离、未覆盖矿量与敌侧惩罚对全图安全矿簇排序（最多 48 块）。
        List<PatchCluster> clusters = scanClusters(item, walkRecv, walkSpawn, queued, 4);
        clusters.removeIf(c -> {
            if (!c.hasDrillSite) return true;
            double coverage = c.totalOre == 0 ? 1.0 : (double) c.coveredOre / c.totalOre;
            return c.freeOre < 6 && coverage >= 0.65;
        });
        clusters.sort(Comparator.comparingDouble(c -> {
            double coverage = c.totalOre == 0 ? 1.0 : (double) c.coveredOre / c.totalOre;
            double score = c.walkRecv * 0.6 - Math.min(100, c.freeOre) * 1.2;
            if (coverage >= 0.65) score += 500;
            else if (coverage >= 0.35) score += 180;
            if (c.walkSpawn >= 0 && c.walkSpawn < c.walkRecv + 16) score += 600;
            return score;
        }));
        for (PatchCluster c : clusters) {
            if (result.size() >= 48) break;
            result.add(new int[]{c.cx, c.cy, c.rad});
        }
        if (result.isEmpty()) throw new PlannerLayout.NoPlan("no safe mineable patch found for " + item.name);
        return result;
    }

    private static List<int[]> autoSelectFactorySites(Item product, Map<Item, Double> needs, Building receiver, int[] terrainWalk) {
        Item primary = null;
        for (Item it : needs.keySet()) {
            if (it != Items.sand) {
                primary = it;
                break;
            }
        }
        if (primary == null) primary = needs.keySet().iterator().next();
        boolean needSand = needs.containsKey(Items.sand);

        int[] walkRecv = terrainWalk != null ? terrainWalk : walkDistances(List.of(receiver.tile), receiver);
        int[] walkSpawn = walkDistances(spawnTiles(), receiver);
        Map<Tile, BuildPlan> queued = Plans.reservations(player.unit());
        List<PatchCluster> clusters = scanClusters(primary, walkRecv, walkSpawn, queued, 8);

        record SiteCand(int x, int y, int rad, double score) {}
        List<SiteCand> cands = new ArrayList<>();
        int w = world.width(), h = world.height();
        for (PatchCluster c : clusters) {
            if (!c.hasDrillSite) continue;
            if (c.walkSpawn >= 0 && c.walkSpawn < c.walkRecv + 16) continue;
            double coverage = c.totalOre == 0 ? 1.0 : (double) c.coveredOre / c.totalOre;
            double covPenalty = coverage >= 0.65 ? 500 : (coverage >= 0.35 ? 180 : 0);
            if (!needSand) {
                double score = c.walkRecv * 0.35 - Math.min(60, c.freeOre) * 0.9 + covPenalty;
                cands.add(new SiteCand(c.cx, c.cy, Math.max(16, Math.min(24, c.rad + 4)), score));
                continue;
            }
            int sandCount = 0;
            long sx = 0, sy = 0;
            int minX = Math.max(0, c.cx - 22), maxX = Math.min(w - 1, c.cx + 22);
            int minY = Math.max(0, c.cy - 22), maxY = Math.min(h - 1, c.cy + 22);
            for (int y = minY; y <= maxY; y++) {
                for (int x = minX; x <= maxX; x++) {
                    Tile t = world.tile(x, y);
                    if (t == null || t.drop() != Items.sand || t.floor().isLiquid || t.block() != Blocks.air || !inSafeZone(t) || queued.containsKey(t)) continue;
                    sandCount++;
                    sx += x;
                    sy += y;
                }
            }
            if (sandCount < 12) continue;
            int scx = (int) Math.round((double) sx / sandCount);
            int scy = (int) Math.round((double) sy / sandCount);
            double sandDist = Math.hypot(c.cx - scx, c.cy - scy);
            int midX = (c.cx + scx) / 2, midY = (c.cy + scy) / 2;
            int rad = Math.max(18, Math.min(28, (int) Math.ceil(sandDist / 2.0) + 10));
            double score = c.walkRecv * 0.35 + sandDist * 2.5 - Math.min(60, c.freeOre) * 0.9 - Math.min(60, sandCount) * 0.4 + covPenalty;
            cands.add(new SiteCand(midX, midY, rad, score));
        }
        cands.sort(Comparator.comparingDouble(SiteCand::score));
        List<int[]> result = new ArrayList<>();
        for (SiteCand sc : cands) {
            if (result.size() >= 16) break;
            result.add(new int[]{sc.x, sc.y, sc.rad});
        }
        if (result.isEmpty()) throw new PlannerLayout.NoPlan("no safe factory site found for " + product.name);
        return result;
    }

    private Outcome solve() {
        if ((autoSelectedPatch || autoSelectedSite) && receiver instanceof CoreBuild core) {
            if (layout.coreSinkCount() < 6 && (layout.directCoreOccupiedCount() >= 1 || layout.freeCoreSinkFaces() <= 10)) {
                layout.tryAddCoreCollector(core, centerX, centerY);
            }
        }
        if (field != null) {
            for (var mine : field.solve()) feeds.add(new Feed(product, mine, layout.destination));
            return report();
        }
        if (factory == null) {
            if (supply(layout.destination) < target) return new Outcome(false, error(shortage));
        } else if (!placeGroup()) {
            var candidates = sites.factories();
            for (int i = 0; i < count; i++) {
                try {
                    shortage = "no isolated factory site with a deliverable output";
                    if (!placeFactory(candidates)) return new Outcome(false, incomplete(shortage));
                } catch (PlannerLayout.NoPlan exhausted) {
                    return new Outcome(false, incomplete(exhausted.getMessage()));
                }
            }
        }
        layout.checkTime();
        return report();
    }

    private boolean placeGroup() {
        if (group == null || !group.place()) return false;
        feeds.addAll(group.feeds);
        for (var p : group.factories) machines.add(new Machine(p, target / count, recipe.outputPerSec()));
        return true;
    }

    private String incomplete(String reason) {
        return error("connected " + machines.size() + "/" + count + " factories, " + reason);
    }

    private boolean placeFactory(List<Tile> candidates) {
        int tries = 0;
        // 按满载产量预留共用成品带，避免分摊目标低于实际进料能力时超订。
        var output = new PlannerLanes.Cargo(product, layout.destination, Math.min(recipe.outputPerSec(), beltRate));
        // 单原料产线优先沿首台工厂的出货侧排开。保留同组内的原选址顺序及未对齐的候选。
        if (needs.size() == 1 && !machines.isEmpty()) {
            var first = machines.get(0).plan;
            boolean horizontal = Math.abs(first.x - layout.destination.x) >= Math.abs(first.y - layout.destination.y);
            candidates = candidates.stream().sorted(Comparator.comparing(
                t -> horizontal ? t.x != first.x : t.y != first.y)).toList();
        }
        for (Tile t : candidates) {
            int mark = layout.plans.size(), n = feeds.size();
            BuildPlan p = new BuildPlan(t.x, t.y, 0, factory);
            if (!layout.connect(p, output)) continue;
            double capacity = supply(p);
            if (capacity >= target / count) {
                machines.add(new Machine(p, target / count, capacity));
                return true;
            }
            layout.undo(mark);
            feeds.subList(n, feeds.size()).clear();
            if (++tries >= 16) break;
        }
        return false;
    }

    private double supply(BuildPlan sink) {
        double capacity = factory == null ? Double.POSITIVE_INFINITY : Math.min(recipe.outputPerSec(), beltRate);
        for (var entry : needs.entrySet()) {
            Item item = entry.getKey();
            double needed = entry.getValue() / count, supplied = 0;
            while (supplied < needed) {
                if (feeds.size() >= 24) {
                    shortage = "drill limit while supplying " + item.name;
                    return 0;
                }
                PlannerSites.Mine chosen = null;
                for (var m : sites.ranked(item, sink, needed - supplied)) {
                    BuildPlan p = new BuildPlan(m.tile().x, m.tile().y, 0, m.drill());
                    if (layout.connect(p, new PlannerLanes.Cargo(item, sink, Math.min(m.rate(), beltRate)))) {
                        chosen = m;
                        break;
                    }
                }
                if (chosen == null) {
                    shortage = "no further isolated " + item.name + " supply, connected " + supplied + " of " + needed + "/s";
                    return 0;
                }
                feeds.add(new Feed(item, chosen, sink));
                supplied += Math.min(chosen.rate(), beltRate);
            }
            capacity = Math.min(capacity, supplied * (target / entry.getValue()));
        }
        return capacity;
    }

    private Outcome report() {
        layout.pruneUnusedCollectors();
        StringJoiner plans = new StringJoiner(",", "[", "]");
        double power = field != null ? 0 : recipe.powerPerSec() * machines.size();
        int bridgeCount = 0;
        for (BuildPlan p : layout.plans) {
            String bridgeCfg = "";
            if (p.config instanceof Point2 off) {
                bridgeCfg = ",\"bridge_to\":[" + (p.x + off.x) + "," + (p.y + off.y) + "]";
            }
            if (p.block instanceof mindustry.world.blocks.distribution.ItemBridge) bridgeCount++;
            plans.add("{\"block\":" + quote(p.block.name) + ",\"x\":" + p.x + ",\"y\":" + p.y + ",\"rotation\":" + p.rotation + bridgeCfg + "}");
            if (p.block != factory && p.block.consPower != null) power += 60f * p.block.consPower.usage;
        }
        // 与 batch_build 共享最终放置、相邻带、资源倍率和库存语义。永不转发调用者的执行参数。
        boolean merge = layout.lanes.requiresMerge();
        Jval preview = BuildTools.previewPlans(layout.plans, merge).toJval();
        if (!preview.has("missing_cost")) {
            return new Outcome(false, error(preview.getString("error", "batch validation failed")));
        }
        Jval missing = preview.get("missing_cost");
        if (!preview.getBool("ok", false) && (missing.asObject().size == 0 || preview.get("errors").asArray().size != 1)) {
            Jval errs = preview.get("errors");
            String firstErr = errs != null && errs.isArray() && errs.asArray().size > 0
                ? errs.asArray().get(0).asString() : "unknown";
            return new Outcome(false, error("batch validation failed: " + firstErr));
        }
        boolean stocked = state.rules.infiniteResources || player.bestCore() != null && missing.asObject().size == 0;
        boolean ready = stocked && !player.dead() && player.unit() != null && player.unit().canBuild();
        StringJoiner drills = new StringJoiner(",", "[", "]"), factories = new StringJoiner(",", "[", "]");
        Map<Item, Double> supply = new LinkedHashMap<>();
        for (Feed f : feeds) {
            var m = f.mine;
            supply.merge(f.item, Math.min(m.rate(), beltRate), Double::sum);
            drills.add("{\"block\":" + quote(m.drill().name) + ",\"x\":" + m.tile().x + ",\"y\":" + m.tile().y
                + ",\"item\":" + quote(f.item.name) + ",\"ore_tiles\":" + m.count() + ",\"items_per_sec\":" + m.rate()
                + (field == null ? "" : ",\"lane\":" + layout.lanes.lane(m.tile()))
                + ",\"to_x\":" + f.sink.x + ",\"to_y\":" + f.sink.y + "}");
        }
        if (field != null) {
            for (var link : layout.existingLinks) {
                supply.merge(link.item(), Math.min(link.rate(), beltRate), Double::sum);
            }
        }
        for (Machine m : machines) {
            factories.add("{\"block\":" + quote(m.plan.block.name) + ",\"x\":" + m.plan.x + ",\"y\":" + m.plan.y
                + ",\"target_per_sec\":" + m.target + ",\"estimated_per_sec\":" + m.capacity + "}");
        }
        double estimate = factory == null ? supply.getOrDefault(product, 0.0) : machines.stream().mapToDouble(Machine::capacity).sum();
        Map<Item, Double> full = new LinkedHashMap<>();
        if (field == null) recipe.inputsPerSec().forEach((item, rate) -> full.put(content.item(item), rate * count));
        boolean externalSink = layout.destination.block instanceof GenericCrafter;
        boolean execOk = false;
        long taskId = 0;
        String taskState = null;
        int execQueued = 0, pendingTasks = 0, queuePos = -1;
        String execError = null;
        if (execute && ready) {
            Jval exec = ConstructionTask.executeOrQueue(layout.plans, merge);
            execOk = exec.getBool("ok", false);
            if (execOk) {
                taskId = exec.getLong("task_id", 0);
                taskState = exec.getString("state", "running");
                execQueued = exec.getInt("queued", 0);
                pendingTasks = exec.getInt("pending_tasks", 0);
                if (exec.has("queue_position")) queuePos = exec.getInt("queue_position", 0);
            } else {
                execError = exec.getString("error", "execution failed");
            }
        }
        boolean finalOk = execute ? (ready && execOk) : ready;
        String finalErr = !ready ? (stocked ? "no active builder" : "insufficient core resources")
            : (execute && !execOk ? execError : null);
        return new Outcome(true, "{\"ok\":" + finalOk + ",\"dry_run\":" + !(execute && execOk) + ",\"queued\":" + execQueued
            + (execute ? ",\"executed\":" + (ready && execOk) + ",\"plans_count\":" + layout.plans.size() : "")
            + (execute && execOk ? ",\"task_id\":" + taskId + ",\"task_state\":" + quote(taskState)
                + ",\"pending_tasks\":" + pendingTasks + (queuePos >= 0 ? ",\"queue_position\":" + queuePos : "") : "")
            + ",\"batch_ready\":" + ready
            + ",\"model\":\"steady_state_upper_bound\",\"requires_downstream_check\":" + externalSink
            + ",\"executable\":" + (ready && power == 0 && !externalSink) + ",\"product\":" + quote(product.name)
            + ",\"allow_merge\":" + merge
            + (autoSelectedPatch ? ",\"auto_selected_patch\":true,\"x\":" + centerX + ",\"y\":" + centerY + ",\"radius\":" + searchRadius : "")
            + (autoSelectedSite ? ",\"auto_selected_site\":true,\"x\":" + centerX + ",\"y\":" + centerY + ",\"radius\":" + searchRadius : "")
            + ",\"added_collectors\":" + layout.addedCollectorCount()
            + ",\"merged_existing_routes\":" + layout.existingMergeCount()
            + ",\"bridges\":" + (bridgeCount / 2)
            + (field == null ? ",\"target_per_sec\":" + target : field.report())
            + ",\"estimated_per_sec\":" + estimate
            + ",\"to_x\":" + layout.destination.x + ",\"to_y\":" + layout.destination.y
            + ",\"belt_per_sec\":" + beltRate + ",\"inputs_per_sec\":" + rates(full)
            + ",\"target_inputs_per_sec\":" + rates(needs) + ",\"supply_per_sec\":" + rates(supply)
            + ",\"drills\":" + drills + ",\"factories\":" + factories + ",\"power_needed_per_sec\":" + power
            + ",\"requires_external_power\":" + (power > 0) + ",\"infinite_resources\":" + state.rules.infiniteResources
            + ",\"core_available\":" + (player.bestCore() != null)
            + ",\"total_cost\":" + Plans.toJson(preview.get("total_cost"))
            + ",\"missing_cost\":" + Plans.toJson(missing)
            + (finalErr == null ? "" : ",\"error\":" + quote(finalErr))
            + ",\"plans\":" + (execute && execOk ? "[]" : plans) + "}");
    }

    private static String rates(Map<Item, Double> rates) {
        StringJoiner json = new StringJoiner(",", "{", "}");
        rates.forEach((item, rate) -> json.add(quote(item.name) + ":" + rate));
        return json.toString();
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"dry_run\":true,\"queued\":0,\"batch_ready\":false,\"executable\":false,\"plans\":[],\"error\":" + quote(reason) + "}";
    }
}
