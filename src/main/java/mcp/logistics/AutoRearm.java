package mcp.logistics;

import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.game.Team;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.type.UnitType;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static mindustry.Vars.*;

/** 主线程区域补弹。持续监测与独占机体分开，每次只向 AutoSupply 提交一批。 */
public final class AutoRearm {
    private static final Set<String> FIELDS = Set.of("action", "x", "y", "radius", "item", "items", "reserve");
    private static final long SCAN_MS = 1000;

    private final AutoSupply trip;
    private AutoSupply handoff;
    private final BooleanSupplier connected;
    private final LongSupplier clock;
    private RearmArea area;
    private RearmArea.Batch batch;
    private Jval scan;
    private Player owner;
    private Unit unit;
    private UnitType type;
    private Team team;
    private int playerId, unitId, last = -1;
    private long completed, delivered, nextScan;
    private String phase = "idle", reason;
    private boolean paused;

    public AutoRearm() {
        trip = new AutoSupply();
        connected = () -> net != null && net.client();
        clock = () -> System.nanoTime() / 1_000_000;
    }

    AutoRearm(AutoSupply.Requests requests) {
        trip = new AutoSupply(requests);
        connected = requests::connected;
        clock = requests::now;
    }

    public boolean active() { return trip.active(); }
    public boolean enabled() { return unit != null; }
    public boolean reservesCargo(Unit current) { return trip.reservesCargo(current); }

    private boolean ready() {
        return connected.getAsBoolean() && state != null && state.isPlaying() && !state.isEditor()
            && !state.gameOver && world != null && player != null;
    }

    private static CoreBuild core(Unit u) {
        CoreBuild c = u.closestCore();
        return c != null && c.team == u.team && c.items != null && c.isValid() && c.interactable(u.team)
            && world.build(c.tileX(), c.tileY()) == c ? c : null;
    }

    private String error(String code) {
        return Jval.newObject().put("ok", false).put("error", code).put("enabled", enabled())
            .put("active", active()).toString(Jval.Jformat.plain);
    }

