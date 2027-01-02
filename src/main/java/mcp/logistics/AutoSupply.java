package mcp.logistics;

import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Unit;
import mindustry.type.Item;

import java.util.HashSet;
import java.util.Set;

import static mindustry.Vars.*;

/** 单个主线程运输任务。驱动器独占移动控制，本模块只发送原版玩家请求。 */
public final class AutoSupply {
    private static final long TIMEOUT = 120_000, FEEDBACK = 8_000;
    private static final int MAX_RECHECKS = 3;
    private static final Set<String> FIELDS = Set.of("action", "item", "x", "y", "amount", "reserve");

    interface Requests {
        boolean connected();
        long now();
        void take(Building core, Item item, int count);
        void deposit(Building target);
    }

    public AutoSupply() {
        this(new Requests() {
            // 离线 Call 会直接执行 InputHandler，不能让断线后的任务进入该路径。
            public boolean connected() { return net != null && net.client(); }
            public long now() { return System.nanoTime() / 1_000_000; }
            public void take(Building core, Item item, int count) { Call.requestItem(player, core, item, count); }
            public void deposit(Building target) { Call.transferInventory(player, target); }
        });
    }

    AutoSupply(Requests requests) {
        this.requests = requests;
    }

    private enum Phase { idle, to_core, withdrawing, to_target, depositing, completed, stopped, failed }

    private final Requests requests;
    private SupplyOrder order;
    private Phase phase = Phase.idle;
    private String reason;
    private boolean paused, protectCargo;
    private int delivered, cargo, requested, stockBefore, rechecks;
    private long deadline, feedbackUntil, nextRequest;

