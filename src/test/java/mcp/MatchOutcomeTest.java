package mcp;

import arc.util.io.Reads;
import arc.util.io.Writes;
import arc.util.serialization.JsonReader;
import mindustry.content.Blocks;
import mindustry.core.GameState;
import mindustry.game.Team;
import mindustry.gen.GameOverCallPacket;
import mindustry.gen.UpdateGameOverCallPacket;
import mindustry.net.Packet;

import java.io.*;

import static mindustry.Vars.*;

final class MatchOutcomeTest {
    private static void check(MindustryMcpServer server, int cores, boolean over, String result, Team winner) {
        var value = new JsonReader().parse(server.toolGetStatus());
        if (!value.has("construction_task") || !value.has("power_alert")) {
            throw new AssertionError("missing summary fields: " + value);
        }
        var task = value.get("construction_task");
        var alert = value.get("power_alert");
        if (!task.has("state") || !alert.has("deficit_grids") || !alert.has("unpowered_loads")
            || !alert.has("critical_affected")) {
            throw new AssertionError("invalid summary structure: " + value);
        }
        if (value.getInt("core_count") != cores || value.has("core") != (cores > 0)
            || value.getBoolean("game_over") != over || !value.getString("result").equals(result)
            || !(winner == null ? value.get("winner_team").isNull() : winner.name.equals(value.getString("winner_team")))) {
            throw new AssertionError(value);
        }
    }

    private static void deliver(Packet packet) {
        var bytes = new ByteArrayOutputStream();
        packet.write(new Writes(new DataOutputStream(bytes)));
        packet.read(new Reads(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))), bytes.size());
        net.handleClientReceived(packet);
    }

    static void run(MindustryMcpServer server) {
        net.setClientLoaded(true);
        world.tile(6, 6).setBlock(Blocks.coreShard, player.team());
        world.tile(20, 20).setBlock(Blocks.coreShard, player.team());
        state.set(GameState.State.paused);
        check(server, 2, false, "ongoing", null);
        world.tile(6, 6).setAir();
        check(server, 1, false, "ongoing", null);
        world.tile(20, 20).setAir();
        check(server, 0, false, "ongoing", null);
        state.gameOver = true;
        check(server, 0, true, "unknown", null);
        state.gameOver = false;
        var loss = new UpdateGameOverCallPacket();
        loss.winner = player.team() == Team.crux ? Team.sharded : Team.crux;
        deliver(loss);
        if (!state.gameOver) throw new AssertionError("原版终局处理未执行");
        check(server, 0, true, "defeat", loss.winner);

        state.set(GameState.State.playing);
        state.gameOver = false;
        RegressionSuite.reset();
        check(server, 0, false, "ongoing", null);
        var win = new GameOverCallPacket();
        win.winner = player.team();
        deliver(win);
        if (!state.won) throw new AssertionError("原版胜方处理未执行");
        check(server, 0, true, "victory", win.winner);
        System.out.println("MatchOutcomeTest OK");
    }
}
