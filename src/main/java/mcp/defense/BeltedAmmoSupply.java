package mcp.defense;

import arc.math.geom.Geometry;
import arc.math.geom.Point2;
import arc.util.serialization.Jval;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.core.DrillOre;
import mcp.core.GameGuards;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.production.Drill;

import java.util.*;

import static mindustry.Vars.*;

/** 就地采矿/制弹直供前线拉链炮阵 ammo_inlet（支持直行交叉与跨障物品桥）。仅在游戏主线程使用。 */
final class BeltedAmmoSupply {
    private static final int SEARCH_RADIUS = 80;
    private static final int MAX_ROUTE_LEN = 144;
    private static final int MAX_VISITS = 40000;
    private static final int MAX_BRIDGES = 3;

    record Result(boolean supplied, boolean allowMerge, String reason, int drills, int crafters, List<BuildPlan> extraPlans) {}

    private record Step(Tile tile, Step prev, int dir, int cost, int length, int turns, int bridgesUsed,
                        Tile bridgeSender, Tile bridgeReceiver, int bridgeDir, int junctions) {}
    private record ValidationOutcome(Result result, boolean insufficient) {}

    private BeltedAmmoSupply() {}

    static Result attach(
        Block turret,
        int[] inlet,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressUsed,
        Map<Tile, BuildPlan> reserved
    ) {
        if (inlet == null) return fail("no_ammo_inlet");
        Tile inletTile = world.tile(inlet[0], inlet[1]);
        if (inletTile == null) return fail("invalid_ammo_inlet");

        Set<Tile> fortressSet = new HashSet<>(fortressUsed);
        fortressSet.remove(inletTile);

        if (turret == Blocks.duo) {
            return attachDirectOre(Items.copper, inletTile, facing, beltRot, fortressGoals, fortressSet, reserved);
        }
        if (turret == Blocks.scatter) {
            return attachDirectOre(Items.lead, inletTile, facing, beltRot, fortressGoals, fortressSet, reserved);
        }
        if (turret == Blocks.hail) {
            return attachGraphite(inletTile, facing, beltRot, fortressGoals, fortressSet, reserved);
        }
        return fail("turret_needs_no_belt_ammo");
    }

    private static Result fail(String reason) {
        return new Result(false, false, reason, 0, 0, List.of());
    }

    private static Result attachDirectOre(
        Item ore,
        Tile inletTile,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved
    ) {
        var core = GameGuards.activeCore();
        boolean usePneumatic = !state.rules.isBanned(Blocks.pneumaticDrill)
            && (state.rules.infiniteResources || (core != null && core.items.get(Items.graphite) >= 50));
        if (usePneumatic) {
            Result res = attachDirectOreWithDrill((Drill) Blocks.pneumaticDrill, ore, inletTile, facing, beltRot,
                fortressGoals, fortressSet, reserved);
            if (res.supplied()) return res;
        }
        return attachDirectOreWithDrill((Drill) Blocks.mechanicalDrill, ore, inletTile, facing, beltRot,
            fortressGoals, fortressSet, reserved);
    }

