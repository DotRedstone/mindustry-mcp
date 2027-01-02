package mcp.logistics;

import mcp.core.Args;
import mcp.core.Plans;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.production.GenericCrafter;

import java.util.*;

import static mindustry.Vars.*;

/** 仅在游戏主线程内使用。起点可取料，终点可投料，途中不允许接收其他线路的物品。 */
public final class ConveyorRouter {
    private record Step(Tile tile, int cost, int dir, Step prev, boolean crossed, BridgeRoute bridge) {}

    private final Tile start, target;
    private final boolean allowJunctions, allowBridges;
    private final Map<Tile, BuildPlan> pending;

    private ConveyorRouter(Tile start, Tile target, boolean allowJunctions, boolean allowBridges, Unit unit) {
        this.start = start;
        this.target = target;
        this.allowJunctions = allowJunctions;
        this.allowBridges = allowBridges;
        pending = Plans.reservations(unit);
    }

    public static String route(JsonValue args) {
        int fromX, fromY, toX, toY;
        boolean allowJunctions, allowBridges, dryRun;
        try {
            Args.requireObject(args);
            fromX = Args.reqInt(args, "from_x");
            fromY = Args.reqInt(args, "from_y");
            toX = Args.reqInt(args, "to_x");
            toY = Args.reqInt(args, "to_y");
            allowJunctions = Args.optBool(args, "allow_junctions", true);
            allowBridges = Args.optBool(args, "allow_bridges", false);
            dryRun = Args.optBool(args, "dry_run", false);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
        if (!state.isGame() || player.dead() || !player.unit().canBuild()) return error("no active builder");
        Tile start = world.tile(fromX, fromY);
        Tile target = world.tile(toX, toY);
        if (start == null || target == null) return error("coordinates out of bounds");
        if (start == target) return error("start and target must differ");
        var router = new ConveyorRouter(start, target, allowJunctions, allowBridges, player.unit());
        return router.plan(dryRun);
    }

    private String plan(boolean dryRun) {
        if (pending.containsKey(start) || pending.containsKey(target)) return error("endpoint reserved by queued plan");
        if (target.build != null && target.team() != player.team()) return error("target is not allied");
        if (target.build != null && !target.block().hasItems && !target.block().acceptsItems) {
            return error("target has no item interface");
        }
        // 目标带可能沿已有线路把物料送回起点。
        Set<Tile> downstream = new HashSet<>();
        for (Tile t = target; t != null && t.build != null && t.block() instanceof Conveyor; ) {
            if (!downstream.add(t)) return error("target line already loops");
            t = t.nearby(t.build.rotation);
            if (t == start) return error("target feeds back into start");
        }
        if (start.build != null) {
            if (!(start.block() instanceof Conveyor) || start.team() != player.team()) return error("start is not an allied belt");
        } else if (!Build.validPlace(Blocks.conveyor, player.team(), start.x, start.y, 0) || !isolated(start)) {
            return error("start cannot accept a belt or has multiple inputs");
        }

        Step goal = search();
        if (goal == null) return error("no isolated route found");
        List<BuildPlan> plans = new ArrayList<>();
        // 逆向还原，跨越的格子必须保持直行。已有起点只沿原方向延伸。
        if (target.build == null) plans.add(new BuildPlan(target.x, target.y, goal.dir, Blocks.conveyor));
        for (Step s = goal; s.prev != null; s = s.prev) {
            Tile from = s.prev.tile;
            if (s.bridge != s.prev.bridge) {
                s.bridge.appendReversed(plans);
            } else {
                for (Tile t = s.tile.nearby((s.dir + 2) % 4); t != from; t = t.nearby((s.dir + 2) % 4)) {
                    plans.add(new BuildPlan(t.x, t.y, 0, Blocks.junction));
                }
            }
            if (from.build == null) plans.add(new BuildPlan(from.x, from.y, s.dir, Blocks.conveyor));
        }
        Collections.reverse(plans);
        Set<Tile> used = new HashSet<>();
        int junctions = 0;
        for (BuildPlan p : plans) {
            if (!used.add(p.tile()) || !Build.validPlace(p.block, player.team(), p.x, p.y, p.rotation)) {
                return error("route failed final placement check");
            }
            if (p.block == Blocks.junction) junctions++;
        }
        if (target.build == null && used.contains(target.nearby(goal.dir))) return error("output loops back into route");

        var conflicts = PlanSafety.check(plans, false);
        if (!conflicts.isEmpty()) return error(conflicts.get(0));
        if (goal.bridge != null) {
            if (target.block() instanceof ItemBridge) return error("cannot extend an existing bridge");
            if (!goal.bridge.clearOfRoute(used)) return error("bridge touches another route segment");
            if (!BridgeRoute.affordable(plans)) return error("insufficient core resources");
        }

        if (!dryRun) {
            // 先替换交叉点，再从末端向取料口铺带，减少施工期间混料。
            for (BuildPlan p : plans) if (p.block == Blocks.junction) player.unit().addBuild(p);
            for (int i = plans.size() - 1; i >= 0; i--) {
                BuildPlan p = plans.get(i);
                if (p.block != Blocks.junction) player.unit().addBuild(p);
            }
        }
        StringJoiner preview = new StringJoiner(",", "[", "]");
        for (BuildPlan p : plans) {
            preview.add("{\"x\":" + p.x + ",\"y\":" + p.y + ",\"block\":\"" + p.block.name
                + "\",\"rotation\":" + p.rotation + BridgeRoute.configJson(p) + "}");
        }
        return "{\"ok\":true,\"dry_run\":" + dryRun + ",\"queued\":" + (dryRun ? 0 : plans.size())
            + ",\"length\":" + plans.size() + ",\"junctions\":" + junctions
            + (allowBridges ? ",\"bridges\":" + (goal.bridge == null ? 0 : 1) : "")
            + ",\"start\":[" + start.x + "," + start.y + "],\"end\":[" + target.x + "," + target.y + "],\"plans\":" + preview + "}";
    }

    private Step search() {
        int[] best = new int[world.width() * world.height()];
        Arrays.fill(best, Integer.MAX_VALUE);
        // 两层共用访问上限，过桥后不能再次架桥或替换既有线路。
        int[] bridged = allowBridges ? best.clone() : null;
        var queue = new PriorityQueue<>(Comparator.comparingInt(Step::cost).thenComparingInt(s -> s.tile.pos()));
        queue.add(new Step(start, 0, -1, null, false, null));
        best[start.array()] = 0;
        int visited = 0;
        while (!queue.isEmpty() && visited < 80000) {
            Step cur = queue.remove();
            int[] costs = cur.bridge == null ? best : bridged;
            if (cur.cost != costs[cur.tile.array()]) continue;
            if (destination(cur.tile)) return cur;
            visited++;
            // 贴近收料厂的空格只能作为最后一格，横向经过会接走该厂的成品。
            boolean intake = cur.tile.build == null && besideFactory(cur.tile);
            for (int dir = 0; dir < 4; dir++) {
                if (intake && (cur.tile.nearby(dir) == null || !destination(cur.tile.nearby(dir)))) continue;
                if (cur.tile == start && start.build != null && dir != start.build.rotation) continue;
                int turn = cur.dir != -1 && dir != cur.dir ? 1 : 0;
                if (!intake && allowBridges && cur.bridge == null && !cur.crossed) {
                    offerBridges(cur, dir, turn, bridged, queue);
                }
                Tile next = cur.tile.nearby(dir);
                int crossings = 0;
                while (next != null && next.build != null && !destination(next)
                    && allowJunctions && cur.bridge == null && crossings < 2 && cur.tile.build == null && straightCrossing(next, dir)) {
                    next = next.nearby(dir);
                    crossings++;
                }
                if (next == null || pending.containsKey(next)) continue;
                int cost = cur.cost + 1 + 25 * crossings + turn;
                if (cost >= costs[next.array()]) continue;
                if (cur.bridge != null && (next == start || cur.bridge.reserved(next))) continue;
                if (next.build != null) {
                    if (!destination(next)) continue;
                    if (next.block() == Blocks.junction) {
                        Tile out = next.nearby(dir);
                        if (out == null || out.build == null || out.team() != player.team()
                            || pending.containsKey(out) || !out.block().hasItems) continue;
                    }
                    if (next.block() instanceof Conveyor && next.build.rotation == (dir + 2) % 4) continue;
                } else if (!freeBelt(next, dir)) continue;
                costs[next.array()] = cost;
                queue.add(new Step(next, cost, dir, cur, cur.crossed || crossings > 0, cur.bridge));
            }
        }
        return null;
    }

    private boolean besideFactory(Tile t) {
        if (!(target.block() instanceof GenericCrafter factory) || factory.outputItems == null) return false;
        for (int d = 0; d < 4; d++) {
            Tile n = t.nearby(d);
            if (n != null && destination(n)) return true;
        }
        return false;
    }

    private boolean freeBelt(Tile next, int dir) {
        if (!Build.validPlace(Blocks.conveyor, player.team(), next.x, next.y, dir) || !isolated(next)) return false;
        // 空终点不自动接入旁边的核心或其他线路。
        if (next != target) return true;
        Tile out = next.nearby(dir);
        return out == null || (out.build == null && !pending.containsKey(out));
    }

    private void offerBridges(Step cur, int dir, int turn, int[] costs, Queue<Step> queue) {
        Tile sender = cur.tile.nearby(dir);
        if (sender == null || sender == start || sender == target
            || sender.block() != Blocks.air || pending.containsKey(sender)) return;
        Tile receiver = sender.nearby(dir);
        boolean blocked = false;
        for (int distance = 2; distance <= BridgeRoute.range() && receiver != null; distance++) {
            blocked |= receiver.block() != Blocks.air || pending.containsKey(receiver)
                || receiver.floor().isDeep() || !receiver.floor().placeableOn;
            receiver = receiver.nearby(dir);
            if (!blocked || receiver == null || receiver == start || receiver == target || receiver.block() != Blocks.air) continue;
            Tile out = receiver.nearby(dir);
            if (out == null || out == start || out.block() != Blocks.air || pending.containsKey(out)) continue;
            // 按实际跨度计步并加固定代价，短绕行优先于架桥。
            int cost = cur.cost + turn + distance + 2 + 12;
            if (cost >= costs[out.array()] || !freeBelt(out, dir)) continue;
            var bridge = new BridgeRoute(sender, receiver, dir);
            if (!bridge.canPlace(pending)) continue;
            costs[out.array()] = cost;
            queue.add(new Step(out, cost, dir, cur, false, bridge));
        }
    }

    private boolean destination(Tile t) {
        // 多格建筑可从任一边缘送入。
        return t == target || (target.build != null && t.build == target.build);
    }

    private boolean straightCrossing(Tile t, int dir) {
        if (!(t.block() instanceof Conveyor) || pending.containsKey(t) || t.team() != player.team()) return false;
        int flow = t.build.rotation;
        if (flow % 2 == dir % 2) return false;
        // 转角、汇入口和端点不能直接替换成交叉器。
        for (int d : new int[]{flow, (flow + 2) % 4}) {
            Tile side = t.nearby(d);
            if (side == null || pending.containsKey(side) || !(side.block() instanceof Conveyor)
                || side.team() != player.team() || side.build.rotation != flow) return false;
        }
        return Build.validPlace(Blocks.junction, player.team(), t.x, t.y, 0);
    }

    private boolean isolated(Tile tile) {
        Building source = null;
        for (int dir = 0; dir < 4; dir++) {
            Tile adj = tile.nearby(dir);
            if (adj == null) continue;
            BuildPlan plan = pending.get(adj);
            int inward = (dir + 2) % 4;
            if (plan != null && !plan.breaking && feeds(plan.block, plan.rotation, inward)) return false;
            Building b = adj.build;
            if (b == null || b == start.build || b.team != player.team() || !feeds(b.block, b.rotation, inward)) continue;
            if (b == target.build) {
                if (b.block instanceof Conveyor) return false;
                continue;
            }
            if (tile != start || (source != null && source != b)) return false;
            source = b;
        }
        return true;
    }

    private static boolean feeds(Block block, int rotation, int inward) {
        return block instanceof Conveyor ? rotation == inward : block.outputsItems();
    }

    private static String error(String message) {
        return "{\"ok\":false,\"queued\":0,\"error\":\"" + message + "\"}";
    }
}
