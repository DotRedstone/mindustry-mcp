package mcp.blueprint;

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
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;

/** 为燃煤浅水电厂蓝图自动寻找安全煤矿并附带隔离煤钻与输煤带（支持交叉器与最多 2 座物品桥）。 */
final class BlueprintFuelSupply {
    private static final int SEARCH_RADIUS = 44;
    private static final int MAX_ROUTE_LEN = 80;
    private static final int MAX_VISITS = 20000;
    private static final int MAX_BRIDGES = 2;

    record Result(boolean supplied, boolean allowMerge, String reason, int drills, String drillBlock,
                  double coalRate, double targetRate, List<BuildPlan> extraPlans) {
        boolean fullFuel() {
            return supplied && coalRate + 1e-6 >= targetRate * 0.94;
        }
    }

    private record Step(Tile tile, Step prev, int dir, int cost, int length, int turns, int bridgesUsed,
                        Tile bridgeSender, Tile bridgeReceiver, int bridgeDir, int junctions) {}

    private BlueprintFuelSupply() {}

    static Result attachCoal(
        BlueprintCodec.Decoded decoded,
        int ox,
        int oy,
        List<BuildPlan> bpPlans,
        Map<Tile, BuildPlan> reserved
    ) {
        BlueprintCatalog.Port coalPort = null;
        for (BlueprintCatalog.Port p : decoded.ports()) {
            if ("input".equals(p.role()) && "coal".equals(p.resource()) && "item".equals(p.kind())) {
                coalPort = p;
                break;
            }
        }
        if (coalPort == null) return fail("no_coal_input_port");

        Tile portTile = world.tile(ox + coalPort.x(), oy + coalPort.y());
        if (portTile == null || !GameGuards.insideLimits(portTile) || !GameGuards.visible(portTile)
            || portTile.block() != Blocks.air || reserved.containsKey(portTile)) {
            return fail("coal_port_blocked");
        }

        Set<Tile> bpSet = new HashSet<>();
        for (BuildPlan bp : bpPlans) addFootprint(bp.block, bp.x, bp.y, bpSet);

        CoreBuild core = GameGuards.activeCore();
        boolean usePneumatic = !state.rules.isBanned(Blocks.pneumaticDrill)
            && (state.rules.infiniteResources || (core != null && core.items.get(Items.graphite) >= 40));
        Drill drill = (Drill) (usePneumatic ? Blocks.pneumaticDrill : Blocks.mechanicalDrill);
        boolean isCoal4 = decoded.id() != null && decoded.id().contains("steam_coal_4");
        int maxDrills = isCoal4 ? 8 : 5;
        double targetRate = isCoal4 ? 2.85 : 1.42;
        double perTile = DrillOre.drillPerTile(drill, Items.coal);

        List<Tile> candidates = findCoalDrillSites(drill, portTile, bpSet, reserved, Set.of());
        if (candidates.isEmpty() && usePneumatic) {
            drill = (Drill) Blocks.mechanicalDrill;
            perTile = DrillOre.drillPerTile(drill, Items.coal);
            candidates = findCoalDrillSites(drill, portTile, bpSet, reserved, Set.of());
        }
        if (candidates.isEmpty()) return fail("no_safe_coal_ore_nearby");

        int tried = 0;
        Result bestPartial = null;
        for (Tile dAnchor : candidates) {
            if (++tried > 16) break;
            Set<Tile> drillFoot = footprintSet(drill, dAnchor.x, dAnchor.y);
            if (!drillClear(drillFoot, bpSet, reserved, Set.of())) continue;

            List<Tile> starts = emptyPerimeter(drillFoot, bpSet, reserved, Set.of());
            if (starts.isEmpty()) continue;

            List<BuildPlan> route = routeToPort(starts, portTile, coalPort.dir(), drillFoot, bpSet, reserved);
            if (route == null) continue;

            double coalRate = DrillOre.count(drill, dAnchor, Items.coal) * perTile;
            List<BuildPlan> extras = new ArrayList<>();
            extras.add(new BuildPlan(dAnchor.x, dAnchor.y, 0, drill));
            extras.addAll(route);
            Result best = validateCombined(bpPlans, extras, 1, drill.name, coalRate, targetRate);
            if (best == null) continue;

            int drillCount = 1;
            Map<Tile, Integer> coalBelts = new LinkedHashMap<>();
            Set<Tile> used = new LinkedHashSet<>(drillFoot);
            for (BuildPlan bp : route) {
                used.add(bp.tile());
                if (bp.block == Blocks.conveyor) coalBelts.put(bp.tile(), bp.rotation);
            }

            // 按需求产率逐台增量补钻并逐台复核；优先直贴主煤带，其次用短距隔离支线汇入。
            while (drillCount < maxDrills && coalRate < targetRate) {
                boolean added = false;
                List<Tile> more = findCoalDrillSites(drill, portTile, bpSet, reserved, used);
                for (Tile d2 : more) {
                    Set<Tile> foot2 = footprintSet(drill, d2.x, d2.y);
                    if (!touchesSet(foot2, coalBelts.keySet())) continue;
                    if (!drillClear(foot2, bpSet, reserved, used)) continue;
                    List<BuildPlan> trial = new ArrayList<>(extras.size() + 1);
                    trial.addAll(extras);
                    trial.add(new BuildPlan(d2.x, d2.y, 0, drill));
                    double nextRate = coalRate + DrillOre.count(drill, d2, Items.coal) * perTile;
                    Result ok = validateCombined(bpPlans, trial, drillCount + 1, drill.name, nextRate, targetRate);
                    if (ok != null) {
                        extras = trial;
                        best = ok;
                        used.addAll(foot2);
                        drillCount++;
                        coalRate = nextRate;
                        added = true;
                        break;
                    }
                }
                if (added) continue;

                for (Tile d2 : more) {
                    Set<Tile> foot2 = footprintSet(drill, d2.x, d2.y);
                    if (!drillClear(foot2, bpSet, reserved, used)) continue;
                    List<BuildPlan> tap = findCoalTap(foot2, coalBelts, used, bpSet, reserved, 16);
                    if (tap == null) continue;
                    List<BuildPlan> trial = new ArrayList<>(extras.size() + 1 + tap.size());
                    trial.addAll(extras);
                    trial.add(new BuildPlan(d2.x, d2.y, 0, drill));
                    trial.addAll(tap);
                    double nextRate = coalRate + DrillOre.count(drill, d2, Items.coal) * perTile;
                    Result ok = validateCombined(bpPlans, trial, drillCount + 1, drill.name, nextRate, targetRate);
                    if (ok != null) {
                        extras = trial;
                        best = ok;
                        used.addAll(foot2);
                        for (BuildPlan bp : tap) {
                            used.add(bp.tile());
                            coalBelts.put(bp.tile(), bp.rotation);
                        }
                        drillCount++;
                        coalRate = nextRate;
                        added = true;
                        break;
                    }
                }
                if (!added) break;
            }
            if (best.fullFuel()) return best;
            if (bestPartial == null || best.coalRate() > bestPartial.coalRate()) bestPartial = best;
        }
        return bestPartial != null ? bestPartial : fail("no_isolated_coal_route_to_port");
    }

