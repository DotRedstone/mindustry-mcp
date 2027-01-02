package mcp.production;

import mcp.core.DrillOre;
import mcp.core.Plans;
import mcp.production.PlannerLanes.Cargo;

import arc.struct.Seq;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.StorageBlock;

import java.util.*;
import java.util.function.Predicate;

import static mindustry.Vars.*;

/** 一次请求内的虚拟占地与料线。只在游戏主线程使用。 */
final class PlannerLayout {
    private static final int MAX_PLANS = 512;
    static final int MAX_LENGTH = 160;
    record ExistingLink(int planMark, Drill.DrillBuild drill, Item item, double rate) {}

    final PlannerLanes lanes = new PlannerLanes(((Conveyor) Blocks.conveyor).displayedSpeed);
    private final long started = System.nanoTime();
    private final Map<Tile, BuildPlan> queued = Plans.reservations(player.unit());
    private final Map<Tile, BuildPlan> occupied = new HashMap<>();
    private final Map<Tile, Boolean> conveyorValid = new HashMap<>();
    private int remaining = 64000, routes = 96;
    final List<BuildPlan> plans = new ArrayList<>();
    final Set<Drill.DrillBuild> connectedExisting = new LinkedHashSet<>();
    final List<ExistingLink> existingLinks = new ArrayList<>();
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
        while (!existingLinks.isEmpty() && existingLinks.get(existingLinks.size() - 1).planMark >= mark) {
            ExistingLink link = existingLinks.remove(existingLinks.size() - 1);
            connectedExisting.remove(link.drill);
            lanes.removeSource(link.drill.tile);
        }
        while (plans.size() > mark) {
            BuildPlan p = plans.remove(plans.size() - 1);
            lanes.remove(p);
            p.tile().getLinkedTilesAs(p.block, occupied::remove);
        }
    }

    boolean free(Tile t) {
        return t != null && t.block() == Blocks.air && !queued.containsKey(t) && !occupied.containsKey(t);
    }

    static double drillRate(Drill.DrillBuild db) {
        if (db.dominantItem == null) return 0;
        return DrillOre.drillPerTile((Drill) db.block, db.dominantItem) * db.dominantItems;
    }

    static boolean isUnconnectedDrill(Drill.DrillBuild db) {
        if (db == null || db.team != player.team() || db.dominantItem == null || db.dominantItems <= 0) return false;
        boolean[] connected = {false};
        db.tile.getLinkedTilesAs(db.block, t -> {
            if (connected[0]) return;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || n.build == null || n.build == db || n.team() != player.team()) continue;
                if (n.build instanceof Drill.DrillBuild) continue;
                if (n.block() instanceof Conveyor) {
                    if (n.build.rotation != (d + 2) % 4) connected[0] = true;
                } else if (n.block().acceptsItems || n.block() instanceof StorageBlock || n.block() instanceof GenericCrafter) {
                    connected[0] = true;
                }
            }
        });
        return !connected[0];
    }

    private boolean externalForSource(Tile t, BuildPlan source) {
        if (queued.containsKey(t)) return true;
        if (t.build == null || t.team() != player.team()) return false;
        Block b = t.block();
        if (source.block instanceof Drill && t.build instanceof Drill.DrillBuild) return false;
        return b != Blocks.air && (b.hasItems || b.acceptsItems || b.outputsItems());
    }

    // 仅允许直采线贴过未接线的同矿己方钻头以及无输出的己方建筑（炮塔/墙/维修器等）。
    private boolean externalForBelt(Tile t, Cargo cargo, Building currentExistingSource) {
        if (queued.containsKey(t)) return true;
        if (t.build == null || t.team() != player.team() || t.build == currentExistingSource) return false;
        Block b = t.block();
        if (b == Blocks.air) return false;
        if (b instanceof Conveyor) return true;
        if (!b.outputsItems()) return false;
        if (cargo.sink().block instanceof StorageBlock
            && t.build instanceof Drill.DrillBuild db
            && db.dominantItem == cargo.item()
            && isUnconnectedDrill(db)
            && !connectedExisting.contains(db)) {
            return false;
        }
        return true;
    }

    private boolean adjacentToDestination(Building b) {
        boolean[] hit = {false};
        b.tile.getLinkedTilesAs(b.block, t -> {
            if (hit[0]) return;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n != null && occupied.get(n) == destination) {
                    hit[0] = true;
                    return;
                }
            }
        });
        return hit[0];
    }

    boolean connectExistingDrill(Drill.DrillBuild db, Cargo cargo) {
        if (connectedExisting.contains(db)) return true;
        if (cargo.rate() <= 0 || cargo.rate() > lanes.budget || adjacentToDestination(db)) return false;
        checkTime();
        var footprint = db.tile.getLinkedTilesAs(db.block, new Seq<>());
        BuildPlan direct = null;
        for (Tile t : footprint) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null) continue;
                BuildPlan other = occupied.get(n);
                if (other != null && other.block instanceof Conveyor) {
                    if (!lanes.accepts(other, cargo, 0) || (direct != null && !lanes.sameLane(direct, other))) return false;
                    direct = other;
                }
            }
        }
        int mark = plans.size();
        if (direct != null) {
            lanes.attachExisting(plans, mark, direct, db.tile, cargo);
            connectedExisting.add(db);
            existingLinks.add(new ExistingLink(mark, db, cargo.item(), cargo.rate()));
            return true;
        }
        var res = route(null, db, cargo, footprint, null);
        if (res == null) return false;
        lanes.attachExisting(plans, mark, res.receiver, db.tile, cargo);
        connectedExisting.add(db);
        existingLinks.add(new ExistingLink(mark, db, cargo.item(), cargo.rate()));
        attachAbsorbed(mark, res.absorbed, res.laneAnchor, cargo);
        return true;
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

    private record RouteResult(BuildPlan receiver, BuildPlan laneAnchor, List<Drill.DrillBuild> absorbed) {}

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
                } else if (externalForSource(n, source)) return false;
            }
        }
        if (!Build.validPlace(source.block, player.team(), source.x, source.y, 0)) return false;
        int mark = plans.size();
        add(source);
        RouteResult res = null;
        if (direct == null && (run == null || run.length > 0)) {
            res = route(source, null, required, footprint, run);
            if (res != null) direct = res.receiver;
        }
        if (direct != null) {
            lanes.attach(plans, mark, direct, cargo);
            if (res != null) attachAbsorbed(mark, res.absorbed, res.laneAnchor, cargo);
            return true;
        }
        undo(mark);
        return false;
    }

    private void attachAbsorbed(int mark, List<Drill.DrillBuild> absorbed, BuildPlan laneAnchor, Cargo cargo) {
        for (Drill.DrillBuild adjDb : absorbed) {
            if (connectedExisting.contains(adjDb)) continue;
            double rate = drillRate(adjDb);
            if (rate <= 0) continue;
            lanes.attachExisting(plans, plans.size(), laneAnchor, adjDb.tile, new Cargo(cargo.item(), cargo.sink(), rate));
            connectedExisting.add(adjDb);
            existingLinks.add(new ExistingLink(mark, adjDb, cargo.item(), rate));
        }
    }

    private record Step(Tile tile, Step prev, int length, int distance, int turns) {}

    private RouteResult route(BuildPlan source, Building existingSource, Cargo cargo, Seq<Tile> footprint, Run run) {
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
                else if (source != null && other == source && s.prev == null) continue;
                else if (other != null && other != source && !(other.block instanceof Conveyor) && adjacent == null) {
                    adjacent = other;
                } else if (other != null ? !(other.block instanceof Conveyor) : externalForBelt(n, cargo, existingSource)) {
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
                List<Drill.DrillBuild> absorbed = List.of();
                if (sink.block instanceof StorageBlock) {
                    Set<Drill.DrillBuild> extra = new LinkedHashSet<>();
                    double extraRate = 0;
                    for (Step p = s; p != null; p = p.prev) {
                        for (int d = 0; d < 4; d++) {
                            Tile n = p.tile.nearby(d);
                            if (n != null && n.build instanceof Drill.DrillBuild db
                                && db != existingSource
                                && db.team == player.team()
                                && db.dominantItem == cargo.item()
                                && isUnconnectedDrill(db)
                                && !connectedExisting.contains(db)
                                && extra.add(db)) {
                                extraRate += drillRate(db);
                            }
                        }
                    }
                    if (extraRate > 0) {
                        double totalRate = cargo.rate() + extraRate;
                        boolean fits = receiver == sink
                            ? totalRate <= lanes.budget
                            : lanes.accepts(receiver, new Cargo(cargo.item(), cargo.sink(), totalRate), s.length);
                        if (!fits) continue;
                        absorbed = new ArrayList<>(extra);
                    }
                }
                BuildPlan lastBelt = null;
                for (Step p = s; p != null; p = p.prev) {
                    BuildPlan bp = new BuildPlan(p.tile.x, p.tile.y, end, Blocks.conveyor);
                    add(bp);
                    if (lastBelt == null) lastBelt = bp;
                    if (p.prev != null) end = p.prev.tile.relativeTo(p.tile);
                }
                return new RouteResult(receiver, receiver == sink ? lastBelt : receiver, absorbed);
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
