package mcp;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.*;

import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 仅在游戏主线程使用。每次原版 Logic 消费队列前核对本批目标。 */
final class ConstructionTask {
    private static final int MAX_RETRIES = 2;
    private static final long RETRY_MS = 1_000, TIMEOUT_MS = 60_000;
    private static ConstructionTask current;
    private static long sequence;

    private final Unit owner = player.unit();
    private final int ownerId = owner.id;
    private final Team team = player.team();
    private final Tile origin = world.tile(0, 0);
    private final boolean networked = net.client();
    private final List<ConstructionPlan> plans = new ArrayList<>();
    private final List<ConstructionPlan> batch = new ArrayList<>();
    private final int batchSize;
    private final boolean allowMerge;
    private long id, lastProgress;
    private String status = "running", reason, failure;
    private int retries;

    private ConstructionTask(JsonValue args) {
        batchSize = args.has("batch_size") ? ConstructionPlan.integer(args.get("batch_size")) : 8;
        if (batchSize < 1 || batchSize > 64) throw new IllegalArgumentException("batch_size must be 1..64");
        allowMerge = args.getBoolean("allow_merge", false);
        JsonValue array = args.get("plans");
        if (array == null || !array.isArray() || array.size < 1 || array.size > 1024) {
            throw new IllegalArgumentException("expected 1..1024 plans");
        }
        for (JsonValue p : array) {
            try {
                plans.add(new ConstructionPlan(plans.size(), p));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("plan[" + plans.size() + "]: " + e.getMessage());
            }
        }
    }

    static String validate(JsonValue args) {
        return prepare(args, true);
    }

    static String execute(JsonValue args) {
        return prepare(args, false);
    }

