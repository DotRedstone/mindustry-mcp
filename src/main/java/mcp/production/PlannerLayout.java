package mcp.production;

import mcp.construction.BuildSafety;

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

import static mindustry.Vars.*;

/** 一次请求内的虚拟占地与独立料线。只在游戏主线程使用。 */
final class PlannerLayout {
    private static final int MAX_PLANS = 512, MAX_LENGTH = 160;
    private final long started = System.nanoTime();
    private final Map<Tile, BuildPlan> queued = BuildSafety.reservations(player.unit());
    private final Map<Tile, BuildPlan> occupied = new HashMap<>();
    private int remaining = 32000, routes = 96;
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
        if (System.nanoTime() - started > 150_000_000L) throw new NoPlan("planner time limit");
    }

    private void add(BuildPlan p) {
        if (plans.size() >= MAX_PLANS) throw new NoPlan("plan size limit");
        plans.add(p);
        p.tile().getLinkedTilesAs(p.block, t -> occupied.put(t, p));
    }

    void undo(int mark) {
        while (plans.size() > mark) {
            BuildPlan p = plans.remove(plans.size() - 1);
            p.tile().getLinkedTilesAs(p.block, occupied::remove);
        }
    }

    boolean free(Tile t) {
        return t != null && t.block() == Blocks.air && !queued.containsKey(t) && !occupied.containsKey(t);
    }

    // 旧物流和队列可能从侧面注入或抽走物品。仅对本次规划的带子已知唯一去向。
    private boolean external(Tile t) {
        if (queued.containsKey(t)) return true;
        Block b = t.block();
        return b != Blocks.air && (b.hasItems || b.acceptsItems || b.outputsItems());
    }

    boolean connect(BuildPlan source, BuildPlan sink) {
        return connect(source, sink, null);
    }

    // 只有整片同矿直采可将本批专线当作收料端。普通配方仍逐台隔离。
    boolean connect(BuildPlan source, BuildPlan sink, OreField field) {
        checkTime();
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
                } else if (field != null && other != null && other.block instanceof Conveyor) {
                    if (!field.accepts(other) || (direct != null && !field.sameLane(direct, other))) return false;
                    direct = other;
                } else if (other != null) {
                    if (!(source.block instanceof Drill && other.block instanceof Drill)) return false;
                } else if (external(n)) return false;
            }
        }
        if (!Build.validPlace(source.block, player.team(), source.x, source.y, 0)) return false;
        int mark = plans.size();
        add(source);
        if (direct == null) direct = route(source, sink, footprint, field);
        if (direct != null) {
            if (field != null) field.attach(direct, mark);
            return true;
        }
        undo(mark);
        return false;
    }

    private record Step(Tile tile, Step prev, int length, int distance) {}

    private BuildPlan route(BuildPlan source, BuildPlan sink, Seq<Tile> footprint, OreField field) {
        if (--routes < 0) throw new NoPlan("route attempt limit");
        var open = new PriorityQueue<>(Comparator.comparingInt((Step s) -> s.length + s.distance)
            .thenComparingInt(Step::distance).thenComparingInt(s -> s.tile.pos()));
        Set<Tile> seen = new HashSet<>();
        for (Tile t : footprint) {
            for (int d = 0; d < 4; d++) offer(t.nearby(d), null, sink, seen, open);
        }
        int visits = 0;
        while (!open.isEmpty() && visits++ < 2400) {
            if (--remaining < 0) throw new NoPlan("route search limit");
            checkTime();
            Step s = open.remove();
            int end = -1;
            boolean safe = true;
            for (int d = 0; d < 4; d++) {
                Tile n = s.tile.nearby(d);
                if (n == null) continue;
                BuildPlan other = occupied.get(n);
                if (other == sink || (field != null && other != null && field.accepts(other))) end = d;
                else if (other == source && s.prev == null) continue;
                else if (other != null ? !(other.block instanceof Conveyor) : external(n)) {
                    safe = false;
                    break;
                }
            }
            if (!safe) continue;
            // 仅末格接触收料机，且带头必须指入机器，使其不能把产物反送至原料带。
            if (end >= 0) {
                BuildPlan receiver = occupied.get(s.tile.nearby(end));
                for (Step p = s; p != null; p = p.prev) {
                    add(new BuildPlan(p.tile.x, p.tile.y, end, Blocks.conveyor));
                    if (p.prev != null) end = p.prev.tile.relativeTo(p.tile);
                }
                return receiver;
            }
            if (s.length < MAX_LENGTH) {
                for (int d = 0; d < 4; d++) offer(s.tile.nearby(d), s, sink, seen, open);
            }
        }
        return null;
    }

    private void offer(Tile t, Step prev, BuildPlan sink, Set<Tile> seen, Queue<Step> open) {
        if (!free(t) || !seen.add(t)) return;
        int length = prev == null ? 1 : prev.length + 1;
        int dx = t.x - sink.x - sink.block.sizeOffset, dy = t.y - sink.y - sink.block.sizeOffset;
        int edge = sink.block.size - 1;
        int distance = Math.max(0, Math.max(-dx, dx - edge)) + Math.max(0, Math.max(-dy, dy - edge));
        if (length + distance - 1 > MAX_LENGTH || !Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) return;
        open.add(new Step(t, prev, length, distance));
    }
}
