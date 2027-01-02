package mcp.construction;

import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.BaselineGhosts;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.game.Teams.BlockPlan;
import mindustry.type.Category;
import mindustry.type.Item;
import mindustry.type.UnitType;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.defense.turrets.LiquidTurret.LiquidTurretBuild;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.logic.LogicBlock;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.power.SolarGenerator;
import mindustry.world.blocks.sandbox.PowerSource;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.units.UnitFactory;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 主线程只读快照。原版重建记录优先，已验收的旧计划只补齐缺失坐标。 */
public final class RepairPlanner {
    private static final Set<String> PLAN_FIELDS = Set.of(
        "x", "y", "rotation", "rot", "block", "bridge_to", "config_item", "config_unit", "config_logic"
    );
    private final int x, y, radius, limit;
    private final boolean allowMerge, includeDerelict, includeTeam, execute;
    private final Set<Tile> reserved = Plans.reservations(player.unit()).keySet();
    private final Set<Tile> ghosts = new HashSet<>();
    private final Set<Tile> derelictTiles = new HashSet<>();
    private final Set<Tile> ghostFootprint = new HashSet<>();
    private final Map<Tile, Point2[]> powerLinks = new HashMap<>();
    private final Map<Tile, Jval> logicConfigs = new HashMap<>();
    private final Set<Tile> ghostLogicProcessors = new HashSet<>();
    private final Set<Tile> rotAlias = new HashSet<>();
    private final Map<Tile, ConstructionPlan> missing = new LinkedHashMap<>();
    private final Map<Tile, BuildPlan> selected = new LinkedHashMap<>();
    private final Map<Item, Integer> spent = new HashMap<>();
    private final Jval result = base(), reasons = newObject(), skipped = newArray(), damaged = newArray();
    private final Jval criticalDamaged = newArray(), unpoweredTurrets = newArray(), emptyTurrets = newArray(), starvedGenerators = newArray();
    private int known, damagedCount;
    private int criticalDamagedCount, unpoweredTurretCount, emptyTurretCount, starvedGeneratorCount;