    private static String prepare(JsonValue args, boolean preview) {
        if (args == null || !args.isObject()) return error("expected arguments");
        for (String flag : List.of("dry_run", "allow_merge")) {
            if (args.has(flag) && !args.get(flag).isBoolean()) return error("expected boolean " + flag);
        }
        preview |= args.getBoolean("dry_run", false);
        if (!preview && current != null && current.running()) return error("construction already running");
        if (!state.isGame() || player == null || player.dead() || !player.unit().canBuild()) {
            return error("requires an active builder");
        }
        ConstructionTask task;
        try {
            task = new ConstructionTask(args);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
        List<ConstructionPlan> pending = task.plans.stream().filter(p -> !p.verified).toList();
        for (var p : pending) {
            String issue = p.conflict();
            if (issue != null) return error("plan[" + p.index + "]: " + issue);
        }
        // 已建目标不再计费，但仍参与整单占地和物流冲突检查。
        if (pending.size() != task.plans.size()) {
            var errors = BuildSafety.check(task.plans.stream().map(p -> p.goal).toList(), task.allowMerge);
            if (!errors.isEmpty()) return error(errors.get(0));
        }
        JsonValue check = task.submit(pending, true);
        if (!check.getBoolean("ok")) return json(check);
        task.batch.addAll(pending.subList(0, Math.min(task.batchSize, pending.size())));
        if (preview) {
            if (task.batch.size() < pending.size()) {
                JsonValue first = task.submit(task.batch, true);
                if (!first.getBoolean("ok")) return json(first);
            }
            check.addChild("batch_size", new JsonValue(task.batchSize));
            check.addChild("total", new JsonValue(task.plans.size()));
            check.addChild("completed", new JsonValue(task.plans.size() - pending.size()));
            return json(check);
        }
        if (task.batch.isEmpty()) {
            task.status = "completed";
        } else {
            JsonValue result = task.submit(task.batch, false);
            if (!result.getBoolean("ok")) return json(result);
        }
        task.lastProgress = now();
        task.id = ++sequence;
        current = task;
        return task.report();
    }

    // BuildTools 原子校验后按输入顺序追加。只持有本次新增的计划对象，不按坐标认领。
    private JsonValue submit(List<ConstructionPlan> targets, boolean preview) {
        var input = new StringJoiner(",", "{\"dry_run\":" + preview + ",\"allow_merge\":" + allowMerge + ",\"plans\":[", "]}");
        for (var p : targets) input.add(p.json);
        int start = owner.plans.size;
        var reader = new JsonReader();
        JsonValue result = reader.parse(BuildTools.batchBuild(reader.parse(input.toString())));
        if (!preview && result.getBoolean("ok")) {
            for (var p : targets) {
                p.queued = owner.plans.get(start++);
                p.missingSince = -1;
            }
        }
        return result;
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    static void tick() {
        tick(now());
    }

    static void tick(long time) {
        if (current == null) return;
        if (!state.isGame() || player == null || world.tile(0, 0) != current.origin
            || player.team() != current.team || (current.networked && !net.client())) {
            reset();
        } else if (current.running()) {
            if (player.dead() || player.unit() != current.owner || current.owner.id != current.ownerId
                || current.owner.team != current.team || !current.owner.canBuild()) {
                current.stop("invalidated", "builder changed or unavailable");
            } else {
                current.update(time);
            }
        }
    }

    private void update(long time) {
        for (var it = batch.iterator(); it.hasNext();) {
            var p = it.next();
            if (p.built()) {
                p.verified = true;
                release(p);
                it.remove();
                lastProgress = time;
                continue;
            }
            String issue = p.conflict();
            if (issue != null) {
                stop("blocked", "plan[" + p.index + "]: " + issue);
                return;
            }
            if (p.tile.build instanceof ConstructBuild c && c.progress > p.progress) {
                p.progress = c.progress;
                lastProgress = time;
            }
            if (owner.plans.contains(p.queued, true)) {
                p.missingSince = -1;
                continue;
            }
            // 联机时队列消失可能先于地图同步，留出回读时间后才重试。
            if (p.missingSince == -1) p.missingSince = time;
            if (time - p.missingSince < RETRY_MS || time - lastProgress >= TIMEOUT_MS) continue;
            if (p.retries >= MAX_RETRIES) {
                stop("blocked", "plan[" + p.index + "]: retry limit reached");
                return;
            }
            if (!enqueue(List.of(p))) return;
            p.retries++;
            retries++;
        }
        if (!batch.isEmpty()) {
            if (time - lastProgress >= TIMEOUT_MS) stop("timed_out", "no construction progress for 60s");
            return;
        }
        // 批次交接和最终验收时重新核对前面已建的目标。
        for (var p : plans) {
            if (p.built()) {
                p.verified = true;
            } else if (p.verified || batch.size() < batchSize) {
                String issue = p.conflict();
                if (issue != null) {
                    stop("blocked", "plan[" + p.index + "]: " + issue);
                    return;
                }
                batch.add(p);
            }
        }
        if (batch.isEmpty()) stop("completed", null);
        else enqueue(batch);
    }

    private boolean enqueue(List<ConstructionPlan> targets) {
        JsonValue result = submit(targets, false);
        if (result.getBoolean("ok")) return true;
        failure = json(result);
        stop("blocked", result.has("errors") ? result.get("errors").getString(0) : result.getString("error"));
        return false;
    }

    private void release(ConstructionPlan p) {
        if (p.queued != null) owner.plans.remove(p.queued, true);
        p.queued = null;
    }

    private void stop(String status, String reason) {
        for (var p : batch) release(p);
        batch.clear();
        this.status = status;
        this.reason = reason;
    }

    private boolean running() {
        return status.equals("running");
    }

    static void reset() {
        if (current != null) current.stop("cancelled", "reset");
        current = null;
    }

    static String inspect(JsonValue args) {
        if (current == null) return "{\"ok\":true,\"state\":\"idle\",\"queued\":0}";
        if (!current.matches(args)) return error("task_id mismatch");
        return current.report();
    }

    private boolean matches(JsonValue args) {
        return args == null || (args.isObject() && (!args.has("task_id")
            || (args.get("task_id").isLong() && args.getLong("task_id") == id)));
    }

    static String cancel(JsonValue args) {
        if (current == null || !current.running()) return error("no running construction");
        if (!current.matches(args)) return error("task_id mismatch");
        current.stop("cancelled", "cancelled by caller");
        return current.report();
    }

    private String report() {
        int completed = 0, queued = 0;
        StringJoiner details = new StringJoiner(",", "[", "]");
        for (var p : plans) {
            if (p.built()) completed++;
            boolean inQueue = p.queued != null && owner.plans.contains(p.queued, true);
            if (inQueue) queued++;
            details.add(p.describe(inQueue));
        }
        return "{\"ok\":true,\"task_id\":" + id + ",\"state\":" + quote(status) + ",\"reason\":" + quote(reason)
            + ",\"failure\":" + failure + ",\"total\":" + plans.size() + ",\"completed\":" + completed
            + ",\"remaining\":" + (plans.size() - completed) + ",\"batch_size\":" + batchSize
            + ",\"queued\":" + queued + ",\"retries\":" + retries + ",\"plans\":" + details + "}";
    }

    private static String json(JsonValue value) {
        return value.toJson(arc.util.serialization.JsonWriter.OutputType.json);
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"queued\":0,\"error\":" + quote(reason) + "}";
    }
}
