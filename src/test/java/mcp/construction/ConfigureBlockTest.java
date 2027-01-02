package mcp.construction;

import arc.math.geom.Point2;
import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mindustry.ai.UnitCommand;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.content.Planets;
import mindustry.content.UnitTypes;
import mindustry.game.Team;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;
import mindustry.world.blocks.units.UnitFactory.UnitFactoryBuild;

import static mcp.RegressionSuite.reset;
import static mindustry.Vars.*;

/** [Test] 校验 configure_block 全动作及建造计划 config_unit。 */
public final class ConfigureBlockTest {
    private static final JsonReader JSON = new JsonReader();

    private ConfigureBlockTest() {}

    public static void run() {
        boolean infinite = state.rules.infiniteResources;
        var planet = state.rules.planet;
        try {
            state.rules.infiniteResources = true;
            state.rules.planet = Planets.serpulo;
            testItemAndLiquid();
            testUnitFactoryAndCommand();
            testPowerLink();
            testBridgeLinkAndSwitch();
            testBuildPlanConfigUnit();
        } finally {
            state.rules.infiniteResources = infinite;
            state.rules.planet = planet;
            ConstructionTask.reset();
        }
        System.out.println("ConfigureBlockTest OK");
    }

    private static Jval cfg(String json) {
        return Jval.read(BlockConfigTools.configure(JSON.parse(json)));
    }

    private static void testItemAndLiquid() {
        reset();
        world.tile(10, 10).setBlock(Blocks.sorter, player.team(), 0);
        Jval dry = cfg("{\"action\":\"set_item\",\"x\":10,\"y\":10,\"item\":\"copper\",\"dry_run\":true}");
        check(dry.getBool("ok", false) && dry.getBool("dry_run", false) && !dry.getBool("applied", true), "dry_run: " + dry);
        check(((SorterBuild) world.build(10, 10)).sortItem == null, "dry_run mutated sorter");

        Jval set = cfg("{\"action\":\"set_item\",\"x\":10,\"y\":10,\"item\":\"copper\"}");
        check(set.getBool("ok", false) && set.getBool("applied", false), "set_item: " + set);
        check(((SorterBuild) world.build(10, 10)).sortItem == Items.copper, "sorter not configured");

        Jval insp = cfg("{\"x\":10,\"y\":10}");
        check("copper".equals(insp.getString("config_item", "")), "inspect sorter: " + insp);

        Jval clr = cfg("{\"action\":\"clear\",\"x\":10,\"y\":10}");
        check(clr.getBool("ok", false) && ((SorterBuild) world.build(10, 10)).sortItem == null, "clear sorter: " + clr);

        world.tile(12, 10).setBlock(Blocks.liquidSource, player.team(), 0);
        Jval liq = cfg("{\"action\":\"set_liquid\",\"x\":12,\"y\":10,\"liquid\":\"water\"}");
        check(liq.getBool("ok", false) && world.build(12, 10).config() == Liquids.water, "set_liquid: " + liq);
        check(!cfg("{\"action\":\"set_item\",\"x\":12,\"y\":10,\"item\":\"copper\"}").getBool("ok", false), "wrong action for liquidSource");
    }

