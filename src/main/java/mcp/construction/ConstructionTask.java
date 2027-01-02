package mcp.construction;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Plans;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Unit;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.*;

import static mindustry.Vars.*;

/** 仅在游戏主线程使用。每次原版 Logic 消费队列前核对本批目标。 */
public final class ConstructionTask {
    private static final int MAX_RETRIES = 2, MAX_PENDING_TASKS = 16;
    private static final long RETRY_MS = 1_000, CONFIG_SYNC_MS = 2_000, TIMEOUT_MS = 60_000;
    private record QueuedOrder(long id, List<BuildPlan> goals, boolean allowMerge) {}
    private static final ArrayDeque<QueuedOrder> pendingQueue = new ArrayDeque<>();
    private static ConstructionTask current;
    private static long sequence;
    private static boolean suppressTaskReservations;

    static {
        Plans.registerExtraReservations(ConstructionTask::appendTaskReservations);
    }

    private static void appendTaskReservations(Map<Tile, BuildPlan> out) {
        if (suppressTaskReservations) return;
        if (current != null && (current.running() || current.resumable()) && current.sameGame()) {
            for (var p : current.plans) {
                if (p.built()) continue;
                markPlanFootprint(out, p.goal);
            }
        }
        if (!pendingQueue.isEmpty() && (current == null || current.sameGame())) {
            for (var order : pendingQueue) {
                for (var goal : order.goals) markPlanFootprint(out, goal);
            }
        }
    }

    private static void markPlanFootprint(Map<Tile, BuildPlan> out, BuildPlan p) {
        Tile t = p.tile();
        if (t == null) return;
        if (p.breaking && t.build != null) t = t.build.tile;
        t.getLinkedTilesAs(p.breaking ? t.block() : p.block, part -> out.putIfAbsent(part, p));
    }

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
    private long pausedAt, pausedMillis;
    private boolean paused;
    private String status = "running", reason;
    private Jval failure;
    private int retries, resumes;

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

    // 验证成功后才替换 current。沿用原目标及其场地快照，不把中断期间的变化当成新基线。
    private ConstructionTask(ConstructionTask previous) {
        id = previous.id;
        batchSize = previous.batchSize;
        allowMerge = previous.allowMerge;
        plans.addAll(previous.plans);
        retries = previous.retries;
        resumes = previous.resumes + 1;
    }

    private ConstructionTask(List<BuildPlan> goals, boolean allowMerge) {
        batchSize = 8;
        this.allowMerge = allowMerge;
        if (goals == null || goals.isEmpty() || goals.size() > 1024) {
            throw new IllegalArgumentException("expected 1..1024 plans");
        }
        for (BuildPlan goal : goals) {
            try {
                plans.add(new ConstructionPlan(plans.size(), goal));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("plan[" + plans.size() + "]: " + e.getMessage());
            }
        }
    }

    private ConstructionTask(long id, boolean allowMerge, String reason, Jval failure) {
        this.id = id;
        this.batchSize = 8;
        this.allowMerge = allowMerge;
        this.status = "blocked";
        this.reason = reason;
        this.failure = failure;
    }

    private void validateBridges() {
        if (plans.stream().noneMatch(p -> p.receiver != null)) return;
        var config = new BuildConfig(plans.stream().map(p -> p.goal).toList());
        Map<Tile, ConstructionPlan> byTile = new HashMap<>();
        for (var p : plans) byTile.put(p.tile, p);
        Set<ConstructionPlan> checked = new HashSet<>();
        for (var start : plans) {
            if (start.receiver == null || checked.contains(start)) continue;
            Set<ConstructionPlan> path = new HashSet<>();
            for (var p = start; p != null && p.receiver != null && !checked.contains(p);) {
                if (!path.add(p)) throw new IllegalArgumentException("plan[" + p.index + "]: cyclic bridge_to");
                String error = config.linkError(p.goal);
                if (error != null) throw new IllegalArgumentException("plan[" + p.index + "]: " + error);
                if (!byTile.containsKey(p.receiver) && !p.receiverReady()) {
                    throw new IllegalArgumentException("plan[" + p.index + "]: bridge_to requires a built or in-task receiver");
                }
                p = byTile.get(p.receiver);
            }
            checked.addAll(path);
        }
    }

    // 同批中的原版计划可能被重排，发送端必须等接收端实际落成后才能入队。
    private void selectBatch(List<ConstructionPlan> pending) {
        for (var p : pending) {
            if (p.receiverReady()) batch.add(p);
            if (batch.size() == batchSize) break;
        }
    }

    public static String validate(JsonValue args) {
        return Plans.toJson(prepare(args, true));
    }

