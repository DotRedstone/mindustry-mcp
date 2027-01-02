package mcp.logistics;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.ItemSeq;
import mindustry.type.Liquid;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.liquid.Conduit;
import mindustry.world.blocks.liquid.LiquidBridge;
import mindustry.world.blocks.liquid.LiquidRouter;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.Pump;

import java.util.*;

import static mindustry.Vars.*;

/** [Logistics] 液体管网自动寻路：支持导管交叉器、单对液桥与异种液体隔离。 */
public final class ConduitRouter {
    private static final Set<String> FIELDS = Set.of(
        "from_x", "from_y", "to_x", "to_y", "conduit", "liquid",
        "allow_junctions", "allow_bridges", "dry_run"
    );

    private record LiquidBridgePair(Tile sender, Tile receiver, int dir) {
        boolean reserved(Tile t) {
            return Math.abs(t.x - sender.x) + Math.abs(t.y - sender.y) <= 1
                || Math.abs(t.x - receiver.x) + Math.abs(t.y - receiver.y) <= 1;
        }

        boolean clearOfRoute(Set<Tile> used) {
            for (int d = 0; d < 4; d++) {
                if (d != (dir + 2) % 4 && used.contains(sender.nearby(d))) return false;
                if (d != dir && used.contains(receiver.nearby(d))) return false;
            }
            return true;
        }

        void appendReversed(List<BuildPlan> plans) {
            plans.add(new BuildPlan(receiver.x, receiver.y, 0, Blocks.bridgeConduit));
            plans.add(new BuildPlan(sender.x, sender.y, 0, Blocks.bridgeConduit,
                new Point2(receiver.x - sender.x, receiver.y - sender.y)));
        }
    }

    private record Step(Tile tile, int cost, int dir, Step prev, boolean crossed, LiquidBridgePair bridge) {}

    private final Tile start, target;
    private final Block conduit;
    private final Liquid expected;
    private final boolean allowJunctions, allowBridges;
    private final Map<Tile, BuildPlan> pending;
    private final int bridgeRange;

    private ConduitRouter(
        Tile start, Tile target, Block conduit, Liquid expected,
        boolean allowJunctions, boolean allowBridges
    ) {
        this.start = start;
        this.target = target;
        this.conduit = conduit;
        this.expected = expected;
        this.allowJunctions = allowJunctions;
        this.allowBridges = allowBridges;
        this.pending = Plans.reservations(player.unit());
        this.bridgeRange = allowBridges && !state.rules.isBanned(Blocks.bridgeConduit)
            && Blocks.bridgeConduit instanceof ItemBridge b && b.linkSameType && b.range <= 4 ? b.range : 0;
    }

