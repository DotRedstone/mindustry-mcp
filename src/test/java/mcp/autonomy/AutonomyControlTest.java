package mcp.autonomy;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.autonomy.AutonomyControl.Mode;

public final class AutonomyControlTest {
    public static void run() {
        priorities();
        manualOverride();
        commands();
        System.out.println("AutonomyControlTest OK");
    }

    private static void priorities() {
        var control = new AutonomyControl();
        Mode[] priority = {Mode.BUILD, Mode.MOVE, Mode.PAUSED, Mode.RETREAT, Mode.COMBAT,
            Mode.DUTY, Mode.SUPPLY, Mode.SALVAGE, Mode.MINE, Mode.IDLE};
        // 低位优先，额外的常真位表示空闲。暂停位通过命令设置。
        for (int mask = 0; mask < 512; mask++) {
            command(control, (mask & 4) != 0 ? "pause" : "resume");
            Mode expected = priority[Integer.numberOfTrailingZeros(mask | 512)];
            Mode actual = control.select((mask & 1) != 0, (mask & 2) != 0, (mask & 8) != 0,
                (mask & 16) != 0, (mask & 32) != 0, (mask & 64) != 0, (mask & 128) != 0, (mask & 256) != 0);
            check(actual == expected, "mask=" + mask + " expected " + expected + " got " + actual);
        }
    }

    private static void manualOverride() {
        var control = new AutonomyControl();
        history(control, Mode.IDLE, Mode.IDLE, 0);
        control.select(false, false, false, false, false, false, false, true);
        history(control, Mode.MINE, Mode.IDLE, 1);
        command(control, "pause");
        command(control, "pause");
        check(control.paused(), "pause");
        history(control, Mode.MINE, Mode.IDLE, 1);
        control.select(false, false, false, false, false, false, false, true);
        history(control, Mode.PAUSED, Mode.MINE, 2);
        command(control, "resume");
        control.select(false, false, false, false, false, false, false, true);
        history(control, Mode.MINE, Mode.PAUSED, 3);
        command(control, "pause");
        control.select(true, true, false, false, false, false, false, true);
        history(control, Mode.BUILD, Mode.MINE, 4);
        command(control, "stop");
        check(control.consumeStop() && control.paused(), "stop preserves pause");
        control.select(true, true, false, false, false, false, false, false);
        history(control, Mode.BUILD, Mode.MINE, 4);
        control.select(false, true, false, false, false, false, false, false);
        history(control, Mode.MOVE, Mode.BUILD, 5);
        control.select(false, false, false, false, false, false, false, false);
        history(control, Mode.PAUSED, Mode.MOVE, 6);
        command(control, "resume");
        command(control, "resume");
        check(!control.paused(), "resume");
        control.select(false, false, false, false, false, false, false, false);
        history(control, Mode.IDLE, Mode.PAUSED, 7);
    }

    private static void commands() {
        var control = new AutonomyControl();
        var reader = new JsonReader();
        String initial = control.status();
        check(!control.paused() && !control.consumeStop(), initial);
        String query = control.command(null);
        check(query.equals(control.command(reader.parse("{}")))
            && query.equals(control.command(reader.parse("{action:status}"))), query);
        command(control, "pause");
        control.select(false, true, false, false, false, false, false, false);
        String before = control.status();
        for (String invalid : new String[]{"[]", "{action:null}", "{action:true}", "{action:1}",
                "{action:{}}", "{action:[]}", "{action:start}", "{action:resume,extra:true}",
                "{action:stop,action:resume}"}) {
            var result = reader.parse(control.command(reader.parse(invalid)));
            check(!result.getBoolean("ok") && result.has("error") && before.equals(control.status()), invalid);
        }
        check(command(control, "stop").getBoolean("stop_pending"), "pending stop");
        command(control, "stop");
        command(control, "status");
        command(control, "resume");
        check(control.consumeStop() && !control.consumeStop(), "consume exactly once");
        check(!command(control, "status").getBoolean("stop_pending"), "stop consumed");
        command(control, "stop");
        check(!control.paused() && control.consumeStop(), "stop while running");
        command(control, "pause");
        command(control, "stop");
        control.select(false, false, false, false, false, false, false, false);
        control.reset();
        check(initial.equals(control.status()) && !control.consumeStop(), control.status());
    }

    private static JsonValue command(AutonomyControl control, String action) {
        var reader = new JsonReader();
        String raw = control.command(reader.parse("{action:" + action + "}"));
        var result = reader.parse(raw);
        check(result.getBoolean("ok"), raw);
        return result.get("autonomy");
    }

    private static void history(AutonomyControl control, Mode mode, Mode previous, long switches) {
        String raw = control.status();
        var status = new JsonReader().parse(raw);
        check(mode.name().equals(status.getString("mode")) && previous.name().equals(status.getString("previous_mode"))
            && switches == status.getLong("switches") && control.paused() == status.getBoolean("paused"), raw);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