    public static Jval validatePlans(List<BuildPlan> plans, boolean allowMerge) {
        if (!BuildTools.activeBuilder()) return errorJval("requires an active builder");
        ConstructionTask task;
        try {
            task = new ConstructionTask(plans, allowMerge);
        } catch (IllegalArgumentException e) {
            return errorJval(e.getMessage());
        }
        return start(task, true);
    }

    public static String execute(JsonValue args) {
        return Plans.toJson(prepare(args, false));
    }

    public static Jval executeOrQueue(List<BuildPlan> goals, boolean allowMerge) {
        if (!BuildTools.activeBuilder()) return errorJval("requires an active builder");
        if (current != null && current.resumable()) {
            return errorJval("construction interrupted; resume or cancel task " + current.id + " first");
        }
        if (goals == null || goals.isEmpty() || goals.size() > 1024) {
            return errorJval("expected 1..1024 plans");
        }
        if (current != null && current.running()) {
            if (pendingQueue.size() >= MAX_PENDING_TASKS) {
                return errorJval("construction queue full (max " + MAX_PENDING_TASKS + " pending tasks)");
            }
            long qid = ++sequence;
            pendingQueue.addLast(new QueuedOrder(qid, List.copyOf(goals), allowMerge));
            return Jval.newObject()
                .put("ok", true)
                .put("task_id", qid)
                .put("state", "queued")
                .put("queue_position", pendingQueue.size())
                .put("pending_tasks", pendingQueue.size())
                .put("active_task_id", current.id)
                .put("total", goals.size())
                .put("queued", 0);
        }
        ConstructionTask task;
        try {
            task = new ConstructionTask(goals, allowMerge);
        } catch (IllegalArgumentException e) {
            return errorJval(e.getMessage());
        }
        return start(task, false);
    }

    public static Jval attachExecution(Jval target, List<BuildPlan> goals, boolean allowMerge) {
        Jval exec = executeOrQueue(goals, allowMerge);
        boolean ok = exec.getBool("ok", false);
        target.put("dry_run", false).put("executed", ok).put("plans_count", goals.size());
        if (ok) {
            target.put("task_id", exec.getLong("task_id", 0))
                .put("task_state", exec.getString("state", "running"))
                .put("queued", exec.getInt("queued", 0))
                .put("pending_tasks", pendingQueue.size())
                .put("plans", Jval.newArray());
            if (exec.has("queue_position")) target.put("queue_position", exec.getInt("queue_position", 0));
        } else {
            target.put("ok", false).put("error", exec.getString("error", "execution failed"));
        }
        return target;
    }

    public static String resume(JsonValue args) {
        if (current == null || !current.resumable() || !current.sameGame()) return error("no resumable construction");
        if (args == null || !args.isObject() || args.size != 1 || !args.has("task_id") || !current.matches(args)) {
            return error("expected only the interrupted task_id");
        }
        if (!BuildTools.activeBuilder()) return error("requires an active builder");
        if (player.bestCore() == null && !state.rules.infiniteResources && !current.team.rules().infiniteResources) {
            return error("requires a core to resume construction");
        }
        boolean prev = suppressTaskReservations;
        suppressTaskReservations = true;
        try {
            return Plans.toJson(start(new ConstructionTask(current), false));
        } finally {
            suppressTaskReservations = prev;
        }
    }

    private static Jval prepare(JsonValue args, boolean preview) {
        if (args == null || !args.isObject()) return errorJval("expected arguments");
        if (args.has("config_item") || args.has("bridge_to") || args.has("config_unit") || args.has("config_logic")) {
            return errorJval("configuration belongs inside individual plans");
        }
        for (String flag : List.of("dry_run", "allow_merge")) {
            if (args.has(flag) && !args.get(flag).isBoolean()) return errorJval("expected boolean " + flag);
        }
        preview |= args.getBoolean("dry_run", false);
        if (!preview && current != null && current.running()) return errorJval("construction already running");
        if (!preview && current != null && current.resumable()) {
            return errorJval("construction interrupted; resume or cancel task " + current.id + " first");
        }
        if (!BuildTools.activeBuilder()) return errorJval("requires an active builder");
        ConstructionTask task;
        try {
            task = new ConstructionTask(args);
        } catch (IllegalArgumentException e) {
            return errorJval(e.getMessage());
        }
        return start(task, preview);
    }

