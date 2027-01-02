package mcp.construction;

import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.Map;

import static mindustry.Vars.*;

/** 授权绑定到原建筑。即使同格同种方块也不能继承授权。 */
record SalvageTarget(Building building, int id, Block block, int x, int y) {
    SalvageTarget(Building b) {
        this(b, b.id, b.block, b.tileX(), b.tileY());
    }

    private static boolean allowed(Block b) {
        return b == Blocks.copperWall || b == Blocks.copperWallLarge || b == Blocks.titaniumWall
            || b == Blocks.titaniumWallLarge || b == Blocks.scrapWall || b == Blocks.scrapWallLarge
            || b == Blocks.conveyor || b == Blocks.titaniumConveyor || b == Blocks.junction
            || b == Blocks.router || b == Blocks.mechanicalDrill || b == Blocks.pneumaticDrill
            || b == Blocks.graphitePress;
    }

    // 原版 beginBreak 将原建筑保存在 prevBuild。无法追溯来源的过渡对象一律放弃。
    boolean continuing(ConstructBuild c, Unit u) {
        return c.team == u.team && c.isValid() && c.tileX() == x && c.tileY() == y
            && c.previous == block && c.current == block && !c.wasConstructing
            && c.prevBuild != null && c.prevBuild.size == 1 && c.prevBuild.first() == building
            && building.id == id && building.team == Team.derelict && building.block == block
            && inventoryIssue() == null && u.core() != null && !state.rules.isInfiniteResources(u.team)
            && !c.inFogTo(u.team) && Build.validBreak(u.team, x, y);
    }

    private String inventoryIssue() {
        if (building.items != null && building.items.total() > 0) return "items_present";
        if (building.liquids != null && building.liquids.sum((liquid, amount) -> amount) > 0) return "liquids_present";
        return null;
    }

    String invalid(Unit u) {
        Building now = world.build(x, y);
        if (now == null) return "missing";
        if (now instanceof ConstructBuild) return "partial";
        if (now.team != Team.derelict) return "team_changed";
        if (now != building || now.id != id || now.block != block || !now.isValid()
            || now.tileX() != x || now.tileY() != y) return "replaced";
        if (!allowed(block) || !block.synthetic() || block.instantDeconstruct || block.baseExplosiveness > 0)
            return "unsafe_block";
        if (state.rules.derelictRepair && block.allowDerelictRepair
            && (block == Blocks.mechanicalDrill || block == Blocks.pneumaticDrill || block == Blocks.graphitePress)) {
            return "reclaim_free_instead";
        }
        if (now.inFogTo(u.team)) return "fog";
        String issue = inventoryIssue();
        if (issue != null) return issue;
        if (u.team == Team.derelict || !Build.validBreak(u.team, x, y)) return "cannot_break";
        if (u.core() == null) return "no_core";
        if (state.rules.isInfiniteResources(u.team)) return "infinite_resources";
        return estimate(u, Map.of(), null) > 0 ? null : "no_refund";
    }

    // 以原版完工结算公式估算，共享同一核心的余量。逐帧复核只检查当前可得数量。
    long estimate(Unit u, Map<String, Integer> reserved, Map<String, Integer> output) {
        var core = u.core();
        long total = 0;
        for (var req : block.requirements) {
            if (!req.item.unlockedNowHost()) continue;
            int refund = Math.round(req.amount * state.rules.buildCostMultiplier * state.rules.deconstructRefundMultiplier);
            int space = core.storageCapacity - core.items.get(req.item) - reserved.getOrDefault(req.item.name, 0);
            int amount = Math.min(refund, space);
            if (amount <= 0) continue;
            total += amount;
            if (output != null) output.put(req.item.name, amount);
        }
        return total;
    }
}
