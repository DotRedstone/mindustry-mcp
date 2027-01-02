package mcp.production;

import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.*;

/** 每条线只送一种物品到同一建筑。按整条线的总注入量预留带宽，不重复计算共用段。 */
final class PlannerLanes {
    record Cargo(Item item, BuildPlan sink, double rate) {}

    static final class Lane {
        final int id;
        final BuildPlan end;
        final Cargo first;
        double rate;
        int sources;

        Lane(int id, BuildPlan end, Cargo first) {
            this.id = id;
            this.end = end;
            this.first = first;
        }
    }

    private record Segment(Lane lane, int depth) {}
    private record Source(Lane lane, double added) {}
    private final Map<BuildPlan, Segment> belts = new IdentityHashMap<>();
    private final Map<Tile, Source> sources = new HashMap<>();
    final List<Lane> lines = new ArrayList<>();
    final double budget;
    private boolean externalMerge;

    PlannerLanes(double beltRate) {
        budget = beltRate * 0.9;
    }

    boolean accepts(BuildPlan belt, Cargo cargo, int length) {
        Segment s = belts.get(belt);
        return s != null && s.depth + length <= PlannerLayout.MAX_LENGTH
            && s.lane.first.item == cargo.item && s.lane.first.sink == cargo.sink
            && s.lane.rate + cargo.rate <= budget;
    }

    boolean sameLane(BuildPlan a, BuildPlan b) {
        return belts.containsKey(a) && belts.get(a).lane == belts.get(b).lane;
    }

    boolean feeds(BuildPlan source, BuildPlan belt) {
        Source s = sources.get(source.tile());
        Segment segment = belts.get(belt);
        return s != null && segment != null && s.lane == segment.lane && segment.depth < PlannerLayout.MAX_LENGTH;
    }

    List<BuildPlan> targets(Cargo cargo) {
        List<BuildPlan> result = new ArrayList<>();
        for (var belt : belts.keySet()) if (accepts(belt, cargo, 1)) result.add(belt);
        return result;
    }

    void attach(List<BuildPlan> plans, int mark, BuildPlan receiver, Cargo cargo) {
        Segment join = belts.get(receiver);
        // 路径按从收料端到料源的顺序回填。直接交付时没有带格，交叉器仅计深度不作合流锚点。
        Lane lane;
        if (join == null) {
            BuildPlan end = firstBelt(plans, mark + 1, plans.get(mark));
            lane = new Lane(lines.size() + 1, end, cargo);
            lines.add(lane);
        } else {
            lane = join.lane;
        }
        sources.put(plans.get(mark).tile(), new Source(lane, cargo.rate));
        lane.rate += cargo.rate;
        lane.sources++;
        int depth = join == null ? 0 : join.depth;
        for (int i = mark + 1; i < plans.size(); i++) {
            depth++;
            if (plans.get(i).block instanceof Conveyor) belts.put(plans.get(i), new Segment(lane, depth));
        }
    }

    // 既有钻头直接接入规划干线或自带新传送带（plans[mark..end] 为传送带或交叉器）。
    void attachExisting(List<BuildPlan> plans, int mark, BuildPlan receiver, Tile sourceTile, Cargo cargo) {
        Segment join = belts.get(receiver);
        Lane lane;
        if (join == null) {
            BuildPlan end = firstBelt(plans, mark, receiver);
            lane = new Lane(lines.size() + 1, end, cargo);
            lines.add(lane);
        } else {
            lane = join.lane;
        }
        sources.put(sourceTile, new Source(lane, cargo.rate));
        lane.rate += cargo.rate;
        lane.sources++;
        int depth = join == null ? 0 : join.depth;
        for (int i = mark; i < plans.size(); i++) {
            depth++;
            if (plans.get(i).block instanceof Conveyor) belts.put(plans.get(i), new Segment(lane, depth));
        }
    }

    private static BuildPlan firstBelt(List<BuildPlan> plans, int from, BuildPlan fallback) {
        for (int i = from; i < plans.size(); i++) {
            if (plans.get(i).block instanceof Conveyor) return plans.get(i);
        }
        return fallback;
    }

    // 与虚拟占地逆序回滚。失败试放可能曾接入之前已选中的干线。
    void remove(BuildPlan p) {
        belts.remove(p);
        removeSource(p.tile());
    }

    void removeSource(Tile tile) {
        Source source = sources.remove(tile);
        if (source == null) return;
        source.lane.rate = Math.max(0, source.lane.rate - source.added);
        if (--source.lane.sources == 0) lines.remove(source.lane);
    }

    int lane(Tile source) {
        return sources.get(source).lane.id;
    }

    void setExternalMerge(boolean value) {
        externalMerge = value;
    }

    boolean requiresMerge() {
        if (externalMerge) return true;
        Set<Tile> inputs = new HashSet<>();
        for (var belt : belts.keySet()) {
            if (belt != belts.get(belt).lane.end && !inputs.add(belt.tile().nearby(belt.rotation))) return true;
        }
        return false;
    }
}
