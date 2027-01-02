package mcp.core;

import mindustry.game.Team;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** [Guards] 统一原版对局、建造者、核心、迷雾与地图边界状态检查。 */
public final class GameGuards {
    private GameGuards() {}

    public static boolean inGame() {
        return state != null && state.isGame() && world != null && player != null;
    }

    public static boolean activeTeam() {
        return inGame() && player.team() != Team.derelict;
    }

    public static boolean activeBuilder() {
        return inGame() && !state.gameOver && !player.dead() && player.unit() != null
            && player.unit().team == player.team() && player.unit().canBuild();
    }

    public static CoreBuild activeCore() {
        if (!inGame()) return null;
        CoreBuild core = player.bestCore();
        return core != null && core.isValid() && core.team == player.team()
            && world.build(core.tileX(), core.tileY()) == core ? core : null;
    }

    public static boolean visible(Tile tile) {
        return tile != null && (!state.rules.fog
            || fogControl != null && fogControl.isVisibleTile(player.team(), tile.x, tile.y));
    }

    public static boolean insideLimits(Tile tile) {
        var r = state.rules;
        return tile != null && (!r.limitMapArea || tile.x >= r.limitX && tile.y >= r.limitY
            && tile.x < r.limitX + r.limitWidth && tile.y < r.limitY + r.limitHeight);
    }

    public static String carrierIssue(Tile coreTile) {
        if (coreTile == null || coreTile.build == null) return "no_core";
        var unit = player.unit();
        if (player.dead() || unit == null || !unit.canBuild()) return "no_builder";
        if (!unit.type.flying || unit.itemCapacity() <= 0 || unit.team != player.team()
            || unit.controller() != player) return "invalid_carrier";
        if (unit.stack.amount != 0) return "cargo_not_empty";
        if (state.rules.onlyDepositCore) return "only_deposit_core";
        var source = unit.closestCore();
        if (source == null || !source.isValid() || source.team != unit.team || !source.interactable(unit.team)
            || source.items == null || source.items != coreTile.build.items || !insideLimits(source.tile)
            || world.build(source.tileX(), source.tileY()) != source) return "no_shared_supply_core";
        return null;
    }
}