    public String command(JsonValue args) {
        if (args == null || !args.isObject()) return error("invalid_arguments");
        Set<String> seen = new HashSet<>();
        for (JsonValue field : args) {
            if (field.name == null || !FIELDS.contains(field.name) || !seen.add(field.name)) return error("invalid_field");
        }
        JsonValue op = args.get("action");
        String action = op == null ? "preview" : op.isString() ? op.asString() : "";
        if (action.equals("status") || action.equals("stop")) {
            if (args.size != 1) return error("unexpected_arguments");
            if (action.equals("stop")) stop();
            return status();
        }
        boolean start = action.equals("start");
        if (!start && !action.equals("preview")) return error("invalid_action");
        if (start && enabled()) return error("already_running");
        if (!ready() || player.dead()) return error("no_player");
        Unit u = player.unit();
        if (u.controller() != player || u.team != player.team() || !u.type.flying || u.itemCapacity() <= 0)
            return error("invalid_unit");
        if (u.stack.amount != 0) {
            CoreBuild c = core(u);
            Jval out = Jval.newObject().put("ok", false).put("error", "cargo_not_empty")
                .put("cargo_item", u.stack.item == null ? null : u.stack.item.name)
                .put("cargo_amount", u.stack.amount)
                .put("enabled", enabled()).put("active", active());
            if (c != null) {
                out.put("hint", "fly to core via move_to(x=" + c.tileX() + ",y=" + c.tileY()
                    + ") to deposit cargo before starting rearm_turrets");
            }
            return out.toString(Jval.Jformat.plain);
        }
        CoreBuild source = core(u);
        if (source == null) return error("no_core");
        RearmArea candidate;
        try {
            candidate = RearmArea.parse(args);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
        var preview = candidate.scan(u, source, -1).describe();
        if (!start) return candidate.describe().put("ok", true).put("phase", "preview").put("enabled", enabled())
            .put("active", active()).put("scan", preview).toString(Jval.Jformat.plain);
        if (handoff != null && (handoff.active() || handoff.reservesCargo(u))) return error("supply_busy");
        if (reservesCargo(u)) return error("cargo_protected");

        handoff = null;
        area = candidate;
        scan = preview;
        owner = player;
        playerId = owner.id;
        unit = u;
        unitId = u.id;
        team = u.team;
        type = u.type;
        completed = delivered = 0;
        last = -1;
        phase = "watching";
        reason = null;
        nextScan = clock.getAsLong();
        return status();
    }

    /** 手动定点运输可抢占尚未取货的行程。失败、查询和预览不得撤销原任务。 */
    public String supplyCommand(AutoSupply manual, JsonValue args) {
        if (args == null || !args.isObject() || !args.has("action") || !args.get("action").isString()
            || !"start".equals(args.getString("action"))) return manual.command(args);
        if (trip.isCargoProtected() || active() && !trip.isToCore()) {
            return Jval.newObject().put("ok", false).put("error", "rearm_busy")
                .put("active", manual.active()).toString(Jval.Jformat.plain);
        }
        boolean wasActive = manual.active();
        String result = manual.command(args);
        if (!wasActive && manual.active()) {
            handoff = manual;
            if (active()) {
                trip.stop();
                settle();
            }
            pause();
        }
        return result;
    }

    public String status() {
        Jval out = area == null ? Jval.newObject() : area.describe().put("scan", scan);
        Jval order = trip.statusJval();
        if (active()) out.put("trip", order);
        if (reason != null) out.put("reason", reason);
        return out.put("ok", true).put("enabled", enabled()).put("active", active())
            .put("paused", paused || active() && order.getBool("paused", false))
            .put("phase", phase).put("completed", completed)
            .put("delivered", delivered + (active() ? order.getInt("delivered", 0) : 0))
            .put("cargo_protected", order.getBool("cargo_protected", false)).toString(Jval.Jformat.plain);
    }

    public void stop() {
        if (enabled()) finish("stopped", null);
    }

    public void reset() {
        stop();
        trip.reset();
        handoff = null;
        area = null;
        scan = null;
        completed = delivered = 0;
        phase = "idle";
        reason = null;
    }

    private void finish(String end, String why) {
        if (active()) {
            trip.stop();
            delivered += trip.deliveredCount();
        }
        owner = null;
        unit = null;
        type = null;
        team = null;
        batch = null;
        phase = end;
        reason = why;
        paused = false;
    }

    private boolean valid(Unit current) {
        if (!enabled()) return false;
        if (!ready()) finish("failed", "disconnected");
        else if (player != owner || player.id != playerId || player.dead() || player.team() != team
            || current != unit || player.unit() != unit || unit.id != unitId || unit.type != type
            || unit.team != team || unit.controller() != owner) finish("failed", "unit_changed");
        else if (active() && (batch.target().id != batch.id() || !batch.target().enabled
            || !RearmArea.compatible(batch.target(), batch.item()))) finish("failed", "target_changed");
        return enabled();
    }

    /** 每帧在高优先级任务让出后、选择模式前调用。只匹配订单，不移动或发送请求。 */
    public void poll(Unit current) {
        if (!valid(current)) return;
        if (handoff != null) {
            if (handoff.active() || handoff.reservesCargo(current)) {
                paused = true;
                return;
            }
            // 手工请求也可能没有反馈，不能在交还机体后自动补发。
            if ("feedback_timeout".equals(handoff.lastReason())) {
                finish("failed", "supply_feedback_timeout");
                return;
            }
            handoff = null;
        }
        paused = false;
        if (active()) return;
        if (unit.stack.amount != 0) {
            reason = "cargo_not_empty";
            return;
        }
        long now = clock.getAsLong();
        if (now < nextScan) return;
        nextScan = now + SCAN_MS;
        CoreBuild source = core(unit);
        if (source == null) {
            finish("failed", "no_core");
            return;
        }
        var snapshot = area.scan(unit, source, last);
        scan = snapshot.describe();
        batch = snapshot.next();
        if (batch == null) {
            reason = snapshot.needs() > 0 ? "insufficient_stock" : "no_demand";
            return;
        }
        String err = trip.startDirect(batch.order(area.reserve()));
        if (err != null) {
            finish("failed", err);
            return;
        }
        phase = "running";
        reason = null;
    }

    public void pause() {
        if (!valid(unit)) return;
        paused = true;
        if (active()) {
            trip.pause();
            settle();
        }
    }

    public Position update(Unit current) {
        poll(current);
        if (!active()) return null;
        Position goal = trip.update(current);
        settle();
        return goal;
    }

    // 只在终态读取一次定点任务结果。反馈不足、身份变化或残货均禁止自动重开。
    private void settle() {
        if (active()) return;
        delivered += trip.deliveredCount();
        reason = trip.lastReason();
        if (trip.isCompleted()) {
            completed++;
            last = batch.target().pos();
        } else if (trip.isCargoProtected() || (trip.isFailed()
            && !"insufficient_stock".equals(reason) && !"target_rejected".equals(reason))) {
            finish("failed", reason);
            return;
        }
        batch = null;
        phase = "watching";
        nextScan = clock.getAsLong() + SCAN_MS;
    }
}
