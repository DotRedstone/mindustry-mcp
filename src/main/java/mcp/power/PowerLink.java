package mcp.power;

import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.power.PowerNode;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 主线程只读诊断。电网身份、实际通路和末端供电分开取证，支持冗余双链路与多目标补接。 */
public final class PowerLink {
    private static final Set<String> FIELDS = Set.of("from_x", "from_y", "x", "y", "redundant", "targets", "execute");
    private static final int MAX_BUILDINGS = 4096, MAX_DETAILS = 64, MAX_TARGETS = 8, MAX_SPOFS = 16;

    private PowerLink() {}

    public static String plan(JsonValue args) {
        var result = newObject().put("ok", false).put("dry_run", true).put("queued", 0)
            .put("batch_ready", false).put("plans", newArray()).put("steps", newArray());
        try {
            if (!GameGuards.activeTeam()) throw new IllegalArgumentException("requires an active team");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            Set<String> seen = new HashSet<>();
            for (var arg : args) {
                if (!FIELDS.contains(arg.name) || !seen.add(arg.name)) {
                    throw new IllegalArgumentException("unexpected, duplicate or non-integer argument " + arg.name);
                }
            }
            if (args.has("from_x") != args.has("from_y")) {
                throw new IllegalArgumentException("from_x and from_y must be provided together");
            }
            for (String key : List.of("x", "y")) {
                if (!args.has(key) || !Args.isInt(args.get(key))) {
                    throw new IllegalArgumentException("requires integer x and y");
                }
            }
            boolean hasFrom = args.has("from_x");
            if (hasFrom && (!Args.isInt(args.get("from_x")) || !Args.isInt(args.get("from_y")))) {
                throw new IllegalArgumentException("requires integer from_x and from_y");
            }
            boolean redundant = Args.optBool(args, "redundant", false);
            boolean execute = Args.optBool(args, "execute", false);
            Building primaryTarget = endpoint(args.getInt("x"), args.getInt("y"), "x,y");
            Building source;
            if (hasFrom) {
                source = endpoint(args.getInt("from_x"), args.getInt("from_y"), "from_x,from_y");
                if (!source.block.outputsPower && !(source.block instanceof PowerNode)) {
                    throw new IllegalArgumentException("expected a generator, battery or power node at source");
                }
            } else {
                source = autoSelectSource(primaryTarget);
                result.put("auto_selected_source", true);
            }

            List<BuildPlan> planned;
            if (args.has("targets")) {
                List<Building> targets = parseTargets(args.get("targets"), primaryTarget);
                planned = diagnoseMulti(source, targets, redundant, result);
            } else {
                planned = diagnose(source, primaryTarget, redundant, result);
            }
            result.put("ok", true);
            if (execute && result.getBool("batch_ready", false) && !planned.isEmpty()) {
                ConstructionTask.attachExecution(result, planned, false);
            }
        } catch (IllegalArgumentException e) {
            result.put("error", e.getMessage());
        }
        return result.toString(Jformat.plain);
    }

    private static List<Building> parseTargets(JsonValue arr, Building primary) {
        if (arr == null || !arr.isArray() || arr.size < 1 || arr.size > MAX_TARGETS) {
            throw new IllegalArgumentException("targets must be an array of 1.." + MAX_TARGETS + " coordinate objects");
        }
        Map<Integer, Building> unique = new LinkedHashMap<>();
        unique.put(primary.pos(), primary);
        for (JsonValue item : arr) {
            if (item == null || !item.isObject()) {
                throw new IllegalArgumentException("each target must be an object with integer x and y");
            }
            Set<String> seen = new HashSet<>();
            for (var f : item) {
                if (!("x".equals(f.name) || "y".equals(f.name)) || !seen.add(f.name) || !Args.isInt(f)) {
                    throw new IllegalArgumentException("each target must contain only integer x and y");
                }
            }
            if (seen.size() != 2) throw new IllegalArgumentException("each target requires integer x and y");
            Building b = endpoint(item.getInt("x"), item.getInt("y"), "target");
            unique.putIfAbsent(b.pos(), b);
        }
        return new ArrayList<>(unique.values());
    }

    static boolean visible(Tile t) {
        return GameGuards.visible(t);
    }