    private record TapStep(Tile tile, TapStep prev, int dir, int len) {}

    private static List<BuildPlan> findCoalTap(
        Set<Tile> drillFoot,
        Map<Tile, Integer> coalBelts,
        Set<Tile> used,
        Set<Tile> bpSet,
        Map<Tile, BuildPlan> reserved,
        int maxLen
    ) {
        ArrayDeque<TapStep> queue = new ArrayDeque<>();
        Set<Tile> visited = new HashSet<>();
        for (Tile d : drillFoot) {
            for (int dir = 0; dir < 4; dir++) {
                Tile s1 = d.nearby(dir);
                if (s1 == null || drillFoot.contains(s1) || coalBelts.containsKey(s1)) continue;
                if (!canTapTile(s1, used, bpSet, reserved) || !visited.add(s1)) continue;
                queue.add(new TapStep(s1, null, dir, 1));
            }
        }
        while (!queue.isEmpty()) {
            TapStep cur = queue.remove();
            for (int dir = 0; dir < 4; dir++) {
                Tile v = cur.tile.nearby(dir);
                if (v == null) continue;
                Integer trunkRot = coalBelts.get(v);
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
                if (!canTapTile(v, used, bpSet, reserved) || !visited.add(v)) continue;
                queue.add(new TapStep(v, cur, dir, cur.len + 1));
            }
        }
        return null;
    }

    private static boolean canTapTile(Tile t, Set<Tile> used, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved) {
        if (t == null || used.contains(t) || bpSet.contains(t) || reserved.containsKey(t)
            || t.block() != Blocks.air || inDropZone(t)) {
            return false;
        }
        if (!GameGuards.insideLimits(t) || !GameGuards.visible(t)) return false;
        if (!Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile adj = t.nearby(d);
            if (adj == null) continue;
            if (bpSet.contains(adj) || reserved.containsKey(adj)) return false;
            Building b = adj.build;
            if (b == null || b.team != player.team()) continue;
            if (b.block instanceof Conveyor || b.block instanceof Junction) return false;
            if (b.block.outputsItems()) {
                if (b instanceof Drill.DrillBuild db && db.dominantItem == Items.coal) continue;
                return false;
            }
        }
        return true;
    }

