package mcp;

import mcp.autonomy.AutoRetreatTest;
import mcp.autonomy.AutonomyControlTest;
import mcp.autonomy.FlightControlTest;
import mcp.autonomy.GuardPatrolTest;
import mcp.combat.CombatTacticsTest;
import mcp.combat.NavalContactTest;
import mcp.construction.BuildConfigTest;
import mcp.construction.BuildSafety;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTaskTest;
import mcp.construction.SalvageTest;
import mcp.defense.CoastalDefenseTest;
import mcp.defense.EnemyFlowTest;
import mcp.defense.EnemyRoutesTest;
import mcp.defense.PathSnapshotTest;
import mcp.defense.TurretCoverageTest;
import mcp.logistics.BridgeRouteTest;
import mcp.logistics.ConveyorRouter;
import mcp.logistics.FlowAnalysisTest;
import mcp.logistics.SupplyTest;
import mcp.mining.DrillPackingTest;
import mcp.mining.MiningTest;
import mcp.mining.OreAuditTest;
import mcp.production.CapacityAnalysisTest;
import mcp.production.OreFieldTest;
import mcp.production.ProductionPlannerTest;
import mcp.production.ProductionSamplerTest;
import mcp.production.ProductionTools;
import mcp.world.CoastSurveyTest;

import arc.ApplicationListener;
import arc.backend.headless.HeadlessApplication;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.core.Platform;
import mindustry.entities.units.BuildPlan;
import mindustry.net.Net;
import mindustry.world.Block;

import java.util.List;

import static mindustry.Vars.*;

/** 在独立进程中用原版方块和放置规则构造固定地图，不连接游戏服。 */
public final class ConveyorRouterTest implements ApplicationListener {
    public static void main(String[] args) {
        platform = new Platform() {};
        net = new Net(platform.getNet());
        new HeadlessApplication(new ConveyorRouterTest(), t -> { t.printStackTrace(); System.exit(1); });
    }