    private static Building autoSelectSource(Building target) {
        var data = state.teams.getOrNull(player.team());
        if (data == null) {
            throw new IllegalArgumentException("no_online_power_source_found (build a generator first, e.g. blueprint steam_coal_2)");
        }
        Map<Integer, Double> graphProd = new HashMap<>();
        Building best = null;
        double bestDist2 = Double.POSITIVE_INFINITY;
        for (Building b : data.buildings) {
            if (b == target || b.team != player.team() || !visible(b.tile) || b instanceof ConstructBuild) continue;
            if (!b.isValid() || world.build(b.pos()) != b) continue;
            if (b.power == null || b.power.graph == null || !b.block.connectedPower) continue;
            if (!b.block.outputsPower && !(b.block instanceof PowerNode)) continue;
            int gid = b.power.graph.getID();
            double produced = graphProd.computeIfAbsent(gid, ignored -> {
                var reading = new PowerReading();
                for (var member : b.power.graph.all) reading.add(member);
                return reading.produced;
            });
            if (produced <= 0d) continue;
            double d2 = b.dst2(target);
            if (d2 < bestDist2) {
                bestDist2 = d2;
                best = b;
            }
        }
        if (best == null) {
            throw new IllegalArgumentException("no_online_power_source_found (build a generator first, e.g. blueprint steam_coal_2)");
        }
        return best;
    }

    private static Building endpoint(int x, int y, String label) {
        Tile t = world.tile(x, y);
        Building b = t == null || !visible(t) ? null : t.build;
        if (b == null || b.team != player.team() || !visible(b.tile) || b instanceof ConstructBuild
            || b.power == null || b.power.graph == null || !b.block.connectedPower) {
            throw new IllegalArgumentException("expected a visible friendly power building at " + label);
        }
        return b;
    }

    static Jval xy(Tile t) {
        return newObject().put("x", t.x).put("y", t.y);
    }

    static Jval port(Building b) {
        var p = xy(b.tile).put("block", b.block.name).put("links", b.power.links.size);
        if (b.block instanceof PowerNode node) {
            p.put("max_links", node.maxNodes).put("range_tiles", node.laserRange);
        }
        return p;
    }

    private static PowerReading read(Building b) {
        var reading = new PowerReading();
        for (var member : b.power.graph.all) reading.add(member);
        return reading;
    }

    private static Jval report(Building b, PowerReading reading) {
        var graph = b.power.graph;
        // 保留旧接口的时间步电量。零帧长时的供需判断使用与分网审计一致的每秒速率。
        return reading.appendTo(port(b).put("graph_id", graph.getID()).put("members", graph.all.size)
            .put("enabled", b.enabled).put("status", b.power.status).put("delivery", PowerReading.delivery(b))
            .put("produced", graph.getPowerProduced()).put("needed", graph.getPowerNeeded()));
    }

