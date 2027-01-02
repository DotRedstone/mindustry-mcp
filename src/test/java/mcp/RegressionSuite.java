package mcp;

import mcp.autonomy.AutoRetreatTest;
import mcp.autonomy.AutonomyControlTest;
import mcp.autonomy.FlightControlTest;
import mcp.autonomy.GuardPatrolTest;
import mcp.blueprint.BlueprintTest;
import mcp.blueprint.LogicTemplateTest;
import mcp.combat.AttackReconTest;
import mcp.combat.CombatTacticsTest;
import mcp.combat.NavalContactTest;
import mcp.combat.WaveForecastTest;
import mcp.construction.BuildConfigTest;
import mcp.construction.ConfigureBlockTest;
import mcp.construction.ConstructionResumeTest;
import mcp.construction.ConstructionTaskTest;
import mcp.construction.RepairPlannerTest;
import mcp.construction.SalvageTest;
import mcp.core.CoreFoundationTest;
import mcp.defense.AirDefenseTest;
import mcp.defense.BeltedDefenseTest;
import mcp.defense.CoastalDefenseTest;
import mcp.defense.EnemyFlowTest;
import mcp.defense.EnemyRoutesTest;
import mcp.defense.GroundBlackoutTest;
import mcp.defense.GroundDefenseTest;
import mcp.defense.GroundFunnelTest;
import mcp.defense.MapSurveyTest;
import mcp.defense.PathSnapshotTest;
import mcp.defense.TurretCoverageTest;
import mcp.logistics.BeltIsolationTest;
import mcp.logistics.BridgeRouteTest;
import mcp.logistics.ConduitRouterTest;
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
import mcp.production.ProductionSamplerTest;
import mcp.production.SiliconGroupTest;
import mcp.squad.SquadTest;
import mcp.world.CoastSurveyTest;

import arc.ApplicationListener;
import arc.backend.headless.HeadlessApplication;
import arc.util.Time;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.core.Platform;
import mindustry.net.Net;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static mindustry.Vars.*;

/** 在独立进程中用原版方块和放置规则构造固定地图，不连接游戏服。 */
public final class RegressionSuite implements ApplicationListener {
    private record Entry(String name, Runnable run) {}

    private final List<String> filters;

    private RegressionSuite(List<String> filters) {
        this.filters = filters;
    }

    public static void main(String[] args) {
        List<String> filters = new ArrayList<>();
        for (String arg : args) {
            if (arg != null && !arg.isBlank()) filters.add(arg.toLowerCase(Locale.ROOT));
        }
        platform = new Platform() {};
        net = new Net(platform.getNet());
        new HeadlessApplication(new RegressionSuite(filters), t -> { t.printStackTrace(); System.exit(1); });
    }

    public static void reset() {
        if (!player.dead()) player.unit().remove();
        // 原版重建地图后仍可能保留旧核心引用。
        player.team().cores().clear();
        world.loadGenerator(32, 32, tiles -> {
            tiles.fill();
            for (var tile : tiles) tile.setFloor(Blocks.stone.asFloor());
        });
        Time.delta = 1f;
        state.gameOver = false;
        state.won = false;
        state.rules.unitCap = 100;
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private boolean selected(String name) {
        if (filters.isEmpty()) return true;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String filter : filters) {
            if (lower.contains(filter)) return true;
        }
        return false;
    }

