package mcp.power;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.RegressionSuite;
import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.power.PowerGenerator.GeneratorBuild;

import static mindustry.Vars.*;

public final class PowerAuditTest {
    private static final JsonReader reader = new JsonReader();

    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void near(double actual, double expected) {
        check(Math.abs(actual - expected) < 0.0001, actual + " != " + expected);
    }

    private static Building place(Block block, int x, int y) {
        world.tile(x, y).setBlock(block, player.team(), 0);
        return world.build(x, y);
    }

    private static void link(Building node, Building end) {
        node.configured(null, end.pos());
        check(node.power.graph == end.power.graph, "failed to link " + node + " to " + end);
    }

    private static String snapshot() {
        var out = new StringBuilder().append(Time.delta).append(player.unit().plans);
        for (var b : player.team().data().buildings) {
            if (b.power == null) continue;
            var g = b.power.graph;
            out.append(b.id).append('/').append(b.enabled).append('/').append(b.shouldConsumePower)
                .append('/').append(b.power.status).append('/').append(b.power.links)
                .append('/').append(g.getID()).append('/').append(g.getLastPowerNeeded())
                .append('/').append(g.getLastPowerProduced()).append('/').append(g.getBatteryStored());
        }
        return out.toString();
    }

    private static JsonValue audit(String args) {
        String before = snapshot();
        var q = reader.parse(PowerAudit.audit(args == null ? null : reader.parse(args)));
        var status = reader.parse(PowerAudit.status());
        check(before.equals(snapshot()), "changed power state");
        check(q.getBoolean("ok"), q);
        for (String key : new String[]{"grids", "produced_per_sec", "needed_per_sec"})
            check(q.getLong(key) == status.getLong(key), q);
        return q;
    }

    private static JsonValue grid(JsonValue q, Building b) {
        for (var item : q.get("networks"))
            if (item.getInt("graph_id") == b.power.graph.getID()) return item;
        throw new AssertionError(q);
    }

    private static void rates() {
        var panel = (GeneratorBuild)place(Blocks.solarPanel, 2, 4);
        var node = place(Blocks.powerNode, 5, 4);
        var gun = place(Blocks.lancer, 10, 4);
        link(node, panel);
        link(node, gun);
        panel.productionEfficiency = 1;
        gun.shouldConsumePower = true;
        panel.applyBoost(1.5f, 100);
        gun.applyBoost(1.5f, 100);
        var graph = gun.power.graph;
        graph.update();
        for (float delta : new float[]{0.25f, 1, 2, 0}) {
            Time.delta = delta;
            // 原 get_status 的换算随帧时长变化；零帧长也不能修改 Time.delta 来探测。
            near(graph.getPowerProduced() * 60, 10.8 * delta);
            near(graph.getPowerNeeded() * 60, 540 * delta);
            var q = audit(null);
            check(q.getInt("grids") == 1 && q.getInt("produced_per_sec") == 11
                && q.getInt("needed_per_sec") == 540, q);
            var grid = grid(q, gun);
            near(grid.getDouble("produced_per_sec"), 10.8);
            near(grid.getDouble("needed_per_sec"), 540);
            near(grid.getDouble("deficit_per_sec"), 529.2);
            check(grid.getInt("low_supply") == 1 && grid.getString("supply").equals("deficit"), grid);
            var link = reader.parse(PowerLink.plan(reader.parse("{from_x:2,from_y:4,x:10,y:4}")));
            var target = link.get("target");
            check(link.getBoolean("connected") && link.getString("diagnosis").equals("low_supply"), link);
            near(target.getDouble("produced"), graph.getPowerProduced());
            near(target.getDouble("needed"), graph.getPowerNeeded());
            near(target.getDouble("produced_per_sec"), 10.8);
            near(target.getDouble("needed_per_sec"), 540);
            System.out.println("PowerAudit delta=" + delta + " old=" + graph.getPowerProduced() * 60
                + "/" + graph.getPowerNeeded() * 60 + " normalized=" + grid.getDouble("produced_per_sec")
                + "/" + grid.getDouble("needed_per_sec"));
        }
        gun.applySlowdown(0.5f, 100);
        panel.productionEfficiency = 0.25f;
        var mixed = grid(audit("{}"), gun);
        near(mixed.getDouble("produced_per_sec"), 2.7);
        near(mixed.getDouble("needed_per_sec"), 180);
        Time.delta = 1;
        panel.productionEfficiency = 0;
        gun.shouldConsumePower = false;
        graph.update();
        var idle = grid(audit("{}"), gun);
        check(idle.getInt("produced_per_sec") == 0 && idle.getInt("needed_per_sec") == 0
            && idle.getInt("requesting_affected") == 0
            && !idle.get("affected_loads").get(0).getBoolean("requesting"), idle);
        gun.enabled = false;
        check(grid(audit("{}"), gun).getInt("unpowered") == 0, "disabled consumer");
    }