    private static List<BuildPlan> diagnose(Building source, Building target, boolean redundant, Jval result) {
        boolean same = source.power.graph == target.power.graph;
        var reading = read(source);
        var from = report(source, reading);
        var to = report(target, same ? reading : read(target));
        var audit = new Audit();
        var left = audit.walk(source);
        boolean connected = same && left.contains(target);
        var right = connected ? left : audit.walk(target);
        result.put("source", from).put("target", to).put("same_graph", same).put("connected", connected)
            .put("source_isolated", left.size() == 1).put("target_isolated", right.size() == 1)
            .put("audit", audit.summary()).put("repair", "none");
        if (same) {
            String delivery = to.getString("delivery"), supply = to.getString("supply");
            String reason = !connected ? "unverified_path" : supply.equals("no_generation") ? supply
                : delivery.equals("low_supply") || delivery.equals("unpowered") ? delivery
                : supply.equals("deficit") || supply.equals("battery_only") ? supply : "same_graph";
            result.put("diagnosis", reason);
            if (redundant && connected) {
                var bypass = checkConnectedRedundancy(source, target, left, result, Plans.reservations(player.unit()));
                if (!bypass.isEmpty()) {
                    var check = BuildTools.previewPlans(bypass, false).toJval();
                    result.put("validation", check).put("batch_ready", check.getBool("ok", false)
                        && !player.dead() && player.unit().canBuild() && (state.rules.infiniteResources || player.bestCore() != null));
                }
                return bypass;
            }
            return List.of();
        }
        result.put("diagnosis", right.size() == 1 ? "isolated_target" : "disconnected");
        var reserved = Plans.reservations(player.unit());
        if (audit.inconsistent || audit.limited || left.stream().anyMatch(b -> reserved.containsKey(b.tile))
            || right.stream().anyMatch(b -> reserved.containsKey(b.tile))) {
            result.put("repair", audit.inconsistent || audit.limited ? "verify_network" : "reserved_network");
            if (redundant) result.put("redundant", true).put("backup_found", false).put("redundant_ok", false)
                .put("single_points_of_failure", newArray());
            return List.of();
        }
        var relay = new RelayRoute(reserved, result);
        relay.plan(left, right, source, target);
        List<BuildPlan> combined = new ArrayList<>(relay.plans());

        if (redundant && !relay.plannedTiles().isEmpty()) {
            Set<Tile> primary = new LinkedHashSet<>(relay.plannedTiles());
            Set<Tile> buffered = expandExcluded(primary);
            Jval backupRes = newObject().put("plans", newArray()).put("steps", newArray());
            var backup = new RelayRoute(reserved, backupRes, buffered);
            backup.plan(left, right, source, target);
            if (backup.plannedTiles().isEmpty()) {
                backupRes = newObject().put("plans", newArray()).put("steps", newArray());
                backup = new RelayRoute(reserved, backupRes, primary);
                backup.plan(left, right, source, target);
            }
            boolean backupFound = !backup.plannedTiles().isEmpty();
            if (backupFound) {
                appendUniquePlans(combined, result, backup.plans(), backupRes);
            }
            result.put("redundant", true)
                .put("backup_found", backupFound)
                .put("primary_nodes", primary.size())
                .put("backup_nodes", backup.plannedTiles().size())
                .put("single_points_of_failure", newArray())
                .put("redundant_ok", backupFound);
        } else if (redundant) {
            result.put("redundant", true)
                .put("backup_found", false)
                .put("primary_nodes", 0)
                .put("backup_nodes", 0)
                .put("single_points_of_failure", newArray())
                .put("redundant_ok", false);
        }

        if (!combined.isEmpty()) {
            var check = BuildTools.previewPlans(combined, false).toJval();
            result.put("validation", check).put("batch_ready", check.getBool("ok", false)
                && !player.dead() && player.unit().canBuild() && (state.rules.infiniteResources || player.bestCore() != null));
        }
        return combined;
    }

    private static List<BuildPlan> checkConnectedRedundancy(
        Building source, Building target, Set<Building> component, Jval result, Map<Tile, BuildPlan> reserved
    ) {
        List<Building> spofs = new ArrayList<>();
        for (Building candidate : component) {
            if (candidate == source || candidate == target) continue;
            Set<Building> reached = bfsAvoiding(source, component, candidate);
            if (!reached.contains(target)) spofs.add(candidate);
        }
        Jval spofArr = newArray();
        for (int i = 0; i < Math.min(spofs.size(), MAX_SPOFS); i++) {
            Building b = spofs.get(i);
            spofArr.add(xy(b.tile).put("block", b.block.name));
        }
        result.put("redundant", true)
            .put("single_points_of_failure", spofArr)
            .put("redundant_ok", spofs.isEmpty());
        if (spofs.isEmpty()) return List.of();

        Building cut = spofs.get(0);
        Set<Building> leftSide = bfsAvoiding(source, component, cut);
        Set<Building> rightSide = bfsAvoiding(target, component, cut);
        Jval bypassRes = newObject().put("plans", newArray()).put("steps", newArray());
        var bypass = new RelayRoute(reserved, bypassRes, Set.of(cut.tile));
        bypass.plan(leftSide, rightSide, source, target);
        String bypassRepair = bypassRes.getString("repair", "no_route");
        boolean found = !bypass.plans().isEmpty() || "manual_link".equals(bypassRepair);
        result.put("backup_found", found);
        if (found) {
            result.put("plans", bypassRes.get("plans"))
                .put("steps", bypassRes.get("steps"))
                .put("repair", "manual_link".equals(bypassRepair) ? "manual_link" : "build_redundant_bypass");
            return bypass.plans();
        }
        return List.of();
    }

