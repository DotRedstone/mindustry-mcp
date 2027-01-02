package mcp.production;

import mcp.core.Plans;
import mcp.production.PlannerLanes.Cargo;

import arc.struct.Seq;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill;

import java.util.*;
import java.util.function.Predicate;

import static mindustry.Vars.*;

/** 一次请求内的虚拟占地与料线。只在游戏主线程使用。 */
final class PlannerLayout {
    private static final int MAX_PLANS = 512;
    static final int MAX_LENGTH = 160;
    final PlannerLanes lanes = new PlannerLanes(((Conveyor) Blocks.conveyor).displayedSpeed);
    private final long started = System.nanoTime();
    private final Map<Tile, BuildPlan> queued = Plans.reservations(player.unit());
    private final Map<Tile, BuildPlan> occupied = new HashMap<>();
    private final Map<Tile, Boolean> conveyorValid = new HashMap<>();
    private int remaining = 64000, routes = 96;
    final List<BuildPlan> plans = new ArrayList<>();
    final BuildPlan destination;

    static final class NoPlan extends RuntimeException {
        NoPlan(String reason) { super(reason); }
    }

    PlannerLayout(Building receiver) {
        destination = new BuildPlan(receiver.tileX(), receiver.tileY(), 0, receiver.block);
        receiver.tile.getLinkedTilesAs(receiver.block, t -> {
            if (queued.containsKey(t)) throw new NoPlan("destination reserved by queued plan");
            occupied.put(t, destination);
        });
    }

    void checkTime() {
        if (System.nanoTime() - started > 450_000_000L) throw new NoPlan("planner time limit");
    }

    private void add(BuildPlan p) {
        if (plans.size() >= MAX_PLANS) throw new NoPlan("plan size limit");
        plans.add(p);
        p.tile().getLinkedTilesAs(p.block, t -> occupied.put(t, p));
    }

    void undo(int mark) {
        while (plans.size() > mark) {
            BuildPlan p = plans.remove(plans.size() - 1);
            lanes.remove(p);
            p.tile().getLinkedTilesAs(p.block, occupied::remove);
        }
    }

    boolean free(Tile t) {
        return t != null && t.block() == Blocks.air && !queued.containsKey(t) && !occupied.containsKey(t);
    }

    // 旧物流和队列可能从侧面注入或抽走物品。仅对本次规划的带子已知唯一去向。
    private boolean external(Tile t) {
        if (queued.containsKey(t)) return true;
        if (t.build == null || t.team() != player.team()) return false;
        Block b = t.block();
        return b != Blocks.air && (b.hasItems || b.acceptsItems || b.outputsItems());
    }

    boolean connect(BuildPlan source, Cargo cargo) {
        return connect(source, cargo, null);
    }

    // 矿区成排接入时，首钻先沿指定直线铺带，其余钻头只允许贴带。
    record Run(Tile start, int direction, int length, double reserve, Predicate<Tile> corridor) {
        Run(Tile start, int direction, int length, double reserve) {
            this(start, direction, length, reserve, null);
        }

        static final Run DIRECT = new Run(null, 0, 0, 0);
    }

