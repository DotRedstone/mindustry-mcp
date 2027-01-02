package mcp.defense;

import arc.math.geom.Geometry;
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
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill;

import java.util.*;

import static mindustry.Vars.*;

/** 就地采矿/制弹直供前线拉链炮阵 ammo_inlet。仅在游戏主线程使用，失败不破坏原堡垒规划。 */
final class BeltedAmmoSupply {
    private static final int SEARCH_RADIUS = 56;
    private static final int MAX_ROUTE_LEN = 96;
    private static final int MAX_VISITS = 16000;

    record Result(boolean supplied, boolean allowMerge, String reason, int drills, int crafters, List<BuildPlan> extraPlans) {}

    private record Step(Tile tile, Step prev, int dir, int length, int turns) {}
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
        Drill drill = (Drill) Blocks.mechanicalDrill;
        int bx = -Geometry.d4x(facing), by = -Geometry.d4y(facing);
        List<Tile> candidates = findDrillSites(drill, ore, inletTile, bx, by, fortressSet, reserved, Set.of());
        if (candidates.isEmpty()) return fail("no_safe_" + ore.name + "_ore_nearby");

        int tried = 0;
        boolean sawInsufficient = false;
        for (Tile dAnchor : candidates) {
            if (++tried > 16) break;
            Set<Tile> drillFoot = footprintSet(drill, dAnchor.x, dAnchor.y);
            if (!drillClearForNewBuild(drillFoot, fortressSet, reserved, Set.of())) continue;

            List<Tile> starts = emptyPerimeter(drillFoot, fortressSet, reserved, Set.of(), null);
            if (starts.isEmpty()) continue;

            List<BuildPlan> route = routeToInlet(starts, inletTile, beltRot, drillFoot, fortressSet, reserved, ore, Set.of());
            if (route == null) continue;

            List<BuildPlan> extras = new ArrayList<>();
            extras.add(new BuildPlan(dAnchor.x, dAnchor.y, 0, drill));
            extras.addAll(route);
            int drills = 1;

            // 尝试顺手在首条矿带旁直贴第 2 台同矿钻头（0 额外传送带）。
            Set<Tile> firstBelts = new HashSet<>();
            for (BuildPlan bp : route) firstBelts.add(bp.tile());
            Set<Tile> blocked = new HashSet<>(drillFoot);
            blocked.addAll(firstBelts);
            for (Tile d2 : findDrillSites(drill, ore, inletTile, bx, by, fortressSet, reserved, blocked)) {
                Set<Tile> foot2 = footprintSet(drill, d2.x, d2.y);
                if (!touchesSet(foot2, firstBelts)) continue;
                if (!drillClearForNewBuild(foot2, fortressSet, reserved, blocked)) continue;
                extras.add(new BuildPlan(d2.x, d2.y, 0, drill));
                drills++;
                break;
            }

            ValidationOutcome verified = validateCombined(fortressGoals, extras, drills, 0);
            if (verified.result() != null) return verified.result();
            if (verified.insufficient()) sawInsufficient = true;
        }
        return fail(sawInsufficient ? "insufficient_core_resources" : "no_isolated_" + ore.name + "_route_to_inlet");
    }

    private static Result attachGraphite(
        Tile inletTile,
        int facing,
        int beltRot,
        List<BuildPlan> fortressGoals,
        Set<Tile> fortressSet,
        Map<Tile, BuildPlan> reserved
    ) {
        Drill drill = (Drill) Blocks.mechanicalDrill;
        Block press = Blocks.graphitePress;
        int bx = -Geometry.d4x(facing), by = -Geometry.d4y(facing);
        List<Tile> candidates = findDrillSites(drill, Items.coal, inletTile, bx, by, fortressSet, reserved, Set.of());
        if (candidates.isEmpty()) return fail("no_safe_coal_ore_nearby");

        // 优先尝试零煤带直贴石墨机（彻底杜绝 factory_feedback），最多试前 10 个煤钻位。
        int tried = 0;
        boolean sawInsufficient = false;
        for (Tile dAnchor : candidates) {
            if (++tried > 10) break;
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
                for (int[] dOff : new int[][]{{2, 0}, {-2, 0}, {0, 2}, {0, -2}}) {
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
                if (verified.result() != null) return verified.result();
                if (verified.insufficient()) sawInsufficient = true;
            }
        }
        return fail(sawInsufficient ? "insufficient_core_resources" : "no_valid_local_graphite_press_site");
    }

    private static ValidationOutcome validateCombined(List<BuildPlan> fortressGoals, List<BuildPlan> extras, int drills, int crafters) {
        List<BuildPlan> combined = new ArrayList<>(fortressGoals.size() + extras.size());
        combined.addAll(fortressGoals);
        combined.addAll(extras);
        boolean allowMerge = false;
        BuildTools.BatchResult preview = BuildTools.previewPlans(combined, false);
        if (!preview.ok()) {
            if (preview.errors().size() == 1 && preview.errors().get(0).contains("multiple belt inputs")) {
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
        record Cand(Tile tile, int tiles, boolean rear, int dist2) {}
        List<Cand> list = new ArrayList<>();
        int minX = Math.max(0, inlet.x - SEARCH_RADIUS), maxX = Math.min(world.width() - 1, inlet.x + SEARCH_RADIUS);
        int minY = Math.max(0, inlet.y - SEARCH_RADIUS), maxY = Math.min(world.height() - 1, inlet.y + SEARCH_RADIUS);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                int dx = x - inlet.x, dy = y - inlet.y;
                int d2 = dx * dx + dy * dy;
                if (d2 > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                Tile t = world.tile(x, y);
                if (t == null || !canPlaceBlock(drill, x, y, fortressSet, reserved, extraUsed)) continue;
                int n = DrillOre.count(drill, t, ore);
                if (n < 2) continue;
                boolean rear = (dx * bx + dy * by) >= -2;
                list.add(new Cand(t, n, rear, d2));
            }
        }
        list.sort(Comparator.comparing((Cand c) -> !c.rear)
            .thenComparingInt(c -> -c.tiles)
            .thenComparingInt(Cand::dist2));
        List<Tile> out = new ArrayList<>(list.size());
        for (Cand c : list) out.add(c.tile);
        return out;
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
        PriorityQueue<Step> open = new PriorityQueue<>(Comparator
            .comparingInt((Step s) -> s.length + Math.abs(s.tile.x - inletTile.x) + Math.abs(s.tile.y - inletTile.y))
            .thenComparingInt(Step::turns)
            .thenComparingInt(s -> s.tile.pos()));
        int[] best = new int[world.width() * world.height()];
        Arrays.fill(best, Integer.MAX_VALUE);
        for (Tile st : starts) {
            int cost = 1;
            if (cost < best[st.array()]) {
                best[st.array()] = cost;
                open.add(new Step(st, null, -1, 1, 0));
            }
        }
        int visits = 0;
        while (!open.isEmpty() && visits++ < MAX_VISITS) {
            Step cur = open.remove();
            if (cur.length != best[cur.tile.array()]) continue;
            for (int d = 0; d < 4; d++) {
                Tile n = cur.tile.nearby(d);
                if (n == null) continue;
                if (n == inletTile) {
                    // 禁止迎头顶撞 inlet 传送带朝向。
                    if (d == (beltRot + 2) % 4) continue;
                    List<BuildPlan> out = new ArrayList<>();
                    int outDir = d;
                    for (Step p = cur; p != null; p = p.prev) {
                        out.add(new BuildPlan(p.tile.x, p.tile.y, outDir, Blocks.conveyor));
                        if (p.prev != null) outDir = p.prev.tile.relativeTo(p.tile);
                    }
                    Collections.reverse(out);
                    return out;
                }
                if (cur.length >= MAX_ROUTE_LEN) continue;
                if (!freeBeltTile(n, inletTile, ownBuildings, fortressSet, reserved, allowedDrillOre, forbiddenAdjacent)) continue;
                int nextLen = cur.length + 1;
                if (nextLen >= best[n.array()]) continue;
                int turns = cur.turns + (cur.dir >= 0 && cur.dir != d ? 1 : 0);
                best[n.array()] = nextLen;
                open.add(new Step(n, cur, d, nextLen, turns));
            }
        }
        return null;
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
            if (b.block instanceof Conveyor) return false;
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
        Set<Tile> set = new HashSet<>();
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
