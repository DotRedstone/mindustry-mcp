package mcp.construction;

import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.game.Teams.BlockPlan;
import mindustry.type.Item;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.storage.CoreBlock;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 主线程只读快照。原版重建记录优先，已验收的旧计划只补齐缺失坐标。 */
public final class RepairPlanner {
    private static final Set<String> PLAN_FIELDS = Set.of("x", "y", "rotation", "rot", "block", "bridge_to", "config_item");
    private final int x, y, radius, limit;
    private final boolean allowMerge;
    private final Set<Tile> reserved = BuildSafety.reservations(player.unit()).keySet();
    private final Set<Tile> ghosts = new HashSet<>();
    private final Set<Tile> ghostFootprint = new HashSet<>();
    private final Map<Tile, ConstructionPlan> missing = new LinkedHashMap<>();
    private final Map<Tile, BuildPlan> selected = new LinkedHashMap<>();
    private final Map<Item, Integer> spent = new HashMap<>();
    private final Jval result = base(), reasons = newObject(), skipped = newArray(), damaged = newArray();
    private int known, damagedCount;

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
                case "allow_merge", "dry_run" -> {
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
        result.put("x", x).put("y", y).put("radius", radius).put("limit", limit).put("allow_merge", allowMerge);
    }

    private long distance(int tx, int ty) {
        long dx = (long)tx - x, dy = (long)ty - y;
        return dx * dx + dy * dy;
    }

    private static boolean visible(Tile tile) {
        return !state.rules.fog || fogControl != null && fogControl.isVisibleTile(player.team(), tile.x, tile.y);
    }

    private void surveyDamage() {
        for (int tx = Math.max(0, x - radius); tx <= Math.min(world.width() - 1, x + radius); tx++) {
            for (int ty = Math.max(0, y - radius); ty <= Math.min(world.height() - 1, y + radius); ty++) {
                var b = world.build(tx, ty);
                if (b == null || b.team != player.team() || b.tileX() != tx || b.tileY() != ty
                    || b instanceof ConstructBuild || !b.damaged() || distance(tx, ty) > radius * radius || !visible(b.tile)) continue;
                damagedCount++;
                if (damagedCount <= limit) damaged.add(newObject().put("x", tx).put("y", ty)
                    .put("block", b.block.name).put("health", b.health).put("max_health", b.maxHealth));
            }
        }
    }

    private void skip(int tx, int ty, String reason) {
        reasons.put(reason, reasons.getInt(reason, 0) + 1);
        if (!reason.equals("intact") && skipped.asArray().size < limit)
            skipped.add(newObject().put("x", tx).put("y", ty).put("reason", reason));
    }

    // ItemBridgeBuild.config() 将未链接的 -1 也转成相对偏移，须还原后再判断。
    private static JsonValue original(BlockPlan record) {
        if (record.block == null) throw new IllegalArgumentException("missing block");
        Jval plan = newObject().put("block", record.block.name).put("x", record.x).put("y", record.y)
            .put("rotation", record.rotation);
        if (record.config instanceof Item item) {
            plan.put("config_item", item.name);
        } else if (record.config != null) {
            if (!(record.block instanceof ItemBridge)) throw new IllegalArgumentException("unsupported config");
            int tx, ty;
            if (record.config instanceof Point2 offset) {
                tx = record.x + offset.x;
                ty = record.y + offset.y;
            } else if (record.config instanceof Integer pos) {
                tx = Point2.x(pos);
                ty = Point2.y(pos);
            } else throw new IllegalArgumentException("unsupported bridge config");
            if (tx != -1 || ty != -1) plan.put("bridge_to", newArray().add(tx).add(ty));
        }
        return new JsonReader().parse(plan.toString(Jformat.plain));
    }