    private static Result attachDirectOreWithDrill(
        Drill drill,
        Item ore,
        Tile inletTile,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved
    ) {
        int bx = -Geometry.d4x(facing), by = -Geometry.d4y(facing);
        List<Tile> candidates = findDrillSites(drill, ore, inletTile, bx, by, fortressSet, reserved, Set.of());
        if (candidates.isEmpty()) return fail("no_safe_" + ore.name + "_ore_nearby");

        double perTile = DrillOre.drillPerTile(drill, ore);
        double targetRate = 1.5;
        int maxDrills = drill == Blocks.pneumaticDrill ? 3 : 4;
        int tried = 0;
        boolean sawInsufficient = false;
        for (Tile dAnchor : candidates) {
            if (++tried > 20) break;
            Set<Tile> drillFoot = footprintSet(drill, dAnchor.x, dAnchor.y);
            if (!drillClearForNewBuild(drillFoot, fortressSet, reserved, Set.of())) continue;

            List<Tile> starts = emptyPerimeter(drillFoot, fortressSet, reserved, Set.of(), null);
            if (starts.isEmpty()) continue;

            List<BuildPlan> route = routeToInlet(starts, inletTile, beltRot, drillFoot, fortressSet, reserved, ore, Set.of());
            if (route == null) continue;

            List<BuildPlan> extras = new ArrayList<>();
            extras.add(new BuildPlan(dAnchor.x, dAnchor.y, 0, drill));
            extras.addAll(route);
            ValidationOutcome first = validateCombined(fortressGoals, extras, 1, 0);
            if (first.result() == null) {
                if (first.insufficient()) sawInsufficient = true;
                continue;
            }
            Result best = first.result();
            int drills = 1;
            double rate = DrillOre.count(drill, dAnchor, ore) * perTile;
            Map<Tile, Integer> oreBelts = new LinkedHashMap<>();
            Set<Tile> used = new LinkedHashSet<>(drillFoot);
            for (BuildPlan bp : route) {
                used.add(bp.tile());
                if (bp.block == Blocks.conveyor) oreBelts.put(bp.tile(), bp.rotation);
            }

            // 按目标吞吐增量补钻并逐台复核；优先直贴矿带，否则用短距隔离支线汇入主带。
            while (drills < maxDrills && rate < targetRate) {
                boolean added = false;
                List<Tile> more = findDrillSites(drill, ore, inletTile, bx, by, fortressSet, reserved, used);
                for (Tile d2 : more) {
                    Set<Tile> foot2 = footprintSet(drill, d2.x, d2.y);
                    if (!touchesSet(foot2, oreBelts.keySet())) continue;
                    if (!drillClearForNewBuild(foot2, fortressSet, reserved, used)) continue;
                    List<BuildPlan> trial = new ArrayList<>(extras.size() + 1);
                    trial.addAll(extras);
                    trial.add(new BuildPlan(d2.x, d2.y, 0, drill));
                    ValidationOutcome ok = validateCombined(fortressGoals, trial, drills + 1, 0);
                    if (ok.result() != null) {
                        extras = trial;
                        best = ok.result();
                        used.addAll(foot2);
                        drills++;
                        rate += DrillOre.count(drill, d2, ore) * perTile;
                        added = true;
                        break;
                    }
                }
                if (added) continue;

                for (Tile d2 : more) {
                    Set<Tile> foot2 = footprintSet(drill, d2.x, d2.y);
                    if (!drillClearForNewBuild(foot2, fortressSet, reserved, used)) continue;
                    List<BuildPlan> tap = findOreTap(foot2, oreBelts, used, fortressSet, reserved, ore, 8);
                    if (tap == null) continue;
                    List<BuildPlan> trial = new ArrayList<>(extras.size() + 1 + tap.size());
                    trial.addAll(extras);
                    trial.add(new BuildPlan(d2.x, d2.y, 0, drill));
                    trial.addAll(tap);
                    ValidationOutcome ok = validateCombined(fortressGoals, trial, drills + 1, 0);
                    if (ok.result() != null) {
                        extras = trial;
                        best = ok.result();
                        used.addAll(foot2);
                        for (BuildPlan bp : tap) {
                            used.add(bp.tile());
                            oreBelts.put(bp.tile(), bp.rotation);
                        }
                        drills++;
                        rate += DrillOre.count(drill, d2, ore) * perTile;
                        added = true;
                        break;
                    }
                }
                if (!added) break;
            }
            return best;
        }
        return fail(sawInsufficient ? "insufficient_core_resources" : "no_isolated_" + ore.name + "_route_to_inlet");
    }

    private record TapStep(Tile tile, TapStep prev, int dir, int len) {}

