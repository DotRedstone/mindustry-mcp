package mcp;

import mcp.autonomy.AutoRetreatTest;
import mcp.autonomy.AutonomyControlTest;
import mcp.autonomy.FlightControlTest;
import mcp.autonomy.GuardPatrolTest;
import mcp.combat.CombatTacticsTest;
import mcp.combat.NavalContactTest;
import mcp.combat.WaveForecastTest;
import mcp.construction.BuildConfigTest;
import mcp.construction.ConstructionResumeTest;
import mcp.construction.ConstructionTaskTest;
import mcp.construction.RepairPlannerTest;
import mcp.construction.SalvageTest;
import mcp.defense.AirDefenseTest;
import mcp.defense.CoastalDefenseTest;
import mcp.defense.EnemyFlowTest;
import mcp.defense.EnemyRoutesTest;
import mcp.defense.GroundBlackoutTest;
import mcp.defense.GroundDefenseTest;
import mcp.defense.GroundFunnelTest;
import mcp.defense.PathSnapshotTest;
import mcp.defense.TurretCoverageTest;
import mcp.logistics.BeltIsolationTest;
import mcp.logistics.BridgeRouteTest;
import mcp.logistics.ConveyorRouterTest;
import mcp.logistics.FlowAnalysisTest;
import mcp.logistics.RearmTest;
import mcp.logistics.SupplyTest;
import mcp.mining.DrillPackingTest;
import mcp.mining.MiningTest;
import mcp.mining.OreAuditTest;
import mcp.power.PowerAuditTest;
import mcp.power.PowerLinkTest;
import mcp.production.CapacityAnalysisTest;
import mcp.production.FactoryArrayTest;
import mcp.production.FactoryLayoutTest;
import mcp.production.GeneratorAuditTest;
import mcp.production.OreFieldTest;
import mcp.production.ProductionPlannerTest;
import mcp.production.ProductionScaleTest;
import mcp.production.SiliconGroupTest;
import mcp.production.ProductionSamplerTest;
import mcp.world.CoastSurveyTest;

import arc.ApplicationListener;
import arc.backend.headless.HeadlessApplication;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.core.Platform;
import mindustry.net.Net;

import java.util.List;

import static mindustry.Vars.*;

/** 在独立进程中用原版方块和放置规则构造固定地图，不连接游戏服。 */
public final class RegressionSuite implements ApplicationListener {
    public static void main(String[] args) {
        platform = new Platform() {};
        net = new Net(platform.getNet());
        new HeadlessApplication(new RegressionSuite(), t -> { t.printStackTrace(); System.exit(1); });
    }

    public static void reset() {
        if (!player.dead()) player.unit().remove();
        // 原版重建地图后仍可能保留旧核心引用。
        player.team().cores().clear();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        state.rules.unitCap = 100;
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    @Override
    public void init() {
        var server = new MindustryMcpServer("127.0.0.1", 0, "", "Test", "", 0, List.of());
        server.init();
        state.set(GameState.State.playing);
        Runnable[] tests = {
            ConveyorRouterTest::run,
            ToolRegistryTest::run,
            CapacityAnalysisTest::run,
            GeneratorAuditTest::run,
            BuildConfigTest::run,
            BridgeRouteTest::run,
            FlowAnalysisTest::run,
            BeltIsolationTest::run,
            ProductionPlannerTest::run,
            OreFieldTest::run,
            ProductionScaleTest::run,
            FactoryLayoutTest::run,
            FactoryLayoutTest::parallelSilicon,
            SiliconGroupTest::run,
            FactoryArrayTest::run,
            OreAuditTest::run,
            DrillPackingTest::run,
            ProductionSamplerTest::run,
            ConstructionTaskTest::run,
            ConstructionResumeTest::run,
            RepairPlannerTest::run,
            AutonomyTest::run,
            AutonomyControlTest::run,
            GuardPatrolTest::run,
            FlightControlTest::run,
            NavalContactTest::run,
            WaveForecastTest::run,
            PowerLinkTest::run,
            PowerAuditTest::run,
            CoastSurveyTest::run,
            TurretCoverageTest::run,
            CoastalDefenseTest::run,
            PathSnapshotTest::run,
            EnemyFlowTest::run,
            EnemyRoutesTest::run,
            GroundDefenseTest::run,
            GroundBlackoutTest::run,
            GroundFunnelTest::run,
            AirDefenseTest::run,
            CombatTacticsTest::run,
            AutoRetreatTest::run,
            MiningTest::run,
            SalvageTest::run,
            SupplyTest::run,
            RearmTest::run,
            DriverIntegrationTest::run,
            InterceptTest::run,
            () -> MatchOutcomeTest.run(server)
        };
        for (var test : tests) {
            reset();
            test.run();
        }
        System.exit(0);
    }
}