    public static String route(JsonValue args) {
        try {
            Args.checkFields(args, FIELDS);
            if (!GameGuards.activeTeam()) return error("requires an active team");
            int fromX = Args.reqInt(args, "from_x");
            int fromY = Args.reqInt(args, "from_y");
            int toX = Args.reqInt(args, "to_x");
            int toY = Args.reqInt(args, "to_y");
            String conduitName = Args.optString(args, "conduit", "conduit").trim().toLowerCase(Locale.ROOT);
            Block conduit = switch (conduitName) {
                case "conduit" -> Blocks.conduit;
                case "pulse-conduit" -> Blocks.pulseConduit;
                default -> throw new IllegalArgumentException("conduit must be conduit or pulse-conduit");
            };
            if (state.rules.isBanned(conduit)) return error("banned block: " + conduit.name);

            Liquid liquid = null;
            if (args.has("liquid")) {
                String liqName = Args.reqString(args, "liquid").trim();
                liquid = content.liquids().find(l -> l.name.equalsIgnoreCase(liqName));
                if (liquid == null) return error("unknown liquid: " + liqName);
            }
            boolean allowJunctions = Args.optBool(args, "allow_junctions", true);
            boolean allowBridges = Args.optBool(args, "allow_bridges", false);
            boolean dryRun = Args.optBool(args, "dry_run", true);

            Tile start = world.tile(fromX, fromY);
            Tile target = world.tile(toX, toY);
            if (start == null || target == null) return error("coordinates out of bounds");
            if (start == target) return error("start and target must differ");
            if (start.build != null && target.build != null && start.build == target.build) {
                return error("start and target belong to the same building");
            }
            if (!dryRun && state.gameOver) return error("match is already over");
            if (!dryRun && !GameGuards.activeBuilder()) return error("no active builder");

            Liquid resolved = liquid != null ? liquid : inferLiquid(start);
            return new ConduitRouter(start, target, conduit, resolved, allowJunctions, allowBridges).plan(dryRun);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    private static Liquid inferLiquid(Tile start) {
        if (start.build != null) {
            if (start.build.team != player.team()) throw new IllegalArgumentException("start is not allied");
            return liquidFromBuilding(start.build);
        }
        Set<Liquid> found = new LinkedHashSet<>();
        for (int d = 0; d < 4; d++) {
            Tile adj = start.nearby(d);
            if (adj == null || adj.build == null || adj.team() != player.team()) continue;
            if (!producesLiquid(adj.block())) continue;
            Liquid liq = liquidFromBuilding(adj.build);
            if (liq != null) found.add(liq);
        }
        if (found.size() > 1) {
            throw new IllegalArgumentException("multiple adjacent liquids found; specify liquid explicitly");
        }
        return found.isEmpty() ? null : found.iterator().next();
    }

    private static Liquid liquidFromBuilding(Building b) {
        if (b == null) return null;
        if (b.liquids != null && b.liquids.currentAmount() > 0.01f) return b.liquids.current();
        if (b.block instanceof Pump) {
            Set<Liquid> drops = new LinkedHashSet<>();
            b.tile.getLinkedTilesAs(b.block, t -> {
                if (t.floor().liquidDrop != null) drops.add(t.floor().liquidDrop);
            });
            return drops.size() == 1 ? drops.iterator().next() : null;
        }
        if (b.block instanceof GenericCrafter gc) {
            if (gc.outputLiquid != null) return gc.outputLiquid.liquid;
            if (gc.outputLiquids != null && gc.outputLiquids.length == 1) return gc.outputLiquids[0].liquid;
        }
        return null;
    }

    private static boolean producesLiquid(Block block) {
        if (block instanceof Pump || block instanceof LiquidRouter || block instanceof LiquidBridge) return true;
        if (block instanceof GenericCrafter gc) {
            return gc.outputLiquid != null || (gc.outputLiquids != null && gc.outputLiquids.length > 0);
        }
        return false;
    }

    private static boolean crafterOutputsLiquid(GenericCrafter gc, Liquid liq) {
        if (gc.outputLiquid != null && gc.outputLiquid.liquid == liq) return true;
        if (gc.outputLiquids != null) {
            for (var s : gc.outputLiquids) {
                if (s != null && s.liquid == liq) return true;
            }
        }
        return false;
    }

    private String plan(boolean dryRun) {
        if (pending.containsKey(start) || pending.containsKey(target)) {
            return error("endpoint reserved by queued plan");
        }
        if (target.build != null) {
            if (target.team() != player.team()) return error("target is not allied");
            if (!target.block().hasLiquids) return error("target has no liquid interface");
            if (expected != null && target.build.liquids != null
                && target.build.liquids.currentAmount() > 0.01f
                && target.build.liquids.current() != expected) {
                return error("liquid mismatch with target");
            }
            if (expected != null && target.block() instanceof GenericCrafter gc
                && !gc.consumesLiquid(expected) && !crafterOutputsLiquid(gc, expected)) {
                return error("liquid mismatch with target");
            }
        }
        // 检查目标导管链是否已回指起点。
        Set<Tile> downstream = new HashSet<>();
        for (Tile t = target; t != null && t.build != null && t.block() instanceof Conduit; ) {
            if (!downstream.add(t)) return error("target line already loops");
            t = t.nearby(t.build.rotation);
            if (t == start || (start.build != null && t != null && t.build == start.build)) {
                return error("target feeds back into start");
            }
        }
        if (start.build != null) {
            if (start.team() != player.team()) return error("start is not allied");
            if (start.block() instanceof Conduit) {
                if (expected != null && start.build.liquids != null
                    && start.build.liquids.currentAmount() > 0.01f
                    && start.build.liquids.current() != expected) {
                    return error("liquid mismatch with start conduit");
                }
            } else if (!start.block().hasLiquids) {
                return error("start has no liquid interface");
            }
        } else if (!Build.validPlace(conduit, player.team(), start.x, start.y, 0) || !liquidSafe(start, -1)) {
            return error("start cannot accept a conduit or risks mixing liquids");
        }

        Step goal = search();
        if (goal == null) return error("no isolated liquid route found");

        List<BuildPlan> plans = new ArrayList<>();
        if (target.build == null) plans.add(new BuildPlan(target.x, target.y, goal.dir, conduit));
        for (Step s = goal; s.prev != null; s = s.prev) {
            Tile from = s.prev.tile;
            if (s.bridge != s.prev.bridge) {
                s.bridge.appendReversed(plans);
            } else {
                for (Tile t = s.tile.nearby((s.dir + 2) % 4); t != from; t = t.nearby((s.dir + 2) % 4)) {
                    plans.add(new BuildPlan(t.x, t.y, 0, Blocks.liquidJunction));
                }
            }
            if (from.build == null) plans.add(new BuildPlan(from.x, from.y, s.dir, conduit));
        }
        Collections.reverse(plans);

        Set<Tile> used = new HashSet<>();
        int junctions = 0;
        for (BuildPlan p : plans) {
            if (!used.add(p.tile()) || !Build.validPlace(p.block, player.team(), p.x, p.y, p.rotation)) {
                return error("route failed final placement check");
            }
            if (p.block == Blocks.liquidJunction) junctions++;
        }
        if (target.build == null && used.contains(target.nearby(goal.dir))) {
            return error("output loops back into route");
        }
        var conflicts = PlanSafety.check(plans, false);
        if (!conflicts.isEmpty()) return error(conflicts.get(0));
        if (goal.bridge != null) {
            if (target.block() instanceof ItemBridge) return error("cannot extend an existing bridge");
            if (!goal.bridge.clearOfRoute(used)) return error("bridge touches another route segment");
        }

        Map<String, Integer> missing = missingCost(plans);
        if (!dryRun) {
            if (!missing.isEmpty()) {
                return Plans.toJson(baseResult(true, 0, junctions, goal.bridge != null, plans)
                    .put("ok", false)
                    .put("error", "insufficient core resources")
                    .put("missing_cost", toJvalMap(missing)));
            }
            // 先放交叉器，再放液桥接收端，最后其余导管和液桥发送端。
            for (BuildPlan p : plans) {
                if (p.block == Blocks.liquidJunction) player.unit().addBuild(p);
            }
            for (BuildPlan p : plans) {
                if (p.block == Blocks.bridgeConduit && p.config == null) player.unit().addBuild(p);
            }
            for (int i = plans.size() - 1; i >= 0; i--) {
                BuildPlan p = plans.get(i);
                if (p.block != Blocks.liquidJunction && !(p.block == Blocks.bridgeConduit && p.config == null)) {
                    player.unit().addBuild(p);
                }
            }
        }
        Jval out = baseResult(dryRun, dryRun ? 0 : plans.size(), junctions, goal.bridge != null, plans);
        if (!missing.isEmpty()) out.put("missing_cost", toJvalMap(missing));
        return Plans.toJson(out);
    }

    private Jval baseResult(boolean dryRun, int queued, int junctions, boolean bridged, List<BuildPlan> plans) {
        Jval planArr = Jval.newArray();
        for (BuildPlan p : plans) planArr.add(Plans.toJval(p));
        Jval out = Jval.newObject()
            .put("ok", true)
            .put("dry_run", dryRun)
            .put("queued", queued)
            .put("conduit", conduit.name);
        Plans.putNullable(out, "liquid", expected == null ? null : expected.name);
        out.put("length", plans.size())
            .put("junctions", junctions)
            .put("bridges", bridged ? 1 : 0)
            .put("start", Jval.newArray().add(start.x).add(start.y))
            .put("end", Jval.newArray().add(target.x).add(target.y))
            .put("plans", planArr);
        return out;
    }

    private Step search() {
        int[] best = new int[world.width() * world.height()];
        Arrays.fill(best, Integer.MAX_VALUE);
        int[] bridged = bridgeRange >= 2 ? best.clone() : null;
        var queue = new PriorityQueue<>(Comparator.comparingInt(Step::cost).thenComparingInt(s -> s.tile.pos()));

        if (start.build != null && !(start.block() instanceof Conduit)) {
            List<Tile> seeds = new ArrayList<>();
            start.build.tile.getLinkedTilesAs(start.block(), seeds::add);
            for (Tile seed : seeds) {
                best[seed.array()] = 0;
                queue.add(new Step(seed, 0, -1, null, false, null));
            }
        } else {
            best[start.array()] = 0;
            queue.add(new Step(start, 0, -1, null, false, null));
        }

        int visited = 0;
        while (!queue.isEmpty() && visited < 80000) {
            Step cur = queue.remove();
            int[] costs = cur.bridge == null ? best : bridged;
            if (cur.cost != costs[cur.tile.array()]) continue;
            if (destination(cur.tile)) return cur;
            visited++;

            for (int dir = 0; dir < 4; dir++) {
                if (isStartTile(cur.tile) && start.block() instanceof Conduit && dir != start.build.rotation) continue;
                int turn = cur.dir != -1 && dir != cur.dir ? 1 : 0;
                if (bridged != null && cur.bridge == null && !cur.crossed) {
                    offerBridges(cur, dir, turn, bridged, queue);
                }
                Tile next = cur.tile.nearby(dir);
                int crossings = 0;
                while (next != null && next.build != null && !destination(next)
                    && allowJunctions && cur.bridge == null && crossings < 2
                    && cur.tile.build == null && straightCrossing(next, dir)) {
                    next = next.nearby(dir);
                    crossings++;
                }
                if (next == null || pending.containsKey(next)) continue;
                int cost = cur.cost + 1 + 25 * crossings + turn;
                if (cost >= costs[next.array()]) continue;
                if (cur.bridge != null && (isStartTile(next) || cur.bridge.reserved(next))) continue;
                if (next.build != null) {
                    if (!destination(next)) continue;
                    if (next.block() instanceof Conduit && next.build.rotation == (dir + 2) % 4) continue;
                    if (next.block() == Blocks.liquidJunction) {
                        Tile out = next.nearby(dir);
                        if (out == null || out.build == null || out.team() != player.team()
                            || pending.containsKey(out) || !out.block().hasLiquids) continue;
                    }
                } else if (!freeConduit(next, dir)) continue;
                costs[next.array()] = cost;
                queue.add(new Step(next, cost, dir, cur, cur.crossed || crossings > 0, cur.bridge));
            }
        }
        return null;
    }

    private boolean isStartTile(Tile t) {
        return t == start || (start.build != null && t.build == start.build);
    }

    private boolean destination(Tile t) {
        return t == target || (target.build != null && t.build == target.build);
    }

    private boolean freeConduit(Tile next, int dir) {
        if (!Build.validPlace(conduit, player.team(), next.x, next.y, dir) || !liquidSafe(next, dir)) return false;
        if (next != target) return true;
        Tile out = next.nearby(dir);
        return out == null || (out.build == null && !pending.containsKey(out)) || destination(out);
    }

    private boolean straightCrossing(Tile t, int dir) {
        if (!(t.block() instanceof Conduit) || pending.containsKey(t) || t.team() != player.team()) return false;
        if (state.rules.isBanned(Blocks.liquidJunction)) return false;
        int flow = t.build.rotation;
        if (flow % 2 == dir % 2) return false;
        for (int d : new int[]{flow, (flow + 2) % 4}) {
            Tile side = t.nearby(d);
            if (side == null || pending.containsKey(side) || !(side.block() instanceof Conduit)
                || side.team() != player.team() || side.build.rotation != flow) return false;
        }
        return Build.validPlace(Blocks.liquidJunction, player.team(), t.x, t.y, 0);
    }

    private boolean liquidSafe(Tile tile, int outDir) {
        Building source = null;
        for (int d = 0; d < 4; d++) {
            Tile adj = tile.nearby(d);
            if (adj == null) continue;
            int inward = (d + 2) % 4;
            BuildPlan plan = pending.get(adj);
            if (plan != null && !plan.breaking) {
                if (plan.block instanceof Conduit && plan.rotation == inward) return false;
                if (producesLiquid(plan.block)) return false;
            }
            Building b = adj.build;
            if (b == null || b.team != player.team()) continue;
            if (isStartTile(adj)) {
                if (tile != start && !(start.build != null && start.build.tile == b.tile && outDir >= 0)) {
                    // 从多格液体建筑起步时，允许贴着起点建筑离开，但禁止回指。
                    if (outDir == d) return false;
                }
                if (source != null && source != b) return false;
                source = b;
                continue;
            }
            if (destination(adj)) {
                if (b.block instanceof Conduit && b.rotation == inward) return false;
                continue;
            }
            if (b.block instanceof Conduit && b.rotation == inward) return false;
            if (b.block.hasLiquids) {
                if (expected != null && b.liquids != null && b.liquids.currentAmount() > 0.01f
                    && b.liquids.current() != expected) return false;
                if (producesLiquid(b.block)) return false;
            }
        }
        return true;
    }

    private void offerBridges(Step cur, int dir, int turn, int[] costs, Queue<Step> queue) {
        Tile sender = cur.tile.nearby(dir);
        if (sender == null || isStartTile(sender) || destination(sender)
            || sender.block() != Blocks.air || pending.containsKey(sender)) return;
        Tile receiver = sender.nearby(dir);
        boolean blocked = false;
        for (int distance = 2; distance <= bridgeRange && receiver != null; distance++) {
            blocked |= receiver.block() != Blocks.air || pending.containsKey(receiver)
                || receiver.floor().isDeep() || !receiver.floor().placeableOn;
            receiver = receiver.nearby(dir);
            if (!blocked || receiver == null || isStartTile(receiver) || destination(receiver)
                || receiver.block() != Blocks.air) continue;
            Tile out = receiver.nearby(dir);
            if (out == null || isStartTile(out) || out.block() != Blocks.air || pending.containsKey(out)) continue;
            int cost = cur.cost + turn + distance + 2 + 12;
            if (cost >= costs[out.array()] || !freeConduit(out, dir)) continue;
            if (!canPlaceBridge(sender, receiver, dir)) continue;
            costs[out.array()] = cost;
            queue.add(new Step(out, cost, dir, cur, false, new LiquidBridgePair(sender, receiver, dir)));
        }
    }

    private boolean canPlaceBridge(Tile sender, Tile receiver, int dir) {
        return bridgeRange >= 2
            && ((ItemBridge) Blocks.bridgeConduit).positionsValid(sender.x, sender.y, receiver.x, receiver.y)
            && clearBridgeEnd(sender, (dir + 2) % 4)
            && clearBridgeEnd(receiver, dir);
    }

    private boolean clearBridgeEnd(Tile end, int port) {
        if (end.block() != Blocks.air || pending.containsKey(end)
            || !Build.validPlace(Blocks.bridgeConduit, player.team(), end.x, end.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile t = end.nearby(d);
            if (d != port && t != null && (pending.containsKey(t) || t.build instanceof ConstructBuild
                || t.block().hasLiquids)) return false;
            for (int i = 1; i <= bridgeRange && t != null; i++, t = t.nearby(d)) {
                if (t.block() == Blocks.bridgeConduit && t.build instanceof ItemBridgeBuild b
                    && b.link == end.pos()) return false;
                if (t.build instanceof ConstructBuild b && b.current == Blocks.bridgeConduit) return false;
                BuildPlan p = pending.get(t);
                if (p != null && p.block == Blocks.bridgeConduit) return false;
            }
        }
        return true;
    }

    private static Map<String, Integer> missingCost(List<BuildPlan> plans) {
        Map<String, Integer> missing = new LinkedHashMap<>();
        var core = player.bestCore();
        if (core == null || state.rules.infiniteResources) return missing;
        var cost = new ItemSeq();
        for (BuildPlan plan : plans) {
            for (var req : plan.block.requirements) {
                cost.add(req.item, Math.round(req.amount * state.rules.buildCostMultiplier));
            }
        }
        for (var req : cost) {
            int have = core.items.get(req.item);
            if (have < req.amount) missing.put(req.item.name, req.amount - have);
        }
        return missing;
    }

    private static Jval toJvalMap(Map<String, Integer> map) {
        Jval obj = Jval.newObject();
        map.forEach(obj::put);
        return obj;
    }

    private static String error(String message) {
        return Plans.toJson(Plans.putNullable(
            Jval.newObject().put("ok", false).put("dry_run", true).put("queued", 0), "error", message));
    }
}