    public static String plan(JsonValue args) {
        try {
            if (!state.isGame() || player == null || player.team() == Team.derelict)
                throw new IllegalArgumentException("requires an active team");
            if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
            return new RepairPlanner(args).solve(args.get("plans")).toString(Jformat.plain);
        } catch (IllegalArgumentException e) {
            return base().put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private static Jval base() {
        return newObject().put("ok", false).put("dry_run", true).put("queued", 0)
            .put("batch_ready", false).put("plans", newArray());
    }

    private RepairPlanner(JsonValue args) {
        Set<String> fields = new HashSet<>();
        for (var field : args) {
            if (!fields.add(field.name)) throw new IllegalArgumentException("duplicate argument");
            switch (field.name) {
                case "x", "y", "radius", "limit" -> ConstructionPlan.integer(field);
                case "allow_merge", "dry_run", "include_derelict", "include_team", "execute" -> {
                    if (!field.isBoolean()) throw new IllegalArgumentException("expected boolean " + field.name);
                }
                case "plans" -> {
                    if (!field.isArray() || field.size > 1024) throw new IllegalArgumentException("expected up to 1024 plans");
                }
                default -> throw new IllegalArgumentException("unknown argument " + field.name);
            }
        }
        x = args.getInt("x", player.dead() ? player.tileX() : player.unit().tileX());
        y = args.getInt("y", player.dead() ? player.tileY() : player.unit().tileY());
        radius = args.getInt("radius", 32);
        limit = args.getInt("limit", 20);
        if (args.has("x") != args.has("y") || world.tile(x, y) == null
            || radius < 0 || radius > 128 || limit < 1 || limit > 64)
            throw new IllegalArgumentException("invalid center, radius or limit");
        allowMerge = args.getBoolean("allow_merge", false);
        includeDerelict = args.getBoolean("include_derelict", true);
        includeTeam = args.getBoolean("include_team", true);
        execute = args.getBoolean("execute", false);
        result.put("x", x).put("y", y).put("radius", radius).put("limit", limit)
            .put("allow_merge", allowMerge).put("include_derelict", includeDerelict)
            .put("include_team", includeTeam);
    }

    private long distance(int tx, int ty) {
        long dx = (long)tx - x, dy = (long)ty - y;
        return dx * dx + dy * dy;
    }

    private static boolean visible(Tile tile) {
        return GameGuards.visible(tile);
    }

    private void surveyDamage() {
        for (int tx = Math.max(0, x - radius); tx <= Math.min(world.width() - 1, x + radius); tx++) {
            for (int ty = Math.max(0, y - radius); ty <= Math.min(world.height() - 1, y + radius); ty++) {
                var b = world.build(tx, ty);
                if (b == null || b.team != player.team() || b.tileX() != tx || b.tileY() != ty
                    || b instanceof ConstructBuild || distance(tx, ty) > radius * radius || !visible(b.tile)) continue;
                if (b.damaged()) {
                    damagedCount++;
                    if (damagedCount <= limit) damaged.add(newObject().put("x", tx).put("y", ty)
                        .put("block", b.block.name).put("health", b.health).put("max_health", b.maxHealth));
                    if (isCritical(b.block)) {
                        criticalDamagedCount++;
                        if (criticalDamagedCount <= limit) criticalDamaged.add(newObject().put("x", tx).put("y", ty)
                            .put("block", b.block.name).put("health", b.health).put("max_health", b.maxHealth));
                    }
                }
                if (b.block instanceof Turret && b.block.consPower != null
                    && (b.power == null || b.power.status < 0.99f)) {
                    unpoweredTurretCount++;
                    if (unpoweredTurretCount <= limit) unpoweredTurrets.add(newObject().put("x", tx).put("y", ty)
                        .put("block", b.block.name).put("power_status", b.power == null ? 0f : b.power.status));
                }
                if ((b instanceof ItemTurretBuild it && it.totalAmmo <= 0)
                    || (b instanceof LiquidTurretBuild lt && (lt.liquids == null || lt.liquids.currentAmount() < 0.1f))) {
                    emptyTurretCount++;
                    if (emptyTurretCount <= limit) emptyTurrets.add(newObject().put("x", tx).put("y", ty)
                        .put("block", b.block.name));
                }
                if (b instanceof PowerGenerator.GeneratorBuild gb
                    && !(b.block instanceof SolarGenerator) && !(b.block instanceof PowerSource)
                    && gb.productionEfficiency < 0.5f) {
                    starvedGeneratorCount++;
                    if (starvedGeneratorCount <= limit) starvedGenerators.add(newObject().put("x", tx).put("y", ty)
                        .put("block", b.block.name).put("efficiency", gb.productionEfficiency));
                }
            }
        }
    }

    private static boolean isCritical(mindustry.world.Block block) {
        if (block instanceof CoreBlock) return true;
        return block.category == Category.turret || block.category == Category.defense
            || block.category == Category.power || block.category == Category.effect;
    }

    private Jval hazardsReport() {
        return newObject()
            .put("critical_damaged_count", criticalDamagedCount).put("critical_damaged", criticalDamaged)
            .put("unpowered_turret_count", unpoweredTurretCount).put("unpowered_turrets", unpoweredTurrets)
            .put("empty_turret_count", emptyTurretCount).put("empty_turrets", emptyTurrets)
            .put("starved_generator_count", starvedGeneratorCount).put("starved_generators", starvedGenerators);
    }

    private void skip(int tx, int ty, String reason) {
        skip(tx, ty, reason, null);
    }

    private void skip(int tx, int ty, String reason, String detail) {
        reasons.put(reason, reasons.getInt(reason, 0) + 1);
        if (!reason.equals("intact") && skipped.asArray().size < limit) {
            var sample = newObject().put("x", tx).put("y", ty).put("reason", reason);
            if (detail != null) sample.put("detail", detail);
            skipped.add(sample);
        }
    }

    // ItemBridgeBuild.config() 将未链接的 -1 也转成相对偏移，须还原后再判断。
    private BuildPlan original(BlockPlan record) {
        if (record.block == null) throw new IllegalArgumentException("missing block");
        if (world.tile(record.x, record.y) == null) throw new IllegalArgumentException("outside map");
        BuildPlan plan = new BuildPlan(record.x, record.y, record.rotation, record.block);
        if (record.block instanceof PowerNode && record.config instanceof Point2[] links) {
            // 施工接口不支持重放电网配置，保留相对坐标供返回时核对。
            powerLinks.put(world.tile(record.x, record.y), links);
        } else if (record.block instanceof UnitFactory uf) {
            if (record.config instanceof Integer idx && idx >= 0 && idx < uf.plans.size) {
                String err = BuildConfig.applyUnit(plan, uf.plans.get(idx).unit.name);
                if (err != null) throw new IllegalArgumentException(err);
            } else if (record.config instanceof UnitType ut) {
                String err = BuildConfig.applyUnit(plan, ut.name);
                if (err != null) throw new IllegalArgumentException(err);
            } else if (record.config != null && !(record.config instanceof Integer idx && idx == -1)) {
                throw new IllegalArgumentException("unsupported unit factory config for " + record.block.name);
            }
        } else if (record.block instanceof LogicBlock) {
            // 原版自由 mlog 不在重建中重放，保留提醒供调用方用受控模板重配。
            if (record.config instanceof byte[] bytes && bytes.length > 0) {
                ghostLogicProcessors.add(world.tile(record.x, record.y));
            }
        } else if (record.config instanceof Item item) {
            String err = BuildConfig.applyItem(plan, item);
            if (err != null) throw new IllegalArgumentException(err);
        } else if (record.config != null) {
            if (!(record.block instanceof ItemBridge))
                throw new IllegalArgumentException("unsupported config for " + record.block.name);
            int tx, ty;
            if (record.config instanceof Point2 offset) {
                tx = record.x + offset.x;
                ty = record.y + offset.y;
            } else if (record.config instanceof Integer pos) {
                tx = Point2.x(pos);
                ty = Point2.y(pos);
            } else throw new IllegalArgumentException("unsupported bridge config");
            if (tx != -1 || ty != -1) {
                String err = BuildConfig.applyBridge(plan, tx, ty);
                if (err != null) throw new IllegalArgumentException(err);
            }
        }
        return plan;
    }

    // 原版 addPlan 向队首插入，只按锚点去重。先按完整占地排除旧记录，再按抢修优先级排序。
    private static Tile newerRecord(Tile anchor, BlockPlan record, Map<Tile, Tile> latest) {
        Tile newer = null;
        if (record.block == null) return null;
        for (Tile part : anchor.getLinkedTilesAs(record.block, new Seq<>())) {
            var previous = latest.putIfAbsent(part, anchor);
            if (previous != null) newer = previous;
        }
        return newer;
    }

    private void collect(JsonValue plans) {
        Map<Tile, Tile> latest = new HashMap<>();
        Set<Tile> removed = new HashSet<>();
        if (includeTeam) {
            var records = player.team().data().plans;
            for (var record : records) {
                if (BaselineGhosts.isBaseline(record.x, record.y)) continue;
                long d = distance(record.x, record.y);
                // 圈外的多格建筑也可能覆盖圈内旧记录，不能因选区缩小而复活旧目标。
                int margin = radius + (record.block == null ? 0 : record.block.size);
                if (d > margin * margin) continue;
                Tile t = world.tile(record.x, record.y);
                if (record.removed || t == null) {
                    if (d > radius * radius) continue;
                    if (record.removed && t != null) removed.add(t);
                    skip(record.x, record.y, "stale", record.removed ? "removed record" : "outside map");
                    continue;
                }
                var newer = newerRecord(t, record, latest);
                if (d > radius * radius) continue;
                if (newer != null || !ghosts.add(t)) {
                    var owner = newer == null ? t : newer;
                    if (!ghosts.contains(t)) removed.add(t);
                    skip(t.x, t.y, "stale", "newer record at (" + owner.x + "," + owner.y + ")");
                    continue;
                }
                try {
                    inspect(new ConstructionPlan(0, original(record)));
                } catch (IllegalArgumentException e) {
                    skip(record.x, record.y, "invalid", e.getMessage());
                }
            }
        }
        if (plans == null || plans.size == 0) return;
        for (var p : missing.values()) p.tile.getLinkedTilesAs(p.goal.block, ghostFootprint::add);
        Set<Tile> seen = new HashSet<>();
        boolean matched = false;
        for (var p : plans) {
            if (!p.isObject()) throw new IllegalArgumentException("expected plan object");
            int tx = ConstructionPlan.integer(p.get("x")), ty = ConstructionPlan.integer(p.get("y"));
            if (distance(tx, ty) > radius * radius) continue;
            Tile t = world.tile(tx, ty);
            if (removed.contains(t)) continue;
            if (ghosts.contains(t)) {
                var original = missing.get(t);
                if (original != null && p.has("block") && p.get("block").isString()
                    && original.goal.block.name.equalsIgnoreCase(p.getString("block"))) matched = true;
                continue;
            }
            if (t != null && !seen.add(t)) throw new IllegalArgumentException("duplicate plan coordinates");
            known++;
            try {
                Set<String> fields = new HashSet<>();
                for (var field : p) {
                    if (!fields.add(field.name) || !PLAN_FIELDS.contains(field.name))
                        throw new IllegalArgumentException("unsupported plan field");
                }
                if (!p.has("block") || !p.get("block").isString()) throw new IllegalArgumentException("expected block");
                if (p.has("rot") && !p.has("rotation") && t != null) rotAlias.add(t);
                ConstructionPlan cp = new ConstructionPlan(0, p);
                matched |= inspect(cp);
                if (p.has("config_logic") && t != null && missing.containsKey(t)) {
                    logicConfigs.put(t, LogicTemplateConfig.compile(
                        p.get("config_logic"), cp.goal.block, cp.goal.x, cp.goal.y).descriptor());
                }
            } catch (IllegalArgumentException e) {
                skip(tx, ty, "invalid", e.getMessage());
            }
        }
        // 多项旧计划若与现场和战损记录完全对不上，不能把整份蓝图当成战损。
        if (known > 1 && !matched) {
            for (var t : seen) if (missing.remove(t) != null) skip(t.x, t.y, "unconfirmed");
        }
    }

    private boolean inspect(ConstructionPlan p) {
        String issue = issue(p);
        if (issue == null) missing.put(p.tile, p);
        else skip(p.goal.x, p.goal.y, issue, switch (issue) {
            case "conflict" -> "overlaps team rebuild footprint";
            case "invalid" -> "not rebuildable or invalid placement for " + p.goal.block.name;
            case "reserved" -> "overlaps current builder queue";
            default -> null;
        });
        return "intact".equals(issue) || "damaged".equals(issue) || "link_down".equals(issue);
    }

    private String issue(ConstructionPlan p) {
        var g = p.goal;
        var block = g.block;
        if (!block.rebuildable || !block.synthetic() || block.privileged || block instanceof CoreBlock) return "invalid";
        var parts = p.tile.getLinkedTilesAs(block, new Seq<>());
        if (parts.size != block.size * block.size) return "invalid";
        for (var t : parts) {
            if (distance(t.x, t.y) > radius * radius) return "outside";
            if (!visible(t)) return "unseen";
            if (reserved.contains(t)) return "reserved";
            if (ghostFootprint.contains(t)) return "conflict";
        }
        if (p.receiver != null && !visible(p.receiver)) return "unseen";
        if (p.built()) return p.tile.build.damaged() ? "damaged" : "intact";
        // 接收端被毁会使 built() 失败，但仍指向该格的己方发送端可作为旧线证据。
        if (p.receiver != null && p.placed() && p.tile.build instanceof ItemBridgeBuild bridge
            && bridge.link == p.receiver.pos() && p.receiver.block() == Blocks.air) return "link_down";
        // 原版放置允许升级、旋转和续建。抢修接受整块空地或同型中立废墟零成本接管。
        if (Plans.isFreeDerelictRepair(g)) {
            for (var t : parts) if (t.build != p.tile.build) return "occupied";
        } else {
            for (var t : parts) if (t.block() != Blocks.air || t.build != null) return "occupied";
        }
        if (!Build.validPlace(block, player.team(), g.x, g.y, g.rotation)) return "invalid";
        return null;
    }

    private int priority(ConstructionPlan p) {
        if (derelictTiles.contains(p.tile)) {
            return switch (p.goal.block.category) {
                case production, power, turret -> 0;
                case defense, effect -> 1;
                case distribution, liquid -> 2;
                default -> 3;
            };
        }
        return switch (p.goal.block.category) {
            case turret -> 0;
            case defense -> 1;
            case distribution -> 2;
            default -> 3;
        };
    }

    // 沿接收端倒序尝试。循环、超限或接收端落选时，发送端不能单独进入结果。
    private void select(ConstructionPlan start, Set<Tile> visited) {
        Deque<ConstructionPlan> chain = new ArrayDeque<>();
        for (var p = start; p != null && p.goal.block == start.goal.block && visited.add(p.tile); p = missing.get(p.receiver))
            chain.push(p);
        for (var p : chain) trySelect(p);
    }

    private void trySelect(ConstructionPlan p) {
        var g = p.goal;
        if (selected.size() >= limit) {
            skip(g.x, g.y, "limit");
            return;
        }
        if (p.receiver != null) {
            var target = selected.get(p.receiver);
            if (!visible(p.receiver) || reserved.contains(p.receiver)
                || !(p.receiverReady() || target != null && target.block == g.block)) {
                skip(g.x, g.y, "receiver");
                return;
            }
        }
        boolean freeDerelict = Plans.isFreeDerelictRepair(g);
        if (!freeDerelict && !state.rules.infiniteResources) {
            for (var req : g.block.requirements) {
                int cost = Math.round(req.amount * state.rules.buildCostMultiplier);
                if (player.bestCore().items.get(req.item) - spent.getOrDefault(req.item, 0) < cost) {
                    skip(g.x, g.y, "insufficient", req.item.name);
                    return;
                }
            }
        }
        var layout = new ArrayList<>(selected.values());
        layout.add(g);
        var errors = BuildSafety.check(layout, allowMerge);
        if (!errors.isEmpty()) {
            skip(g.x, g.y, "conflict", errors.get(0));
            return;
        }
        if (p.receiver != null && new BuildConfig(layout).linkError(g) != null) {
            skip(g.x, g.y, "receiver");
            return;
        }
        selected.put(p.tile, g);
        if (!freeDerelict) {
            for (var req : g.block.requirements)
                spent.merge(req.item, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
        }
    }

    private String endpoint(Tile node, Tile target) {
        if (target == null || target == node) return "invalid";
        if (!visible(target)) return "unseen";
        if (reserved.contains(target)) return "reserved";
        BuildPlan next = selected.get(target);
        if (next != null) return next.block.hasPower && next.block.connectedPower ? "planned" : "incompatible";
        var b = target.build;
        if (b == null) return target.block() == Blocks.air ? "missing" : "incompatible";
        if (b.tile != target || b.team != player.team() || b instanceof ConstructBuild
            || b.power == null || !b.block.connectedPower) return "incompatible";
        if (b.block instanceof PowerNode n && b.power.links.size >= n.maxNodes) return "capacity";
        if (!state.rules.fog && (PowerNode.insulated(node, target) || PowerNode.insulated(target, node))) return "insulated";
        return "present";
    }

    // 只说明旧端点当前可见的状态。原版落成时自行选线，带载供电需另查实际用电端。
    private Jval powerReport(Tile node) {
        var offsets = powerLinks.get(node);
        var links = newArray();
        if (offsets != null) {
            for (var offset : offsets) {
                if (offset == null) {
                    links.add(newObject().put("state", "invalid"));
                    continue;
                }
                int tx = node.x + offset.x, ty = node.y + offset.y;
                links.add(newObject().put("x", tx).put("y", ty).put("state", endpoint(node, world.tile(tx, ty))));
            }
        }
        return newObject().put("x", node.x).put("y", node.y).put("links_recorded", offsets != null)
            .put("original_links", links).put("links_replayed", false).put("power_verified", false)
            .put("action", "verify_after_build").put("check_tool", "plan_power_link")
            .put("manual_link_may_be_required", true);
    }

    private void collectDerelict() {
        if (!includeDerelict || !state.rules.derelictRepair) return;
        for (int tx = Math.max(0, x - radius); tx <= Math.min(world.width() - 1, x + radius); tx++) {
            for (int ty = Math.max(0, y - radius); ty <= Math.min(world.height() - 1, y + radius); ty++) {
                var b = world.build(tx, ty);
                if (b == null || b.team != Team.derelict || b.tileX() != tx || b.tileY() != ty
                    || b instanceof ConstructBuild || distance(tx, ty) > (long) radius * radius
                    || !visible(b.tile)) continue;
                if (ghosts.contains(b.tile) || missing.containsKey(b.tile) || b.block instanceof LogicBlock
                    || !b.block.allowDerelictRepair || state.rules.isBanned(b.block)) continue;
                BuildPlan bp = new BuildPlan(tx, ty, b.rotation, b.block);
                derelictTiles.add(b.tile);
                inspect(new ConstructionPlan(0, bp));
            }
        }
    }

    private Jval solve(JsonValue plans) {
        surveyDamage();
        collect(plans);
        collectDerelict();
        int activeSources = (ghosts.isEmpty() ? 0 : 1) + (known == 0 ? 0 : 1) + (derelictTiles.isEmpty() ? 0 : 1);
        String source = activeSources == 0 ? "none"
            : activeSources > 1 ? "mixed"
            : !ghosts.isEmpty() ? "team"
            : known > 0 ? "plans" : "derelict";
        result.put("source", source).put("team_records", ghosts.size()).put("known_records", known)
            .put("derelict_records", derelictTiles.size())
            .put("damaged_count", damagedCount).put("damaged", damaged).put("hazards", hazardsReport())
            .put("skipped", skipped).put("skip_reasons", reasons);
        if (includeTeam && !ghosts.isEmpty() && !derelictTiles.isEmpty()) {
            result.put("hint", "mixed " + ghosts.size() + " team rebuild ghost(s) with "
                + derelictTiles.size() + " free 0-cost derelict ruin(s); pass include_team=false "
                + "to reclaim only free derelict ruins without touching team ghosts");
        }
        var core = player.bestCore();
        if (core == null || core.team != player.team() || !core.isValid()) return result.put("error", "no_core");
        if (source.equals("none")) return result.put("error", "no_data");
        if (player.dead() || !player.unit().canBuild()) return result.put("error", "no_builder");
        var ordered = new ArrayList<>(missing.values());
        ordered.sort(Comparator.comparingInt(this::priority)
            .thenComparingLong(p -> distance(p.goal.x, p.goal.y)));
        Set<Tile> visited = new HashSet<>();
        for (var p : ordered) select(p, visited);
        if (selected.isEmpty()) return result.put("error", "no_repairs");

        List<BuildPlan> goals = new ArrayList<>();
        Jval planArray = newArray(), sources = newArray(), nodes = newArray(), logicProcessors = newArray();
        for (Tile t : selected.keySet()) {
            BuildPlan goal = missing.get(t).goal;
            goals.add(goal);
            Jval encoded = Plans.toJval(goal);
            if (rotAlias.contains(t)) {
                encoded.remove("rotation");
                encoded.put("rot", goal.rotation);
            }
            if (logicConfigs.containsKey(t)) {
                encoded.put("config_logic", logicConfigs.get(t));
            } else if (ghostLogicProcessors.contains(t)) {
                logicProcessors.add(newObject().put("x", t.x).put("y", t.y)
                    .put("block", goal.block.name)
                    .put("reconfigure_required", true)
                    .put("action", "set_logic_template"));
            }
            planArray.add(encoded);
            sources.add(ghosts.contains(t) ? "team" : derelictTiles.contains(t) ? "derelict" : "plans");
            if (selected.get(t).block instanceof PowerNode) nodes.add(powerReport(t));
        }
        var validation = ConstructionTask.validatePlans(goals, allowMerge);
        result.put("validation", validation);
        if (!validation.getBool("ok", false)) return result.put("error", "validation_failed");
        result.put("ok", true).put("batch_ready", true).put("plans", planArray)
            .put("plan_sources", sources).put("power_nodes", nodes).put("logic_processors", logicProcessors);
        return execute ? ConstructionTask.attachExecution(result, goals, allowMerge) : result;
    }
}
