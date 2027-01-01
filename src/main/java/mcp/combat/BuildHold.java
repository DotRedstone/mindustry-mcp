package mcp.combat;

import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.Block;
import mindustry.world.Tile;

import java.util.IdentityHashMap;

import static mindustry.Vars.*;

/** 保留原队列与计划身份，同时暂停本机施工和发往服务器的施工开关。 */
final class BuildHold {
    private Unit owner;
    private int ownerId;
    private boolean local, network;
    private final IdentityHashMap<BuildPlan, BreakSite> breaks = new IdentityHashMap<>();

    // 原版拆除计划仅记录坐标。暂停期间换过建筑的格子不能沿用旧授权。
    private record BreakSite(Tile tile, Block block, Team team, Building building, int id) {
        BreakSite(Tile tile) {
            this(tile, tile.block(), tile.team(), tile.build, tile.build == null ? -1 : tile.build.id);
        }

        boolean unchanged(BuildPlan plan) {
            return plan.tile() == tile && tile.block() == block && tile.team() == team
                && tile.build == building && (building == null || building.id == id);
        }
    }

    boolean active() {
        return owner != null;
    }

    boolean heldBy(Unit u) {
        return owner == u && ownerId == u.id;
    }

    void hold(Unit u) {
        if (!heldBy(u)) {
            release();
            owner = u;
            ownerId = u.id;
            local = u.updateBuilding;
            network = control.input.isBuilding;
        }
        u.updateBuilding = false;
        control.input.isBuilding = false;
        for (var plan : u.plans) {
            if (plan.breaking && plan.tile() != null) breaks.computeIfAbsent(plan, p -> new BreakSite(p.tile()));
        }
    }

    void release() {
        if (owner == null) return;
        if (owner.id == ownerId) {
            breaks.forEach((plan, site) -> {
                if (plan.breaking && !site.unchanged(plan)) owner.plans.remove(plan, true);
            });
            owner.updateBuilding = local;
        }
        control.input.isBuilding = network;
        breaks.clear();
        owner = null;
    }
}
