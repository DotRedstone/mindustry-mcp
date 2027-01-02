package mcp.logistics;

import arc.math.geom.Point2;
import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mcp.construction.ConstructionTask;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.gen.Groups;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;

import static mindustry.Vars.*;

/** [Test] 校验 route_conduit 跨带液桥仿真、交叉器防混液、异种液体拦截及队列操作。 */
public final class ConduitRouterTest {
    private static final JsonReader JSON = new JsonReader();

    private ConduitRouterTest() {}

    public static void run() {
        testBridgeOverBeltSimulation();
        testJunctionNoMixSimulation();
        testMismatchAndDryRunQueue();
        System.out.println("ConduitRouterTest OK");
    }

    private static void setupMap(int w, int h, boolean waterStrip) {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(w, h, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor((waterStrip && t.x <= 6 ? Blocks.water : Blocks.stone).asFloor());
            }
        });
        state.set(GameState.State.playing);
        state.rules.infiniteResources = false;
        state.rules.fog = false;
        state.rules.limitMapArea = false;
        world.tile(2, 24).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 4000);
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private static Jval call(String json) {
        return Jval.read(ConduitRouter.route(JSON.parse(json)));
    }

    private static void placePlans(Jval result) {
        for (Jval p : result.get("plans").asArray()) {
            int x = p.getInt("x", -1), y = p.getInt("y", -1), rot = p.getInt("rotation", 0);
            var block = content.blocks().find(b -> b.name.equals(p.getString("block")));
            world.tile(x, y).setBlock(block, player.team(), rot);
            if (p.has("bridge_to")) {
                var arr = p.get("bridge_to").asArray();
                ((ItemBridgeBuild) world.build(x, y)).configureAny(Point2.pack(arr.get(0).asInt(), arr.get(1).asInt()));
            }
        }
    }

    private static void sim(int ticks) {
        Time.delta = 1f;
        for (int t = 0; t < ticks; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
        }
    }

    private static void testBridgeOverBeltSimulation() {
        setupMap(36, 36, true);
        // 浅水泵 (5,12) 向东跨越纵向传送带 x=10（带墙体阻隔避免绕行），接至 cryofluid-mixer (15,12)。
        world.tile(5, 12).setBlock(Blocks.mechanicalPump, player.team(), 0);
        for (int y = 0; y < 36; y++) {
            world.tile(10, y).setBlock(Blocks.conveyor, player.team(), 1);
        }
        world.tile(15, 12).setBlock(Blocks.cryofluidMixer, player.team(), 0);
        world.tile(15, 14).setBlock(Blocks.itemSource, player.team(), 0);
        world.build(15, 14).configureAny(Items.titanium);
        world.tile(17, 12).setBlock(Blocks.powerSource, player.team(), 0);
        var src = world.build(17, 12);
        var mixer = world.build(15, 12);
        src.power.links.addUnique(mixer.pos());
        mixer.power.links.addUnique(src.pos());
        src.power.graph.addGraph(mixer.power.graph);

        Jval noBridge = call("{\"from_x\":5,\"from_y\":12,\"to_x\":15,\"to_y\":12,\"allow_bridges\":false}");
        check(!noBridge.getBool("ok", false), "expected failure without bridges across conveyor wall");

        Jval routed = call("{\"from_x\":5,\"from_y\":12,\"to_x\":15,\"to_y\":12,\"conduit\":\"pulse-conduit\",\"allow_bridges\":true}");
        check(routed.getBool("ok", false) && routed.getBool("dry_run", false)
            && routed.getInt("queued", -1) == 0 && routed.getInt("bridges", 0) == 1
            && "water".equals(routed.getString("liquid", "")), "bridge route failed: " + routed);

        Jval valid = Jval.read(ConstructionTask.validate(JSON.parse("{plans:" + routed.get("plans").toString() + "}")));
        check(valid.getBool("ok", false), "route plans failed ConstructionTask.validate: " + valid);

        placePlans(routed);
        sim(1800);
        check(mixer.liquids.get(Liquids.cryofluid) > 1f,
            "cryofluid mixer did not produce cryofluid, water=" + mixer.liquids.get(Liquids.water)
                + " cryo=" + mixer.liquids.get(Liquids.cryofluid));
    }

    private static void testJunctionNoMixSimulation() {
        setupMap(36, 36, false);
        // 横向 y=12 已有纯净 oil 脉冲导管（x=6..18）。
        world.tile(5, 12).setBlock(Blocks.liquidSource, player.team(), 0);
        world.build(5, 12).configureAny(Liquids.oil);
        for (int x = 6; x <= 18; x++) {
            world.tile(x, 12).setBlock(Blocks.pulseConduit, player.team(), 0);
        }
        world.tile(19, 12).setBlock(Blocks.liquidTank, player.team(), 0);

        // 纵向水线从 (12,7) 跨过油管接到 (12,17) 储液罐。封死 y=12 两侧迫使在 (12,12) 垂直交叉。
        for (int x = 0; x <= 4; x++) {
            world.tile(x, 12).setBlock(Blocks.copperWall, player.team(), 0);
        }
        for (int x = 21; x < 36; x++) {
            world.tile(x, 12).setBlock(Blocks.copperWall, player.team(), 0);
        }
        world.tile(12, 6).setBlock(Blocks.liquidSource, player.team(), 0);
        world.build(12, 6).configureAny(Liquids.water);
        world.tile(12, 17).setBlock(Blocks.liquidTank, player.team(), 0);

        Jval routed = call("{\"from_x\":12,\"from_y\":7,\"to_x\":12,\"to_y\":17,\"conduit\":\"pulse-conduit\",\"liquid\":\"water\",\"allow_junctions\":true}");
        check(routed.getBool("ok", false) && routed.getInt("junctions", 0) == 1,
            "expected liquid-junction crossing: " + routed);

        placePlans(routed);
        sim(900);
        var oilTank = world.build(19, 12);
        var waterTank = world.build(12, 17);
        check(oilTank.liquids.get(Liquids.oil) > 10f && oilTank.liquids.get(Liquids.water) == 0f,
            "oil tank mixed or empty: oil=" + oilTank.liquids.get(Liquids.oil) + " water=" + oilTank.liquids.get(Liquids.water));
        check(waterTank.liquids.get(Liquids.water) > 10f && waterTank.liquids.get(Liquids.oil) == 0f,
            "water tank mixed or empty: water=" + waterTank.liquids.get(Liquids.water) + " oil=" + waterTank.liquids.get(Liquids.oil));
    }

    private static void testMismatchAndDryRunQueue() {
        setupMap(32, 32, false);
        world.tile(8, 12).setBlock(Blocks.liquidSource, player.team(), 0);
        world.build(8, 12).configureAny(Liquids.oil);
        world.tile(16, 12).setBlock(Blocks.cryofluidMixer, player.team(), 0);

        Jval mismatch = call("{\"from_x\":8,\"from_y\":12,\"to_x\":16,\"to_y\":12,\"liquid\":\"oil\"}");
        check(!mismatch.getBool("ok", false) && mismatch.getString("error", "").contains("mismatch"),
            "oil to cryofluid-mixer must fail: " + mismatch);

        Jval unknown = call("{\"from_x\":8,\"from_y\":12,\"to_x\":16,\"to_y\":12,\"liquid\":\"lava\"}");
        check(!unknown.getBool("ok", false), "unknown liquid must fail");

        world.tile(8, 18).setBlock(Blocks.liquidSource, player.team(), 0);
        world.build(8, 18).configureAny(Liquids.water);
        world.tile(16, 18).setBlock(Blocks.liquidTank, player.team(), 0);
        Jval dry = call("{\"from_x\":8,\"from_y\":18,\"to_x\":16,\"to_y\":18,\"dry_run\":true}");
        check(dry.getBool("ok", false) && dry.getInt("queued", -1) == 0 && player.unit().plans.isEmpty(),
            "dry_run must not queue: " + dry);

        boolean oldOver = state.gameOver;
        try {
            state.gameOver = true;
            Jval overBuild = call("{\"from_x\":8,\"from_y\":18,\"to_x\":16,\"to_y\":18,\"dry_run\":false}");
            check(!overBuild.getBool("ok", false) && player.unit().plans.isEmpty(),
                "gameOver must reject non-dry_run conduit build: " + overBuild);
            Jval overDry = call("{\"from_x\":8,\"from_y\":18,\"to_x\":16,\"to_y\":18,\"dry_run\":true}");
            check(overDry.getBool("ok", false) && overDry.getInt("queued", -1) == 0,
                "gameOver must still allow dry_run preview: " + overDry);
        } finally {
            state.gameOver = oldOver;
        }
        Jval queued = call("{\"from_x\":8,\"from_y\":18,\"to_x\":16,\"to_y\":18,\"dry_run\":false}");
        check(queued.getBool("ok", false) && !queued.getBool("dry_run", true)
            && queued.getInt("queued", 0) == queued.getInt("length", -1)
            && player.unit().plans.size == queued.getInt("queued", -1),
            "dry_run=false must queue plans: " + queued);
        player.unit().plans.clear();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
