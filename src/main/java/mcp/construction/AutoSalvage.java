package mcp.construction;

import arc.util.Time;
import arc.util.serialization.JsonValue;
import mcp.core.Args;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.*;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 仅在游戏主线程运行。一次回收限定在启动时选定的中立建筑集合内。 */
public final class AutoSalvage {
    private static final String EMPTY_ESTIMATE = estimateJson(Map.of());
    private final Deque<SalvageTarget> work = new ArrayDeque<>();
    private final Map<String, Integer> skipReasons = new LinkedHashMap<>();
    private Unit owner;
    private Team team;
    private int ownerId;
    private BuildPlan pending;
    private long deadline;
    private int removed, skipped, cancelled;
    private boolean paused;
    private String phase = "idle", reason, lastSkipped = "null";
    private String estimate = EMPTY_ESTIMATE;

    public String command(JsonValue args) {
        if (args == null) args = new JsonValue(JsonValue.ValueType.object);
        if (!args.isObject()) return error("expected object");
        Set<String> fields = new HashSet<>();
        for (JsonValue field : args) {
            if (field.name == null || !fields.add(field.name)) return error("invalid or duplicate argument");
            switch (field.name) {
                case "action" -> {
                    if (!field.isString()) return error("expected string action");
                }
                case "x", "y", "radius", "limit" -> {
                    if (!Args.isInt(field)) return error("expected integer " + field.name);
                }
                default -> { return error("unknown argument " + field.name); }
            }
        }
        String action = args.getString("action", "preview");
        if (action.equals("stop") || action.equals("status")) {
            if (fields.size() != 1) return error("stop and status accept only action");
            if (action.equals("stop")) stop();
            return "{\"ok\":true,\"salvage\":" + status() + "}";
        }
        if (!action.equals("preview") && !action.equals("start")) return error("expected preview, start, status or stop");
        if (!state.isGame() || player == null || player.dead() || !player.unit().canBuild() || !player.unit().type.flying)
            return error("requires an active flying builder");
        Unit u = player.unit();
        int cx = args.getInt("x", u.tileX()), cy = args.getInt("y", u.tileY());
        int radius = args.getInt("radius", 32), limit = args.getInt("limit", 20);
        if (args.has("x") != args.has("y") || world.tile(cx, cy) == null
            || radius < 0 || radius > 128 || limit < 1 || limit > 64) return error("invalid center, radius or limit");
        if (action.equals("start") && active()) return error("already running");

        List<SalvageTarget> found = new ArrayList<>();
        for (int x = Math.max(0, cx - radius); x <= Math.min(world.width() - 1, cx + radius); x++) {
            for (int y = Math.max(0, cy - radius); y <= Math.min(world.height() - 1, cy + radius); y++) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) > radius * radius) continue;
                Building b = world.build(x, y);
                if (b == null || b.team != Team.derelict || b.tileX() != x || b.tileY() != y) continue;
                var target = new SalvageTarget(b);
                if (target.invalid(u) == null) found.add(target);
            }
        }
        found.sort(Comparator.comparingDouble(r -> u.dst2(r.building())));
        List<SalvageTarget> selected = new ArrayList<>();
        Map<String, Integer> totals = new LinkedHashMap<>(), items = new LinkedHashMap<>();
        StringJoiner preview = new StringJoiner(",", "[", "]");
        for (var r : found) {
            items.clear();
            if (r.estimate(u, totals, items) == 0) continue;
            items.forEach((name, count) -> totals.merge(name, count, Integer::sum));
            selected.add(r);
            preview.add("{\"block\":" + quote(r.block().name) + ",\"x\":" + r.x() + ",\"y\":" + r.y()
                + "," + estimateJson(items) + "}");
            if (selected.size() == limit) break;
        }
        String batch = estimateJson(totals);
        if (action.equals("start")) {
            reset();
            work.addAll(selected);
            estimate = batch;
            if (active()) {
                owner = u;
                ownerId = u.id;
                team = u.team;
                phase = "running";
            } else {
                phase = "completed";
                reason = "no_targets";
            }
        }
        return "{\"ok\":true,\"found\":" + found.size() + ",\"selected\":" + preview + "," + batch
            + ",\"salvage\":" + status() + "}";
    }

    private static String counts(Map<String, Integer> values) {
        var result = new StringJoiner(",", "{", "}");
        values.forEach((name, count) -> result.add(quote(name) + ":" + count));
        return result.toString();
    }

    private static String estimateJson(Map<String, Integer> items) {
        return "\"estimated_items\":" + items.values().stream().mapToLong(Integer::longValue).sum()
            + ",\"estimated_by_item\":" + counts(items);
    }

    private static String error(String text) {
        return "{\"ok\":false,\"error\":" + quote(text) + "}";
    }

    public String status() {
        var r = work.peek();
        return "{\"state\":" + quote(paused ? "paused" : phase) + ",\"reason\":" + quote(reason)
            + ",\"active\":" + active() + ",\"paused\":" + paused + ",\"pending\":" + (pending != null)
            + ",\"remaining\":" + work.size() + ",\"removed\":" + removed + ",\"skipped\":" + skipped
            + ",\"cancelled\":" + cancelled + ",\"skip_reasons\":" + counts(skipReasons)
            + ",\"last_skipped\":" + lastSkipped + "," + estimate + ",\"actual_items\":null"
            + ",\"target\":" + (r == null ? "null" : "[" + r.x() + "," + r.y() + "]") + "}";
    }

    public boolean active() {
        return !work.isEmpty();
    }

    public boolean owns(BuildPlan plan) {
        return plan != null && plan == pending;
    }

    private void withdraw() {
        if (pending != null) owner.plans.remove(pending, true);
        pending = null;
        deadline = 0;
    }

    private void finish(String end, String why) {
        withdraw();
        cancelled += work.size();
        work.clear();
        owner = null;
        ownerId = 0;
        team = null;
        paused = false;
        phase = end;
        reason = why;
    }

    public void stop() {
        if (active()) finish("stopped", "cancelled");
    }

    public void reset() {
        finish("idle", null);
        removed = skipped = cancelled = 0;
        skipReasons.clear();
        lastSkipped = "null";
        estimate = EMPTY_ESTIMATE;
    }

    private void advance(String issue) {
        withdraw();
        var r = work.remove();
        if (issue == null) {
            removed++;
        } else {
            skipped++;
            skipReasons.merge(issue, 1, Integer::sum);
            lastSkipped = "{\"x\":" + r.x() + ",\"y\":" + r.y() + ",\"reason\":" + quote(issue) + "}";
        }
        if (!active()) finish("completed", skipped == 0 ? null : "with_skips");
    }

    private boolean validOwner() {
        String issue;
        if (!state.isGame() || player == null) issue = "not_playing";
        else if (player.dead() || owner.dead) issue = "unit_dead";
        else if (player.unit() != owner || owner.id != ownerId || !owner.isValid()) issue = "unit_changed";
        else if (owner.team != team || player.team() != team) issue = "team_changed";
        else if (!owner.canBuild() || !owner.type.flying) issue = "cannot_build";
        else return true;
        finish("invalidated", issue);
        return false;
    }

    // 原版拆除计划仅记录坐标。每帧在 Logic 消费计划之前核对对象及拆除过渡状态。
    public void validate() {
        if (!active() || !validOwner() || pending == null) return;
        var r = work.peek();
        Building now = world.build(r.x(), r.y());
        if (now == null) advance(null);
        else if (!pending.breaking || pending.x != r.x() || pending.y != r.y()) advance("plan_changed");
        else if (!owner.plans.contains(pending, true)) advance("plan_lost");
        else if (Time.millis() >= deadline) advance("timeout");
        else if (now instanceof ConstructBuild c) {
            if (!r.continuing(c, owner)) advance("unverified_transition");
        } else {
            String issue = r.invalid(owner);
            if (issue != null) advance(issue);
        }
    }

    public void pause() {
        validate();
        if (!active() || paused) return;
        // 原建筑已转换为施工占位时，不签发第二个只含坐标的拆除计划。
        var r = work.peek();
        if (world.build(r.x(), r.y()) instanceof ConstructBuild) advance("partial");
        else withdraw();
        paused = active();
    }

    public Building approach(Unit u) {
        if (!active() || !validOwner() || u != owner || pending != null || !u.plans.isEmpty()) return null;
        paused = false;
        // 只复核队首，连续失效时分帧处理，避免重新扫描选区。
        var r = work.peek();
        String issue = r.invalid(u);
        if (issue != null) {
            advance(issue);
            return null;
        }
        if (!u.within(r.building(), u.type.buildRange * 0.65f)) return r.building();
        pending = new BuildPlan(r.x(), r.y());
        deadline = Time.millis() + 30000;
        u.addBuild(pending);
        return null;
    }
}