    private static Jval start(ConstructionTask task, boolean preview) {
        try {
            task.validateBridges();
        } catch (IllegalArgumentException e) {
            return errorJval(e.getMessage());
        }
        List<ConstructionPlan> pending = task.plans.stream().filter(p -> !p.built()).toList();
        for (var p : pending) {
            String issue = p.conflict();
            if (issue != null) {
                return Jval.newObject().put("ok", false).put("queued", 0)
                    .put("error", "plan[" + p.index + "]: " + issue)
                    .put("plan", p.describeJval(false));
            }
        }
        // 已建目标不再计费，但仍参与整单占地和物流冲突检查。
        if (pending.size() != task.plans.size()) {
            var errors = BuildSafety.check(task.plans.stream().map(p -> p.goal).toList(), task.allowMerge);
            if (!errors.isEmpty()) return errorJval(errors.get(0));
        }
        BuildTools.BatchResult check = task.submit(pending, true);
        if (!check.ok()) return check.toJval();
        task.selectBatch(pending);
        if (task.batch.isEmpty() && !pending.isEmpty()) return errorJval("bridge_to receiver unavailable");
        if (preview) {
            if (task.batch.size() < pending.size()) {
                BuildTools.BatchResult first = task.submit(task.batch, true);
                if (!first.ok()) return first.toJval();
            }
            return check.toJval()
                .put("batch_size", task.batchSize)
                .put("total", task.plans.size())
                .put("completed", task.plans.size() - pending.size());
        }
        if (task.batch.isEmpty()) {
            task.status = "completed";
        } else {
            BuildTools.BatchResult result = task.submit(task.batch, false);
            if (!result.ok()) return result.toJval();
        }
        for (var p : task.plans) p.checkpoint();
        task.lastProgress = now();
        if (task.id == 0) task.id = ++sequence;
        current = task;
        return task.reportJval();
    }

