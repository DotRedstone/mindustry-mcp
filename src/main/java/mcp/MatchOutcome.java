package mcp;

import arc.Events;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.gen.GameOverCallPacket;
import mindustry.gen.UpdateGameOverCallPacket;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 快照只同步终局标志，胜方以本局收到的结算包为准。 */
final class MatchOutcome {
    private Team winner;

    void install() {
        // 注册监听会替代原版默认分派，仍须执行一次原包处理。无界面模式下
        // Logic.updateGameOver 不写 state.won，因此不能用其默认值判断战败。
        net.handleClient(UpdateGameOverCallPacket.class, packet -> {
            packet.handleClient();
            winner = packet.winner;
        });
        net.handleClient(GameOverCallPacket.class, packet -> {
            packet.handleClient();
            winner = packet.winner;
        });
        Events.on(WorldLoadEvent.class, e -> winner = null);
        Events.on(ResetEvent.class, e -> winner = null);
    }

    private static boolean current(CoreBuild core) {
        return core != null && core.team == player.team() && core.isValid()
            && world.build(core.tileX(), core.tileY()) == core;
    }

    CoreBuild appendTo(StringBuilder out) {
        boolean active = state.isGame();
        Team known = active ? winner : null;
        boolean over = active && (state.gameOver || known != null);
        String result = !active ? "unknown" : !over ? "ongoing" : known == null ? "unknown"
            : known == player.team() ? "victory" : "defeat";
        CoreBuild best = null;
        int count = 0;
        if (active) {
            best = player.bestCore();
            if (!current(best)) best = null;
            for (CoreBuild core : player.team().cores()) {
                if (!current(core)) continue;
                count++;
                if (best == null) best = core;
            }
        }
        out.append(",\"game_over\":").append(over)
           .append(",\"result\":").append(quote(result))
           .append(",\"winner_team\":").append(quote(known == null ? null : known.name))
           .append(",\"core_count\":").append(active ? Integer.toString(count) : "null");
        return best;
    }
}