    private static List<BuildPlan> diagnoseMulti(Building source, List<Building> targets, boolean redundant, Jval result) {
        targets.sort(Comparator.comparingDouble(source::dst2));
        Map<Tile, BuildPlan> reserved = new HashMap<>(Plans.reservations(player.unit()));
        List<BuildPlan> allPlans = new ArrayList<>();
        Set<Tile> addedTiles = new HashSet<>();
        Set<Tile> virtualNodes = new LinkedHashSet<>();
        Jval allPlanArr = newArray(), allStepsArr = newArray(), targetResults = newArray();
        boolean anyManual = false;

        for (Building t : targets) {
            Jval sub = newObject().put("plans", newArray()).put("steps", newArray());
            boolean same = source.power.graph == t.power.graph;
            var audit = new Audit();
            var left = audit.walk(source);
            boolean connected = same && left.contains(t);
            String repair = "none";
            int added = 0;

            if (!connected && !same && !audit.inconsistent && !audit.limited) {
                var right = audit.walk(t);
                var relay = new RelayRoute(reserved, sub, Set.of(), virtualNodes);
                relay.plan(left, right, source, t);
                repair = sub.getString("repair", "no_route");
                for (BuildPlan bp : relay.plans()) {
                    if (addedTiles.add(bp.tile())) {
                        allPlans.add(bp);
                        reserved.put(bp.tile(), bp);
                        virtualNodes.add(bp.tile());
                        allPlanArr.add(Plans.toJval(bp));
                        added++;
                    }
                }
                for (Jval step : sub.get("steps").asArray()) allStepsArr.add(step);
                if (redundant && !relay.plannedTiles().isEmpty()) {
                    Set<Tile> primary = new LinkedHashSet<>(relay.plannedTiles());
                    Jval bRes = newObject().put("plans", newArray()).put("steps", newArray());
                    var backup = new RelayRoute(reserved, bRes, expandExcluded(primary), Set.of());
                    backup.plan(left, right, source, t);
                    if (backup.plannedTiles().isEmpty()) {
                        bRes = newObject().put("plans", newArray()).put("steps", newArray());
                        backup = new RelayRoute(reserved, bRes, primary, Set.of());
                        backup.plan(left, right, source, t);
                    }
                    for (BuildPlan bp : backup.plans()) {
                        if (addedTiles.add(bp.tile())) {
                            allPlans.add(bp);
                            reserved.put(bp.tile(), bp);
                            allPlanArr.add(Plans.toJval(bp));
                            added++;
                        }
                    }
                    for (Jval step : bRes.get("steps").asArray()) allStepsArr.add(step);
                }
                if ("manual_link".equals(repair)) anyManual = true;
            } else if (connected && redundant) {
                List<BuildPlan> bypassPlans = checkConnectedRedundancy(source, t, left, sub, reserved);
                repair = sub.getString("repair", "none");
                for (BuildPlan bp : bypassPlans) {
                    if (addedTiles.add(bp.tile())) {
                        allPlans.add(bp);
                        reserved.put(bp.tile(), bp);
                        virtualNodes.add(bp.tile());
                        allPlanArr.add(Plans.toJval(bp));
                        added++;
                    }
                }
                for (Jval step : sub.get("steps").asArray()) allStepsArr.add(step);
                if ("manual_link".equals(repair)) anyManual = true;
            }
            Jval entry = xy(t.tile).put("block", t.block.name)
                .put("connected", connected)
                .put("repair", repair)
                .put("added_nodes", added);
            if (connected && redundant) {
                entry.put("redundant_ok", sub.getBool("redundant_ok", true))
                    .put("single_points_of_failure", sub.get("single_points_of_failure"));
            }
            targetResults.add(entry);
        }

        if (redundant) result.put("redundant", true);
        result.put("source", report(source, read(source)))
            .put("plans", allPlanArr)
            .put("steps", allStepsArr)
            .put("target_results", targetResults)
            .put("repair", !allPlans.isEmpty() ? "build_then_verify" : (anyManual ? "manual_link" : "none"));
        if (!allPlans.isEmpty()) {
            var check = BuildTools.previewPlans(allPlans, false).toJval();
            result.put("validation", check).put("batch_ready", check.getBool("ok", false)
                && !player.dead() && player.unit().canBuild() && (state.rules.infiniteResources || player.bestCore() != null));
        }
        return allPlans;
    }

