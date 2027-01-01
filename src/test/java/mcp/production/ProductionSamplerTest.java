package mcp.production;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.core.GameState;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Block;

import static mindustry.Vars.*;

/** 在 ConveyorRouterTest 初始化的原版空地图上手动推进游戏时钟。 */
public final class ProductionSamplerTest {
    public static void run() {
        double clock = state.tick;
        float delta = Time.delta;
        try {
            ProductionSampler.reset();
            Time.delta = 1;
            Building press = place(12, Blocks.graphitePress);
            bufferRunsOut(press);
            interruptedEvidence(press);
            blockedAndPower(press);
            timingAndReset();
            boundsAndIdentity();
            System.out.println("ProductionSamplerTest OK");
        } finally {
            ProductionSampler.reset();
            state.set(GameState.State.playing);
            state.tick = clock;
            Time.delta = delta;
        }
    }

    private static Building place(int x, Block block) {
        world.tile(x, 16).setBlock(block, player.team(), 0);
        return world.build(x, 16);
    }

    private static JsonValue call(String args) {
        var reader = new JsonReader();
        return reader.parse(ProductionSampler.sample(reader.parse("{" + args + "}")));
    }

    private static JsonValue start(int x, int ticks) {
        return call("action:start,x:" + x + ",y:16,radius:0,window_ticks:" + ticks);
    }

    private static JsonValue target() {
        return call("action:status").get("buildings").get(0);
    }

    private static void advance(int ticks) {
        state.tick += ticks;
        ProductionSampler.tick();
    }

    private static void bufferRunsOut(Building press) {
        press.items.add(Items.coal, 4);
        press.updateConsumption();
        check(start(12, 480).getInt("samples") == 1, "initial sample");
        check(start(12, 60).getString("error").equals("already_running"), "one window");
        for (int i = 1; i <= 480; i++) {
            press.updateConsumption();
            press.updateTile();
            advance(1);
            if (i == 60) {
                var early = target();
                check(early.getFloat("full_efficiency_pct") == 100 && early.getBoolean("insufficient_samples")
                    && !early.get("inputs").get("coal").getBoolean("full_then_starved"), early.toString());
            }
        }
        var report = call("action:status");
        check(report.getString("status").equals("completed") && report.getInt("samples") == 32
            && report.getInt("covered_ticks") == 465 && report.getFloat("covered_seconds") == 7.75f
            && report.get("measured_output_per_sec").isNull()
            && !report.getBoolean("insufficient_samples"), report.toString());
        var machine = target();
        var coal = machine.get("inputs").get("coal");
        check(coal.getInt("first") == 4 && coal.getInt("last") == 0 && coal.getInt("delta") == -4
            && coal.getBoolean("full_then_starved") && coal.getBoolean("sustained_shortage")
            && coal.getDouble("idle_missing_tail_ticks") >= 120, coal.toString());
        check(machine.getFloat("active_pct") > 0 && machine.getFloat("active_pct") < 50
            && machine.getFloat("missing_input_pct") > 50 && machine.getFloat("output_blocked_pct") == 0
            && machine.get("outputs").get("graphite").getInt("delta") == 2, machine.toString());
    }

    private static void interruptedEvidence(Building press) {
        press.items.set(Items.coal, 2);
        press.updateConsumption();
        start(12, 360);
        press.items.set(Items.coal, 0);
        press.updateConsumption();
        advance(45);
        for (int i = 0; i < 8; i++) advance(15);
        var coal = target().get("inputs").get("coal");
        check(coal.getBoolean("sustained_shortage") && !coal.getBoolean("full_then_starved"), "gap breaks transition");
        press.enabled = false;
        advance(15);
        check(!target().get("inputs").get("coal").getBoolean("sustained_shortage")
            && target().getFloat("disabled_pct") > 0, "disabled interrupts shortage");
        press.enabled = true;
        call("action:stop");
    }