    private static void split() {
        RegressionSuite.reset();
        var source = place(Blocks.powerSource, 2, 5);
        var gun = place(Blocks.lancer, 14, 5);
        gun.shouldConsumePower = true;
        gun.power.graph.update();
        var q = audit("{}");
        var island = grid(q, gun);
        check(q.getInt("grids") == 2 && q.getInt("produced_per_sec") > q.getInt("needed_per_sec")
            && q.getInt("deficit_grids") == 1 && q.getInt("critical_affected") == 1
            && island.getBoolean("isolated") && island.getInt("critical_affected") == 1
            && island.getInt("unpowered") == 1 && island.getInt("deficit_per_sec") == 360, q);
        var relay = place(Blocks.powerNode, 8, 5);
        link(relay, source);
        link(relay, gun);
        gun.power.graph.update();
        q = audit("{}");
        var online = grid(q, gun);
        check(q.getInt("grids") == 1 && online.getInt("members") == 3
            && online.get("anchor").getInt("x") == 2 && online.getInt("unpowered") == 0
            && online.getInt("consumers") == 1 && online.getInt("generators") == 1
            && online.get("affected_loads").size == 0 && gun.power.status == 1, q);
        relay.tile.remove();
        gun.power.graph.update();
        q = audit("{}");
        var fault = grid(q, gun).get("affected_loads").get(0);
        check(q.getInt("grids") == 2 && grid(q, source).getBoolean("isolated")
            && fault.getInt("x") == 14 && fault.getInt("y") == 5 && fault.getBoolean("requesting")
            && fault.getString("delivery").equals("unpowered"), q);
    }

    private static void storage() {
        RegressionSuite.reset();
        var node = place(Blocks.powerNode, 4, 4);
        var battery = place(Blocks.battery, 12, 4);
        battery.power.status = 0.5f;
        world.tile(20, 4).setBlock(Blocks.powerSource, Team.crux, 0);
        var q = audit("{}");
        var empty = grid(q, node);
        var bank = grid(q, battery);
        check(q.getInt("grids") == 2 && q.getInt("produced_per_sec") == 0
            && empty.getBoolean("nodes_only") && empty.getInt("unpowered") == 0
            && !bank.getBoolean("nodes_only") && bank.getInt("batteries") == 1
            && bank.getInt("consumers") == 0 && bank.getInt("stored") == 2000
            && bank.getInt("capacity") == 4000 && bank.getInt("low_supply") == 0, q);
        var gun = place(Blocks.lancer, 13, 4);
        gun.shouldConsumePower = true;
        gun.power.graph.update();
        var backed = grid(audit("{}"), gun);
        check(backed.getString("supply").equals("battery_only") && backed.getInt("deficit_per_sec") == 360
            && backed.getInt("unpowered") == 0 && backed.getInt("low_supply") == 0, backed);
        near(backed.getDouble("stored"), gun.power.graph.getBatteryStored());
        battery.enabled = false;
        var off = grid(audit("{}"), gun);
        check(off.getInt("stored") == 0 && off.getInt("capacity") == 0, off);
    }

    private static void dualRole() {
        RegressionSuite.reset();
        var reactor = (GeneratorBuild)place(Blocks.impactReactor, 10, 10);
        reactor.productionEfficiency = 0.5f;
        reactor.shouldConsumePower = true;
        var q = grid(audit("{}"), reactor);
        check(q.getInt("generators") == 1 && q.getInt("consumers") == 1 && q.getInt("batteries") == 0, q);
        near(q.getDouble("needed_per_sec"), 1500);
        near(q.getDouble("produced_per_sec"), 3900);
        reactor.enabled = false;
        reactor.shouldConsumePower = false;
        var off = grid(audit("{}"), reactor);
        check(off.getInt("produced_per_sec") == 0 && off.getInt("needed_per_sec") == 0, off);
    }

    private static void limits() {
        RegressionSuite.reset();
        var node = place(Blocks.powerNode, 8, 8);
        var factory = place(Blocks.siliconSmelter, 4, 8);
        var gun = place(Blocks.arc, 12, 8);
        link(node, factory);
        link(node, gun);
        gun.shouldConsumePower = true;
        node.power.graph.update();
        place(Blocks.powerNode, 2, 2);
        var q = audit("{limit:1,load_limit:1}");
        var top = grid(q, node);
        check(q.getBoolean("truncated") && q.getInt("grids") == 2 && q.get("networks").size == 1
            && top.getBoolean("loads_truncated") && top.getInt("unpowered") == 2
            && top.get("affected_loads").size == 1 && top.get("affected_loads").get(0).getInt("x") == 12, q);
        var complete = audit("{limit:32,load_limit:8}");
        check(!complete.getBoolean("truncated") && complete.get("networks").size == 2
            && grid(complete, node).get("affected_loads").size == 2, complete);
        for (String args : new String[]{"[]", "{limit:0}", "{limit:33}", "{limit:2.5}", "{limit:true}",
            "{limit:1,limit:2}", "{load_limit:9}", "{limit:4294967297}", "{execute:true}"}) {
            check(!reader.parse(PowerAudit.audit(reader.parse(args))).getBoolean("ok"), args);
        }
    }

    public static void run() {
        float old = Time.delta;
        try {
            Time.delta = 1;
            rates();
            split();
            storage();
            dualRole();
            limits();
        } finally {
            Time.delta = old;
        }
        System.out.println("PowerAuditTest OK");
    }
}
