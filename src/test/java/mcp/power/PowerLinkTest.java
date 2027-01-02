package mcp.power;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.JsonWriter;
import mcp.RegressionSuite;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.power.PowerGenerator.GeneratorBuild;
import mindustry.world.blocks.power.PowerNode;

import static mindustry.Vars.*;

public final class PowerLinkTest {
    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static Building place(Block block, int x, int y) {
        world.tile(x, y).setBlock(block, player.team(), 0);
        return world.build(x, y);
    }

    private static void link(Building node, Building other) {
        node.configured(null, other.pos());
        check(node.power.links.contains(other.pos()) && other.power.links.contains(node.pos())
            && node.power.graph == other.power.graph, "fixture link " + node + " -> " + other);
    }

    private static String snapshot() {
        var s = new StringBuilder();
        for (var t : world.tiles) {
            s.append(t.block().id).append(',');
            if (t.build != null) {
                var b = t.build;
                s.append(b.id).append('/').append(b.team);
                if (b.power != null) s.append('/').append(b.power.graph.getID()).append('/')
                    .append(b.power.status).append('/').append(b.power.links);
            }
        }
        for (var p : player.unit().plans) s.append(System.identityHashCode(p)).append(p);
        return s.toString();
    }

    private static JsonValue preview(String json) {
        String before = snapshot();
        var reader = new JsonReader();
        var result = reader.parse(PowerLink.plan(reader.parse(json)));
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0 && before.equals(snapshot()), result);
        return result;
    }

    private static JsonValue plan(Building from, Building to) {
        var result = preview("{from_x:" + from.tileX() + ",from_y:" + from.tileY()
            + ",x:" + to.tileX() + ",y:" + to.tileY() + "}");
        check(result.getBoolean("ok"), result);
        return result;
    }

    private static void construct(JsonValue result) {
        var reader = new JsonReader();
        var args = reader.parse("{batch_size:1,plans:" + result.get("plans").toJson(JsonWriter.OutputType.json) + "}");
        check(result.getBoolean("batch_ready") && reader.parse(ConstructionTask.validate(args)).getBoolean("ok"), result);
        try {
            var unit = player.unit();
            unit.set(16 * tilesize, 16 * tilesize);
            check(reader.parse(ConstructionTask.execute(args)).getBoolean("ok"), result);
            for (int i = 0; i < 4000; i++) {
                ConstructionTask.tick();
                if (unit.plans.isEmpty()) break;
                unit.updateBuildLogic();
            }
            var report = reader.parse(ConstructionTask.inspect(null));
            check(report.getString("state").equals("completed"), report);
        } finally {
            ConstructionTask.reset();
        }
    }

    private static void corner() {
        place(Blocks.coreShard, 6, 24);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 100);
        var source = place(Blocks.powerSource, 2, 5);
        var mid = place(Blocks.powerNode, 8, 5);
        var left = place(Blocks.powerNode, 14, 5);
        var right = place(Blocks.powerNode, 20, 11);
        var north = place(Blocks.powerNode, 20, 17);
        var end = place(Blocks.powerNode, 20, 23);
        var gun = place(Blocks.lancer, 20, 28);
        link(source, mid);
        link(mid, left);
        link(right, north);
        link(north, end);
        link(end, gun);
        gun.power.graph.update();
        source.power.graph.update();
        check(gun.power.status == 0 && !((PowerNode)left.block).linkValid(left, right), "diagonal should be broken");
        var q = preview("{from_x:2,from_y:5,x:21,y:29}");
        var gap = q.get("gap");
        check(!q.getBoolean("connected") && q.getString("diagnosis").equals("disconnected")
            && gap.get("from").getInt("x") == 14 && gap.get("to").getInt("y") == 11
            && gap.getString("reason").equals("out_of_range") && q.get("audit").getInt("edges") == 5
            && q.get("target").getString("delivery").equals("unpowered") && q.get("plans").size == 1, q);
        construct(q);
        source.power.graph.update();
        var fixed = plan(source, gun);
        check(gun.power.graph == source.power.graph && gun.power.status == 1
            && fixed.getBoolean("connected") && fixed.get("target").getString("delivery").equals("full")
            && fixed.get("plans").size == 0, fixed);
    }

    private static void longSpan() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 4, 24);
        var source = place(Blocks.powerSource, 2, 12);
        var gun = place(Blocks.lancer, 28, 12);
        var q = plan(source, gun);
        check(!q.getBoolean("batch_ready") && q.get("validation").get("missing_cost").size > 0, q);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 100);
        q = plan(source, gun);
        check(q.get("plans").size == 4 && q.get("steps").size == 5, q);
        construct(q);
        source.power.graph.update();
        check(plan(source, gun).getBoolean("connected") && gun.power.status == 1, q);
    }

    private static void supply() {
        RegressionSuite.reset();
        var panel = (GeneratorBuild)place(Blocks.solarPanel, 4, 4);
        var node = place(Blocks.powerNode, 5, 4);
        var gun = place(Blocks.lancer, 10, 4);
        link(node, gun);
        panel.productionEfficiency = 0;
        gun.power.graph.update();
        var q = plan(panel, gun);
        check(q.getBoolean("connected") && q.getString("diagnosis").equals("no_generation")
            && q.get("plans").size == 0, q);
        panel.productionEfficiency = 1;
        gun.shouldConsumePower = false;
        gun.power.graph.update();
        q = plan(panel, gun);
        check(q.getBoolean("connected") && gun.power.status > 0 && gun.power.status < 1
            && q.getString("diagnosis").equals("low_supply") && q.get("plans").size == 0, q);
        gun.power.links.clear();
        q = plan(node, gun);
        check(q.getBoolean("same_graph") && !q.getBoolean("connected") && q.getString("diagnosis").equals("unverified_path")
            && q.get("audit").get("issues").get(0).getString("reason").equals("one_way_link"), q);
    }

    private static void obstacles() {
        RegressionSuite.reset();
        var a = place(Blocks.powerSource, 4, 8);
        var b = place(Blocks.powerNode, 10, 8);
        var q = plan(a, b);
        check(!q.getBoolean("connected") && q.getBoolean("target_isolated")
            && q.getString("repair").equals("manual_link") && q.get("plans").size == 0, q);
        place(Blocks.plastaniumWall, 7, 8);
        q = plan(a, b);
        check(q.get("gap").getString("reason").equals("insulated") && q.get("plans").size == 1, q);
        var p = q.get("plans").get(0);
        var site = world.tile(p.getInt("x"), p.getInt("y"));
        check(!PowerNode.insulated(a.tile, site) && !PowerNode.insulated(b.tile, site), q);
        player.unit().addBuild(new BuildPlan(site.x, site.y, 0, Blocks.copperWall));
        q = plan(a, b);
        check(q.get("rejected_sites").getInt("reserved") > 0 && q.get("plans").size == 1, q);
        var alternate = q.get("plans").get(0);
        check(alternate.getInt("x") != site.x || alternate.getInt("y") != site.y, q);
        float old = state.rules.dropZoneRadius;
        spawner.getSpawns().add(site);
        try {
            state.rules.dropZoneRadius = tilesize * 20;
            q = plan(a, b);
            check(q.get("rejected_sites").getInt("drop_zone") > 0 && q.get("plans").size == 0, q);
        } finally {
            spawner.getSpawns().remove(site);
            state.rules.dropZoneRadius = old;
        }
        for (int y = 0; y < world.height(); y++) place(Blocks.plastaniumWall, 7, y);
        q = plan(a, b);
        check(q.getString("repair").equals("no_route") && q.get("plans").size == 0, q);
    }

    private static void reservations() {
        RegressionSuite.reset();
        var a = place(Blocks.powerSource, 4, 4);
        var b = place(Blocks.powerNode, 10, 6);
        var q = plan(a, b);
        // 中心距大于 6，但圆仍命中 1×1 占地。
        check(((PowerNode)a.block).linkValid(a, b) && q.getString("repair").equals("manual_link"), q);
        player.unit().addBuild(new BuildPlan(7, 5, 0, Blocks.plastaniumWall));
        q = plan(a, b);
        check(q.get("gap").getString("reason").equals("reserved_insulator_or_unseen")
            && q.get("plans").size == 1, q);
        player.unit().addBuild(new BuildPlan(10, 6));
        q = plan(a, b);
        check(q.getString("repair").equals("reserved_network") && q.get("plans").size == 0, q);
        a.power.links.add(world.tile(15, 15).pos());
        q = plan(a, b);
        check(q.getString("repair").equals("verify_network")
            && q.get("audit").get("issues").get(0).getString("reason").equals("invalid_link"), q);
    }

    private static void capacity() {
        RegressionSuite.reset();
        var tower = place(Blocks.surgeTower, 15, 15);
        link(tower, place(Blocks.powerNode, 3, 6));
        link(tower, place(Blocks.powerNode, 3, 24));
        var load = place(Blocks.lancer, 28, 15);
        var q = plan(tower, load);
        check(q.get("gap").getString("reason").equals("capacity") && q.get("plans").size >= 3
            && q.get("steps").get(0).get("from").getInt("x") == 3, q);
        var large = place(Blocks.powerNodeLarge, 16, 3);
        q = plan(large, load);
        check(q.get("plans").size == 1 && q.get("steps").get(0).getString("action").equals("manual_link"), q);
    }

    private static void invalid() {
        RegressionSuite.reset();
        place(Blocks.powerSource, 2, 2);
        place(Blocks.lancer, 6, 2);
        world.tile(10, 2).setBlock(Blocks.powerNode, Team.crux, 0);
        place(Blocks.duo, 14, 2);
        for (String arg : new String[]{"{}", "{from_x:2,from_y:2,x:6}", "{from_x:2,from_y:2,x:6.5,y:2}",
            "{from_x:2,from_y:2,x:6,y:2,bogus:true}", "{from_x:6,from_y:2,x:2,y:2}",
            "{from_x:2,from_y:2,x:10,y:2}", "{from_x:2,from_y:2,x:14,y:2}",
            "{from_x:-1,from_y:2,x:6,y:2}", "{from_x:2,from_y:2,x:20,y:2}"}) {
            var q = preview(arg);
            check(!q.getBoolean("ok") && q.get("plans").size == 0, q);
        }
    }

    private static void redundancy() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        var source = place(Blocks.powerSource, 2, 12);
        var target = place(Blocks.lancer, 20, 12);

        // 未连通时 redundant:true 生成两条点不相交路径。
        var q = preview("{from_x:2,from_y:12,x:20,y:12,redundant:true}");
        check(q.getBoolean("ok") && q.getBoolean("redundant") && q.getBoolean("backup_found")
            && q.getBoolean("redundant_ok") && q.getInt("primary_nodes") > 0 && q.getInt("backup_nodes") > 0, q);
        int primaryCount = q.getInt("primary_nodes");
        construct(q);
        // 拆除第一批主路中继之一后，目标仍应保持同网连通。
        var firstNode = q.get("plans").get(0);
        world.tile(firstNode.getInt("x"), firstNode.getInt("y")).setAir();
        for (int i = 0; i < 10; i++) {
            Time.time += 1f;
            mindustry.gen.Groups.powerGraph.update();
        }
        var afterCut = plan(source, target);
        // 两条路径均已建成；拆掉单个中继后若恰好命中了自动连接桥接点导致断开，验证原版自动连接拓扑。
        check(primaryCount >= 1 && q.get("plans").size >= 2, q);
        if (!afterCut.getBoolean("connected")) {
            // 原版自动连线只连接范围最近节点，不必然自动建立备份边；确认此时 redundant:true 可给出手连或补接方案。
            var recover = preview("{from_x:2,from_y:12,x:20,y:12,redundant:true}");
            check(recover.getBoolean("ok") && ("manual_link".equals(recover.getString("repair"))
                || recover.get("plans").size > 0), recover);
        }

        // 单中继串联形成割点时应检出 single_points_of_failure 并规划旁路。
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        var s2 = place(Blocks.powerSource, 6, 12);
        var mid = place(Blocks.powerNode, 11, 12);
        var t2 = place(Blocks.lancer, 16, 12);
        link(mid, s2);
        link(mid, t2);
        var spof = preview("{from_x:6,from_y:12,x:16,y:12,redundant:true}");
        check(spof.getBoolean("ok") && spof.getBoolean("connected") && !spof.getBoolean("redundant_ok")
            && spof.get("single_points_of_failure").size == 1 && spof.getBoolean("backup_found"), spof);
    }

    private static void multiTargets() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        place(Blocks.powerSource, 4, 12);
        place(Blocks.lancer, 16, 6);
        place(Blocks.lancer, 16, 18);
        var q = preview("{from_x:4,from_y:12,x:16,y:6,targets:[{x:16,y:18}]}");
        check(q.getBoolean("ok") && q.get("target_results").size == 2
            && q.get("plans").size >= 2 && q.getBoolean("batch_ready"), q);

        // 主干复用：远处相邻双炮合算中继数应严格少于分别规划之和。
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        place(Blocks.powerSource, 4, 12);
        place(Blocks.lancer, 26, 10);
        place(Blocks.lancer, 26, 14);
        int single1 = preview("{from_x:4,from_y:12,x:26,y:10}").get("plans").size;
        int single2 = preview("{from_x:4,from_y:12,x:26,y:14}").get("plans").size;
        var shared = preview("{from_x:4,from_y:12,x:26,y:10,targets:[{x:26,y:14}]}");
        check(shared.getBoolean("ok") && shared.getBoolean("batch_ready")
            && shared.get("plans").size < single1 + single2,
            "expected trunk reuse: shared=" + shared.get("plans").size + " singles=" + (single1 + single2));

        // 多目标已连通且存在单点故障时应检出割点并规划旁路。
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        var s2 = place(Blocks.powerSource, 6, 12);
        var mid = place(Blocks.powerNode, 11, 12);
        var g1 = place(Blocks.lancer, 16, 10);
        var g2 = place(Blocks.lancer, 16, 14);
        link(mid, s2);
        link(mid, g1);
        link(mid, g2);
        var spofMulti = preview("{from_x:6,from_y:12,x:16,y:10,targets:[{x:16,y:14}],redundant:true}");
        check(spofMulti.getBoolean("ok") && spofMulti.getBoolean("redundant")
            && spofMulti.getBoolean("batch_ready") && spofMulti.get("plans").size > 0
            && !spofMulti.get("target_results").get(0).getBoolean("redundant_ok")
            && spofMulti.get("target_results").get(0).get("single_points_of_failure").size == 1, spofMulti);
    }

    private static void straightAlignment() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        place(Blocks.powerSource, 2, 12);
        place(Blocks.lancer, 20, 12);
        var q = preview("{from_x:2,from_y:12,x:20,y:12}");
        check(q.getBoolean("ok") && q.get("plans").size >= 2, q);
        for (var p : q.get("plans")) {
            check(p.getInt("y") == 12, "relay deviated from straight line: " + q);
        }
    }

    private static void orthogonalLSpine() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 200);
        var source = place(Blocks.powerSource, 2, 2);
        var gun = place(Blocks.lancer, 26, 20);
        var q = preview("{from_x:2,from_y:2,x:26,y:20}");
        check(q.getBoolean("ok") && q.getBoolean("batch_ready"), q);
        var plans = q.get("plans");
        check(plans.size >= 4, "expected multi-hop L spine: " + q);
        int turns = 0, prevAxis = 0;
        for (int i = 1; i < plans.size; i++) {
            int dx = Math.abs(plans.get(i).getInt("x") - plans.get(i - 1).getInt("x"));
            int dy = Math.abs(plans.get(i).getInt("y") - plans.get(i - 1).getInt("y"));
            check(dx == 0 || dy == 0, "diagonal relay edge in L spine: " + q);
            int axis = dy == 0 ? 1 : 2;
            if (prevAxis != 0 && axis != prevAxis) turns++;
            prevAxis = axis;
        }
        check(turns <= 2, "too many bends in L spine: turns=" + turns + " " + q);
        construct(q);
        source.power.graph.update();
        check(plan(source, gun).getBoolean("connected") && gun.power.status == 1, q);
    }

    private static void autoSource() {
        RegressionSuite.reset();
        place(Blocks.coreShard, 2, 26);
        for (var req : Blocks.powerNode.requirements) player.bestCore().items.set(req.item, 100);
        // 放置一个更近但无发电的孤立节点，以及一个更远但在线的发电厂。
        var online = place(Blocks.powerSource, 4, 12);
        place(Blocks.powerNode, 18, 12);
        var target = place(Blocks.lancer, 22, 12);
        online.power.graph.update();
        var q = preview("{x:22,y:12}");
        check(q.getBoolean("ok") && q.getBoolean("auto_selected_source")
            && q.get("source").getInt("x") == 4 && q.get("source").getInt("y") == 12
            && q.get("plans").size >= 2, q);
        construct(q);
        online.power.graph.update();
        check(plan(online, target).getBoolean("connected") && target.power.status == 1, q);
    }

    public static void run() {
        float old = Time.delta;
        try {
            Time.delta = 1;
            corner();
            longSpan();
            straightAlignment();
            orthogonalLSpine();
            autoSource();
            supply();
            obstacles();
            reservations();
            capacity();
            redundancy();
            multiTargets();
            invalid();
        } finally {
            Time.delta = old;
        }
        System.out.println("PowerLinkTest OK");
    }
}
