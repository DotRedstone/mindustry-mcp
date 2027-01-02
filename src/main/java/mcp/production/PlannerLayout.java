package mcp.production;

import mcp.core.DrillOre;
import mcp.core.Plans;
import mcp.production.PlannerLanes.Cargo;

import arc.math.geom.Point2;
import arc.struct.Seq;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.distribution.OverflowGate;
import mindustry.world.blocks.distribution.Router;
import mindustry.world.blocks.distribution.Sorter;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.storage.StorageBlock;

import java.util.*;
import java.util.function.Predicate;

import static mindustry.Vars.*;

/** 一次请求内的虚拟占地与料线。只在游戏主线程使用。 */
final class PlannerLayout {
    private static final int MAX_PLANS = 1024;
    static final int MAX_LENGTH = 380;
    private static final int JUNCTION_PENALTY = 24;
    private static final int BRIDGE_PENALTY = 64;
    private static final int MAX_BRIDGES_PER_ROUTE = 4;
    record ExistingLink(int planMark, Drill.DrillBuild drill, Item item, double rate) {}
    private record ExistingMergeLink(int planMark, List<Tile> path, double rate) {}
    private record ExistingMergeTarget(Tile tile, int distToSink, List<Tile> downstream) {}

    final PlannerLanes lanes = new PlannerLanes(((Conveyor) Blocks.conveyor).displayedSpeed);
    private final long started = System.nanoTime();
    private final Map<Tile, BuildPlan> queued = Plans.reservations(player.unit());
    private final Map<Tile, BuildPlan> occupied = new HashMap<>();
    private final Map<Tile, Boolean> conveyorValid = new HashMap<>();
    private final int[] walkToSink;
    private final boolean enableAutoExtras;
    private final boolean allowBridges;
    private final Set<BuildPlan> coreSinks = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<BuildPlan> addedCollectors = new ArrayList<>();
    private final Map<Item, Map<Tile, ExistingMergeTarget>> mergeTargetCache = new HashMap<>();
    private final Map<Tile, Double> mergeTileHeadroom = new HashMap<>();
    private final List<ExistingMergeLink> existingMergeLinks = new ArrayList<>();
    private int remaining = 320000, routes = 220;
    final List<BuildPlan> plans = new ArrayList<>();
    final Set<Drill.DrillBuild> connectedExisting = new LinkedHashSet<>();
    final List<ExistingLink> existingLinks = new ArrayList<>();
    final BuildPlan destination;

    static final class NoPlan extends RuntimeException {
        NoPlan(String reason) { super(reason); }
    }

    PlannerLayout(Building receiver) {
        this(receiver, null, false);
    }

    PlannerLayout(Building receiver, int[] walkToSink, boolean enableAutoExtras) {
        this.walkToSink = walkToSink;
        this.enableAutoExtras = enableAutoExtras;
        this.allowBridges = enableAutoExtras && !state.rules.bannedBlocks.contains(Blocks.itemBridge)
            && bridgeRange() >= 2 && canAffordBlock(player.bestCore(), Blocks.itemBridge, 2);
        destination = new BuildPlan(receiver.tileX(), receiver.tileY(), 0, receiver.block);
        receiver.tile.getLinkedTilesAs(receiver.block, t -> {
            if (queued.containsKey(t)) throw new NoPlan("destination reserved by queued plan");
            occupied.put(t, destination);
        });
        if (receiver instanceof CoreBuild core) registerExistingCoreSinks(core);
    }

    private void registerExistingCoreSinks(CoreBuild core) {
        Set<Building> seen = new HashSet<>();
        core.tile.getLinkedTilesAs(core.block, ct -> {
            for (int d = 0; d < 4; d++) {
                Tile n = ct.nearby(d);
                if (n == null || n.build == null || n.build == core || n.team() != player.team()) continue;
                Building b = n.build;
                if (!seen.add(b)) continue;
                boolean ok = b.block instanceof StorageBlock;
                if (!ok && (b.block == Blocks.router || b.block == Blocks.distributor)) {
                    ok = isSafeExistingCollector(b, core);
                }
                if (!ok) continue;
                boolean[] freeAll = {true};
                b.tile.getLinkedTilesAs(b.block, t -> {
                    if (queued.containsKey(t) || occupied.containsKey(t)) freeAll[0] = false;
                });
                if (!freeAll[0]) continue;
                BuildPlan proxy = new BuildPlan(b.tileX(), b.tileY(), 0, b.block);
                coreSinks.add(proxy);
                b.tile.getLinkedTilesAs(b.block, t -> occupied.put(t, proxy));
            }
        });
    }