    @Override
    public void init() {
        var server = new MindustryMcpServer("127.0.0.1", 0, "", "Test", "", 0, List.of());
        server.init();
        state.set(GameState.State.playing);
        List<Entry> tests = List.of(
            new Entry("ArchitectureTest", ArchitectureTest::run),
            new Entry("CoreFoundationTest", () -> CoreFoundationTest.run(server)),
            new Entry("ConveyorRouterTest", ConveyorRouterTest::run),
            new Entry("ConduitRouterTest", ConduitRouterTest::run),
            new Entry("ToolRegistryTest", ToolRegistryTest::run),
            new Entry("CapacityAnalysisTest", CapacityAnalysisTest::run),
            new Entry("GeneratorAuditTest", GeneratorAuditTest::run),
            new Entry("BuildConfigTest", BuildConfigTest::run),
            new Entry("ConfigureBlockTest", ConfigureBlockTest::run),
            new Entry("BridgeRouteTest", BridgeRouteTest::run),
            new Entry("FlowAnalysisTest", FlowAnalysisTest::run),
            new Entry("BeltIsolationTest", BeltIsolationTest::run),
            new Entry("ProductionPlannerTest", ProductionPlannerTest::run),
            new Entry("OreFieldTest", OreFieldTest::run),
            new Entry("ProductionScaleTest", ProductionScaleTest::run),
            new Entry("FactoryLayoutTest", FactoryLayoutTest::run),
            new Entry("FactoryLayoutTest.parallelSilicon", FactoryLayoutTest::parallelSilicon),
            new Entry("SiliconGroupTest", SiliconGroupTest::run),
            new Entry("FactoryArrayTest", FactoryArrayTest::run),
            new Entry("OreAuditTest", OreAuditTest::run),
            new Entry("DrillPackingTest", DrillPackingTest::run),
            new Entry("ProductionSamplerTest", ProductionSamplerTest::run),
            new Entry("ConstructionTaskTest", ConstructionTaskTest::run),
            new Entry("ConstructionResumeTest", ConstructionResumeTest::run),
            new Entry("RepairPlannerTest", RepairPlannerTest::run),
            new Entry("AutonomyTest", AutonomyTest::run),
            new Entry("AutonomyControlTest", AutonomyControlTest::run),
            new Entry("GuardPatrolTest", GuardPatrolTest::run),
            new Entry("FlightControlTest", FlightControlTest::run),
            new Entry("NavalContactTest", NavalContactTest::run),
            new Entry("WaveForecastTest", WaveForecastTest::run),
            new Entry("PowerLinkTest", PowerLinkTest::run),
            new Entry("PowerAuditTest", PowerAuditTest::run),
            new Entry("SquadTest", SquadTest::run),
            new Entry("BlueprintTest", BlueprintTest::run),
            new Entry("LogicTemplateTest", LogicTemplateTest::run),
            new Entry("AttackReconTest", AttackReconTest::run),
            new Entry("CoastSurveyTest", CoastSurveyTest::run),
            new Entry("TurretCoverageTest", TurretCoverageTest::run),
            new Entry("CoastalDefenseTest", CoastalDefenseTest::run),
            new Entry("PathSnapshotTest", PathSnapshotTest::run),
            new Entry("EnemyFlowTest", EnemyFlowTest::run),
            new Entry("EnemyRoutesTest", EnemyRoutesTest::run),
            new Entry("GroundDefenseTest", GroundDefenseTest::run),
            new Entry("GroundBlackoutTest", GroundBlackoutTest::run),
            new Entry("GroundFunnelTest", GroundFunnelTest::run),
            new Entry("AirDefenseTest", AirDefenseTest::run),
            new Entry("MapSurveyTest", MapSurveyTest::run),
            new Entry("BeltedDefenseTest", BeltedDefenseTest::run),
            new Entry("CombatTacticsTest", CombatTacticsTest::run),
            new Entry("AutoRetreatTest", AutoRetreatTest::run),
            new Entry("MiningTest", MiningTest::run),
            new Entry("SalvageTest", SalvageTest::run),
            new Entry("SupplyTest", SupplyTest::run),
            new Entry("RearmTest", RearmTest::run),
            new Entry("DriverIntegrationTest", DriverIntegrationTest::run),
            new Entry("InterceptTest", InterceptTest::run),
            new Entry("MatchOutcomeTest", () -> MatchOutcomeTest.run(server))
        );
        int ran = 0;
        for (var test : tests) {
            if (!selected(test.name)) continue;
            reset();
            test.run.run();
            ran++;
        }
        if (ran == 0) throw new AssertionError("no tests matched filters: " + filters);
        System.out.println("RegressionSuite OK (" + ran + "/" + ran + ")");
        System.exit(0);
    }
}