    boolean connect(BuildPlan source, Cargo cargo, Run run) {
        checkTime();
        Cargo required = run == null || run.reserve == 0 ? cargo : new Cargo(cargo.item(), cargo.sink(), run.reserve);
        BuildPlan sink = cargo.sink();
        var footprint = source.tile().getLinkedTilesAs(source.block, new Seq<>());
        BuildPlan direct = null;
        for (Tile t : footprint) {
            if (!free(t)) return false;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null) continue;
                BuildPlan other = occupied.get(n);
                if (other == sink) {
                    if (direct != null && direct != sink) return false;
                    direct = sink;
                } else if (other != null && other.block instanceof Conveyor) {
                    if (!lanes.accepts(other, required, 0) || (direct != null && !lanes.sameLane(direct, other))) return false;
                    direct = other;
                } else if (other != null) {
                    if (!(source.block instanceof Drill && other.block instanceof Drill)) return false;
                } else if (external(n)) return false;
            }
        }
        if (!Build.validPlace(source.block, player.team(), source.x, source.y, 0)) return false;
        int mark = plans.size();
        add(source);
        if (direct == null && (run == null || run.length > 0)) direct = route(source, required, footprint, run);
        if (direct != null) {
            lanes.attach(plans, mark, direct, cargo);
            return true;
        }
        undo(mark);
        return false;
    }

    private record Step(Tile tile, Step prev, int length, int distance, int turns) {}

    private BuildPlan route(BuildPlan source, Cargo cargo, Seq<Tile> footprint, Run run) {
        BuildPlan sink = cargo.sink();
        var targets = lanes.targets(cargo);
        if (--routes < 0) throw new NoPlan("route attempt limit");
        var open = new PriorityQueue<>(Comparator.comparingInt((Step s) -> s.length + s.distance)
            .thenComparingInt(Step::turns).thenComparingInt(Step::distance).thenComparingInt(s -> s.tile.pos()));
        Set<Tile> seen = new HashSet<>();
        if (run != null) {
            offer(run.start, null, sink, targets, seen, open);
        } else {
            for (Tile t : footprint) {
                for (int d = 0; d < 4; d++) offer(t.nearby(d), null, sink, targets, seen, open);
            }
        }
        int visits = 0;
        while (!open.isEmpty() && visits++ < 4800) {
            if (--remaining < 0) throw new NoPlan("route search limit");
            checkTime();
            Step s = open.remove();
            if (run != null && run.corridor != null && !run.corridor.test(s.tile)) continue;
            int end = -1;
            boolean safe = true;
            BuildPlan adjacent = null;
            for (int d = 0; d < 4; d++) {
                Tile n = s.tile.nearby(d);
                if (n == null) continue;
                BuildPlan other = occupied.get(n);
                if (other == sink) end = d;
                else if (end < 0 && other != null && lanes.accepts(other, cargo, s.length)) end = d;
                else if (other == source && s.prev == null) continue;
                else if (other != null && other != source && !(other.block instanceof Conveyor) && adjacent == null) {
                    adjacent = other;
                } else if (other != null ? !(other.block instanceof Conveyor) : external(n)) {
                    safe = false;
                    break;
                }
            }
            if (!safe) continue;
            // 末格可以贴上一台料源延伸同侧干线，但只能汇入它原本的出口，不能新增分流或串线。
            if (adjacent != null && (end < 0 || !lanes.feeds(adjacent, occupied.get(s.tile.nearby(end))))) continue;
            // 仅末格接触收料机，且带头必须指入机器，使其不能把产物反送至原料带。
            if (end >= 0) {
                BuildPlan receiver = occupied.get(s.tile.nearby(end));
                for (Step p = s; p != null; p = p.prev) {
                    add(new BuildPlan(p.tile.x, p.tile.y, end, Blocks.conveyor));
                    if (p.prev != null) end = p.prev.tile.relativeTo(p.tile);
                }
                return receiver;
            }
            if (run != null && s.length < run.length) {
                offer(s.tile.nearby(run.direction), s, sink, targets, seen, open);
            } else if (s.length < MAX_LENGTH) {
                for (int d = 0; d < 4; d++) offer(s.tile.nearby(d), s, sink, targets, seen, open);
            }
        }
        return null;
    }

    private void offer(Tile t, Step prev, BuildPlan sink, List<BuildPlan> targets, Set<Tile> seen, Queue<Step> open) {
        if (!free(t) || !seen.add(t)) return;
        int length = prev == null ? 1 : prev.length + 1;
        int dx = t.x - sink.x - sink.block.sizeOffset, dy = t.y - sink.y - sink.block.sizeOffset;
        int edge = sink.block.size - 1;
        int distance = Math.max(0, Math.max(-dx, dx - edge)) + Math.max(0, Math.max(-dy, dy - edge));
        // 合流点也可作为终点，不能只按到最终建筑的距离剪枝。
        for (BuildPlan b : targets) distance = Math.min(distance, Math.abs(t.x - b.x) + Math.abs(t.y - b.y));
        if (length + distance - 1 > MAX_LENGTH || !conveyorValid.computeIfAbsent(
            t, tile -> Build.validPlace(Blocks.conveyor, player.team(), tile.x, tile.y, 0))) return;
        int turns = prev == null ? 0 : prev.turns;
        if (prev != null && prev.prev != null && prev.prev.tile.relativeTo(prev.tile) != prev.tile.relativeTo(t)) turns++;
        open.add(new Step(t, prev, length, distance, turns));
    }
}
