package mcp.logistics;

import mcp.construction.BuildTools;

import arc.math.geom.Point2;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;

import static mindustry.Vars.*;

/** 复用 ConveyorRouterTest 的原版环境，每个场景重建地图与单位。 */
public final class BridgeRouteTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void put(int x, int y, Block block, int dir) {
        world.tile(x, y).setBlock(block, player.team(), dir);
    }

    private static void reset() {
        if (!player.dead()) player.unit().remove();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    // 仅 y=10 有一条刚好能跨过的通道，避免冲突用例从其他位置架桥。
    private static void barrier() {
        reset();
        for (int y = 0; y < 32; y++) {
            for (int x = 10; x <= 14; x++) {
                if (y != 10 || (x > 10 && x < 14)) put(x, y, Blocks.copperWall, 0);
            }
        }
    }

    private static JsonValue route(boolean preview, String options) {
        var reader = new JsonReader();
        var args = reader.parse("{from_x:8,from_y:10,to_x:16,to_y:10,dry_run:" + preview + options + "}");
        int size = player.unit().plans.size;
        var result = reader.parse(ConveyorRouter.route(args));
        int queued = result.getInt("queued");
        check(player.unit().plans.size == size + queued, result.toString());
        if (preview || !result.getBoolean("ok")) check(queued == 0, result.toString());
        return result;
    }

    private static void reject(String reason) {
        check(!route(false, ",allow_bridges:true").getBoolean("ok"), reason);
    }

    private static void verifyQueue(JsonValue plans) {
        check(player.unit().plans.size == plans.size, "queue length");
        for (JsonValue p : plans) {
            var plan = player.unit().plans.find(b -> b.x == p.getInt("x") && b.y == p.getInt("y"));
            check(plan != null && plan.block.name.equals(p.getString("block"))
                && plan.rotation == p.getInt("rotation"), p.toString());
            if (p.has("bridge_to")) {
                var to = p.get("bridge_to");
                check(new Point2(to.getInt(0) - plan.x, to.getInt(1) - plan.y).equals(plan.config), p.toString());
            } else check(plan.config == null, p.toString());
        }
    }

    public static void run() {
        boolean infinite = state.rules.infiniteResources;
        state.rules.infiniteResources = true;
        reset();
        put(12, 10, Blocks.copperWall, 0);
        check(route(true, ",allow_bridges:true").getInt("bridges") == 0, "prefer short detour");
        barrier();
        check(!route(false, "").getBoolean("ok"), "default off");
        check(!route(false, ",allow_bridges:false").getBoolean("ok"), "explicit off");
        var preview = route(true, ",allow_bridges:true,allow_junctions:false");
        check(preview.getBoolean("ok") && preview.getInt("bridges") == 1, preview.toString());
        var plans = preview.get("plans");
        check(plans.size == 6 && plans.get(2).getInt("x") == 10 && plans.get(3).getInt("x") == 14, plans.toString());
        check(plans.get(2).getString("block").equals("bridge-conveyor")
            && plans.get(3).getString("block").equals("bridge-conveyor") && !plans.get(3).has("bridge_to"), plans.toString());
        var to = plans.get(2).get("bridge_to");
        check(to.getInt(0) == 14 && to.getInt(1) == 10, plans.toString());
        var actual = route(false, ",allow_bridges:true");
        check(actual.get("plans").toString().equals(plans.toString()), actual.toString());
        verifyQueue(plans);
        check(player.unit().plans.get(2).x == 14 && player.unit().plans.get(3).x == 10, "receiver first");
        reject("queued endpoints");

        // 用原版配置处理器验证相对坐标、同队同型链接和进出料方向。
        for (BuildPlan p : player.unit().plans) put(p.x, p.y, p.block, p.rotation);
        var sender = (ItemBridgeBuild)world.tile(10, 10).build;
        var receiver = (ItemBridgeBuild)world.tile(14, 10).build;
        sender.configured(null, player.unit().plans.get(3).config);
        check(sender.link == receiver.pos() && receiver.link == -1
            && ((ItemBridge)Blocks.itemBridge).linkValid(sender.tile, receiver.tile), "original link");
        check(sender.acceptItem(world.tile(9, 10).build, Items.copper) && receiver.acceptItem(sender, Items.copper)
            && receiver.canDump(world.tile(15, 10).build, Items.copper), "bridge ports");

        barrier();
        preview.get("dry_run").set(false);
        var batch = new JsonReader().parse(BuildTools.batchBuild(preview));
        check(batch.getBoolean("ok"), batch.toString());
        verifyQueue(plans);
        barrier();
        put(16, 10, Blocks.titaniumConveyor, 2);
        var reader = new JsonReader();
        var west = reader.parse(ConveyorRouter.route(reader.parse(
            "{from_x:16,from_y:10,to_x:8,to_y:10,allow_bridges:true}")));
        check(west.getBoolean("ok") && west.getInt("queued") == 5, west.toString());
        verifyQueue(west.get("plans"));
        check(new Point2(-4, 0).equals(player.unit().plans.get(3).config), "negative offset");
        reset();
        for (int x = 0; x < 32; x++) world.tile(x, 12).setFloor(Blocks.deepwater.asFloor());
        var north = reader.parse(ConveyorRouter.route(reader.parse(
            "{from_x:10,from_y:8,to_x:10,to_y:16,allow_bridges:true,dry_run:true}")));
        check(north.getBoolean("ok") && north.getInt("bridges") == 1, north.toString());
        for (JsonValue p : north.get("plans")) {
            if (p.has("bridge_to")) {
                check(p.getInt("x") == p.get("bridge_to").getInt(0)
                    && p.getInt("y") < 12 && p.get("bridge_to").getInt(1) > 12, p.toString());
            }
        }
        reset();
        for (int y = 0; y < 32; y++) {
            put(10, y, Blocks.copperWall, 0);
            put(14, y, Blocks.copperWall, 0);
        }
        reject("two bridges required");
        barrier();
        put(10, 10, Blocks.copperWall, 0);
        reject("span too long");
        barrier();
        put(14, 10, Blocks.itemBridge, 0);
        reject("occupied receiver");
        barrier();
        player.unit().addBuild(new BuildPlan(10, 10, 0, Blocks.conveyor));
        reject("reserved sender");
        barrier();
        put(10, 9, Blocks.conveyor, 1);
        reject("side input");
        barrier();
        put(14, 9, Blocks.conveyor, 0);
        reject("unintended receiver output");
        barrier();
        put(14, 9, Blocks.air, 0);
        player.unit().addBuild(new BuildPlan(14, 9, 1, Blocks.conveyor));
        reject("queued side input");
        barrier();
        put(14, 7, Blocks.itemBridge, 0);
        ((ItemBridgeBuild)world.tile(14, 7).build).link = world.tile(14, 10).pos();
        reject("stale link");
        barrier();
        put(10, 7, Blocks.air, 0);
        player.unit().addBuild(new BuildPlan(10, 7, 0, Blocks.itemBridge, new Point2(0, 3)));
        reject("queued incoming link");
        barrier();
        put(5, 5, Blocks.coreShard, 0);
        state.rules.infiniteResources = false;
        reject("missing bridge cost");
        state.rules.infiniteResources = true;
        reset();
        for (int y = 0; y < 32; y++) put(12, y, Blocks.conveyor, 1);
        var across = route(true, ",allow_bridges:true");
        check(across.getInt("bridges") == 1 && across.getInt("junctions") == 0, across.toString());
        for (JsonValue p : across.get("plans")) check(p.getInt("x") != 12, "preserve line");
        state.rules.infiniteResources = infinite;
        reset();
        System.out.println("BridgeRouteTest OK");
    }
}