    private void collect(JsonValue plans) {
        var records = player.team().data().plans;
        Set<Tile> removed = new HashSet<>();
        for (var record : records) {
            if (distance(record.x, record.y) > radius * radius) continue;
            Tile t = world.tile(record.x, record.y);
            if (record.removed || t == null || !ghosts.add(t)) {
                if (record.removed && t != null) removed.add(t);
                skip(record.x, record.y, "stale");
                continue;
            }
            try {
                inspect(new ConstructionPlan(0, original(record)));
            } catch (IllegalArgumentException e) {
                skip(record.x, record.y, "invalid");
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
                matched |= inspect(new ConstructionPlan(0, p));
            } catch (IllegalArgumentException e) {
                skip(tx, ty, "invalid");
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
        else skip(p.goal.x, p.goal.y, issue);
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
        // 原版放置允许升级、旋转和续建。抢修只接受整块空地。
        for (var t : parts) if (t.block() != Blocks.air || t.build != null) return "occupied";
        if (!Build.validPlace(block, player.team(), g.x, g.y, g.rotation)) return "invalid";
        return null;
    }

    private static int priority(ConstructionPlan p) {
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
        for (var p : chain) {
            String reason = trySelect(p);
            if (reason != null) skip(p.goal.x, p.goal.y, reason);
        }
    }

    private String trySelect(ConstructionPlan p) {
        if (selected.size() >= limit) return "limit";
        var g = p.goal;
        if (p.receiver != null) {
            var target = selected.get(p.receiver);
            if (!visible(p.receiver) || reserved.contains(p.receiver)
                || !(p.receiverReady() || target != null && target.block == g.block)) return "receiver";
        }
        if (!state.rules.infiniteResources) {
            for (var req : g.block.requirements) {
                int cost = Math.round(req.amount * state.rules.buildCostMultiplier);
                if (player.bestCore().items.get(req.item) - spent.getOrDefault(req.item, 0) < cost) return "insufficient";
            }
        }
        var layout = new ArrayList<>(selected.values());
        layout.add(g);
        if (!BuildSafety.check(layout, allowMerge).isEmpty()) return "conflict";
        if (p.receiver != null && new BuildConfig(layout).linkError(g) != null) return "receiver";
        selected.put(p.tile, g);
        for (var req : g.block.requirements)
            spent.merge(req.item, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
        return null;
    }

    private Jval solve(JsonValue plans) {
        surveyDamage();
        collect(plans);
        String source = ghosts.isEmpty() ? known == 0 ? "none" : "plans" : known == 0 ? "team" : "mixed";
        result.put("source", source).put("team_records", ghosts.size()).put("known_records", known)
            .put("damaged_count", damagedCount).put("damaged", damaged).put("skipped", skipped).put("skip_reasons", reasons);
        var core = player.bestCore();
        if (core == null || core.team != player.team() || !core.isValid()) return result.put("error", "no_core");
        if (source.equals("none")) return result.put("error", "no_data");
        if (player.dead() || !player.unit().canBuild()) return result.put("error", "no_builder");
        var ordered = new ArrayList<>(missing.values());
        ordered.sort(Comparator.comparingInt(RepairPlanner::priority)
            .thenComparingLong(p -> distance(p.goal.x, p.goal.y)));
        Set<Tile> visited = new HashSet<>();
        for (var p : ordered) select(p, visited);
        if (selected.isEmpty()) return result.put("error", "no_repairs");

        Jval request = newObject().put("plans", newArray()).put("allow_merge", allowMerge);
        Jval sources = newArray();
        for (Tile t : selected.keySet()) {
            request.get("plans").add(read(missing.get(t).json));
            sources.add(ghosts.contains(t) ? "team" : "plans");
        }
        var validation = read(ConstructionTask.validate(new JsonReader().parse(request.toString(Jformat.plain))));
        result.put("validation", validation);
        if (!validation.getBool("ok", false)) return result.put("error", "validation_failed");
        return result.put("ok", true).put("batch_ready", true).put("plans", request.get("plans")).put("plan_sources", sources);
    }
}
