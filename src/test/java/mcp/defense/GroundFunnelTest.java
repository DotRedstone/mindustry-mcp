package mcp.defense;

import arc.struct.IntSeq;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.construction.ConstructionTask;
import mindustry.ai.Pathfinder;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.EntityCollisions;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;

import java.util.*;

import static mindustry.Vars.*;

public final class GroundFunnelTest {
    private static final String GATE = "gate_x:32,gate_y:23,axis:x,width:3";
    private static final String START = ",from_x:5,from_y:12,to_x:56,to_y:12";
    private static final String WALL = "{x1:32,y1:11,x2:32,y2:13}";
    private static final String TOP = "{x1:32,y1:13,x2:32,y2:13}";
    private static final String PART = "{x1:32,y1:11,x2:32,y2:12}";
    private static final String PLAN = GATE + START + ",segments:[" + WALL + "]";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static JsonValue query(String args) {
        var queue = player.unit().plans;
        var first = queue.isEmpty() ? null : queue.first();
        int size = queue.size;
        int stock = player.bestCore().items.get(Items.copper);
        int[] map = new int[world.width() * world.height()], packed = map.clone();
        for (Tile t : world.tiles) {
            map[t.array()] = PathSnapshot.pack(t);
            packed[t.array()] = pathfinder.get(t.x, t.y);
        }
        var reader = new JsonReader();
        var result = reader.parse(GroundFunnel.plan(reader.parse("{" + args + "}")));
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0, "preview");
        check(result.getBoolean("ok") == result.getBoolean("batch_ready"), "readiness");
        if (result.getBoolean("ok")) {
            check(reader.parse(ConstructionTask.validate(result)).getBoolean("ok"), "not valid");
            for (var p : result.get("plans")) {
                check(p.getString("block").equals("copper-wall") && world.tile(p.getInt("x"), p.getInt("y")).block() == Blocks.air,
                    "replacement or foreign plan");
            }
        } else check(result.get("plans").size == 0, "failed preview returned plans");
        check(queue.size == size && (size == 0 || queue.first() == first)
            && player.bestCore().items.get(Items.copper) == stock, "changed queue or stock");
        for (Tile t : world.tiles) {
            check(map[t.array()] == PathSnapshot.pack(t) && packed[t.array()] == pathfinder.get(t.x, t.y), "changed map");
        }
        return result;
    }

    private static void setup(int gateY) {
        player.team().cores().clear();
        world.loadGenerator(64, 48, tiles -> {
            tiles.fill();
            for (Tile t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x == 32 && Math.abs(t.y - gateY) > 1 && Math.abs(t.y - 12) > 1) t.setBlock(Blocks.stoneWall);
            }
            tiles.get(58, 12).setBlock(Blocks.coreShard, player.team(), 0);
        });
        player.bestCore().items.set(Items.copper, 500);
    }

    /** 独立运行 v160.9 的完整刷新，不向全局寻路线程注册。 */
    private static final class Reference extends Pathfinder.Flowfield {
        private final Tile goal = world.tile(56, 12);

        Reference() throws ReflectiveOperationException {
            team = state.rules.waveTeam;
            cost = Pathfinder.costTypes.get(Pathfinder.costGround);
            var setup = Pathfinder.Flowfield.class.getDeclaredMethod("setup");
            setup.setAccessible(true);
            setup.invoke(this);
            Arrays.fill(weights, -1);
            updateTargetPositions();
            var refresh = Pathfinder.class.getDeclaredMethod("updateTargets", Pathfinder.Flowfield.class);
            refresh.setAccessible(true);
            refresh.invoke(pathfinder, this);
            var update = Pathfinder.class.getDeclaredMethod("updateFrontier", Pathfinder.Flowfield.class, long.class);
            update.setAccessible(true);
            update.invoke(pathfinder, this, -1L);
            check(hasCompleteWeights(), "incomplete reference");
        }

        @Override
        protected void getPositions(IntSeq out) {
            out.add(goal.array());
        }
    }

    private static Tile point(JsonValue pair) {
        return world.tile(pair.getInt(0), pair.getInt(1));
    }

    // 在原图上直接走原版八邻和实体碰撞，逐步核对折线，包括未迈出的碰撞步。
    private static void compare(JsonValue report, EnemyFlow preview) throws ReflectiveOperationException {
        var ref = new Reference();
        for (Tile t : world.tiles) {
            check(preview.weight(t) == ref.completeWeights[t.array()]
                && preview.next(t) == pathfinder.getTargetTile(t, ref, true, 0), "field mismatch at " + t);
        }
        var row = report.get("routes").get(0);
        var points = row.get("waypoints");
        Tile t = point(points.get(0));
        int steps = 0;
        check(t == world.tile(5, 12) && !row.getBoolean("waypoints_truncated"), "sample changed");
        for (int i = 1; i < points.size; i++) {
            Tile end = point(points.get(i));
            while (t != end) {
                var next = pathfinder.getTargetTile(t, ref, true, 0);
                check(next == world.tile(t.x + Integer.signum(end.x - t.x), t.y + Integer.signum(end.y - t.y))
                    && !EntityCollisions.solid(next.x, next.y), "step mismatch at " + t);
                t = next;
                steps++;
            }
        }
        check(steps == row.getInt("steps") && point(row.get("end")) == t, "length mismatch");
        if (row.getString("stop").equals("collision")) {
            Tile blocked = pathfinder.getTargetTile(t, ref, true, 0);
            check(EntityCollisions.solid(blocked.x, blocked.y) && point(row.get("blocked_at")) == blocked, "collision");
        } else check(row.getString("stop").equals("target") && t == ref.goal, "wrong goal");
    }

    private static void reference(int gateY, boolean success) throws ReflectiveOperationException {
        setup(gateY);
        var r = query(PLAN.replace("gate_y:23", "gate_y:" + gateY));
        check(r.getBoolean("ok") == success, r.toString());
        check(r.get("before").getInt("bypass_routes") == 1 && r.get("before").getInt("outside_routes") == 1, "baseline");
        var after = r.get("after");
        if (success) {
            check(after.getInt("redirected") == 1 && r.get("plans").size == 3
                && after.getInt("outside_routes") == 0 && r.get("duo_sites").size == 2, "redirect");
        } else {
            check(after.getInt("stopped_routes") == 1 && after.getInt("redirected") == 0
                && after.get("routes").get(0).getString("outcome").equals("stopped_at_new_wall"), r.toString());
        }
        var goals = List.of(world.tile(56, 12));
        var base = new EnemyFlow(state.rules.waveTeam, Pathfinder.costGround, goals);
        compare(r.get("before"), base);
        var walls = Set.of(world.tile(32, 11), world.tile(32, 12), world.tile(32, 13));
        if (success) {
            var proposed = new HashSet<Tile>();
            for (var plan : r.get("plans")) proposed.add(world.tile(plan.getInt("x"), plan.getInt("y")));
            check(proposed.equals(walls), "different walls from preview");
        }
        var overlay = new EnemyFlow(base, state.rules.waveTeam, goals, walls, player.team());
        for (var t : walls) t.setBlock(Blocks.copperWall, player.team(), 0);
        compare(after, overlay);
        System.out.println("GroundFunnelTest y=" + gateY + " before=" + r.get("before").get("routes").get(0).getInt("steps")
            + " after=" + after.get("routes").get(0).getInt("steps") + " outcome=" + after.get("routes").get(0).getString("outcome"));
    }

    private static void alternateCore() {
        setup(23);
        world.tile(53, 23).setBlock(Blocks.coreShard, player.team(), 0);
        var changed = query(PLAN.replace(",to_x:56,to_y:12", ""));
        check(!changed.getBoolean("ok") && changed.get("before").getInt("target_count") == 2
            && changed.get("after").getInt("changed_target") == 1, changed.toString());
    }

    private static void twoFronts() {
        setup(23);
        for (int y = 37; y <= 39; y++) world.tile(32, y).setAir();
        world.tile(58, 38).setBlock(Blocks.coreShard, player.team(), 0);
        var north = world.tile(5, 38);
        var south = world.tile(5, 12);
        spawner.getSpawns().add(north);
        spawner.getSpawns().add(south);
        try {
            String one = GATE + ",segments:[" + WALL + "]";
            String both = one + ",other_gates:[{gate_x:32,gate_y:38,axis:x}]";
            check(!query(one).getBoolean("ok"), "unprotected northern approach");
            var r = query(both);
            check(r.getBoolean("ok") && r.get("plans").size == 3 && r.get("gate_sites").size == 2
                && !r.getBoolean("crossfire_ready"), r.toString());
            check(r.get("after").getInt("redirected") == 4 && r.get("after").getInt("through_gate") == 8,
                "count both fronts once");
            for (var route : r.get("after").get("routes")) {
                int index = route.get("start").getInt(1) > 30 ? 1 : 0;
                check(route.getInt("gate_index") == index, route.toString());
            }
            check(!query(both.replace("gate_y:38", "gate_y:23")).getBoolean("ok"), "overlapping gates");
            check(!query(both.replace("gate_y:38", "gate_y:12")).getBoolean("ok"), "blocked second gate");
            check(!query(both.replace("axis:x}]", "axis:z}]")).getBoolean("ok"), "malformed secondary gate");
            System.out.println("GroundFunnelTest two fronts: 4 redirected, 8 through gates");
        } finally {
            spawner.getSpawns().remove(north);
            spawner.getSpawns().remove(south);
        }
    }

    private static void diagonal() {
        setup(23);
        world.tile(31, 9).setBlock(Blocks.stoneWall);
        world.tile(33, 15).setBlock(Blocks.stoneWall);
        var r = query(PLAN.replace(WALL, "{x1:31,y1:10,x2:33,y2:14}"));
        check(r.getBoolean("ok") && r.get("plans").size == 7, r.toString());
        Tile last = null;
        for (var plan : r.get("plans")) {
            Tile t = world.tile(plan.getInt("x"), plan.getInt("y"));
            check(last == null || last.adjacentTo(t), "diagonal crack");
            last = t;
        }
    }

    private static void searchBudget() {
        player.team().cores().clear();
        world.loadGenerator(160, 160, tiles -> {
            tiles.fill();
            for (Tile t : tiles) t.setFloor(Blocks.stone.asFloor());
            tiles.get(58, 12).setBlock(Blocks.coreShard, player.team(), 0);
        });
        var segments = new StringJoiner(",");
        for (int y = 50; y < 56; y++) segments.add("{x1:32,y1:" + y + ",x2:32,y2:" + y + "}");
        var r = query(PLAN.replace(WALL, segments.toString()));
        check(!r.getBoolean("ok") && r.getBoolean("search_truncated") && r.getInt("candidates") == 63
            && r.get("trials").size == 40 && r.get("trials").get(39).getInt("walls") == 6, "flow budget");
    }

    private static void guardrails() {
        setup(23);
        var gate = new FunnelGate(world.tile(8, 8), "y", 1, Set.of());
        check(gate.crossing(List.of(world.tile(7, 7), world.tile(8, 8), world.tile(9, 9))) == gate.center,
            "diagonal through single gate");
        check(gate.crossing(List.of(world.tile(7, 7), world.tile(8, 8), world.tile(9, 7))) == null,
            "touch and return");
        for (var bad : List.of(",axis:y", ",extra:true", ",dry_run:0", ",max_walls:0", ",max_walls:65", ",to_x:7")) {
            check(!query(PLAN + bad).getBoolean("ok"), bad);
        }
        for (var bad : List.of("[]", "[{}]", "[{x1:32,y1:11,x2:32,y2:12.5}]", "[{x1:32,y1:11,x2:32,y2:77}]")) {
            check(!query(GATE + START + ",segments:" + bad).getBoolean("ok"), bad);
        }
        check(!query(PLAN + ",max_walls:2").getBoolean("ok"), "wall limit");
        check(!query(PLAN.replace("width:3", "width:4")).getBoolean("ok"), "gate too narrow");
        check(!query(PLAN.replace(WALL, "{x1:32,y1:22,x2:32,y2:24}")).getBoolean("ok"), "blocked gate");
        var partial = query(PLAN.replace(WALL, PART));
        check(!partial.getBoolean("ok") && partial.get("trials").get(0).has("open_end")
            && partial.get("after").getInt("bypass_routes") == 1, "wall end");
        var combined = query(PLAN.replace(WALL, PART + "," + TOP) + ",dry_run:false");
        check(combined.getBoolean("ok") && combined.get("evaluated_segments").size == 2, "multi-segment");
        var candidate = query(PLAN.replace(WALL, "{x1:31,y1:11,x2:32,y2:13}," + WALL));
        check(candidate.getBoolean("ok") && candidate.get("plans").size == 3
            && candidate.get("evaluated_segments").getInt(0) == 1, "short first");
        var tile = world.tile(32, 12);
        tile.setBlock(Blocks.conveyor, player.team(), 0);
        check(!query(PLAN).getBoolean("ok") && tile.block() == Blocks.conveyor, "old belt");
        tile.setAir();
        player.unit().addBuild(new BuildPlan(32, 12, 0, Blocks.copperWall));
        try {
            check(!query(PLAN).getBoolean("ok"), "reserved");
        } finally {
            player.unit().plans.clear();
        }
        state.rules.bannedBlocks.add(Blocks.copperWall);
        try {
            check(!query(PLAN).getBoolean("ok"), "banned");
        } finally {
            state.rules.bannedBlocks.remove(Blocks.copperWall);
        }
        state.rules.bannedBlocks.add(Blocks.duo);
        try {
            var noSite = query(PLAN);
            check(!noSite.getBoolean("ok") && noSite.get("trials").get(0).getString("error").equals("no_crossfire_site"),
                "impossible crossfire");
        } finally {
            state.rules.bannedBlocks.remove(Blocks.duo);
        }
        var spawn = world.tile(30, 12);
        spawner.getSpawns().add(spawn);
        try {
            check(!query(PLAN).getBoolean("ok"), "drop zone");
        } finally {
            spawner.getSpawns().remove(spawn);
        }
        int price = Math.round(Blocks.copperWall.requirements[0].amount * state.rules.buildCostMultiplier) * 3;
        player.bestCore().items.set(Items.copper, price - 1);
        var poor = query(PLAN);
        check(!poor.getBoolean("ok") && poor.get("construction").get("missing_cost").getInt("copper") == 1, "missing copper");
        player.bestCore().items.set(Items.copper, price);
        check(query(PLAN).getBoolean("ok"), "exact budget");
        world.tile(32, 17).setAir();
        var flank = query(PLAN);
        check(!flank.getBoolean("ok") && flank.get("after").getInt("bypass_routes") == 1, "third route");
        player.bestCore().items.set(Items.copper, 500);
        var both = query(PLAN.replace(WALL, WALL + ",{x1:32,y1:17,x2:32,y2:17}"));
        check(both.getBoolean("ok") && both.get("plans").size == 4 && both.get("evaluated_segments").size == 2,
            "two side passages");
        for (int y = 0; y < world.height(); y++) world.tile(28, y).setBlock(Blocks.stoneWall);
        check(query(PLAN).get("before").getInt("prediction_missing") == 1, "unreachable");
    }

    private static void guns() {
        setup(23);
        check(query(PLAN.replace(START, "")).getString("error").equals("no_matching_origins"), "no start");
        var spawn = world.tile(6, 12);
        spawner.getSpawns().add(spawn);
        try {
            var request = PLAN.replace(START, "");
            var low = world.tile(30, 19);
            var high = world.tile(30, 27);
            low.setBlock(Blocks.duo, player.team(), 0);
            high.setBlock(Blocks.duo, player.team(), 0);
            var empty = query(request);
            check(empty.getBoolean("ok") && empty.get("after").getInt("redirected") == 4, empty.toString());
            check(!empty.get("gate").get("fire").getBoolean("crossfire_ready"), "unloaded");
            ((ItemTurretBuild)low.build).handleItem(null, Items.copper);
            var half = query(request).get("gate").get("fire");
            check(half.get("low").get("needs_fire").size == 0 && half.get("high").get("needs_fire").size == 3,
                "one side");
            ((ItemTurretBuild)high.build).handleItem(null, Items.copper);
            var ready = query(request);
            check(ready.get("gate").get("fire").getBoolean("crossfire_ready"), "crossfire");
            for (var row : ready.get("after").get("routes")) {
                check(point(row.get("destination")) == player.bestCore().tile && row.has("gate_at")
                    && row.getString("stop").equals("core_contact"), "wrong destination");
            }
            var other = world.tile(48, 12);
            spawner.getSpawns().add(other);
            try {
                var split = query(request);
                check(!split.getBoolean("ok") && split.get("after").getInt("redirected") == 4
                    && split.get("after").getInt("outside_routes") == 4 && split.get("after").getInt("bypass_routes") == 4,
                    "partial redirect hid outside samples");
            } finally {
                spawner.getSpawns().remove(other);
            }
            for (var p : ready.get("plans")) world.tile(p.getInt("x"), p.getInt("y")).setBlock(Blocks.copperWall, player.team(), 0);
            check(query(request).getString("error").equals("no_confirmed_bypass"), "unnecessary wall");
        } finally {
            spawner.getSpawns().remove(spawn);
        }
    }

    public static void run() {
        float drop = state.rules.dropZoneRadius;
        state.rules.dropZoneRadius = 4 * tilesize;
        try {
            reference(23, true);
            reference(40, false);
            alternateCore();
            twoFronts();
            diagonal();
            guardrails();
            guns();
            searchBudget();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("v160.9 Pathfinder API changed", e);
        } finally {
            state.rules.dropZoneRadius = drop;
            player.team().cores().clear();
        }
        System.out.println("GroundFunnelTest OK");
    }
}
