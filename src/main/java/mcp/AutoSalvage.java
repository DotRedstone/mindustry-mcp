package mcp;

import arc.util.Time;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.*;

import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 一次回收限定在启动时选定的中立建筑集合内，不按坐标追拆后来放置的建筑。 */
final class AutoSalvage {
    private record Ruin(Building building, int id, Block block, int x, int y) {
        Ruin(Building b) { this(b, b.id, b.block, b.tileX(), b.tileY()); }

        boolean unchanged() {
            return world.build(x, y) == building && building.id == id && building.block == block
                && building.team == Team.derelict && building.isValid();
        }
    }

    private final Deque<Ruin> work = new ArrayDeque<>();
    private Unit owner;
    private BuildPlan pending;
    private long deadline;
    private int removed, skipped;

    private static boolean allowed(Block b) {
        return b == Blocks.copperWall || b == Blocks.copperWallLarge || b == Blocks.titaniumWall
            || b == Blocks.titaniumWallLarge || b == Blocks.scrapWall || b == Blocks.scrapWallLarge
            || b == Blocks.conveyor || b == Blocks.titaniumConveyor || b == Blocks.junction
            || b == Blocks.router || b == Blocks.mechanicalDrill || b == Blocks.pneumaticDrill
            || b == Blocks.graphitePress;
    }

    private static int value(Unit u, Ruin r) {
        Building b = r.building;
        var core = u.core();
        if (!r.unchanged() || u.team == Team.derelict || !allowed(r.block) || !r.block.synthetic()
            || b.inFogTo(u.team) || r.block.instantDeconstruct || r.block.baseExplosiveness > 0
            || (b.items != null && b.items.total() > 0) || (b.liquids != null && b.liquids.currentAmount() > 0)
            || core == null || state.rules.isInfiniteResources(u.team) || !Build.validBreak(u.team, r.x, r.y)) return 0;
        int amount = 0;
        for (var req : r.block.requirements) {
            if (!req.item.unlockedNowHost()) continue;
            int refund = Math.round(req.amount * state.rules.buildCostMultiplier * state.rules.deconstructRefundMultiplier);
            amount += Math.max(0, Math.min(refund, core.storageCapacity - core.items.get(req.item)));
        }
        return amount;
    }

    String command(JsonValue args) {
        if (args == null) args = new JsonValue(JsonValue.ValueType.object);
        String action = args.getString("action", "preview");
        if (action.equals("stop")) {
            stop();
            return "{\"ok\":true,\"salvage\":" + status() + "}";
        }
        if (!action.equals("preview") && !action.equals("start")) return error("expected preview, start or stop");
        if (!state.isGame() || player.dead() || !player.unit().canBuild() || !player.unit().type.flying) {
            return error("requires an active flying builder");
        }
        Unit u = player.unit();
        int cx = args.getInt("x", u.tileX()), cy = args.getInt("y", u.tileY());
        int radius = args.getInt("radius", 32), limit = args.getInt("limit", 20);
        if (args.has("x") != args.has("y") || world.tile(cx, cy) == null
            || radius < 0 || radius > 128 || limit < 1 || limit > 64) return error("invalid center, radius or limit");
        List<Ruin> found = new ArrayList<>();
        for (int x = Math.max(0, cx - radius); x <= Math.min(world.width() - 1, cx + radius); x++) {
            for (int y = Math.max(0, cy - radius); y <= Math.min(world.height() - 1, cy + radius); y++) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) > radius * radius) continue;
                Building b = world.build(x, y);
                if (b == null || b.team != Team.derelict || b.tileX() != x || b.tileY() != y) continue;
                Ruin r = new Ruin(b);
                if (value(u, r) > 0) found.add(r);
            }
        }
        found.sort(Comparator.comparingDouble(r -> u.dst2(r.building)));
        List<Ruin> selected = found.subList(0, Math.min(limit, found.size()));
        StringJoiner preview = new StringJoiner(",", "[", "]");
        for (Ruin r : selected) {
            preview.add("{\"block\":" + quote(r.block.name) + ",\"x\":" + r.x + ",\"y\":" + r.y
                + ",\"estimated_items\":" + value(u, r) + "}");
        }
        if (action.equals("start")) {
            if (!work.isEmpty()) return error("already running");
            removed = skipped = 0;
            owner = u;
            work.addAll(selected);
        }
        return "{\"ok\":true,\"found\":" + found.size() + ",\"selected\":" + preview + ",\"salvage\":" + status() + "}";
    }

    private static String error(String text) {
        return "{\"ok\":false,\"error\":" + quote(text) + "}";
    }

    String status() {
        Ruin r = work.peek();
        return "{\"remaining\":" + work.size() + ",\"removed\":" + removed + ",\"skipped\":" + skipped
            + ",\"target\":" + (r == null ? "null" : "[" + r.x + "," + r.y + "]") + "}";
    }

    void stop() {
        if (pending != null && owner != null) owner.plans.remove(pending, true);
        pending = null;
        owner = null;
        work.clear();
    }

    // 原版拆除计划仅记录坐标。每帧在 Logic 消费计划之前核对对象及拆除过渡状态。
    void validate() {
        if (work.isEmpty()) return;
        if (!state.isGame() || player.dead() || player.unit() != owner || !owner.canBuild()) {
            stop();
            return;
        }
        if (pending == null) return;
        Ruin r = work.peek();
        Building now = world.build(r.x, r.y);
        boolean transition = now instanceof ConstructBuild c && c.team == owner.team
            && c.previous == r.block && c.current == r.block && !c.wasConstructing;
        if (Time.millis() < deadline && owner.plans.contains(pending, true)
            && (transition || value(owner, r) > 0)) return;
        owner.plans.remove(pending, true);
        pending = null;
        work.remove();
        if (now == null) removed++;
        else skipped++;
    }

    Building approach(Unit u) {
        while (!work.isEmpty() && pending == null && u == owner && u.plans.isEmpty()) {
            Ruin r = work.peek();
            if (value(u, r) <= 0) {
                work.remove();
                skipped++;
                continue;
            }
            if (!u.within(r.building, u.type.buildRange * 0.65f)) return r.building;
            pending = new BuildPlan(r.x, r.y);
            deadline = Time.millis() + 30000;
            u.addBuild(pending);
        }
        return null;
    }

    boolean active() {
        return !work.isEmpty();
    }
}