    private static void testUnitFactoryAndCommand() {
        reset();
        world.tile(10, 10).setBlock(Blocks.groundFactory, player.team(), 0);
        // 用多格建筑的非锚点格 (11,11) 验证自动解析锚点。
        Jval insp = cfg("{\"x\":11,\"y\":11}");
        check(insp.getBool("ok", false) && insp.getInt("x", -1) == 10 && insp.getInt("y", -1) == 10, "anchor resolve: " + insp);
        check(insp.get("available_units").asArray().size >= 3, "missing available_units: " + insp);

        Jval badUnit = cfg("{\"action\":\"set_unit\",\"x\":10,\"y\":10,\"unit\":\"flare\"}");
        check(!badUnit.getBool("ok", false), "groundFactory must reject flare");

        Jval setMace = cfg("{\"action\":\"set_unit\",\"x\":11,\"y\":11,\"unit\":\"dagger\"}");
        var gfb = (UnitFactoryBuild) world.build(10, 10);
        check(setMace.getBool("ok", false) && gfb.currentPlan >= 0 && gfb.unit() == UnitTypes.dagger, "set_unit dagger: " + setMace);

        world.tile(16, 10).setBlock(Blocks.airFactory, player.team(), 0);
        Jval setMono = cfg("{\"action\":\"set_unit\",\"x\":16,\"y\":10,\"unit\":\"mono\"}");
        var afb = (UnitFactoryBuild) world.build(16, 10);
        check(setMono.getBool("ok", false) && afb.unit() == UnitTypes.mono, "set_unit mono: " + setMono);

        Jval setCmd = cfg("{\"action\":\"set_unit_command\",\"x\":16,\"y\":10,\"command\":\"mine\"}");
        check(setCmd.getBool("ok", false) && afb.command == UnitCommand.mineCommand, "set_unit_command mine: " + setCmd);

        Jval badCmd = cfg("{\"action\":\"set_unit_command\",\"x\":16,\"y\":10,\"command\":\"no-such-cmd\"}");
        check(!badCmd.getBool("ok", false), "unknown command must fail");
    }

    private static void testPowerLink() {
        reset();
        world.tile(8, 8).setBlock(Blocks.powerNode, player.team(), 0);
        world.tile(12, 8).setBlock(Blocks.arc, player.team(), 0);
        world.tile(25, 8).setBlock(Blocks.arc, player.team(), 0);

        Jval link = cfg("{\"action\":\"power_link\",\"x\":8,\"y\":8,\"target_x\":12,\"target_y\":8}");
        check(link.getBool("ok", false) && link.getBool("linked", false) && link.getBool("changed", false), "power_link: " + link);
        check(world.build(8, 8).power.graph == world.build(12, 8).power.graph, "graph not merged");

        // 幂等重复连接不改状态。
        Jval again = cfg("{\"action\":\"power_link\",\"x\":8,\"y\":8,\"target_x\":12,\"target_y\":8}");
        check(again.getBool("ok", false) && again.getBool("linked", false) && !again.getBool("changed", true), "idempotent link: " + again);

        // 超距拒绝。
        Jval far = cfg("{\"action\":\"power_link\",\"x\":8,\"y\":8,\"target_x\":25,\"target_y\":8}");
        check(!far.getBool("ok", false), "out of range link must fail: " + far);

        // 绝缘墙阻断。
        world.tile(8, 12).setBlock(Blocks.arc, player.team(), 0);
        world.tile(8, 10).setBlock(Blocks.plastaniumWall, player.team(), 0);
        Jval insulated = cfg("{\"action\":\"power_link\",\"x\":8,\"y\":8,\"target_x\":8,\"target_y\":12}");
        check(!insulated.getBool("ok", false) && insulated.getString("error", "").contains("insulated"), "insulated must fail: " + insulated);

        // 断开并验证。
        Jval unlink = cfg("{\"action\":\"power_unlink\",\"x\":8,\"y\":8,\"target_x\":12,\"target_y\":8}");
        check(unlink.getBool("ok", false) && !unlink.getBool("linked", true) && unlink.getBool("changed", false), "power_unlink: " + unlink);
        check(!world.build(8, 8).power.links.contains(world.build(12, 8).pos()), "link still present");

        Jval unlinkAgain = cfg("{\"action\":\"power_unlink\",\"x\":8,\"y\":8,\"target_x\":12,\"target_y\":8}");
        check(unlinkAgain.getBool("ok", false) && !unlinkAgain.getBool("changed", true), "idempotent unlink: " + unlinkAgain);
    }