    private void reset() {
        if (!player.dead()) player.unit().remove();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        state.rules.unitCap = 100;
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private void put(int x, int y, Block block, int rot) {
        world.tile(x, y).setBlock(block, player.team(), rot);
    }

    private JsonValue route(int x, int y, boolean preview, boolean junctions) {
        int before = player.unit().plans.size;
        var args = new JsonReader().parse("{from_x:8,from_y:10,to_x:" + x + ",to_y:" + y
            + ",dry_run:" + preview + ",allow_junctions:" + junctions + "}");
        String raw = ConveyorRouter.route(args);
        JsonValue result = new JsonReader().parse(raw);
        int queued = result.getInt("queued");
        check(player.unit().plans.size == before + queued, raw);
        if (preview || !result.getBoolean("ok")) check(queued == 0, raw);
        return result;
    }

    private JsonValue preview() {
        var r = route(16, 10, true, true);
        check(r.getBoolean("ok"), r.toString());
        return r.get("plans");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static boolean contains(JsonValue plans, int x, int y) {
        for (JsonValue p : plans) if (p.getInt("x") == x && p.getInt("y") == y) return true;
        return false;
    }

    @Override
    public void init() {
        new MindustryMcpServer("127.0.0.1", 0, "", "Test", "", 0, List.of()).init();
        state.set(GameState.State.playing);
        reset();
        check(preview().size == 9, "straight");
        put(12, 9, Blocks.conveyor, 1);
        check(!contains(preview(), 12, 10), "side input");
        put(12, 9, Blocks.conveyor, 0);
        check(preview().size == 9, "parallel lanes");
        put(12, 9, Blocks.router, 0);
        check(!contains(preview(), 12, 10), "router");
        put(12, 9, Blocks.underflowGate, 0);
        check(!contains(preview(), 12, 10), "gate");
        reset();
        put(8, 9, Blocks.conveyor, 1);
        put(7, 10, Blocks.conveyor, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "mixed pickup");
        reset();
        put(8, 10, Blocks.titaniumConveyor, 1);
        var path = preview();
        check(!contains(path, 8, 10) && contains(path, 8, 11), "preserve existing start");
        reset();
        put(16, 10, Blocks.graphitePress, 0);
        var edge = route(17, 11, true, true);
        check(edge.getBoolean("ok") && edge.getInt("length") == 8, "multiblock destination");
        reset();
        put(17, 10, Blocks.conveyor, 0);
        var end = preview();
        check(end.get(end.size - 1).getInt("rotation") != 0, "unintended output");
        reset();
        player.unit().addBuild(new BuildPlan(12, 9, 1, Blocks.conveyor));
        player.unit().addBuild(new BuildPlan(14, 9, 0, Blocks.mechanicalDrill));
        var detour = route(18, 10, true, true).get("plans");
        check(!contains(detour, 12, 10) && !contains(detour, 15, 10) && !contains(detour, 15, 11), "queued inputs");
        check(!route(15, 10, false, true).getBoolean("ok"), "reserved endpoint");
        reset();
        for (int y = 0; y < 32; y++) put(12, y, y >= 9 && y <= 11 ? Blocks.conveyor : Blocks.copperWall, 1);
        check(!route(16, 10, false, false).getBoolean("ok"), "junctions disabled");
        var crossing = route(16, 10, true, true);
        check(crossing.getBoolean("ok") && crossing.getInt("junctions") == 1, crossing.toString());
        put(12, 9, Blocks.conveyor, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "corner");
        put(12, 9, Blocks.conveyor, 1);
        var built = route(16, 10, false, true);
        check(built.getInt("queued") == 9 && player.unit().plans.first().block == Blocks.junction, "junction first");
        check(!route(16, 10, false, true).getBoolean("ok"), "overlapping queue");
        reset();
        put(9, 10, Blocks.conveyor, 2);
        check(!route(9, 10, false, true).getBoolean("ok"), "direct feedback");
        put(10, 10, Blocks.conveyor, 2);
        check(!route(10, 10, false, true).getBoolean("ok"), "indirect feedback");
        reset();
        put(16, 10, Blocks.copperWall, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "wall destination");
        put(16, 10, Blocks.junction, 0);
        check(!route(16, 10, false, true).getBoolean("ok"), "junction without output");
        reset();
        var reader = new JsonReader();
        String merge = "plans:[{block:conveyor,x:12,y:9,rot:1},{block:conveyor,x:12,y:10},{block:conveyor,x:11,y:10}]";
        var rejected = reader.parse(BuildTools.batchBuild(reader.parse("{" + merge + "}")));
        check(!rejected.getBoolean("ok") && rejected.getInt("queued") == 0 && player.unit().plans.isEmpty(), "batch merge");
        var allowed = reader.parse(BuildTools.batchBuild(reader.parse("{allow_merge:true," + merge + "}")));
        check(allowed.getInt("queued") == 3, "intentional merge");
        reset();
        put(11, 10, Blocks.conveyor, 0);
        put(12, 10, Blocks.conveyor, 0);
        String branch = "{block:conveyor,x:12,y:9,rot:1}";
        check(!reader.parse(BuildTools.queueBuild(reader.parse(branch))).getBoolean("ok"), "side merge");
        String facing = "{block:conveyor,x:13,y:10,rot:2,allow_merge:true}";
        check(!reader.parse(BuildTools.queueBuild(reader.parse(facing))).getBoolean("ok"), "head-on");
        String conflict = "{block:conveyor,x:13,y:10,rot:1,rotation:0}";
        check(!reader.parse(BuildTools.queueBuild(reader.parse(conflict))).getBoolean("ok"), "alias conflict");
        check(player.unit().plans.isEmpty(), "failed checks must not queue");
        reset();
        player.unit().addBuild(new BuildPlan(14, 9, 0, Blocks.mechanicalDrill));
        String overlap = "{plans:[{block:conveyor,x:11,y:10},{block:conveyor,x:15,y:10}]}";
        check(!reader.parse(BuildTools.batchBuild(reader.parse(overlap))).getBoolean("ok"), "overlap queued drill");
        check(player.unit().plans.size == 1, "atomic rejection");
        reset();
        put(14, 9, Blocks.graphitePress, 0);
        player.unit().addBuild(new BuildPlan(15, 10));
        check(BuildSafety.reservations(player.unit()).containsKey(world.tile(14, 9)), "break footprint");
        reset();
        put(8, 8, Blocks.coreShard, 0);
        var missing = reader.parse(BuildTools.batchBuild(reader.parse("{plans:[{block:titanium-conveyor,x:15,y:10}]}")));
        check(!missing.getBoolean("ok") && missing.get("missing_cost").has("titanium") && player.unit().plans.isEmpty(), "missing cost");
        reset();
        for (int x = 12; x <= 13; x++) {
            for (int y = 10; y <= 11; y++) world.tile(x, y).setOverlay(Blocks.oreCopper);
        }
        var coverage = reader.parse(ProductionTools.packDrills(reader.parse("{x:12,y:10,radius:0}")));
        check(coverage.getInt("covered_ore_tiles") == 1 && coverage.getFloat("coverage_pct") == 100, coverage.toString());
        var empty = reader.parse(ProductionTools.packDrills(reader.parse("{x:20,y:20,radius:0,auto_build:true}")));
        check(!empty.getBoolean("auto_built") && empty.getInt("queued") == 0, "empty placement");
        System.out.println("ConveyorRouterTest OK");
        ToolRegistryTest.run();
        CapacityAnalysisTest.run();
        reset();
        BuildConfigTest.run();
        reset();
        BridgeRouteTest.run();
        reset();
        FlowAnalysisTest.run();
        reset();
        ProductionPlannerTest.run();
        reset();
        OreFieldTest.run();
        reset();
        OreAuditTest.run();
        reset();
        DrillPackingTest.run();
        reset();
        ProductionSamplerTest.run();
        reset();
        ConstructionTaskTest.run();
        reset();
        AutonomyTest.run();
        reset();
        AutonomyControlTest.run();
        reset();
        GuardPatrolTest.run();
        reset();
        FlightControlTest.run();
        reset();
        NavalContactTest.run();
        reset();
        CoastSurveyTest.run();
        reset();
        TurretCoverageTest.run();
        reset();
        CoastalDefenseTest.run();
        reset();
        PathSnapshotTest.run();
        reset();
        EnemyFlowTest.run();
        reset();
        EnemyRoutesTest.run();
        reset();
        CombatTacticsTest.run();
        reset();
        AutoRetreatTest.run();
        reset();
        MiningTest.run();
        reset();
        SalvageTest.run();
        reset();
        SupplyTest.run();
        reset();
        DriverIntegrationTest.run();
        System.exit(0);
    }
}
