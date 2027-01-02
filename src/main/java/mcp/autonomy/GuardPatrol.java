package mcp.autonomy;

import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import mindustry.gen.Unit;

import java.util.StringJoiner;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 由主线程驱动。驻守是单点路线，巡逻至少两点，二者共用一个追击锚点。 */
public final class GuardPatrol {
    private static final float ARRIVAL = tilesize * 0.45f, DEPARTURE = tilesize * 0.75f;

    // Tile.getX/Y 使用建筑绘制偏移，建筑变更不应移动已指定的格坐标。
    private record Point(int x, int y) implements Position {
        public float getX() { return x * (float)tilesize; }
        public float getY() { return y * (float)tilesize; }
        String json() { return "[" + x + "," + y + "]"; }
    }

    private Point[] route;
    private int index, radius, dwell, remaining;
    private boolean arrived;
    private String phase = "off";

    public boolean active() { return route != null; }
    public Position anchor() { return active() ? route[index] : null; }
    public float radiusWorld() { return radius * (float)tilesize; }

    public String guard(JsonValue args) { return configure(args, false); }
    public String patrol(JsonValue args) { return configure(args, true); }

    private static boolean playing() {
        return state != null && state.isPlaying() && !state.isEditor() && !state.gameOver;
    }

    private static boolean flying(Unit unit) {
        return unit != null && unit.isValid() && unit.type.flying && unit.isFlying();
    }

    private String configure(JsonValue args, boolean patrol) {
        if (args == null || !args.isObject() || !args.has("enabled") || !args.get("enabled").isBoolean()) {
            return error("enabled must be a boolean");
        }
        if (!args.getBoolean("enabled")) {
            if (active() && patrol == (route.length > 1)) reset();
            return success();
        }
        if (!playing() || world == null || player == null || !flying(player.unit())) {
            return error("requires an active flying unit in play");
        }

        int range = args.has("radius") ? integer(args.get("radius")) : 12;
        if (range < 1 || range > 64) return error("radius must be an integer in 1..64");
        int ticks = patrol && args.has("dwell_ticks") ? integer(args.get("dwell_ticks")) : 0;
        if (ticks < 0) return error("dwell_ticks must be a nonnegative integer");

        Point[] points;
        if (patrol) {
            var input = args.get("points");
            if (input == null || !input.isArray() || input.size < 2 || input.size > 16) {
                return error("points must contain 2..16 pairs");
            }
            points = new Point[input.size];
            int i = 0;
            for (var pair : input) {
                if (!pair.isArray() || pair.size != 2) return error("expected [x,y] at index " + i);
                points[i] = point(pair.get(0), pair.get(1));
                if (points[i] == null) return error("invalid map tile at index " + i);
                i++;
            }
        } else {
            var target = point(args.get("x"), args.get("y"));
            if (target == null) return error("expected integer x,y in map area");
            points = new Point[]{target};
        }

        // 验证整条路线后再替换，失败时保留旧锚点和已计入的停留时间。
        route = points;
        radius = range;
        dwell = ticks;
        index = 0;
        beginPoint("approaching");
        return success();
    }

    private static int integer(JsonValue value) {
        if (value == null || !value.isNumber()) return -1;
        double n = value.asDouble();
        return n >= 0 && n <= Integer.MAX_VALUE && n == (int)n ? (int)n : -1;
    }

    private static Point point(JsonValue x, JsonValue y) {
        int tx = integer(x), ty = integer(y);
        return world.isInMapArea(tx, ty) ? new Point(tx, ty) : null;
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"error\":" + quote(reason) + "}";
    }

    private String success() {
        return "{\"ok\":true,\"duty\":" + status() + "}";
    }

    public String status() {
        if (!active()) return "{\"enabled\":false,\"mode\":\"off\",\"phase\":\"off\",\"anchor\":null}";
        var points = new StringJoiner(",", "[", "]");
        for (var p : route) points.add(p.json());
        return "{\"enabled\":true,\"mode\":" + quote(route.length == 1 ? "guard" : "patrol")
            + ",\"phase\":" + quote(phase) + ",\"anchor\":" + route[index].json()
            + ",\"radius\":" + radius + ",\"index\":" + index + ",\"points\":" + points
            + ",\"dwell_ticks\":" + dwell + ",\"dwell_remaining\":" + remaining + "}";
    }

    public void reset() {
        route = null;
        index = radius = dwell = remaining = 0;
        arrived = false;
        phase = "off";
    }

    private void beginPoint(String phase) {
        arrived = false;
        remaining = dwell;
        this.phase = phase;
    }

    public void respawn() {
        if (active()) beginPoint("respawning");
    }

    /** 每次接管移动记一帧。手动移动、施工或战斗期间跳过调用，返回后先归位再续计。 */
    public Position update(Unit unit) {
        if (!active()) return null;
        if (!playing()) {
            phase = "paused";
            return null;
        }
        if (!flying(unit)) {
            phase = "waiting_for_flyer";
            return null;
        }

        // 到点容差小于半格，避免相邻点同时命中。驻留后放宽离点阈值以吸收惯性。
        if (!unit.within(anchor(), arrived ? DEPARTURE : ARRIVAL)) {
            arrived = false;
            phase = "approaching";
            return anchor();
        }
        arrived = true;
        if (route.length == 1) {
            phase = "holding";
            return null;
        }
        if (remaining > 0) {
            remaining--;
            phase = "dwelling";
            return null;
        }

        // 允许重复点，每帧最多推进一次，避免原地循环。
        index = (index + 1) % route.length;
        beginPoint("approaching");
        return unit.within(anchor(), ARRIVAL) ? null : anchor();
    }
}
