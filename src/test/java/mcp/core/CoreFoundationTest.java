package mcp.core;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.MindustryMcpServer;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.logistics.ConveyorRouter;
import mcp.production.ProductionTools;
import mcp.world.WorldTools;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;

import java.util.List;
import java.util.Set;

import static mindustry.Vars.*;

/** [Core] 验证 mcp.core 基础工具、强类型建造校验接口与早期工具异常入参保护。 */
public final class CoreFoundationTest {
    private static final JsonReader READER = new JsonReader();

    public static void run(MindustryMcpServer server) {
        testArgs();
        testPlans();
        testGuardsAndTypedApis();
        testEarlyToolArgGuards(server);
        System.out.println("CoreFoundationTest OK");
    }

    private static JsonValue parse(String json) {
        return READER.parse(json);
    }

    private static void testArgs() {
        JsonValue obj = parse("{x:12,y:15,flag:true,bad:1.5,str:\"ok\",from_x:3,from_y:4}");
        check(Args.isInt(obj.get("x")), "integer accepted");
        check(!Args.isInt(obj.get("bad")), "float rejected");
        check(!Args.isInt(obj.get("flag")), "boolean rejected");
        check(Args.reqInt(obj, "x") == 12, "reqInt");
        check(Args.optInt(obj, "missing", 7, 1, 10) == 7, "optInt fallback");
        check(Args.optBool(obj, "flag", false), "optBool");
        check(Args.optString(obj, "str", "no").equals("ok"), "optString");
        check(Args.reqTile(obj.get("x"), obj.get("y")) == world.tile(12, 15), "reqTile");
        check(Args.optTilePair(obj, "from_") == world.tile(3, 4), "optTilePair");
        check(Args.optTilePair(obj, "to_") == null, "optTilePair absent");
        expectThrow(() -> Args.checkFields(obj, Set.of("x")), "unexpected field");
        expectThrow(() -> Args.optInt(obj, "bad", 1), "non-integer");
        expectThrow(() -> Args.optInt(obj, "x", 1, 1, 5), "out of range");
        expectThrow(() -> Args.optBool(obj, "x", false), "non-boolean");
        expectThrow(() -> Args.optTilePair(parse("{to_x:1}"), "to_"), "half pair");
        expectThrow(() -> Args.reqTile(parse("{v:999}").get("v"), obj.get("y")), "outside map");
    }

    private static void testPlans() {
        BuildPlan bridge = new BuildPlan(8, 10, 0, Blocks.itemBridge);
        bridge.config = new arc.math.geom.Point2(4, 0);
        Jval bridgeJson = Plans.toJval(bridge);
        check(bridgeJson.get("bridge_to").asArray().get(0).asInt() == 12
            && bridgeJson.get("bridge_to").asArray().get(1).asInt() == 10, "bridge_to absolute");
        BuildPlan sorter = new BuildPlan(9, 10, 0, Blocks.sorter);
        sorter.config = Items.copper;
        check("copper".equals(Plans.toJval(sorter).getString("config_item")), "config_item");
        Jval nullable = Plans.putNullable(Jval.newObject(), "reason", null);
        check(nullable.get("reason").isNull(), "nullable field writes Jval.NULL");
        JsonValue err = parse(Plans.errorJson("boom"));
        check(!err.getBoolean("ok") && "boom".equals(err.getString("error")), "errorJson");
    }

    private static void testGuardsAndTypedApis() {
        world.tile(4, 4).setBlock(Blocks.coreShard, player.team(), 0);
        var core = GameGuards.activeCore();
        check(core != null && core.tile == world.tile(4, 4), "activeCore");
        check(GameGuards.activeBuilder(), "activeBuilder");
        check(GameGuards.visible(world.tile(10, 10)), "visible");
        check(GameGuards.insideLimits(world.tile(10, 10)), "insideLimits");
        check(GameGuards.carrierIssue(core.tile) == null, "carrierIssue ok");

        core.items.clear();
        var missing = BuildTools.previewPlans(List.of(new BuildPlan(10, 10, 0, Blocks.conveyor)), false);
        check(!missing.ok() && missing.missingCost().containsKey("copper"), "previewPlans missing stock");
        core.items.add(Items.copper, 100);
        var ok = BuildTools.previewPlans(List.of(new BuildPlan(10, 10, 0, Blocks.conveyor)), false);
        check(ok.ok() && ok.dryRun() && ok.queued() == 0 && player.unit().plans.isEmpty(), "previewPlans ok");

        Jval taskPreview = ConstructionTask.validatePlans(List.of(new BuildPlan(10, 10, 0, Blocks.conveyor)), false);
        check(taskPreview.getBool("ok", false) && taskPreview.getInt("total", 0) == 1
            && player.unit().plans.isEmpty(), "validatePlans ok");
        var submitted = BuildTools.submitPlans(List.of(new BuildPlan(10, 10, 0, Blocks.conveyor)), false, false);
        check(submitted.ok() && submitted.queued() == 1 && player.unit().plans.size == 1, "submitPlans ok");
    }

    private static void testEarlyToolArgGuards(MindustryMcpServer server) {
        for (String resp : new String[]{
            WorldTools.inspectRegion(null),
            WorldTools.inspectRegion(parse("{x:10}")),
            WorldTools.inspectRegion(parse("{x:10,y:10,radius:-1}")),
            WorldTools.inspectRegion(parse("{x:10,y:10,include_items:1}")),
            WorldTools.findOres(parse("{limit:0}")),
            WorldTools.findOres(parse("{x:5}")),
            WorldTools.findOres(parse("{item:123}")),
            BuildTools.queueDeconstruct(null),
            BuildTools.queueDeconstruct(parse("{x:10}")),
            BuildTools.queueDeconstruct(parse("{x:999,y:10}")),
            ConveyorRouter.route(parse("{from_x:1.5,from_y:1,to_x:2,to_y:2}")),
            ConveyorRouter.route(parse("{from_x:1,from_y:1,to_x:2,to_y:2,dry_run:\"no\"}")),
            ProductionTools.getRecipes(parse("{filter:42}"))
        }) {
            JsonValue parsed = parse(resp);
            check(!parsed.getBoolean("ok", true) && parsed.has("error"), "expected ok:false error for " + resp);
        }
        // 确认未传 filter 仍正常返回
        check(parse(ProductionTools.getRecipes(null)).has("blocks"), "getRecipes null ok");
    }

    private static void expectThrow(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected IllegalArgumentException: " + label);
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
