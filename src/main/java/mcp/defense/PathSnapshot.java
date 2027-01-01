package mcp.defense;

import arc.math.geom.Geometry;
import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.gen.PathTile;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock;

import static mindustry.Vars.state;

/** 主线程按 v160.9 Pathfinder.packTile 的规则编码当前地图，避免读取过期索引或回写邻格。 */
final class PathSnapshot {
    // 只用于可建的空旱地。地形与深水标志不变，墙体只影响本格及四邻的 nearSolid。
    static int copperWall(Tile tile, Team owner) {
        int packed = PathTile.team(pack(tile), owner.id);
        packed = PathTile.health(packed, Math.min(80, Blocks.copperWall.health / 40));
        return PathTile.solid(packed, true);
    }

    static int pack(Tile tile) {
        boolean deep = tile.isDeep(), allDeep = deep, nearDeep = deep;
        boolean nearLiquid = false, nearGround = false, nearSolid = false, nearLegSolid = false;
        for (int dir = 0; dir < 4; dir++) {
            Tile n = tile.nearby(dir);
            if (n == null) continue;
            boolean water = n.floor().isLiquid, drowned = n.isDeep();
            nearLiquid |= water && drowned;
            nearGround |= !water;
            nearSolid |= n.solid() && !n.block().teamPassable;
            nearLegSolid |= n.legSolid();
            allDeep &= drowned;
            nearDeep |= drowned;
        }
        // 只有整片深水的判定涉及斜角，越界格不算岸。
        if (allDeep) {
            for (var offset : Geometry.d8edge) {
                Tile n = tile.nearby(offset);
                if (n != null && !n.isDeep()) {
                    allDeep = false;
                    break;
                }
            }
        }

        var block = tile.block();
        boolean solid = tile.solid();
        int health = tile.build != null && solid && !(block instanceof CoreBlock)
            ? Math.min(80, (int)(tile.build.health / 40f)) : 0;
        int team = tile.getTeamID();
        if (team == 0 && tile.build != null && state.rules.coreCapture) team = 255;
        // 原版水路标志看静态 block.solid，过墙及生命代价看含门开关的 tile.solid()。
        return PathTile.get(health, team, solid, tile.floor().isLiquid && !block.solid, tile.legSolid(),
            nearLiquid, nearGround, nearSolid, nearLegSolid, deep, tile.floor().damages(),
            allDeep, nearDeep, block.teamPassable);
    }
}