    private String handleCommand(JsonValue args, boolean startOnly) {
        if (args == null || !args.isObject()) return "invalid_arguments";
        Set<String> seen = new HashSet<>();
        for (JsonValue field : args) {
            if (field.name == null || !FIELDS.contains(field.name) || !seen.add(field.name)) return "invalid_field";
        }
        JsonValue op = args.get("action");
        String action = op == null ? "preview" : op.isString() ? op.asString() : "";
        if (!action.equals("start")) return startOnly ? "invalid_action" : null;
        if (active()) return "already_running";
        if (!ready() || player.dead()) return "no_player";
        SupplyOrder plan;
        try {
            plan = new SupplyOrder(args);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        order = plan;
        protectCargo = false;
        deadline = requests.now() + TIMEOUT;
        delivered = cargo = requested = rechecks = 0;
        reason = null;
        paused = false;
        phase = Phase.to_core;
        return null;
    }

    String startDirect(JsonValue args) {
        return handleCommand(args, true);
    }

    public String command(JsonValue args) {
        if (args == null || !args.isObject()) return error("invalid_arguments");
        Set<String> seen = new HashSet<>();
        for (JsonValue field : args) {
            if (field.name == null || !FIELDS.contains(field.name) || !seen.add(field.name)) return error("invalid_field");
        }
        JsonValue op = args.get("action");
        String action = op == null ? "preview" : op.isString() ? op.asString() : "";
        switch (action) {
            case "status", "stop" -> {
                if (args.size != 1) return error("unexpected_arguments");
                if (action.equals("stop")) stop();
                return status();
            }
            case "start" -> {
                String err = handleCommand(args, true);
                return err != null ? error(err) : status();
            }
            case "preview" -> {
                if (!ready() || player.dead()) return error("no_player");
                SupplyOrder plan;
                try {
                    plan = new SupplyOrder(args);
                } catch (IllegalArgumentException e) {
                    return error(e.getMessage());
                }
                return plan.describe().put("ok", true).put("phase", "preview")
                    .put("active", active()).toString(Jval.Jformat.plain);
            }
            default -> { return error("invalid_action"); }
        }
    }

    private boolean ready() {
        return requests.connected() && state != null && state.isPlaying() && !state.isEditor()
            && !state.gameOver && world != null && player != null;
    }

    private String error(String code) {
        Jval out = Jval.newObject().put("ok", false).put("error", code).put("active", active());
        if ("cargo_not_empty".equals(code) && player != null && player.unit() != null && player.unit().stack.amount > 0) {
            var u = player.unit();
            out.put("cargo_item", u.stack.item == null ? "" : u.stack.item.name)
                .put("cargo_amount", u.stack.amount);
            var core = u.closestCore();
            if (core != null) {
                out.put("hint", "deposit cargo at core first via move_to(x=" + core.tileX() + ",y=" + core.tileY() + ")");
            }
        }
        return out.toString(Jval.Jformat.plain);
    }

    public boolean active() {
        return switch (phase) {
            case to_core, withdrawing, to_target, depositing -> true;
            default -> false;
        };
    }

    public void stop() {
        if (active()) finish(Phase.stopped, null);
    }

    // 取货请求在取消后仍可能到达。确认当前机体空载且反馈等待期已过，才交回采矿模块。
    public boolean reservesCargo(Unit u) {
        if (protectCargo && (order.unit != u || order.unitId != u.id
            || (u.stack.amount == 0 && requests.now() >= nextRequest))) protectCargo = false;
        return protectCargo;
    }

    boolean isToCore() { return phase == Phase.to_core; }
    boolean isCompleted() { return phase == Phase.completed; }
    boolean isFailed() { return phase == Phase.failed; }
    boolean isPaused() { return paused; }
    boolean isCargoProtected() { return protectCargo; }
    int deliveredCount() { return delivered; }
    String lastReason() { return reason; }

    Jval statusJval() {
        Jval result = order == null ? Jval.newObject() : order.describe();
        result.put("ok", true).put("active", active()).put("phase", phase.name()).put("cargo_protected", protectCargo)
            .put("paused", paused).put("delivered", delivered).put("rechecks", rechecks);
        if (reason != null) result.put("reason", reason);
        if (order != null) result.put("remaining", order.amount - delivered);
        if (phase == Phase.withdrawing) result.put("requested", requested);
        if (active()) result.put("confirmed_cargo", cargo);
        return result;
    }

    public String status() {
        return statusJval().toString(Jval.Jformat.plain);
    }

    public void reset() {
        protectCargo = false;
        order = null;
        phase = Phase.idle;
        reason = null;
        paused = false;
        delivered = cargo = requested = rechecks = 0;
        nextRequest = 0;
    }

    private void finish(Phase end, String why) {
        protectCargo = phase == Phase.withdrawing || phase == Phase.depositing || order.unit.stack.amount > 0;
        // 原版没有撤销或去重键。停止后也不要紧接着再取一批。
        if (phase == Phase.withdrawing || phase == Phase.depositing) {
            nextRequest = Math.max(nextRequest, feedbackUntil);
        }
        phase = end;
        reason = why;
        paused = false;
    }

    /** 暂停也要核对在途请求。只有调用前后都处于移动阶段时才允许本帧发出新请求。 */
    private boolean observe(Unit u, long now) {
        String invalid = !ready() ? "disconnected" : order.invalid(u);
        if (invalid == null && now >= deadline) invalid = "timeout";
        if (invalid == null && (phase == Phase.withdrawing || phase == Phase.depositing)
            && now >= feedbackUntil) invalid = "feedback_timeout";
        if (invalid != null) {
            finish(Phase.failed, invalid);
            return false;
        }
        int count = u.stack.amount;
        if (count < 0 || count > 0 && u.stack.item != order.item) {
            finish(Phase.failed, "cargo_changed");
            return false;
        }
        if (phase == Phase.withdrawing) {
            if (count > requested) finish(Phase.failed, "cargo_changed");
            else if (count > 0 && stockBefore - order.core.items.get(order.item) >= count) {
                cargo = count;
                phase = Phase.to_target;
            }
            return false;
        }
        if (phase == Phase.depositing) {
            if (count > cargo) finish(Phase.failed, "cargo_changed");
            else if (count < cargo && order.received(stockBefore, cargo - count)) {
                delivered += cargo - count;
                cargo = count;
                if (delivered == order.amount) phase = Phase.completed;
                else phase = cargo > 0 ? Phase.to_target : Phase.to_core;
            }
            return false;
        }
        if (count != cargo) {
            finish(Phase.failed, "cargo_changed");
            return false;
        }
        return true;
    }

    public void pause() {
        if (!active()) return;
        observe(order.unit, requests.now());
        paused = active();
    }

    public Position update(Unit u) {
        if (!active()) return null;
        long now = requests.now();
        boolean canMove = observe(u, now);
        paused = active() && (u.buildPlan() != null || u.mineTile != null || player.shooting);
        if (!canMove || paused) return null;

        boolean taking = phase == Phase.to_core;
        Building goal = taking ? order.core : order.target;
        if (!u.within(goal, itemTransferRange * 0.8f)) return goal;
        if (now < nextRequest || !player.within(goal, itemTransferRange)) return null;

        if (taking && delivered > 0 && cargo == 0 && order.room(order.amount - delivered) <= 0) {
            finish(Phase.completed, "target_full");
            return null;
        }
        // 每次发送前重算库存与容量。仅对尚未发出的受阻请求重试。
        int batch = taking ? order.batch(order.amount - delivered) : order.room(cargo);
        if (batch <= 0 || !taking && batch < cargo) {
            reason = taking && order.core.items.get(order.item) <= order.reserve ? "insufficient_stock" : "target_rejected";
            nextRequest = now + 1000;
            if (++rechecks > MAX_RECHECKS) finish(Phase.failed, reason);
            return null;
        }
        rechecks = 0;
        reason = null;
        nextRequest = now + Math.max(1000L, (long)(state.rules.itemDepositCooldown * 1000f + 200f));
        feedbackUntil = now + FEEDBACK;
        if (taking) {
            requested = batch;
            stockBefore = order.core.items.get(order.item);
            phase = Phase.withdrawing;
            requests.take(order.core, order.item, batch);
        } else {
            stockBefore = order.receivedStock();
            phase = Phase.depositing;
            requests.deposit(order.target);
        }
        return null;
    }
}
