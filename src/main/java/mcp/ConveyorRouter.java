package mcp;

import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor;

import java.util.*;

import static mindustry.Vars.*;

/** 仅在游戏主线程内使用。起点可取料，终点可投料，途中不允许接收其他线路的物品。 */
final class ConveyorRouter {
    private record Step(Tile tile, int cost, int dir, Step prev) {}

    private final Tile start, target;
    private final boolean allowJunctions;
    private final Map<Tile, BuildPlan> pending;

    private ConveyorRouter(Tile start, Tile target, boolean allowJunctions, Unit unit) {
        this.start = start;
        this.target = target;
        this.allowJunctions = allowJunctions;
        pending = BuildSafety.reservations(unit);
    }

    static String route(JsonValue args) {
        if (args == null || !args.has("from_x") || !args.has("from_y") || !args.has("to_x") || !args.has("to_y")) {
            return error("from_x, from_y, to_x and to_y are required");
        }
        if (!state.isGame() || player.dead() || !player.unit().canBuild()) return error("no active builder");
        Tile start = world.tile(args.getInt("from_x"), args.getInt("from_y"));
        Tile target = world.tile(args.getInt("to_x"), args.getInt("to_y"));
        if (start == null || target == null) return error("coordinates out of bounds");
        if (start == target) return error("start and target must differ");
        var router = new ConveyorRouter(start, target, args.getBoolean("allow_junctions", true), player.unit());
        return router.plan(args.getBoolean("dry_run", false));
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
            for (Tile t = s.tile.nearby((s.dir + 2) % 4); t != from; t = t.nearby((s.dir + 2) % 4)) {
                plans.add(new BuildPlan(t.x, t.y, 0, Blocks.junction));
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

        var conflicts = BuildSafety.check(plans, false);
        if (!conflicts.isEmpty()) return error(conflicts.get(0));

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
            preview.add("{\"x\":" + p.x + ",\"y\":" + p.y + ",\"block\":\"" + p.block.name + "\",\"rotation\":" + p.rotation + "}");
        }
        return "{\"ok\":true,\"dry_run\":" + dryRun + ",\"queued\":" + (dryRun ? 0 : plans.size())
            + ",\"length\":" + plans.size() + ",\"junctions\":" + junctions
            + ",\"start\":[" + start.x + "," + start.y + "],\"end\":[" + target.x + "," + target.y + "],\"plans\":" + preview + "}";
    }

    private Step search() {
        int[] best = new int[world.width() * world.height()];
        Arrays.fill(best, Integer.MAX_VALUE);
        var queue = new PriorityQueue<>(Comparator.comparingInt(Step::cost).thenComparingInt(s -> s.tile.pos()));
        queue.add(new Step(start, 0, -1, null));
        best[start.array()] = 0;
        int visited = 0;
        while (!queue.isEmpty() && visited < 80000) {
            Step cur = queue.remove();
            if (cur.cost != best[cur.tile.array()]) continue;
            if (destination(cur.tile)) return cur;
            visited++;
            for (int dir = 0; dir < 4; dir++) {
                if (cur.tile == start && start.build != null && dir != start.build.rotation) continue;
                Tile next = cur.tile.nearby(dir);
                int crossings = 0;
                while (next != null && next.build != null && !destination(next)
                    && allowJunctions && crossings < 2 && cur.tile.build == null && straightCrossing(next, dir)) {
                    next = next.nearby(dir);
                    crossings++;
                }
                if (next == null || pending.containsKey(next)) continue;
                int cost = cur.cost + 1 + 25 * crossings + (cur.dir != -1 && dir != cur.dir ? 1 : 0);
                if (cost >= best[next.array()]) continue;
                if (next.build != null) {
                    if (!destination(next)) continue;
                    if (next.block() == Blocks.junction) {
                        Tile out = next.nearby(dir);
                        if (out == null || out.build == null || out.team() != player.team()
                            || pending.containsKey(out) || !out.block().hasItems) continue;
                    }
                    if (next.block() instanceof Conveyor && next.build.rotation == (dir + 2) % 4) continue;
                } else {
                    if (!Build.validPlace(Blocks.conveyor, player.team(), next.x, next.y, dir) || !isolated(next)) continue;
                    // 空终点不自动接入旁边的核心或其他线路。
                    if (next == target) {
                        Tile out = next.nearby(dir);
                        if (out != null && (out.build != null || pending.containsKey(out))) continue;
                    }
                }
                best[next.array()] = cost;
                queue.add(new Step(next, cost, dir, cur));
            }
        }
        return null;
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