    private static void blockedAndPower(Building press) {
        press.items.set(Items.coal, 4);
        press.items.set(Items.graphite, press.block.itemCapacity);
        press.updateConsumption();
        start(12, 150);
        for (int i = 0; i < 10; i++) advance(15);
        var jam = target();
        check(jam.getFloat("output_blocked_pct") == 100 && jam.getFloat("active_pct") == 0
            && jam.getFloat("missing_input_pct") == 0 && press.items.get(Items.coal) == 4, jam.toString());
        Building smelter = place(16, Blocks.siliconSmelter);
        smelter.items.add(Items.sand, 4);
        smelter.items.add(Items.coal, 2);
        smelter.power.status = 0.5f;
        smelter.updateConsumption();
        start(16, 60);
        var low = target();
        check(low.getFloat("low_power_pct") == 100 && low.getFloat("active_pct") == 100
            && low.getFloat("full_efficiency_pct") == 0 && low.getFloat("missing_input_pct") == 0, low.toString());
        call("action:stop");
        Building multi = place(20, Blocks.multiPress);
        multi.items.set(Items.graphite, multi.block.itemCapacity - 1);
        start(20, 60);
        check(!multi.shouldConsume() && target().getInt("output_blocked_pct") == 100
            && target().get("inputs").get("water").getInt("missing_pct") == 100, "room for less than a batch");
        call("action:stop");
    }

    private static void timingAndReset() {
        state.set(GameState.State.paused);
        check(start(12, 300).getInt("samples") == 0 && target().get("active_pct").isNull(), "start paused");
        advance(15);
        state.set(GameState.State.playing);
        advance(1);
        advance(0);
        state.set(GameState.State.paused);
        advance(120);
        check(call("").getInt("samples") == 1 && call("").getInt("elapsed_ticks") == 1, "paused");
        state.set(GameState.State.playing);
        advance(60);
        check(call("").getInt("missed_slots") == 3 && call("").getInt("samples") == 2, "no backfill");
        var stopped = call("action:stop");
        advance(300);
        check(stopped.getBoolean("insufficient_samples") && stopped.getString("status").equals("stopped")
            && call("").getInt("covered_ticks") == 60, stopped.toString());
        ProductionSampler.reset();
        check(call("").getString("status").equals("idle"), "explicit reset");
        start(12, 60);
        advance(-1);
        check(call("").getString("status").equals("idle"), "clock rewind");
    }

    private static void boundsAndIdentity() {
        for (String args : new String[]{"radius:49", "window_ticks:59", "window_ticks:10801", "limit:33",
            "radius:-1", "limit:1.5", "limit:0", "radius:4294967296"}) {
            check(!call("action:start,x:12,y:16," + args).getBoolean("ok"), args);
        }
        check(!call("action:start,x:-1,y:16").getBoolean("ok") && !call("action:unknown").getBoolean("ok"), "invalid");
        world.tile(8, 16).setOverlay(Blocks.oreCoal);
        Building drill = place(8, Blocks.mechanicalDrill);
        drill.items.set(Items.coal, drill.block.itemCapacity);
        world.tile(4, 16).setBlock(Blocks.graphitePress, Team.crux, 0);
        check(start(4, 60).getString("error").equals("no_targets"), "exclude enemy");
        var selection = call("action:start,x:8,y:16,radius:8,limit:1");
        check(selection.getInt("found") == 3 && selection.getBoolean("truncated")
            && selection.get("buildings").size == 1 && target().getInt("output_blocked_pct") == 100, selection.toString());
        world.tile(8, 16).setAir();
        place(8, Blocks.mechanicalDrill);
        advance(15);
        check(call("").getString("status").equals("targets_lost") && target().getBoolean("target_lost")
            && target().getInt("samples") == 1 && target().getInt("output_blocked_pct") == 100, "replacement");
        call("action:start,x:10,y:16,radius:2");
        world.tile(8, 16).setAir();
        advance(15);
        check(target().getBoolean("target_lost") && call("").get("buildings").get(1).getInt("samples") == 2,
            "one loss must not stop other targets");
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        check(call("").getString("status").equals("idle"), "same size map reload");
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