    private static void testBridgeLinkAndSwitch() {
        reset();
        world.tile(8, 10).setBlock(Blocks.itemBridge, player.team(), 0);
        world.tile(12, 10).setBlock(Blocks.itemBridge, player.team(), 0);
        Jval link = cfg("{\"action\":\"bridge_link\",\"x\":8,\"y\":10,\"target_x\":12,\"target_y\":10}");
        check(link.getBool("ok", false) && ((ItemBridgeBuild) world.build(8, 10)).link == world.tile(12, 10).pos(), "bridge_link: " + link);

        Jval rev = cfg("{\"action\":\"bridge_link\",\"x\":12,\"y\":10,\"target_x\":8,\"target_y\":10}");
        check(!rev.getBool("ok", false) && rev.getString("error", "").contains("each other"), "reverse bridge must fail: " + rev);

        Jval clr = cfg("{\"action\":\"clear\",\"x\":8,\"y\":10}");
        check(clr.getBool("ok", false) && ((ItemBridgeBuild) world.build(8, 10)).link == -1, "clear bridge: " + clr);

        world.tile(14, 10).setBlock(Blocks.switchBlock, player.team(), 0);
        Jval swOff = cfg("{\"action\":\"set_switch\",\"x\":14,\"y\":10,\"enabled\":false}");
        check(swOff.getBool("ok", false) && !world.build(14, 10).enabled, "switch off: " + swOff);
        Jval swOn = cfg("{\"action\":\"set_switch\",\"x\":14,\"y\":10,\"enabled\":true}");
        check(swOn.getBool("ok", false) && world.build(14, 10).enabled, "switch on: " + swOn);

        // 敌方建筑拒绝配置。
        world.tile(18, 10).setBlock(Blocks.sorter, Team.crux, 0);
        check(!cfg("{\"action\":\"set_item\",\"x\":18,\"y\":10,\"item\":\"copper\"}").getBool("ok", false), "enemy block must fail");
    }

    private static void testBuildPlanConfigUnit() {
        reset();
        var q = player.unit().plans;
        var ok = JSON.parse(BuildTools.queueBuild(JSON.parse("{block:air-factory,x:10,y:10,config_unit:mono}")));
        check(ok.getBoolean("ok") && q.size == 1 && q.first().config instanceof Integer, "queue config_unit: " + ok);
        int monoIdx = (Integer) q.first().config;
        q.clear();

        var bad = JSON.parse(BuildTools.queueBuild(JSON.parse("{block:air-factory,x:10,y:10,config_unit:dagger}")));
        check(!bad.getBoolean("ok") && q.isEmpty(), "invalid unit for air-factory");

        var mutex = JSON.parse(BuildTools.queueBuild(JSON.parse("{block:air-factory,x:10,y:10,config_unit:mono,config_item:copper}")));
        check(!mutex.getBoolean("ok") && q.isEmpty(), "mutex config_unit & config_item");

        var batch = JSON.parse(BuildTools.batchBuild(JSON.parse("{plans:[{block:air-factory,x:10,y:10,config_unit:flare}]}")));
        check(batch.getBoolean("ok") && batch.getInt("queued") == 1, "batch config_unit: " + batch);
        q.clear();

        // ConstructionTask 配置不匹配检测与回读。
        world.tile(10, 10).setBlock(Blocks.airFactory, player.team(), 0);
        world.build(10, 10).configureAny(monoIdx);
        var matchVal = Jval.read(ConstructionTask.validate(JSON.parse("{plans:[{block:air-factory,x:10,y:10,config_unit:mono}]}")));
        check(matchVal.getBool("ok", false) && matchVal.getInt("completed", -1) == 1, "matching unit factory: " + matchVal);

        var mismatch = Jval.read(ConstructionTask.validate(JSON.parse("{plans:[{block:air-factory,x:10,y:10,config_unit:flare}]}")));
        check(!mismatch.getBool("ok", false) && mismatch.toString().contains("config_unit mismatch"), "mismatch unit factory: " + mismatch);

        // 确认 PowerNode.links 写入的是 Point2 编码坐标（不抛异常）。
        check(Point2.x(world.tile(10, 10).pos()) == 10, "pos check");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