    private static List<BuildPlan> findOreTap(
        Set<Tile> drillFoot, Map<Tile, Integer> oreBelts, Set<Tile> used,
        Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Item ore, int maxLen
    ) {
        ArrayDeque<TapStep> queue = new ArrayDeque<>();
        Set<Tile> visited = new HashSet<>();
        for (Tile d : drillFoot) {
            for (int dir = 0; dir < 4; dir++) {
                Tile s1 = d.nearby(dir);
                if (s1 == null || drillFoot.contains(s1) || oreBelts.containsKey(s1)) continue;
                if (!canOreTapTile(s1, used, fortressSet, reserved, ore) || !visited.add(s1)) continue;
                queue.add(new TapStep(s1, null, dir, 1));
            }
        }
        while (!queue.isEmpty()) {
            TapStep cur = queue.remove();
            for (int dir = 0; dir < 4; dir++) {
                Tile v = cur.tile.nearby(dir);
                if (v == null) continue;
                Integer trunkRot = oreBelts.get(v);
                if (trunkRot != null) {
                    if (dir == (trunkRot + 2) % 4) continue;
                    List<BuildPlan> plans = new ArrayList<>(cur.len);
                    int outDir = dir;
                    for (TapStep p = cur; p != null; p = p.prev) {
                        plans.add(new BuildPlan(p.tile.x, p.tile.y, outDir, Blocks.conveyor));
                        outDir = p.dir;
                    }
                    Collections.reverse(plans);
                    return plans;
                }
                if (cur.len >= maxLen || drillFoot.contains(v)) continue;
                if (!canOreTapTile(v, used, fortressSet, reserved, ore) || !visited.add(v)) continue;
                queue.add(new TapStep(v, cur, dir, cur.len + 1));
            }
        }
        return null;
    }

    private static boolean canOreTapTile(
        Tile t, Set<Tile> used, Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Item ore
    ) {
        if (t == null || used.contains(t) || fortressSet.contains(t) || reserved.containsKey(t)
            || t.block() != Blocks.air || inDropZone(t)) {
            return false;
        }
        if (!GameGuards.insideLimits(t) || !GameGuards.visible(t)) return false;
        if (!Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile adj = t.nearby(d);
            if (adj == null) continue;
            if (fortressSet.contains(adj) || reserved.containsKey(adj)) return false;
            Building b = adj.build;
            if (b == null || b.team != player.team()) continue;
            if (b.block instanceof Conveyor || b.block instanceof Junction) return false;
            if (b.block.outputsItems()) {
                if (b instanceof Drill.DrillBuild db && db.dominantItem == ore) continue;
                return false;
            }
        }
        return true;
    }

    private static Result attachGraphite(
        Tile inletTile,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved
    ) {
        var core = GameGuards.activeCore();
        boolean usePneumatic = !state.rules.isBanned(Blocks.pneumaticDrill)
            && (state.rules.infiniteResources || (core != null && core.items.get(Items.graphite) >= 50));
        if (usePneumatic) {
            Result res = attachGraphiteWithDrill((Drill) Blocks.pneumaticDrill, inletTile, facing, beltRot,
                fortressGoals, fortressSet, reserved);
            if (res.supplied()) return res;
        }
        return attachGraphiteWithDrill((Drill) Blocks.mechanicalDrill, inletTile, facing, beltRot,
            fortressGoals, fortressSet, reserved);
    }