    private static boolean isSafeExistingCollector(Building b, CoreBuild core) {
        boolean[] safe = {true};
        b.tile.getLinkedTilesAs(b.block, t -> {
            if (!safe[0]) return;
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || n.build == null || n.build == b || n.build == core) continue;
                if (n.team() != player.team()) continue;
                Block nb = n.block();
                if (nb instanceof Router) {
                    safe[0] = false;
                    return;
                }
                if (nb instanceof ItemBridge) {
                    if (n.build instanceof ItemBridgeBuild br && br.link == -1) continue;
                    safe[0] = false;
                    return;
                }
                if (nb instanceof Conveyor) {
                    if (n.build.rotation != (d + 2) % 4) {
                        safe[0] = false;
                        return;
                    }
                } else if (nb.acceptsItems || nb instanceof StorageBlock || nb instanceof GenericCrafter) {
                    safe[0] = false;
                    return;
                }
            }
        });
        return safe[0];
    }

    private boolean isSink(BuildPlan other, BuildPlan sink) {
        return other == sink || (sink == destination && coreSinks.contains(other));
    }

    int freeCoreSinkFaces() {
        Set<Tile> faces = new HashSet<>();
        List<BuildPlan> sinks = new ArrayList<>();
        sinks.add(destination);
        sinks.addAll(coreSinks);
        for (BuildPlan s : sinks) {
            s.tile().getLinkedTilesAs(s.block, t -> {
                for (int d = 0; d < 4; d++) {
                    Tile n = t.nearby(d);
                    if (free(n)) faces.add(n);
                }
            });
        }
        return faces.size();
    }

    int directCoreOccupiedCount() {
        Set<Tile> used = new HashSet<>();
        destination.tile().getLinkedTilesAs(destination.block, t -> {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n == null || occupied.get(n) == destination) continue;
                if (occupied.containsKey(n) || queued.containsKey(n) || (n.build != null && n.team() == player.team())) {
                    used.add(n);
                }
            }
        });
        return used.size();
    }

    int coreSinkCount() {
        return coreSinks.size();
    }

    private static boolean canAffordBlock(CoreBuild core, Block block, int mult) {
        if (state.rules.infiniteResources) return true;
        if (core == null) return false;
        for (var req : block.requirements) {
            if (core.items.get(req.item) < Math.round(req.amount * state.rules.buildCostMultiplier) * mult) return false;
        }
        return true;
    }

    BuildPlan tryAddCoreCollector(CoreBuild core, int targetX, int targetY) {
        if (!enableAutoExtras || destination.block != core.block) return null;
        Block block = null;
        if (!state.rules.bannedBlocks.contains(Blocks.container) && canAffordBlock(core, Blocks.container, 1)) {
            block = Blocks.container;
        } else if (!state.rules.bannedBlocks.contains(Blocks.distributor) && canAffordBlock(core, Blocks.distributor, 1)) {
            block = Blocks.distributor;
        } else if (!state.rules.bannedBlocks.contains(Blocks.router) && canAffordBlock(core, Blocks.router, 1)) {
            block = Blocks.router;
        }
        if (block == null) return null;

        BuildPlan placed = placeCollectorCandidate(core, block, targetX, targetY);
        if (placed == null && block == Blocks.distributor
            && !state.rules.bannedBlocks.contains(Blocks.router) && canAffordBlock(core, Blocks.router, 1)) {
            placed = placeCollectorCandidate(core, Blocks.router, targetX, targetY);
        }
        return placed;
    }

    private BuildPlan placeCollectorCandidate(CoreBuild core, Block block, int targetX, int targetY) {
        int cl = core.tileX() + core.block.sizeOffset;
        int cb = core.tileY() + core.block.sizeOffset;
        int cs = core.block.size;
        int sz = block.size;
        List<int[]> candidates = new ArrayList<>();
        if (sz == 2) {
            // 优先贴核 4 个互不接触的 2×2 风车位，并按来线方向由近到远排序。
            List<int[]> pinwheel = new ArrayList<>(List.of(
                new int[]{cl, cb + cs},
                new int[]{cl + cs, cb + cs - 2},
                new int[]{cl + cs - 2, cb - 2},
                new int[]{cl - 2, cb}
            ));
            pinwheel.sort(Comparator.comparingInt(c -> Math.abs(c[0] - targetX) + Math.abs(c[1] - targetY)));
            candidates.addAll(pinwheel);
            for (int x = cl - 1; x <= cl + cs - 1; x++) {
                candidates.add(new int[]{x, cb + cs});
                candidates.add(new int[]{x, cb - 2});
            }
            for (int y = cb - 1; y <= cb + cs - 1; y++) {
                candidates.add(new int[]{cl + cs, y});
                candidates.add(new int[]{cl - 2, y});
            }
        } else {
            List<int[]> ring = new ArrayList<>();
            for (int x = cl; x < cl + cs; x++) {
                ring.add(new int[]{x, cb + cs});
                ring.add(new int[]{x, cb - 1});
            }
            for (int y = cb; y < cb + cs; y++) {
                ring.add(new int[]{cl + cs, y});
                ring.add(new int[]{cl - 1, y});
            }
            ring.sort(Comparator.comparingInt(c -> Math.abs(c[0] - targetX) + Math.abs(c[1] - targetY)));
            candidates.addAll(ring);
        }
        boolean isRouter = block == Blocks.router || block == Blocks.distributor;
        for (int[] c : candidates) {
            int ax = c[0] - block.sizeOffset, ay = c[1] - block.sizeOffset;
            Tile anchor = world.tile(ax, ay);
            if (anchor == null) continue;
            var footprint = anchor.getLinkedTilesAs(block, new Seq<>());
            boolean valid = true, touchesCore = false;
            Set<Tile> freeEntries = new HashSet<>();
            for (Tile t : footprint) {
                if (!free(t)) {
                    valid = false;
                    break;
                }
                for (int d = 0; d < 4; d++) {
                    Tile n = t.nearby(d);
                    if (n == null) continue;
                    BuildPlan occ = occupied.get(n);
                    if (occ == destination) {
                        touchesCore = true;
                        continue;
                    }
                    if (isRouter) {
                        if (occ != null || queued.containsKey(n)) {
                            valid = false;
                            break;
                        }
                        if (n.build != null && n.team() == player.team()) {
                            Block nb = n.block();
                            if (nb instanceof Conveyor || nb instanceof Router || nb instanceof Junction
                                || nb.acceptsItems || nb.outputsItems() || nb.hasItems) {
                                valid = false;
                                break;
                            }
                        }
                    }
                    if (free(n)) freeEntries.add(n);
                }
                if (!valid) break;
            }
            if (!valid || !touchesCore || freeEntries.size() < 2) continue;
            if (!Build.validPlace(block, player.team(), ax, ay, 0)) continue;
            BuildPlan cp = new BuildPlan(ax, ay, 0, block);
            add(cp);
            coreSinks.add(cp);
            addedCollectors.add(cp);
            return cp;
        }
        return null;
    }

    void pruneUnusedCollectors() {
        for (int i = addedCollectors.size() - 1; i >= 0; i--) {
            BuildPlan cp = addedCollectors.get(i);
            Set<Tile> foot = new HashSet<>();
            cp.tile().getLinkedTilesAs(cp.block, foot::add);
            boolean used = false;
            for (BuildPlan p : plans) {
                if (p == cp) continue;
                if (p.block instanceof Conveyor) {
                    Tile front = p.tile().nearby(p.rotation);
                    if (front != null && foot.contains(front)) {
                        used = true;
                        break;
                    }
                } else if (p.block instanceof ItemBridge && p.config == null) {
                    for (int d = 0; d < 4; d++) {
                        Tile adj = p.tile().nearby(d);
                        if (adj != null && foot.contains(adj)) {
                            used = true;
                            break;
                        }
                    }
                    if (used) break;
                }
            }
            if (!used) {
                plans.remove(cp);
                coreSinks.remove(cp);
                addedCollectors.remove(i);
                for (Tile t : foot) occupied.remove(t);
            }
        }
    }

    int addedCollectorCount() {
        return addedCollectors.size();
    }

    int existingMergeCount() {
        return existingMergeLinks.size();
    }

    void checkTime() {
        if (System.nanoTime() - started > 1_500_000_000L) throw new NoPlan("planner time limit");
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
        while (!existingMergeLinks.isEmpty() && existingMergeLinks.get(existingMergeLinks.size() - 1).planMark >= mark) {
            ExistingMergeLink link = existingMergeLinks.remove(existingMergeLinks.size() - 1);
            for (Tile t : link.path) {
                mergeTileHeadroom.computeIfPresent(t, (k, v) -> v + link.rate);
            }
        }
        lanes.setExternalMerge(!existingMergeLinks.isEmpty());
        while (plans.size() > mark) {
            BuildPlan p = plans.remove(plans.size() - 1);
            if (coreSinks.remove(p)) addedCollectors.remove(p);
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
                if (n != null && isSink(occupied.get(n), destination)) {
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
                if (isSink(other, sink)) {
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

    private record Step(Tile tile, Step prev, int length, int distance, int turns,
                        int junctions, int crossings, int bridges, int bridgeSpan, int inDir, int cost) {}

    private static int bridgeRange() {
        return Blocks.itemBridge instanceof ItemBridge b && b.linkSameType && b.range <= 4 ? b.range : 0;
    }

    private boolean noIncomingBridge(Tile end) {
        int range = bridgeRange();
        if (range < 2) return false;
        for (int d = 0; d < 4; d++) {
            Tile t = end.nearby(d);
            for (int i = 1; i <= range && t != null; i++, t = t.nearby(d)) {
                if (t.block() == Blocks.itemBridge && t.build instanceof ItemBridgeBuild b && b.link == end.pos()) return false;
                if (t.build instanceof ConstructBuild b && b.current == Blocks.itemBridge) return false;
                BuildPlan p = occupied.get(t);
                if (p != null && p.block == Blocks.itemBridge) return false;
                BuildPlan qp = queued.get(t);
                if (qp != null && qp.block == Blocks.itemBridge) return false;
            }
        }
        return true;
    }

    private boolean clearBridgeSender(Tile sender, int inPort) {
        if (!free(sender) || !Build.validPlace(Blocks.itemBridge, player.team(), sender.x, sender.y, 0)) return false;
        for (int sd = 0; sd < 4; sd++) {
            if (sd == inPort) continue;
            Tile n = sender.nearby(sd);
            if (n == null) continue;
            if (occupied.containsKey(n) || queued.containsKey(n) || n.build instanceof ConstructBuild) return false;
            if (n.build != null && n.team() == player.team()) {
                Block nb = n.block();
                if (nb instanceof Conveyor) {
                    if (n.build.rotation == (sd + 2) % 4) return false;
                } else if (nb instanceof Junction) {
                    Tile opp = n.nearby(sd);
                    if (opp != null && opp.build != null && opp.team() == player.team()) {
                        Block ob = opp.block();
                        if ((ob instanceof Conveyor && opp.build.rotation == (sd + 2) % 4)
                            || ob instanceof Drill || ob instanceof GenericCrafter) {
                            return false;
                        }
                    }
                } else if (nb.hasItems || nb.acceptsItems || nb.outputsItems()) {
                    return false;
                }
            } else if (n.block().hasItems || n.block().acceptsItems || n.block().outputsItems()) {
                return false;
            }
        }
        return noIncomingBridge(sender);
    }

    private boolean clearBridgeReceiver(Tile receiver, int outPort) {
        if (!free(receiver) || !Build.validPlace(Blocks.itemBridge, player.team(), receiver.x, receiver.y, 0)) return false;
        for (int rd = 0; rd < 4; rd++) {
            if (rd == outPort) continue;
            Tile n = receiver.nearby(rd);
            if (n == null) continue;
            if (occupied.containsKey(n) || queued.containsKey(n) || n.build instanceof ConstructBuild) return false;
            if (n.block().hasItems || n.block().acceptsItems || n.block().outputsItems()) return false;
        }
        return noIncomingBridge(receiver);
    }

    private static boolean notInBridgeChain(Step s, Tile a, Tile b) {
        for (Step p = s; p != null; p = p.prev) {
            if (p.tile == a || p.tile == b) return false;
            if (p.bridgeSpan > 0 && p.prev != null) {
                Tile prevR = p.tile.nearby((p.inDir + 2) % 4);
                Tile prevS = p.prev.tile.nearby(p.inDir);
                if (prevR == a || prevR == b || prevS == a || prevS == b) return false;
            }
        }
        return true;
    }

    private boolean isCrossableConveyor(Tile c, int crossDir) {
        if (c == null || queued.containsKey(c) || occupied.containsKey(c)) return false;
        if (c.build == null || c.team() != player.team()) return false;
        if (c.block() != Blocks.conveyor && c.block() != Blocks.titaniumConveyor) return false;
        if (c.build.rotation % 2 == crossDir % 2) return false;
        return Build.validPlace(Blocks.junction, player.team(), c.x, c.y, 0);
    }

    private Map<Tile, ExistingMergeTarget> existingMergeTargets(Item item) {
        if (!enableAutoExtras || !(destination.block instanceof StorageBlock)) return Map.of();
        return mergeTargetCache.computeIfAbsent(item, this::scanExistingItemChains);
    }

    private Map<Tile, ExistingMergeTarget> scanExistingItemChains(Item item) {
        Map<Tile, ExistingMergeTarget> result = new HashMap<>();
        Map<Tile, List<Tile>> downPaths = new HashMap<>();
        Map<Tile, Double> upstreamRate = new HashMap<>();
        Set<Tile> badChains = new HashSet<>();
        Map<Tile, Set<Building>> tileSources = new HashMap<>();
        List<Tile> conveyors = new ArrayList<>();

        for (var b : mindustry.gen.Groups.build) {
            if (b.team != player.team() || !(b.block instanceof Conveyor) || queued.containsKey(b.tile)) continue;
            conveyors.add(b.tile);
        }
        // 第一遍：沿每个传送带向前追踪直穿 Junction，确认是否唯一抵达核心或贴核集流器且无分流/桥。
        for (Tile start : conveyors) {
            List<Tile> path = new ArrayList<>();
            Set<Tile> seen = new HashSet<>();
            Tile cur = start;
            boolean ok = false;
            int steps = 0;
            while (cur != null && steps++ <= MAX_LENGTH) {
                if (!seen.add(cur)) break;
                if (cur.build == null || cur.team() != player.team() || queued.containsKey(cur)) break;
                Block cb = cur.block();
                if (cb instanceof Conveyor) {
                    path.add(cur);
                    int dir = cur.build.rotation;
                    Tile next = cur.nearby(dir);
                    while (next != null && next.build != null && next.team() == player.team() && next.block() instanceof Junction && steps++ <= MAX_LENGTH) {
                        next = next.nearby(dir);
                    }
                    if (next == null) break;
                    BuildPlan occ = occupied.get(next);
                    if (occ != null && isSink(occ, destination)) {
                        ok = true;
                        break;
                    }
                    if (next.build == null || next.team() != player.team()) break;
                    if (next.block() instanceof Router || next.block() instanceof ItemBridge
                        || next.block() instanceof OverflowGate || next.block() instanceof Sorter) {
                        break;
                    }
                    if (!(next.block() instanceof Conveyor)) break;
                    cur = next;
                } else {
                    break;
                }
            }
            if (ok) {
                downPaths.put(start, path);
            } else {
                badChains.add(start);
            }
        }
        // 第二遍：统计每个可达带格直接接收的上游生产者，确认全为单一目标 item 并沿下游累加流量。
        for (var entry : downPaths.entrySet()) {
            Tile t = entry.getKey();
            for (int d = 0; d < 4; d++) {
                if (d == t.build.rotation) continue;
                Tile n = t.nearby(d);
                if (n == null || n.build == null || n.team() != player.team()) continue;
                Tile srcTile = n;
                if (srcTile.block() instanceof Junction) {
                    int backDir = d;
                    int hops = 0;
                    while (srcTile != null && srcTile.build != null && srcTile.team() == player.team()
                        && srcTile.block() instanceof Junction && hops++ < 8) {
                        srcTile = srcTile.nearby(backDir);
                    }
                    if (srcTile == null || srcTile.build == null || srcTile.team() != player.team()) continue;
                }
                Building sb = srcTile.build;
                if (sb instanceof Conveyor.ConveyorBuild) continue;
                if (sb instanceof Drill.DrillBuild db) {
                    if (db.dominantItem != item || db.dominantItems <= 0) {
                        for (Tile dt : entry.getValue()) badChains.add(dt);
                        continue;
                    }
                    tileSources.computeIfAbsent(t, k -> new HashSet<>()).add(db);
                } else if (sb instanceof GenericCrafter.GenericCrafterBuild gb) {
                    GenericCrafter gc = (GenericCrafter) gb.block;
                    if (gc.outputItem == null || gc.outputItem.item != item) {
                        for (Tile dt : entry.getValue()) badChains.add(dt);
                        continue;
                    }
                    tileSources.computeIfAbsent(t, k -> new HashSet<>()).add(gb);
                } else if (sb.block instanceof Router || sb.block instanceof ItemBridge
                    || sb.block instanceof OverflowGate || sb.block instanceof Sorter) {
                    for (Tile dt : entry.getValue()) badChains.add(dt);
                }
            }
        }
        Map<Tile, Set<Building>> downstreamSources = new HashMap<>();
        for (var entry : tileSources.entrySet()) {
            List<Tile> path = downPaths.get(entry.getKey());
            if (path == null) continue;
            for (Tile dt : path) {
                downstreamSources.computeIfAbsent(dt, k -> new HashSet<>()).addAll(entry.getValue());
            }
        }
        for (var entry : downPaths.entrySet()) {
            Tile t = entry.getKey();
            if (badChains.contains(t)) continue;
            Set<Building> srcs = downstreamSources.get(t);
            if (srcs == null || srcs.isEmpty()) continue;
            double rate = 0;
            for (Building sb : srcs) {
                if (sb instanceof Drill.DrillBuild db) {
                    double r = drillRate(db);
                    if (db.liquids != null && db.liquids.currentAmount() > 0.01f && db.block instanceof Drill dd) {
                        r *= dd.liquidBoostIntensity * dd.liquidBoostIntensity;
                    }
                    rate += r;
                } else if (sb instanceof GenericCrafter.GenericCrafterBuild gb) {
                    GenericCrafter gc = (GenericCrafter) gb.block;
                    rate += gc.outputItem.amount / (gc.craftTime / 60.0);
                }
            }
            upstreamRate.put(t, rate);
        }
        for (var entry : downPaths.entrySet()) {
            Tile t = entry.getKey();
            List<Tile> path = entry.getValue();
            if (path.size() >= MAX_LENGTH) continue;
            boolean ok = true;
            double minHeadroom = Double.POSITIVE_INFINITY;
            for (Tile dt : path) {
                if (badChains.contains(dt)) {
                    ok = false;
                    break;
                }
                double speed = ((Conveyor) dt.block()).displayedSpeed * 0.9;
                double used = upstreamRate.getOrDefault(dt, 0.0);
                double hr = speed - used;
                if (hr < minHeadroom) minHeadroom = hr;
                mergeTileHeadroom.merge(dt, hr, Math::min);
            }
            if (!ok || minHeadroom <= 0.2 || !upstreamRate.containsKey(t)) continue;
            result.put(t, new ExistingMergeTarget(t, path.size(), path));
        }
        return result;
    }

    private double currentMergeHeadroom(ExistingMergeTarget mt) {
        double hr = Double.POSITIVE_INFINITY;
        for (Tile dt : mt.downstream) {
            hr = Math.min(hr, mergeTileHeadroom.getOrDefault(dt, 0.0));
        }
        return hr;
    }

    private RouteResult finishRoute(int mark, Step s, int endDir, int endCrossings,
                                    Tile endBridgeSender, Tile endBridgeReceiver,
                                    BuildPlan receiver, BuildPlan sink, Building existingSource, Cargo cargo,
                                    ExistingMergeTarget mergeTarget) {
        List<Drill.DrillBuild> absorbed = List.of();
        int endExtra = endBridgeSender != null ? Math.abs(endBridgeReceiver.x - endBridgeSender.x) + Math.abs(endBridgeReceiver.y - endBridgeSender.y) + 1 : endCrossings;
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
                boolean fits;
                if (mergeTarget != null) {
                    fits = totalRate <= currentMergeHeadroom(mergeTarget) && s.length + mergeTarget.distToSink <= MAX_LENGTH;
                } else {
                    fits = isSink(receiver, sink)
                        ? totalRate <= lanes.budget
                        : lanes.accepts(receiver, new Cargo(cargo.item(), cargo.sink(), totalRate), s.length + endExtra);
                }
                if (!fits) return null;
                absorbed = new ArrayList<>(extra);
            }
        }
        int rollbackMark = plans.size();
        try {
            if (endBridgeSender != null) {
                if (occupied.containsKey(endBridgeReceiver) || occupied.containsKey(endBridgeSender)) {
                    undo(rollbackMark);
                    return null;
                }
                add(new BuildPlan(endBridgeReceiver.x, endBridgeReceiver.y, 0, Blocks.itemBridge));
                add(new BuildPlan(endBridgeSender.x, endBridgeSender.y, 0, Blocks.itemBridge,
                    new Point2(endBridgeReceiver.x - endBridgeSender.x, endBridgeReceiver.y - endBridgeSender.y)));
            } else {
                Tile endJt = s.tile;
                for (int k = 0; k < endCrossings; k++) {
                    endJt = endJt.nearby(endDir);
                    if (occupied.containsKey(endJt)) {
                        undo(rollbackMark);
                        return null;
                    }
                    add(new BuildPlan(endJt.x, endJt.y, 0, Blocks.junction));
                }
            }
            BuildPlan lastBelt = null;
            int rot = endDir;
            for (Step p = s; p != null; p = p.prev) {
                if (occupied.containsKey(p.tile)) {
                    undo(rollbackMark);
                    return null;
                }
                BuildPlan bp = new BuildPlan(p.tile.x, p.tile.y, rot, Blocks.conveyor);
                add(bp);
                if (lastBelt == null) lastBelt = bp;
                if (p.prev != null) {
                    if (p.bridgeSpan > 0) {
                        Tile bRecv = p.tile.nearby((p.inDir + 2) % 4);
                        Tile bSend = p.prev.tile.nearby(p.inDir);
                        if (occupied.containsKey(bRecv) || occupied.containsKey(bSend)) {
                            undo(rollbackMark);
                            return null;
                        }
                        add(new BuildPlan(bRecv.x, bRecv.y, 0, Blocks.itemBridge));
                        add(new BuildPlan(bSend.x, bSend.y, 0, Blocks.itemBridge,
                            new Point2(bRecv.x - bSend.x, bRecv.y - bSend.y)));
                    } else {
                        Tile jt = p.prev.tile;
                        for (int k = 0; k < p.crossings; k++) {
                            jt = jt.nearby(p.inDir);
                            if (occupied.containsKey(jt)) {
                                undo(rollbackMark);
                                return null;
                            }
                            add(new BuildPlan(jt.x, jt.y, 0, Blocks.junction));
                        }
                    }
                    rot = p.inDir;
                }
            }
            if (mergeTarget != null) {
                double usedRate = cargo.rate();
                for (Drill.DrillBuild adjDb : absorbed) usedRate += drillRate(adjDb);
                if (usedRate > currentMergeHeadroom(mergeTarget)) {
                    undo(rollbackMark);
                    return null;
                }
                final double mergedRate = usedRate;
                for (Tile dt : mergeTarget.downstream) {
                    mergeTileHeadroom.computeIfPresent(dt, (k, v) -> v - mergedRate);
                }
                existingMergeLinks.add(new ExistingMergeLink(mark, mergeTarget.downstream, usedRate));
                lanes.setExternalMerge(true);
                return new RouteResult(sink, lastBelt, absorbed);
            }
            BuildPlan normalized = isSink(receiver, sink) ? sink : receiver;
            return new RouteResult(normalized, isSink(receiver, sink) ? lastBelt : receiver, absorbed);
        } catch (NoPlan full) {
            if (mark >= 0) undo(rollbackMark);
            throw full;
        }
    }

    private RouteResult route(BuildPlan source, Building existingSource, Cargo cargo, Seq<Tile> footprint, Run run) {
        BuildPlan sink = cargo.sink();
        var targets = lanes.targets(cargo);
        Map<Tile, ExistingMergeTarget> mergeMap = sink == destination ? existingMergeTargets(cargo.item()) : Map.of();
        List<Tile> mergeAnchors = List.of();
        if (!mergeMap.isEmpty()) {
            List<Tile> sampled = new ArrayList<>();
            int idx = 0;
            for (var mt : mergeMap.values()) {
                if (currentMergeHeadroom(mt) >= cargo.rate() && (idx++ % 4 == 0 || mt.distToSink <= 2)) {
                    sampled.add(mt.tile);
                    if (sampled.size() >= 64) break;
                }
            }
            mergeAnchors = sampled;
        }
        if (--routes < 0) throw new NoPlan("route attempt limit");
        var open = new PriorityQueue<>(Comparator.comparingInt(Step::cost)
            .thenComparingInt(Step::bridges).thenComparingInt(Step::junctions).thenComparingInt(Step::turns)
            .thenComparingInt(Step::distance).thenComparingInt(s -> s.tile.pos()));
        Map<Tile, Integer> bestCost = new HashMap<>();
        if (run != null) {
            offer(run.start, null, sink, targets, mergeAnchors, bestCost, open, 0, 0, -1, 0);
        } else {
            for (Tile t : footprint) {
                for (int d = 0; d < 4; d++) offer(t.nearby(d), null, sink, targets, mergeAnchors, bestCost, open, 0, 0, -1, 0);
            }
        }
        int maxLen = sink == destination ? MAX_LENGTH : 96;
        int visits = 0;
        while (!open.isEmpty() && visits++ < 24000) {
            if (--remaining < 0) throw new NoPlan("route search limit");
            checkTime();
            Step s = open.remove();
            if (s.cost > bestCost.getOrDefault(s.tile, Integer.MAX_VALUE)) continue;
            if (run != null && run.corridor != null && !run.corridor.test(s.tile)) continue;
            int end = -1, mergeEnd = -1;
            ExistingMergeTarget mergeTarget = null;
            int parallelMask = 0;
            boolean safe = true;
            BuildPlan adjacent = null;
            for (int d = 0; d < 4; d++) {
                Tile n = s.tile.nearby(d);
                if (n == null) continue;
                BuildPlan other = occupied.get(n);
                if (isSink(other, sink)) end = d;
                else if (end < 0 && other != null && lanes.accepts(other, cargo, s.length)) end = d;
                else if (source != null && other == source && s.prev == null) continue;
                else if (other != null && other != source && !(other.block instanceof Conveyor) && adjacent == null) {
                    adjacent = other;
                } else if (other != null ? !(other.block instanceof Conveyor) : externalForBelt(n, cargo, existingSource)) {
                    if (other == null && s.prev != null && (s.crossings > 0 || s.bridgeSpan > 0) && d == (s.inDir + 2) % 4) {
                        continue;
                    }
                    boolean matchedMerge = false;
                    if (other == null && !mergeMap.isEmpty()) {
                        ExistingMergeTarget mt = mergeMap.get(n);
                        if (mt != null && n.build != null && n.build.rotation != (d + 2) % 4
                            && s.length + mt.distToSink <= maxLen
                            && currentMergeHeadroom(mt) >= cargo.rate()) {
                            if (mergeEnd < 0) {
                                mergeEnd = d;
                                mergeTarget = mt;
                            }
                            matchedMerge = true;
                        }
                    }
                    if (other == null && isCrossableConveyor(n, d)) {
                        parallelMask |= (1 << d);
                    } else if (!matchedMerge) {
                        safe = false;
                        break;
                    }
                }
            }
            if (!safe) continue;
            if (run != null && s.length < run.length) {
                if ((parallelMask & (1 << run.direction)) == 0 && adjacent == null) {
                    offer(s.tile.nearby(run.direction), s, sink, targets, mergeAnchors, bestCost, open, 0, 0, run.direction, parallelMask != 0 ? 2 : 0);
                }
                continue;
            }
            // 允许从平行旧带夹缝直入收料端或合流点，只要带头不指入平行旧带即可。
            if (end >= 0 && (parallelMask & (1 << end)) == 0) {
                if (adjacent == null || lanes.feeds(adjacent, occupied.get(s.tile.nearby(end)))) {
                    BuildPlan receiver = occupied.get(s.tile.nearby(end));
                    RouteResult finished = finishRoute(plans.size(), s, end, 0, null, null, receiver, sink, existingSource, cargo, null);
                    if (finished != null) return finished;
                }
            }
            if (mergeEnd >= 0 && adjacent == null) {
                RouteResult finished = finishRoute(plans.size(), s, mergeEnd, 0, null, null, sink, sink, existingSource, cargo, mergeTarget);
                if (finished != null) return finished;
            }
            if (parallelMask != 0) {
                for (int crossDir = 0; crossDir < 4; crossDir++) {
                    if ((parallelMask & (1 << crossDir)) == 0) continue;
                    Tile c = s.tile.nearby(crossDir);
                    for (int k = 1; k <= 2 && s.length + k <= maxLen && isCrossableConveyor(c, crossDir); k++) {
                        Tile land = c.nearby(crossDir);
                        if (land == null) break;
                        BuildPlan landOcc = occupied.get(land);
                        if (isSink(landOcc, sink) || (landOcc != null && landOcc.block instanceof Conveyor
                            && landOcc.rotation != (crossDir + 2) % 4 && lanes.accepts(landOcc, cargo, s.length + k))) {
                            if (adjacent == null || lanes.feeds(adjacent, landOcc)) {
                                RouteResult finished = finishRoute(plans.size(), s, crossDir, k, null, null, landOcc, sink, existingSource, cargo, null);
                                if (finished != null) return finished;
                            }
                            break;
                        }
                        if (free(land)) {
                            if (adjacent == null) {
                                offer(land, s, sink, targets, mergeAnchors, bestCost, open, k, 0, crossDir, 0);
                            }
                            break;
                        }
                        c = land;
                    }
                }
            }
            if (adjacent != null) continue;
            int back = s.prev != null && (s.crossings > 0 || s.bridgeSpan > 0) ? (s.inDir + 2) % 4 : -1;
            if (allowBridges && s.bridges < MAX_BRIDGES_PER_ROUTE) {
                int maxRange = bridgeRange();
                for (int d = 0; d < 4; d++) {
                    if (d == back || (parallelMask & (1 << d)) != 0) continue;
                    Tile sender = s.tile.nearby(d);
                    if (sender == null || !free(sender)) continue;
                    // 障碍门控：前方紧邻真有非空障碍时才考虑架桥，避免在空地盲搜。
                    Tile mid1 = sender.nearby(d);
                    if (mid1 == null || free(mid1)) continue;
                    if (!clearBridgeSender(sender, (d + 2) % 4)) continue;
                    Tile recv = sender;
                    for (int span = 1; span <= maxRange; span++) {
                        recv = recv.nearby(d);
                        if (recv == null) break;
                        if (span < 2 || s.length + span + 1 > maxLen) continue;
                        if (!notInBridgeChain(s, sender, recv)) continue;
                        for (int sinkDir = 0; sinkDir < 4; sinkDir++) {
                            Tile st = recv.nearby(sinkDir);
                            if (st == null) continue;
                            BuildPlan so = occupied.get(st);
                            if (isSink(so, sink) && clearBridgeReceiver(recv, sinkDir)) {
                                RouteResult finished = finishRoute(plans.size(), s, d, 0, sender, recv, so, sink, existingSource, cargo, null);
                                if (finished != null) return finished;
                            }
                        }
                        Tile land = recv.nearby(d);
                        if (land != null && free(land) && clearBridgeReceiver(recv, d)) {
                            offer(land, s, sink, targets, mergeAnchors, bestCost, open, 0, span, d, 0);
                        }
                    }
                }
            }
            if (s.length < maxLen) {
                for (int d = 0; d < 4; d++) {
                    if (d == back || (parallelMask & (1 << d)) != 0) continue;
                    offer(s.tile.nearby(d), s, sink, targets, mergeAnchors, bestCost, open, 0, 0, d, parallelMask != 0 ? 2 : 0);
                }
            }
        }
        return null;
    }

    private void offer(Tile t, Step prev, BuildPlan sink, List<BuildPlan> targets, List<Tile> mergeAnchors,
                       Map<Tile, Integer> bestCost, Queue<Step> open, int crossings, int bridgeSpan, int inDir, int hugPenalty) {
        if (!free(t)) return;
        int length = prev == null ? 1 : prev.length + (bridgeSpan > 0 ? bridgeSpan + 2 : crossings + 1);
        int distance = sinkDistance(t, sink);
        if (sink == destination && walkToSink != null) {
            int wd = walkToSink[t.y * world.width() + t.x];
            if (wd >= 0) distance = Math.max(distance, Math.max(0, wd - 2));
        }
        if (sink == destination && !coreSinks.isEmpty()) {
            for (BuildPlan cs : coreSinks) distance = Math.min(distance, sinkDistance(t, cs));
        }
        // 合流点与同矿余量旧带也可作为终点，不能只按到最终建筑的距离剪枝。
        for (BuildPlan b : targets) distance = Math.min(distance, Math.abs(t.x - b.x) + Math.abs(t.y - b.y));
        for (Tile mt : mergeAnchors) distance = Math.min(distance, Math.abs(t.x - mt.x) + Math.abs(t.y - mt.y));
        int maxLen = sink == destination ? MAX_LENGTH : 96;
        if (length + distance - 1 > maxLen || !conveyorValid.computeIfAbsent(
            t, tile -> Build.validPlace(Blocks.conveyor, player.team(), tile.x, tile.y, 0))) return;
        int junctions = prev == null ? 0 : prev.junctions + crossings;
        int bridges = prev == null ? 0 : prev.bridges + (bridgeSpan > 0 ? 1 : 0);
        int cost = length + distance + junctions * JUNCTION_PENALTY + bridges * BRIDGE_PENALTY + hugPenalty;
        if (cost >= bestCost.getOrDefault(t, Integer.MAX_VALUE)) return;
        bestCost.put(t, cost);
        int turns = prev == null ? 0 : prev.turns;
        if (prev != null && prev.prev != null && prev.inDir != inDir) turns++;
        open.add(new Step(t, prev, length, distance, turns, junctions, crossings, bridges, bridgeSpan, inDir, cost));
    }

    private static int sinkDistance(Tile t, BuildPlan sink) {
        int dx = t.x - sink.x - sink.block.sizeOffset, dy = t.y - sink.y - sink.block.sizeOffset;
        int edge = sink.block.size - 1;
        return Math.max(0, Math.max(-dx, dx - edge)) + Math.max(0, Math.max(-dy, dy - edge));
    }
}
