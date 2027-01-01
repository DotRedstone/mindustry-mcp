package mcp.autonomy;

import arc.util.serialization.JsonValue;

/** 主线程上的调度策略。只记录选择结果，任务和游戏对象由调用方管理。 */
public final class AutonomyControl {
    public enum Mode { BUILD, MOVE, PAUSED, RETREAT, COMBAT, DUTY, SUPPLY, SALVAGE, MINE, IDLE }

    private boolean paused, stopPending;
    private Mode mode = Mode.IDLE, previous = Mode.IDLE;
    private long switches;

    public String command(JsonValue args) {
        String action = "status";
        if (args != null) {
            if (!args.isObject() || args.size > 1) return invalidAction();
            if (args.size == 1) {
                JsonValue value = args.child;
                if (!"action".equals(value.name) || !value.isString()) return invalidAction();
                action = value.asString();
            }
        }
        switch (action) {
            case "status" -> {}
            case "pause" -> paused = true;
            case "resume" -> paused = false;
            case "stop" -> stopPending = true;
            default -> { return invalidAction(); }
        }
        return "{\"ok\":true,\"autonomy\":" + status() + "}";
    }

    private static String invalidAction() {
        return "{\"ok\":false,\"error\":\"expected status, pause, resume or stop as action\"}";
    }

    public String status() {
        return "{\"paused\":" + paused + ",\"stop_pending\":" + stopPending
            + ",\"mode\":\"" + mode.name() + "\",\"previous_mode\":\"" + previous.name()
            + "\",\"switches\":" + switches + "}";
    }

    public boolean paused() {
        return paused;
    }

    // 主控应在命令返回后立即消费，再检查各自主模式是否可执行。
    public boolean consumeStop() {
        boolean stop = stopPending;
        stopPending = false;
        return stop;
    }

    public void reset() {
        paused = stopPending = false;
        mode = previous = Mode.IDLE;
        switches = 0;
    }

    public Mode select(boolean building, boolean moving, boolean retreat, boolean combat,
                boolean duty, boolean supply, boolean salvage, boolean mining) {
        Mode next;
        if (building) next = Mode.BUILD;
        else if (moving) next = Mode.MOVE;
        else if (paused) next = Mode.PAUSED;
        else if (retreat) next = Mode.RETREAT;
        else if (combat) next = Mode.COMBAT;
        else if (duty) next = Mode.DUTY;
        else if (supply) next = Mode.SUPPLY;
        else if (salvage) next = Mode.SALVAGE;
        else if (mining) next = Mode.MINE;
        else next = Mode.IDLE;

        if (next != mode) {
            previous = mode;
            mode = next;
            switches++;
        }
        return mode;
    }
}