    private static Result attachGraphiteWithDrill(
        Drill drill,
        Tile inletTile,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved
    ) {
        Block press = Blocks.graphitePress;
        int bx = -Geometry.d4x(facing), by = -Geometry.d4y(facing);
        List<Tile> candidates = findDrillSites(drill, Items.coal, inletTile, bx, by, fortressSet, reserved, Set.of());
        if (candidates.isEmpty()) return fail("no_safe_coal_ore_nearby");

        // 优先尝试零煤带直贴石墨机（彻底杜绝 factory_feedback），最多试前 24 个煤钻位，并优先选双煤钻满供解。
        int tried = 0;
        boolean sawInsufficient = false;
        Result bestSingle = null;
        for (Tile dAnchor : candidates) {
            if (++tried > 24) break;
            Set<Tile> drillFoot = footprintSet(drill, dAnchor.x, dAnchor.y);
            if (!drillClearForNewBuild(drillFoot, fortressSet, reserved, Set.of())) continue;

            for (int[] off : new int[][]{{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 1}, {2, -1}, {-2, 1}, {-2, -1}, {1, 2}, {-1, 2}, {1, -2}, {-1, -2}}) {
                int px = dAnchor.x + off[0];
                int py = dAnchor.y + off[1];
                if (!canPlaceBlock(press, px, py, fortressSet, reserved, drillFoot)) continue;
                Set<Tile> pressFoot = footprintSet(press, px, py);
                if (!pressClearForNewBuild(pressFoot, fortressSet, reserved, drillFoot)) continue;

                // 可选在石墨机另一侧再贴 1 台煤钻（不接触任何传送带）。
                Tile d2Tile = null;
                Set<Tile> allDrills = new HashSet<>(drillFoot);
                Set<Tile> pressAndDrill = new HashSet<>(drillFoot);
                pressAndDrill.addAll(pressFoot);
                for (int[] dOff : new int[][]{{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 1}, {2, -1}, {-2, 1}, {-2, -1}, {1, 2}, {-1, 2}, {1, -2}, {-1, -2}}) {
                    int dx2 = px + dOff[0], dy2 = py + dOff[1];
                    Tile t2 = world.tile(dx2, dy2);
                    if (t2 == null || !canPlaceBlock(drill, dx2, dy2, fortressSet, reserved, pressAndDrill)) continue;
                    if (DrillOre.count(drill, t2, Items.coal) < 2) continue;
                    Set<Tile> f2 = footprintSet(drill, dx2, dy2);
                    if (!drillClearForNewBuild(f2, fortressSet, reserved, pressAndDrill)) continue;
                    d2Tile = t2;
                    allDrills.addAll(f2);
                    pressAndDrill.addAll(f2);
                    break;
                }

                // 石墨带起点必须贴着石墨机且绝不接触任何煤钻（防煤混入石墨带）。
                List<Tile> starts = emptyPerimeter(pressFoot, fortressSet, reserved, allDrills, allDrills);
                if (starts.isEmpty()) continue;
                List<BuildPlan> route = routeToInlet(starts, inletTile, beltRot, pressAndDrill, fortressSet, reserved, null, allDrills);
                if (route == null) continue;

                List<BuildPlan> extras = new ArrayList<>();
                extras.add(new BuildPlan(dAnchor.x, dAnchor.y, 0, drill));
                if (d2Tile != null) extras.add(new BuildPlan(d2Tile.x, d2Tile.y, 0, drill));
                extras.add(new BuildPlan(px, py, 0, press));
                extras.addAll(route);
                ValidationOutcome verified = validateCombined(fortressGoals, extras, d2Tile != null ? 2 : 1, 1);
                if (verified.result() != null) {
                    if (d2Tile != null) return verified.result();
                    if (bestSingle == null) bestSingle = verified.result();
                } else if (verified.insufficient()) {
                    sawInsufficient = true;
                }
            }
        }
        if (bestSingle != null) return bestSingle;
        return fail(sawInsufficient ? "insufficient_core_resources" : "no_valid_local_graphite_press_site");
    }

    private static ValidationOutcome validateCombined(List<BuildPlan> fortressGoals, List<BuildPlan> extras, int drills, int crafters) {
        List<BuildPlan> combined = new ArrayList<>(fortressGoals.size() + extras.size());
        combined.addAll(fortressGoals);
        combined.addAll(extras);
        boolean allowMerge = false;
        BuildTools.BatchResult preview = BuildTools.previewPlans(combined, false);
        if (!preview.ok()) {
            if (!preview.errors().isEmpty() && preview.errors().stream().allMatch(e -> e.contains("multiple belt inputs"))) {
                preview = BuildTools.previewPlans(combined, true);
                allowMerge = true;
            }
            if (!preview.ok()) {
                boolean insufficient = preview.errors().size() == 1
                    && preview.errors().get(0).contains("insufficient core resources");
                return new ValidationOutcome(null, insufficient);
            }
        }
        if (GameGuards.activeBuilder()) {
            Jval check = ConstructionTask.validatePlans(combined, allowMerge);
            if (!check.getBool("ok", false)) return new ValidationOutcome(null, false);
        }
        return new ValidationOutcome(new Result(true, allowMerge, null, drills, crafters, extras), false);
    }