    // BuildTools 原子校验后按输入顺序追加。只持有本次新增的计划对象，不按坐标认领。
    private BuildTools.BatchResult submit(List<ConstructionPlan> targets, boolean preview) {
        List<BuildPlan> goals = targets.stream().map(p -> p.goal).toList();
        int start = owner.plans.size;
        boolean prev = suppressTaskReservations;
        if (!preview) suppressTaskReservations = true;
        BuildTools.BatchResult result;
        try {
            result = BuildTools.submitPlans(goals, allowMerge, preview);
        } finally {
            suppressTaskReservations = prev;
        }
        if (!preview && result.ok()) {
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

    public static void tick() {
        tick(now());
    }

    static void tick(long time) {
        if (current == null) return;
        if (!current.sameGame()) {
            reset();
        } else if (current.running()) {
            if (player.dead() || player.unit() != current.owner || current.owner.id != current.ownerId
                || current.owner.team != current.team || !current.owner.canBuild()) {
                for (var p : current.plans) p.checkpoint();
                current.stop("invalidated", "builder changed or unavailable");
            } else if (!current.owner.updateBuilding) {
                if (!current.paused) current.pausedAt = time;
                current.paused = true;
            } else {
                // 进度、配置同步和重试共用有效施工时间，暂停不能重置已花费的预算。
                if (current.paused) current.pausedMillis += time - current.pausedAt;
                current.paused = false;
                current.update(time - current.pausedMillis);
                while (current != null && "completed".equals(current.status) && !pendingQueue.isEmpty()) {
                    startQueued(pendingQueue.pollFirst());
                }
            }
        }
    }

    private static void startQueued(QueuedOrder next) {
        ConstructionTask nextTask;
        try {
            nextTask = new ConstructionTask(next.goals, next.allowMerge);
        } catch (IllegalArgumentException e) {
            current = new ConstructionTask(next.id, next.allowMerge, e.getMessage(), errorJval(e.getMessage()));
            return;
        }
        nextTask.id = next.id;
        boolean prev = suppressTaskReservations;
        suppressTaskReservations = true;
        Jval res;
        try {
            res = start(nextTask, false);
        } finally {
            suppressTaskReservations = prev;
        }
        if (!res.getBool("ok", false)) {
            current = new ConstructionTask(next.id, next.allowMerge,
                res.getString("error", "queued task failed"), res);
        }
    }

    private boolean sameGame() {
        return state.isGame() && !state.gameOver && player != null && player.team() == team
            && world.tile(0, 0) == origin && net.client() == networked;
    }

    private void update(long time) {
        for (var it = batch.iterator(); it.hasNext();) {
            var p = it.next();
            if (p.built()) {
                p.verified = true;
                p.configSince = -1;
                release(p);
                it.remove();
                lastProgress = time;
                continue;
            }
            if (p.placed()) {
                // 地图落成和配置可能分帧同步。撤下原计划，等待期间禁止重建或改写配置。
                release(p);
                if (p.configSince == -1) p.configSince = lastProgress = time;
                if (time - p.configSince < CONFIG_SYNC_MS) continue;
            } else if (!p.receiverReady()) {
                stop("blocked", "plan[" + p.index + "]: bridge_to receiver changed");
                return;
            }
            String issue = p.conflict();
            if (issue != null) {
                stop("blocked", "plan[" + p.index + "]: " + issue);
                return;
            }
            if (p.tile.build instanceof ConstructBuild c && c.progress > p.progress) {
                p.checkpoint();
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
        boolean complete = true;
        for (var p : plans) {
            if (p.built()) {
                p.verified = true;
            } else {
                complete = false;
                String issue = p.conflict();
                if (issue != null) {
                    stop("blocked", "plan[" + p.index + "]: " + issue);
                    return;
                }
            }
        }
        if (complete) {
            stop("completed", null);
            return;
        }
        selectBatch(plans.stream().filter(p -> !p.verified).toList());
        if (batch.isEmpty()) stop("blocked", "bridge_to receiver unavailable");
        else enqueue(batch);
    }

    private boolean enqueue(List<ConstructionPlan> targets) {
        BuildTools.BatchResult result = submit(targets, false);
        if (result.ok()) return true;
        failure = result.toJval();
        stop("blocked", !result.errors().isEmpty() ? result.errors().get(0) : result.error());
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

    private boolean resumable() {
        return status.equals("invalidated");
    }

    public static void reset() {
        pendingQueue.clear();
        if (current != null) current.stop("cancelled", "reset");
        current = null;
    }

    public static String inspect(JsonValue args) {
        if (current == null || !current.sameGame()) return "{\"ok\":true,\"state\":\"idle\",\"queued\":0}";
        if (!current.matches(args)) return error("task_id mismatch");
        return current.report();
    }

    public static String statusSummary() {
        if (current == null || !current.sameGame()) {
            return "{\"state\":\"idle\",\"task_id\":null,\"completed\":0,\"total\":0,\"remaining\":0,\"queued\":0,\"pending_tasks\":0,\"resumable\":false,\"paused\":false}";
        }
        int completed = 0, queued = 0;
        for (var p : current.plans) {
            if (p.built()) completed++;
            if (p.queued != null && current.owner.plans.contains(p.queued, true)) queued++;
        }
        Jval out = Jval.newObject()
            .put("state", current.status)
            .put("task_id", current.id)
            .put("completed", completed)
            .put("total", current.plans.size())
            .put("remaining", current.plans.size() - completed)
            .put("queued", queued)
            .put("pending_tasks", pendingQueue.size())
            .put("resumable", current.resumable())
            .put("paused", current.running() && !current.owner.updateBuilding);
        return Plans.toJson(Plans.putNullable(out, "reason", current.reason));
    }

    private boolean matches(JsonValue args) {
        return args == null || (args.isObject() && (!args.has("task_id")
            || (args.get("task_id").isLong() && args.getLong("task_id") == id)));
    }

    public static String cancel(JsonValue args) {
        if (current == null || !current.sameGame() || !(current.running() || current.resumable())) {
            return error("no active construction");
        }
        if (!current.matches(args)) return error("task_id mismatch");
        pendingQueue.clear();
        current.stop("cancelled", "cancelled by caller");
        return current.report();
    }

    private String report() {
        return Plans.toJson(reportJval());
    }

    private Jval reportJval() {
        int completed = 0, queued = 0;
        Jval details = Jval.newArray();
        for (var p : plans) {
            if (p.built()) completed++;
            boolean inQueue = p.queued != null && owner.plans.contains(p.queued, true);
            if (inQueue) queued++;
            details.add(p.describeJval(inQueue));
        }
        Jval out = Jval.newObject().put("ok", true).put("task_id", id).put("state", status);
        Plans.putNullable(out, "reason", reason);
        out.put("unit_id", ownerId);
        if (player.dead()) out.put("current_unit_id", Jval.NULL);
        else out.put("current_unit_id", player.unit().id);
        out.put("resumable", resumable()).put("resumes", resumes)
            .put("construction_paused", running() && !owner.updateBuilding)
            .put("failure", failure == null ? Jval.NULL : failure)
            .put("total", plans.size()).put("completed", completed)
            .put("remaining", plans.size() - completed).put("batch_size", batchSize)
            .put("queued", queued).put("pending_tasks", pendingQueue.size()).put("retries", retries).put("plans", details);
        return out;
    }

    private static Jval errorJval(String reason) {
        return Plans.putNullable(Jval.newObject().put("ok", false).put("queued", 0), "error", reason);
    }

    private static String error(String reason) {
        return Plans.toJson(errorJval(reason));
    }
}