    private static Result fail(String reason) {
        return new Result(false, false, reason, 0, null, 0.0, 0.0, List.of());
    }

    private static Result validateCombined(List<BuildPlan> bpPlans, List<BuildPlan> extras, int drills, String drillName,
                                           double coalRate, double targetRate) {
        List<BuildPlan> combined = new ArrayList<>(bpPlans.size() + extras.size());
        combined.addAll(bpPlans);
        combined.addAll(extras);
        boolean allowMerge = false;
        BuildTools.BatchResult preview = BuildTools.previewPlans(combined, false);
        if (!preview.ok()) {
            if (!preview.errors().isEmpty() && preview.errors().stream().allMatch(e -> e.contains("multiple belt inputs"))) {
                preview = BuildTools.previewPlans(combined, true);
                allowMerge = true;
            }
            if (!preview.ok()) return null;
        }
        if (GameGuards.activeBuilder()) {
            Jval check = ConstructionTask.validatePlans(combined, allowMerge);
            if (!check.getBool("ok", false)) return null;
        }
        return new Result(true, allowMerge, null, drills, drillName, coalRate, targetRate, extras);
    }

    private static List<Tile> findCoalDrillSites(
        Drill drill, Tile portTile, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        record Cand(Tile tile, int tiles, int dist2) {}
        List<Cand> list = new ArrayList<>();
        int minX = Math.max(0, portTile.x - SEARCH_RADIUS), maxX = Math.min(world.width() - 1, portTile.x + SEARCH_RADIUS);
        int minY = Math.max(0, portTile.y - SEARCH_RADIUS), maxY = Math.min(world.height() - 1, portTile.y + SEARCH_RADIUS);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                int dx = x - portTile.x, dy = y - portTile.y;
                int d2 = dx * dx + dy * dy;
                if (d2 > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                Tile t = world.tile(x, y);
                if (t == null || !canPlaceBlock(drill, x, y, bpSet, reserved, extraUsed)) continue;
                int n = DrillOre.count(drill, t, Items.coal);
                if (n < 2) continue;
                list.add(new Cand(t, n, d2));
            }
        }
        list.sort(Comparator.comparingInt((Cand c) -> -c.tiles).thenComparingInt(Cand::dist2));
        List<Tile> out = new ArrayList<>(list.size());
        for (Cand c : list) out.add(c.tile);
        return out;
    }

    private static int bridgeRange() {
        return Blocks.itemBridge instanceof ItemBridge b && b.linkSameType && b.range <= 4 ? b.range : 0;
    }

    private static List<BuildPlan> routeToPort(
        List<Tile> starts, Tile portTile, int portDir,
        Set<Tile> drillFoot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved
    ) {
        int cells = world.width() * world.height();
        int[][] best = new int[MAX_BRIDGES + 1][cells];
        for (int b = 0; b <= MAX_BRIDGES; b++) Arrays.fill(best[b], Integer.MAX_VALUE);

        PriorityQueue<Step> open = new PriorityQueue<>(Comparator
            .comparingInt((Step s) -> s.cost + Math.abs(s.tile.x - portTile.x) + Math.abs(s.tile.y - portTile.y))
            .thenComparingInt(Step::turns)
            .thenComparingInt(s -> s.tile.pos()));

        for (Tile st : starts) {
            if (st == portTile) {
                return List.of(new BuildPlan(portTile.x, portTile.y, portDir, Blocks.conveyor));
            }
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
                if (n == portTile) {
                    // 禁止迎头顶撞蓝图煤口方向。
                    if (d == (portDir + 2) % 4) continue;
                    return reconstruct(cur, d, portTile, portDir);
                }
                if (cur.length >= MAX_ROUTE_LEN) continue;

                int crossings = 0;
                Tile land = n;
                while (land != null && land != portTile && land.build != null && crossings < 2
                    && straightCrossing(land, d, drillFoot, bpSet, reserved)) {
                    land = land.nearby(d);
                    crossings++;
                }
                if (land == portTile && crossings > 0 && d != (portDir + 2) % 4) {
                    Step jStep = new Step(cur.tile, cur, d, cur.cost, cur.length, cur.turns, cur.bridgesUsed,
                        null, null, -1, crossings);
                    return reconstruct(jStep, d, portTile, portDir);
                }
                if (land != null && land != portTile
                    && freeBeltTile(land, portTile, drillFoot, bpSet, reserved)) {
                    int nextLen = cur.length + 1 + crossings;
                    int nextCost = cur.cost + 1 + 20 * crossings + (cur.dir >= 0 && cur.dir != d ? 1 : 0);
                    if (nextLen <= MAX_ROUTE_LEN && nextCost < best[cur.bridgesUsed][land.array()]) {
                        best[cur.bridgesUsed][land.array()] = nextCost;
                        open.add(new Step(land, cur, d, nextCost, nextLen,
                            cur.turns + (cur.dir >= 0 && cur.dir != d ? 1 : 0),
                            cur.bridgesUsed, null, null, -1, crossings));
                    }
                }

                if (bRange >= 2 && cur.bridgesUsed < MAX_BRIDGES && cur.tile.block() == Blocks.air) {
                    Tile sender = n;
                    if (sender != portTile && canBridgeEnd(sender, (d + 2) % 4, portTile, drillFoot, bpSet, reserved)) {
                        Tile span = sender.nearby(d);
                        boolean sawObstacle = false;
                        for (int dist = 2; dist <= bRange && span != null; dist++) {
                            sawObstacle |= span.block() != Blocks.air || reserved.containsKey(span)
                                || bpSet.contains(span) || span.floor().isDeep() || !span.floor().placeableOn;
                            Tile receiver = span.nearby(d);
                            if (sawObstacle && receiver != null && receiver != portTile
                                && ((ItemBridge) Blocks.itemBridge).positionsValid(sender.x, sender.y, receiver.x, receiver.y)
                                && canBridgeEnd(receiver, d, portTile, drillFoot, bpSet, reserved)) {
                                Tile after = receiver.nearby(d);
                                if (after == portTile && d != (portDir + 2) % 4) {
                                    Step bStep = new Step(receiver, cur, d, cur.cost + 30, cur.length + dist + 1,
                                        cur.turns, cur.bridgesUsed + 1, sender, receiver, d, 0);
                                    return reconstruct(bStep, d, portTile, portDir);
                                }
                                if (after != null && after != portTile
                                    && freeBeltTile(after, portTile, drillFoot, bpSet, reserved)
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

    private static List<BuildPlan> reconstruct(Step endStep, int intoPortDir, Tile portTile, int portDir) {
        List<BuildPlan> bridges = new ArrayList<>();
        List<BuildPlan> belts = new ArrayList<>();
        Set<Tile> seen = new HashSet<>();
        if (seen.add(portTile)) belts.add(new BuildPlan(portTile.x, portTile.y, portDir, Blocks.conveyor));
        int outDir = intoPortDir;
        for (Step s = endStep; s != null; s = s.prev) {
            if (s.bridgeSender != null && s.bridgeReceiver != null) {
                if (seen.add(s.tile)) belts.add(new BuildPlan(s.tile.x, s.tile.y, outDir, Blocks.conveyor));
                if (seen.add(s.bridgeReceiver)) bridges.add(new BuildPlan(s.bridgeReceiver.x, s.bridgeReceiver.y, 0, Blocks.itemBridge));
                if (seen.add(s.bridgeSender)) {
                    bridges.add(new BuildPlan(s.bridgeSender.x, s.bridgeSender.y, 0, Blocks.itemBridge,
                        new Point2(s.bridgeReceiver.x - s.bridgeSender.x, s.bridgeReceiver.y - s.bridgeSender.y)));
                }
                outDir = s.bridgeDir;
                continue;
            }
            if (seen.add(s.tile)) belts.add(new BuildPlan(s.tile.x, s.tile.y, outDir, Blocks.conveyor));
            if (s.junctions > 0 && s.prev != null) {
                Tile back = s.tile.nearby((s.dir + 2) % 4);
                for (int j = 0; j < s.junctions && back != null && back != s.prev.tile; j++) {
                    if (seen.add(back)) belts.add(new BuildPlan(back.x, back.y, 0, Blocks.junction));
                    back = back.nearby((s.dir + 2) % 4);
                }
            }
            if (s.prev != null) outDir = s.dir;
        }
        Collections.reverse(belts);
        List<BuildPlan> out = new ArrayList<>(belts.size() + bridges.size());
        out.addAll(belts);
        out.addAll(bridges);
        return out;
    }

    private static boolean straightCrossing(Tile t, int dir, Set<Tile> drillFoot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved) {
        if (t == null || t.build == null || t.team() != player.team()) return false;
        if (drillFoot.contains(t) || bpSet.contains(t) || reserved.containsKey(t)) return false;
        if (!(t.block() instanceof Conveyor)) return false;
        return (t.build.rotation % 2) != (dir % 2);
    }

    private static boolean canBridgeEnd(
        Tile end, int portDir, Tile portTile, Set<Tile> drillFoot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved
    ) {
        if (end == null || end == portTile || drillFoot.contains(end) || bpSet.contains(end)) return false;
        if (end.block() != Blocks.air || reserved.containsKey(end) || inDropZone(end)) return false;
        if (!GameGuards.insideLimits(end) || !GameGuards.visible(end)) return false;
        if (!Build.validPlace(Blocks.itemBridge, player.team(), end.x, end.y, 0)) return false;
        int bRange = bridgeRange();
        for (int d = 0; d < 4; d++) {
            Tile adj = end.nearby(d);
            if (adj != null && d != portDir && adj != portTile) {
                if (drillFoot.contains(adj) || bpSet.contains(adj) || reserved.containsKey(adj)
                    || adj.build instanceof ConstructBuild
                    || (adj.build != null && adj.team() == player.team()
                        && (adj.block().hasItems || adj.block().acceptsItems || adj.block().outputsItems()))) {
                    return false;
                }
            }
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
        Set<Tile> drillFoot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        Set<Tile> out = new LinkedHashSet<>();
        for (Tile st : drillFoot) {
            for (int d = 0; d < 4; d++) {
                Tile n = st.nearby(d);
                if (n == null || drillFoot.contains(n) || bpSet.contains(n) || extraUsed.contains(n)) continue;
                if (reserved.containsKey(n) || n.block() != Blocks.air || inDropZone(n)) continue;
                if (!GameGuards.insideLimits(n) || !GameGuards.visible(n)) continue;
                if (!Build.validPlace(Blocks.conveyor, player.team(), n.x, n.y, 0)) continue;
                boolean ok = true;
                for (int nd = 0; nd < 4; nd++) {
                    Tile adj = n.nearby(nd);
                    if (adj == null || drillFoot.contains(adj)) continue;
                    if (bpSet.contains(adj) || reserved.containsKey(adj)) { ok = false; break; }
                    if (adj.build != null && adj.team() == player.team()
                        && (adj.block() instanceof Conveyor || adj.block() instanceof Junction || adj.block().outputsItems())) {
                        ok = false; break;
                    }
                }
                if (ok) out.add(n);
            }
        }
        return new ArrayList<>(out);
    }

    private static boolean freeBeltTile(
        Tile t, Tile portTile, Set<Tile> drillFoot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved
    ) {
        if (t == null || t == portTile || drillFoot.contains(t) || bpSet.contains(t)) return false;
        if (t.block() != Blocks.air || reserved.containsKey(t) || inDropZone(t)) return false;
        if (!GameGuards.insideLimits(t) || !GameGuards.visible(t)) return false;
        if (!Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile adj = t.nearby(d);
            if (adj == null || adj == portTile || drillFoot.contains(adj)) continue;
            if (bpSet.contains(adj)) return false;
            BuildPlan rp = reserved.get(adj);
            if (rp != null && !rp.breaking && (rp.block instanceof Conveyor || rp.block.outputsItems())) return false;
            Building b = adj.build;
            if (b == null || b.team != player.team()) continue;
            if (b.block instanceof Conveyor || b.block instanceof Junction) return false;
            if (b.block.outputsItems()) {
                if (b instanceof Drill.DrillBuild db && db.dominantItem == Items.coal) continue;
                return false;
            }
        }
        return true;
    }

    private static boolean canPlaceBlock(
        Block block, int x, int y, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed
    ) {
        Tile anchor = world.tile(x, y);
        if (anchor == null || !Build.validPlace(block, player.team(), x, y, 0)) return false;
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t == null || !GameGuards.insideLimits(t) || !GameGuards.visible(t)
                    || inDropZone(t) || reserved.containsKey(t) || bpSet.contains(t) || extraUsed.contains(t)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean drillClear(Set<Tile> foot, Set<Tile> bpSet, Map<Tile, BuildPlan> reserved, Set<Tile> extraUsed) {
        for (Tile t : foot) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || foot.contains(n) || extraUsed.contains(n)) continue;
                if (bpSet.contains(n) || reserved.containsKey(n)) return false;
                Building b = n.build;
                if (b != null && b.team == player.team() && (b.block.hasItems || b.block.acceptsItems || b.block.outputsItems())) {
                    if (!(b instanceof Drill.DrillBuild)) return false;
                }
            }
        }
        return true;
    }

    private static void addFootprint(Block block, int x, int y, Set<Tile> out) {
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t != null) out.add(t);
            }
        }
    }

    private static Set<Tile> footprintSet(Block block, int x, int y) {
        Set<Tile> set = new LinkedHashSet<>();
        addFootprint(block, x, y, set);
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