    private static List<Tile> findDrillSites(
        Drill drill, Item ore, Tile inlet, int bx, int by,
        Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        record Cand(Tile tile, int tiles, int dist2) {}
        int fx = -bx, fy = -by;
        double inletSpawnDist = nearestSpawnDist(inlet.x, inlet.y);
        List<Cand> list = new ArrayList<>();
        int minX = Math.max(0, inlet.x - SEARCH_RADIUS), maxX = Math.min(world.width() - 1, inlet.x + SEARCH_RADIUS);
        int minY = Math.max(0, inlet.y - SEARCH_RADIUS), maxY = Math.min(world.height() - 1, inlet.y + SEARCH_RADIUS);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                int dx = x - inlet.x, dy = y - inlet.y;
                // 排除前线敌军侧；弧形包围阵侧翼明显远离出生点的安全矿仍允许接入。
                if (dx * fx + dy * fy > 2) {
                    if (inletSpawnDist < 0 || nearestSpawnDist(x, y) <= inletSpawnDist + 2.0) continue;
                }
                int d2 = dx * dx + dy * dy;
                if (d2 > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                Tile t = world.tile(x, y);
                if (t == null || !canPlaceBlock(drill, x, y, fortressSet, reserved, extraUsed)) continue;
                int n = DrillOre.count(drill, t, ore);
                if (n < 2) continue;
                list.add(new Cand(t, n, d2));
            }
        }
        list.sort(Comparator.comparingInt((Cand c) -> -c.tiles).thenComparingInt(Cand::dist2));
        List<Tile> out = new ArrayList<>(list.size());
        for (Cand c : list) out.add(c.tile);
        return out;
    }

    private static double nearestSpawnDist(int x, int y) {
        if (spawner == null) return -1;
        double best = Double.POSITIVE_INFINITY;
        for (Tile sp : spawner.getSpawns()) {
            if (sp != null) best = Math.min(best, Math.hypot(x - sp.x, y - sp.y));
        }
        return Double.isFinite(best) ? best : -1;
    }

    private static int bridgeRange() {
        return Blocks.itemBridge instanceof ItemBridge b && b.linkSameType && b.range <= 4 ? b.range : 0;
    }

    private static List<BuildPlan> routeToInlet(
        List<Tile> starts,
        Tile inletTile,
        int beltRot,
        Set<Tile> ownBuildings,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved,
        Item allowedDrillOre,
        Set<Tile> forbiddenAdjacent
    ) {
        int mapCells = world.width() * world.height();
        int[][] best = new int[MAX_BRIDGES + 1][mapCells];
        for (int b = 0; b <= MAX_BRIDGES; b++) Arrays.fill(best[b], Integer.MAX_VALUE);

        PriorityQueue<Step> open = new PriorityQueue<>(Comparator
            .comparingInt((Step s) -> s.cost + Math.abs(s.tile.x - inletTile.x) + Math.abs(s.tile.y - inletTile.y))
            .thenComparingInt(Step::turns)
            .thenComparingInt(s -> s.tile.pos()));

        for (Tile st : starts) {
            best[0][st.array()] = 1;
            open.add(new Step(st, null, -1, 1, 1, 0, 0, null, null, -1, 0));
        }

        int bRange = bridgeRange();
        int visits = 0;
        while (!open.isEmpty() && visits++ < MAX_VISITS) {
            Step cur = open.remove();
            if (cur.cost != best[cur.bridgesUsed][cur.tile.array()]) continue;

            for (int d = 0; d < 4; d++) {
                Tile n = cur.tile.nearby(d);
                if (n == null) continue;
                if (n == inletTile) {
                    // 禁止迎头顶撞 inlet 传送带朝向。
                    if (d == (beltRot + 2) % 4) continue;
                    return reconstruct(cur, d);
                }
                if (cur.length >= MAX_ROUTE_LEN) continue;

                // 1. 尝试直行传送带（支持连续最多 2 格垂直友军带交叉器）。
                int crossings = 0;
                Tile land = n;
                while (land != null && land != inletTile && land.build != null && crossings < 2
                    && straightCrossing(land, d, ownBuildings, fortressSet, reserved, forbiddenAdjacent)) {
                    land = land.nearby(d);
                    crossings++;
                }
                if (land != null && land == inletTile && crossings > 0 && d != (beltRot + 2) % 4) {
                    Step jStep = new Step(cur.tile, cur, d, cur.cost, cur.length, cur.turns, cur.bridgesUsed,
                        null, null, -1, crossings);
                    return reconstruct(jStep, d);
                }
                if (land != null && land != inletTile
                    && freeBeltTile(land, inletTile, ownBuildings, fortressSet, reserved, allowedDrillOre, forbiddenAdjacent)) {
                    int turns = cur.turns + (cur.dir >= 0 && cur.dir != d ? 1 : 0);
                    int nextLen = cur.length + 1 + crossings;
                    int nextCost = cur.cost + 1 + 20 * crossings + (cur.dir >= 0 && cur.dir != d ? 1 : 0);
                    if (nextLen <= MAX_ROUTE_LEN && nextCost < best[cur.bridgesUsed][land.array()]) {
                        best[cur.bridgesUsed][land.array()] = nextCost;
                        open.add(new Step(land, cur, d, nextCost, nextLen, turns, cur.bridgesUsed,
                            null, null, -1, crossings));
                    }
                }

                // 2. 尝试架设物品桥跨过岩石/浅水/旧带/遗迹（单跨 2..range 格，最多 2 座）。
                if (bRange >= 2 && cur.bridgesUsed < MAX_BRIDGES && cur.tile.block() == Blocks.air) {
                    Tile sender = n;
                    if (sender != inletTile && canBridgeEnd(sender, (d + 2) % 4, inletTile, ownBuildings, fortressSet, reserved, forbiddenAdjacent)) {
                        Tile span = sender.nearby(d);
                        boolean sawObstacle = false;
                        for (int dist = 2; dist <= bRange && span != null; dist++) {
                            sawObstacle |= span.block() != Blocks.air || reserved.containsKey(span)
                                || fortressSet.contains(span) || span.floor().isDeep() || !span.floor().placeableOn;
                            Tile receiver = span.nearby(d);
                            if (sawObstacle && receiver != null && receiver != inletTile
                                && ((ItemBridge) Blocks.itemBridge).positionsValid(sender.x, sender.y, receiver.x, receiver.y)
                                && canBridgeEnd(receiver, d, inletTile, ownBuildings, fortressSet, reserved, forbiddenAdjacent)) {
                                Tile after = receiver.nearby(d);
                                if (after == inletTile && d != (beltRot + 2) % 4) {
                                    Step bStep = new Step(receiver, cur, d, cur.cost + 30, cur.length + dist + 1,
                                        cur.turns, cur.bridgesUsed + 1, sender, receiver, d, 0);
                                    return reconstruct(bStep, d);
                                }
                                if (after != null && after != inletTile
                                    && freeBeltTile(after, inletTile, ownBuildings, fortressSet, reserved, allowedDrillOre, forbiddenAdjacent)
                                    && !touchesBridgeEnd(after, sender, receiver, d)) {
                                    int nextLen = cur.length + dist + 2;
                                    int nextCost = cur.cost + dist + 30;
                                    int nextB = cur.bridgesUsed + 1;
                                    if (nextLen <= MAX_ROUTE_LEN && nextCost < best[nextB][after.array()]) {
                                        best[nextB][after.array()] = nextCost;
                                        open.add(new Step(after, cur, d, nextCost, nextLen, cur.turns, nextB,
                                            sender, receiver, d, 0));
                                    }
                                }
                            }
                            span = receiver;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static List<BuildPlan> reconstruct(Step endStep, int inletDir) {
        List<BuildPlan> bridgesFirst = new ArrayList<>();
        List<BuildPlan> beltsAndJunctions = new ArrayList<>();
        Set<Tile> seen = new HashSet<>();
        int outDir = inletDir;
        for (Step s = endStep; s != null; s = s.prev) {
            if (s.bridgeSender != null && s.bridgeReceiver != null) {
                if (seen.add(s.tile)) beltsAndJunctions.add(new BuildPlan(s.tile.x, s.tile.y, outDir, Blocks.conveyor));
                if (seen.add(s.bridgeReceiver)) bridgesFirst.add(new BuildPlan(s.bridgeReceiver.x, s.bridgeReceiver.y, 0, Blocks.itemBridge));
                if (seen.add(s.bridgeSender)) {
                    bridgesFirst.add(new BuildPlan(s.bridgeSender.x, s.bridgeSender.y, 0, Blocks.itemBridge,
                        new Point2(s.bridgeReceiver.x - s.bridgeSender.x, s.bridgeReceiver.y - s.bridgeSender.y)));
                }
                outDir = s.bridgeDir;
                continue;
            }
            if (seen.add(s.tile)) beltsAndJunctions.add(new BuildPlan(s.tile.x, s.tile.y, outDir, Blocks.conveyor));
            if (s.junctions > 0 && s.prev != null) {
                Tile back = s.tile.nearby((s.dir + 2) % 4);
                for (int j = 0; j < s.junctions && back != null && back != s.prev.tile; j++) {
                    if (seen.add(back)) beltsAndJunctions.add(new BuildPlan(back.x, back.y, 0, Blocks.junction));
                    back = back.nearby((s.dir + 2) % 4);
                }
            }
            if (s.prev != null) outDir = s.dir;
        }
        Collections.reverse(beltsAndJunctions);
        List<BuildPlan> out = new ArrayList<>(bridgesFirst.size() + beltsAndJunctions.size());
        // 先放置接收端/发送端与交叉器，降低施工期混料风险；去重并防止桥重叠。
        out.addAll(beltsAndJunctions);
        out.addAll(bridgesFirst);
        return out;
    }

    private static boolean straightCrossing(
        Tile t, int dir, Set<Tile> ownBuildings, Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved, Set<Tile> forbiddenAdjacent
    ) {
        if (t == null || t.build == null || t.team() != player.team()) return false;
        if (ownBuildings.contains(t) || fortressSet.contains(t) || reserved.containsKey(t)) return false;
        if (forbiddenAdjacent != null && forbiddenAdjacent.contains(t)) return false;
        if (!(t.block() instanceof Conveyor)) return false;
        // 仅允许垂直于当前方向的单格友军传送带替换为交叉器。
        return (t.build.rotation % 2) != (dir % 2);
    }

    private static boolean canBridgeEnd(
        Tile end, int portDir, Tile inletTile, Set<Tile> ownBuildings, Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved, Set<Tile> forbiddenAdjacent
    ) {
        if (end == null || end == inletTile || ownBuildings.contains(end) || fortressSet.contains(end)) return false;
        if (end.block() != Blocks.air || reserved.containsKey(end) || inDropZone(end)) return false;
        if (!GameGuards.insideLimits(end) || !GameGuards.visible(end)) return false;
        if (!Build.validPlace(Blocks.itemBridge, player.team(), end.x, end.y, 0)) return false;
        int bRange = bridgeRange();
        for (int d = 0; d < 4; d++) {
            Tile adj = end.nearby(d);
            if (adj != null && d != portDir && adj != inletTile) {
                if (ownBuildings.contains(adj) || fortressSet.contains(adj)
                    || (forbiddenAdjacent != null && forbiddenAdjacent.contains(adj))
                    || reserved.containsKey(adj)
                    || adj.build instanceof ConstructBuild
                    || (adj.build != null && adj.team() == player.team()
                        && (adj.block().hasItems || adj.block().acceptsItems || adj.block().outputsItems()))) {
                    return false;
                }
            }
            // 避免接入既有断桥的旧链接范围。
            for (int i = 1; i <= bRange && adj != null; i++, adj = adj.nearby(d)) {
                if (adj.block() == Blocks.itemBridge && adj.build instanceof ItemBridgeBuild b && b.link == end.pos()) return false;
                if (adj.build instanceof ConstructBuild b && b.current == Blocks.itemBridge) return false;
                BuildPlan rp = reserved.get(adj);
                if (rp != null && rp.block == Blocks.itemBridge) return false;
            }
        }
        return true;
    }

    private static boolean touchesBridgeEnd(Tile after, Tile sender, Tile receiver, int dir) {
        for (int d = 0; d < 4; d++) {
            Tile n = after.nearby(d);
            if (n == sender) return true;
            if (n == receiver && d != (dir + 2) % 4) return true;
        }
        return false;
    }

    private static List<Tile> emptyPerimeter(
        Set<Tile> sourceFoot,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved,
        Set<Tile> extraUsed,
        Set<Tile> forbiddenAdjacent
    ) {
        Set<Tile> out = new LinkedHashSet<>();
        for (Tile st : sourceFoot) {
            for (int d = 0; d < 4; d++) {
                Tile n = st.nearby(d);
                if (n == null || sourceFoot.contains(n) || fortressSet.contains(n) || extraUsed.contains(n)) continue;
                if (reserved.containsKey(n) || n.block() != Blocks.air || inDropZone(n)) continue;
                if (!GameGuards.insideLimits(n) || !GameGuards.visible(n)) continue;
                if (!Build.validPlace(Blocks.conveyor, player.team(), n.x, n.y, 0)) continue;
                if (forbiddenAdjacent != null && touchesSet(Set.of(n), forbiddenAdjacent)) continue;
                boolean ok = true;
                for (int nd = 0; nd < 4; nd++) {
                    Tile adj = n.nearby(nd);
                    if (adj == null || sourceFoot.contains(adj)) continue;
                    if (fortressSet.contains(adj) || reserved.containsKey(adj)) { ok = false; break; }
                    if (adj.build != null && adj.team() == player.team()
                        && (adj.block() instanceof Conveyor || adj.block().outputsItems())) { ok = false; break; }
                }
                if (ok) out.add(n);
            }
        }
        return new ArrayList<>(out);
    }

    private static boolean freeBeltTile(
        Tile t,
        Tile inletTile,
        Set<Tile> ownBuildings,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved,
        Item allowedDrillOre,
        Set<Tile> forbiddenAdjacent
    ) {
        if (t == null || t == inletTile || ownBuildings.contains(t) || fortressSet.contains(t)) return false;
        if (t.block() != Blocks.air || reserved.containsKey(t) || inDropZone(t)) return false;
        if (!GameGuards.insideLimits(t) || !GameGuards.visible(t)) return false;
        if (!Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile adj = t.nearby(d);
            if (adj == null || adj == inletTile) continue;
            if (ownBuildings.contains(adj) || (forbiddenAdjacent != null && forbiddenAdjacent.contains(adj))) return false;
            if (fortressSet.contains(adj)) return false;
            BuildPlan rp = reserved.get(adj);
            if (rp != null && !rp.breaking && (rp.block instanceof Conveyor || rp.block.outputsItems())) return false;
            Building b = adj.build;
            if (b == null || b.team != player.team()) continue;
            if (b.block instanceof Conveyor || b.block instanceof Junction) return false;
            if (b.block.outputsItems()) {
                if (allowedDrillOre != null && b instanceof Drill.DrillBuild db && db.dominantItem == allowedDrillOre) {
                    continue;
                }
                return false;
            }
        }
        return true;
    }

    private static boolean canPlaceBlock(
        Block block, int x, int y, Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        Tile anchor = world.tile(x, y);
        if (anchor == null || !Build.validPlace(block, player.team(), x, y, 0)) return false;
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t == null || !GameGuards.insideLimits(t) || !GameGuards.visible(t)
                    || inDropZone(t) || reserved.containsKey(t) || fortressSet.contains(t) || extraUsed.contains(t)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean drillClearForNewBuild(
        Set<Tile> foot, Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        for (Tile t : foot) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || foot.contains(n) || extraUsed.contains(n)) continue;
                if (fortressSet.contains(n) || reserved.containsKey(n)) return false;
                Building b = n.build;
                if (b != null && b.team == player.team() && (b.block.hasItems || b.block.acceptsItems || b.block.outputsItems())) {
                    if (!(b instanceof Drill.DrillBuild)) return false;
                }
            }
        }
        return true;
    }

    private static boolean pressClearForNewBuild(
        Set<Tile> foot, Set<Tile> fortressSet, Map<Tile, BuildPlan> reserved, Set<Tile> allowedDrills
    ) {
        for (Tile t : foot) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || foot.contains(n) || allowedDrills.contains(n)) continue;
                if (fortressSet.contains(n) || reserved.containsKey(n)) return false;
                Building b = n.build;
                if (b != null && b.team == player.team() && (b.block.hasItems || b.block.acceptsItems || b.block.outputsItems())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Set<Tile> footprintSet(Block block, int x, int y) {
        Set<Tile> set = new LinkedHashSet<>();
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t != null) set.add(t);
            }
        }
        return set;
    }

    private static boolean touchesSet(Set<Tile> a, Set<Tile> b) {
        for (Tile t : a) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n != null && b.contains(n)) return true;
            }
        }
        return false;
    }

    private static boolean inDropZone(Tile t) {
        if (t == null || spawner == null) return false;
        float limit = state.rules.dropZoneRadius + tilesize;
        for (Tile sp : spawner.getSpawns()) {
            if (sp != null && t.within(sp, limit)) return true;
        }
        return false;
    }
}
