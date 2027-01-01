package mcp.logistics;

import arc.math.geom.Point2;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.type.ItemSeq;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static mindustry.Vars.*;

/** 一条直线上的两座新桥，前后各留一格传送带。 */
record BridgeRoute(Tile sender, Tile receiver, int dir) {
    static int range() {
        // 模组若扩大距离或改变可链接类型，不能再用原版范围排除潜在来料。
        return Blocks.itemBridge instanceof ItemBridge b && b.linkSameType && b.range <= 4 ? b.range : 0;
    }

    boolean canPlace(Map<Tile, BuildPlan> pending) {
        // linkValid 要求两端已经建成。规划时仅用原版几何判定，再分别检查空地和邻接关系。
        return range() >= 2 && ((ItemBridge)Blocks.itemBridge).positionsValid(sender.x, sender.y, receiver.x, receiver.y)
            && clearEnd(sender, (dir + 2) % 4, pending) && clearEnd(receiver, dir, pending);
    }

    private static boolean clearEnd(Tile end, int port, Map<Tile, BuildPlan> pending) {
        if (end.block() != Blocks.air || pending.containsKey(end)
            || !Build.validPlace(Blocks.itemBridge, player.team(), end.x, end.y, 0)) return false;
        for (int d = 0; d < 4; d++) {
            Tile t = end.nearby(d);
            // 发送端可能收侧料，接收端会向可接收的邻居卸货；墙体等无物品接口的障碍可保留。
            if (d != port && t != null && (pending.containsKey(t) || t.build instanceof ConstructBuild
                || t.block().hasItems || t.block().acceptsItems || t.block().outputsItems())) return false;
            // 空格也可能是断桥的目标。新建后旧链接会重新生效。
            for (int i = 1; i <= range() && t != null; i++, t = t.nearby(d)) {
                if (t.block() == Blocks.itemBridge && t.build instanceof ItemBridgeBuild b && b.link == end.pos()) return false;
                if (t.build instanceof ConstructBuild b && b.current == Blocks.itemBridge) return false;
                BuildPlan p = pending.get(t);
                if (p != null && p.block == Blocks.itemBridge) return false;
            }
        }
        return true;
    }

    boolean reserved(Tile t) {
        return Math.abs(t.x - sender.x) + Math.abs(t.y - sender.y) <= 1
            || Math.abs(t.x - receiver.x) + Math.abs(t.y - receiver.y) <= 1;
    }

    boolean clearOfRoute(Set<Tile> used) {
        for (int d = 0; d < 4; d++) {
            if (d != (dir + 2) % 4 && used.contains(sender.nearby(d))) return false;
            if (d != dir && used.contains(receiver.nearby(d))) return false;
        }
        return true;
    }

    void appendReversed(List<BuildPlan> plans) {
        plans.add(new BuildPlan(receiver.x, receiver.y, 0, Blocks.itemBridge));
        plans.add(new BuildPlan(sender.x, sender.y, 0, Blocks.itemBridge,
            new Point2(receiver.x - sender.x, receiver.y - sender.y)));
    }

    static String configJson(BuildPlan p) {
        if (!(p.config instanceof Point2 offset)) return "";
        return ",\"bridge_to\":[" + (p.x + offset.x) + "," + (p.y + offset.y) + "]";
    }

    static boolean affordable(List<BuildPlan> plans) {
        var core = player.bestCore();
        if (core == null || state.rules.infiniteResources) return true;
        var cost = new ItemSeq();
        for (BuildPlan plan : plans) {
            for (var req : plan.block.requirements) {
                cost.add(req.item, Math.round(req.amount * state.rules.buildCostMultiplier));
            }
        }
        for (var req : cost) if (core.items.get(req.item) < req.amount) return false;
        return true;
    }
}