    private static Set<Tile> expandExcluded(Set<Tile> core) {
        Set<Tile> out = new HashSet<>(core);
        for (Tile t : core) {
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n != null) out.add(n);
            }
        }
        return out;
    }

    private static void appendUniquePlans(List<BuildPlan> target, Jval result, List<BuildPlan> extra, Jval extraRes) {
        Set<Tile> seen = new HashSet<>();
        for (BuildPlan bp : target) seen.add(bp.tile());
        Jval plansArr = result.get("plans");
        Jval stepsArr = result.get("steps");
        for (BuildPlan bp : extra) {
            if (seen.add(bp.tile())) {
                target.add(bp);
                plansArr.add(Plans.toJval(bp));
            }
        }
        for (Jval step : extraRes.get("steps").asArray()) stepsArr.add(step);
    }

    private static Set<Building> bfsAvoiding(Building start, Set<Building> allowed, Building skip) {
        Set<Building> reached = new LinkedHashSet<>();
        if (start == skip) return reached;
        ArrayDeque<Building> queue = new ArrayDeque<>();
        Seq<Building> neighbors = new Seq<>();
        reached.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            Building b = queue.remove();
            for (Building other : b.getPowerConnections(neighbors)) {
                if (other == b || other == skip || !allowed.contains(other)) continue;
                boolean explicit = b.power.links.contains(other.pos());
                if (explicit != other.power.links.contains(b.pos())) continue;
                if (!explicit && !b.proximity.contains(other)) continue;
                if (reached.add(other)) queue.add(other);
            }
        }
        return reached;
    }

    private static final class Audit {
        final Jval links = newArray(), issues = newArray();
        int edges, anomalies, buildings;
        boolean inconsistent, limited;

        // 原版连接表还含正交导电邻居；显式 links 须另查失效坐标和反向记录。
        Set<Building> walk(Building start) {
            var reached = new LinkedHashSet<Building>();
            var queue = new ArrayDeque<Building>();
            var neighbors = new Seq<Building>();
            reached.add(start);
            queue.add(start);
            while (!queue.isEmpty()) {
                Building b = queue.remove();
                if (++buildings > MAX_BUILDINGS) {
                    limited = true;
                    break;
                }
                for (int i = 0; i < b.power.links.size; i++) {
                    int pos = b.power.links.get(i);
                    Building other = world.build(pos);
                    if (other == null || other == b || other.pos() != pos || other.power == null || other.team != b.team)
                        issue(b, pos, "invalid_link");
                    else if (!other.power.links.contains(b.pos())) issue(b, pos, "one_way_link");
                    else if (other.power.graph != b.power.graph) issue(b, pos, "graph_mismatch");
                    else if (b.pos() < pos && PowerNode.insulated(b, other)) issue(b, pos, "insulated_existing");
                }
                for (Building other : b.getPowerConnections(neighbors)) {
                    if (other == b || other.power.graph != b.power.graph || !visible(other.tile)) continue;
                    boolean explicit = b.power.links.contains(other.pos());
                    if (explicit != other.power.links.contains(b.pos())) continue;
                    if (!explicit && !b.proximity.contains(other)) continue;
                    if (b.pos() < other.pos() && ++edges <= MAX_DETAILS)
                        links.add(newObject().put("from", xy(b.tile)).put("to", xy(other.tile))
                            .put("kind", explicit ? "link" : "adjacent"));
                    if (reached.add(other)) queue.add(other);
                }
            }
            return reached;
        }

        void issue(Building b, int pos, String reason) {
            if (!reason.equals("insulated_existing")) inconsistent = true;
            if (++anomalies <= MAX_DETAILS)
                issues.add(newObject().put("from", xy(b.tile)).put("to", newObject()
                    .put("x", Point2.x(pos)).put("y", Point2.y(pos))).put("reason", reason));
        }

        Jval summary() {
            return newObject().put("edges", edges).put("links", links).put("issues", issues)
                .put("limited", limited).put("truncated", edges > MAX_DETAILS || anomalies > MAX_DETAILS);
        }
    }
}
