package mcp.construction;

import arc.math.geom.Point2;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Planets;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;

import static mindustry.Vars.*;

/** 复用 ConveyorRouterTest 的空白固定地图，在同一快照上比较预览和入队。 */
public final class BuildConfigTest {
    private static final String source = "{block:bridge-conveyor,x:8,y:10,bridge_to:[12,10]}";
    private static final String target = "{block:bridge-conveyor,x:12,y:10}";
    private static final String sorter = "{block:sorter,x:16,y:10,config_item:\" Copper \"}";

    public static void run() {
        // 重载测试地图后，上一轮资源测试的核心可能仍在阵营缓存中。
        boolean infinite = state.rules.infiniteResources;
        var planet = state.rules.planet;
        try {
            state.rules.infiniteResources = true;
            state.rules.planet = Planets.serpulo;
            exerciseConfigs();
        } finally {
            state.rules.infiniteResources = infinite;
            state.rules.planet = planet;
        }
        System.out.println("BuildConfigTest OK");
    }

    private static void exerciseConfigs() {
        var queue = player.unit().plans;
        BuildPlan saved = new BuildPlan(24, 24, 0, Blocks.router);
        player.unit().addBuild(saved);
        var reader = new JsonReader();
        String malformed = BuildTools.queueBuild(reader.parse("{block:sorter,x:16,y:10,config_item:copper,dry_run:{}}"));
        check(!reader.parse(malformed).getBoolean("ok") && queue.size == 1, malformed);
        malformed = BuildTools.batchBuild(reader.parse("{plans:[" + sorter + "],dry_run:\"no\"}"));
        check(!reader.parse(malformed).getBoolean("ok") && queue.size == 1, malformed);
        batch("{block:sorter,x:16,y:10,config_item:copper,dry_run:true}", 0, "top level");
        exercise("{plans:[" + sorter + "],config_item:copper}", true, 0, "inside individual plans");
        for (String bad : new String[]{"null", "true", "0", "{}", "[]", "\" \"", "\"water\"", "\"no-such-item\""}) {
            reject("{block:sorter,x:16,y:10,config_item:" + bad + "}", "config_item");
        }
        reject("{block:router,x:16,y:10,config_item:copper}", "config_item");
        reject("{block:sorter,x:16,y:10,config_item:beryllium}", "unavailable");
        reject("{block:sorter,x:16,y:10,config_item:copper,bridge_to:null}", "mutually exclusive");
        reject("{block:mass-driver,x:8,y:10,bridge_to:[12,10]}", "bridge_to");
        reject(source, "existing or planned");
        batch(source + ",{block:phase-conveyor,x:12,y:10}", 0, "plan[0]");
        batch(sorter + "," + source + ",{block:bridge-conveyor,x:12,y:10,bridge_to:[8,10]}", 0, "plan[1]");
        batch(source + "," + target + ",{block:unloader,x:16,y:10,config_item:unknown}", 0, "plan[2]");
        batch(target + "," + source + "," + sorter, 3, null);
        check(queue.get(1).config == null && new Point2(4, 0).equals(queue.get(2).config)
            && queue.get(3).config == Items.copper, "receiver first, preserve input order and item");
        queue.clear();
        player.unit().addBuild(new BuildPlan(12, 10, 0, Blocks.itemBridge, new Point2(-4, 0)));
        reject(source, "each other");
        queue.clear();
        player.unit().addBuild(new BuildPlan(12, 10, 0, Blocks.itemBridge, world.tile(8, 10).pos()));
        reject(source, "each other");
        queue.clear();
        single(target, 1, null);
        single(source, 1, null);
        queue.clear();
        batch(source + "," + target, 2, null);
        check(new Point2(4, 0).equals(queue.first().config) && queue.get(1).config == null, "sender first");
        queue.clear();
        batch("{block:bridge-conveyor,x:12,y:10,bridge_to:[12,14]}," + source
            + ",{block:bridge-conveyor,x:12,y:14}", 3, null);
        queue.clear();
        batch("{block:phase-conveyor,x:8,y:20,bridge_to:[8,8]},{block:phase-conveyor,x:8,y:8},"
            + "{block:bridge-conduit,x:14,y:12,bridge_to:[14,16]},{block:bridge-conduit,x:14,y:16},"
            + "{block:unloader,x:18,y:10,config_item:lead},{block:inverted-sorter,x:19,y:10,config_item:sand}", 6, null);
        check(new Point2(0, -12).equals(queue.first().config) && new Point2(0, 4).equals(queue.get(2).config)
            && queue.get(4).config == Items.lead && queue.get(5).config == Items.sand, "configured mixed batch");
        queue.clear();

        var tile = world.tile(12, 10);
        tile.setBlock(Blocks.itemBridge, Team.crux, 0);
        reject(source, "friendly");
        player.unit().addBuild(new BuildPlan(12, 10, 0, Blocks.itemBridge));
        reject(source, "friendly");
        queue.clear();
        tile.setBlock(Blocks.phaseConveyor, player.team(), 0);
        reject(source, "existing or planned");
        tile.setBlock(Blocks.itemBridge, player.team(), 0);
        var receiver = (ItemBridgeBuild)tile.build;
        receiver.link = world.tile(8, 10).pos();
        reject(source, "each other");
        check(receiver.link == world.tile(8, 10).pos(), "failed validation changed existing link");
        receiver.link = -1;
        player.unit().addBuild(new BuildPlan(12, 10));
        reject(source, "matching bridge plan");
        queue.clear();

        for (String bad : new String[]{"null", "false", "{}", "\"12,10\"", "[]", "[12]", "[12,10,0]",
            "[\"12\",10]", "[12.5,10]", "[12,true]", "[12,null]", "[4294967308,10]"}) {
            reject("{block:bridge-conveyor,x:8,y:10,bridge_to:" + bad + "}", "two integer");
        }
        reject("{block:bridge-conveyor,x:8,y:10,bridge_to:[8,10]}", "itself");
        reject("{block:bridge-conveyor,x:8,y:10,bridge_to:[8,-1]}", "outside map");
        reject("{block:bridge-conveyor,x:8,y:10,bridge_to:[32,10]}", "outside map");
        reject("{block:bridge-conveyor,x:7,y:10,bridge_to:[12,10]}", "range");
        reject("{block:bridge-conveyor,x:10,y:11,bridge_to:[12,10]}", "same row");
        reject("{block:bridge-conveyor,x:4294967304,y:10,bridge_to:[12,10]}", "integer coordinates");
        batch(sorter + "," + source, 2, null);
        check(receiver.link == -1 && world.tile(8, 10).build == null && world.tile(16, 10).build == null,
            "preview or enqueue modified map");
        queue.clear();
        single(source, 1, null);
        single(sorter, 1, null);
        check(queue.size == 2 && queue.get(1).config == Items.copper, "single plan config");

        // 直接调用原版配置分派，验证绝对坐标到相对偏移的转换及物品对象类型。
        var sender = world.tile(8, 10);
        sender.setBlock(Blocks.itemBridge, player.team(), 0);
        sender.build.configured(null, queue.first().config);
        check(((ItemBridgeBuild)sender.build).link == tile.pos() && ((ItemBridge)Blocks.itemBridge).linkValid(sender, tile),
            "bridge config round trip");
        var filter = world.tile(16, 10);
        filter.setBlock(Blocks.sorter, player.team(), 0);
        filter.build.configured(null, queue.get(1).config);
        check(((SorterBuild)filter.build).sortItem == Items.copper, "sorter config round trip");
        queue.clear();
    }

    private static void reject(String plan, String reason) {
        single(plan, 0, reason);
        batch(plan, 0, reason);
    }

    private static void single(String plan, int count, String reason) {
        exercise(plan, false, count, reason);
    }

    private static void batch(String plans, int count, String reason) {
        exercise("{plans:[" + plans + "]}", true, count, reason);
    }

    private static void exercise(String request, boolean batch, int count, String reason) {
        var queue = player.unit().plans;
        var before = new BuildPlan[queue.size];
        for (int i = 0; i < before.length; i++) before[i] = queue.get(i);
        var reader = new JsonReader();
        for (boolean preview : new boolean[]{true, false}) {
            var args = reader.parse(request);
            args.addChild("dry_run", new JsonValue(preview));
            String raw = batch ? BuildTools.batchBuild(args) : BuildTools.queueBuild(args);
            JsonValue result = reader.parse(raw);
            check(result.getBoolean("ok") == (reason == null), request + " -> " + raw);
            if (reason != null) check(raw.contains(reason), request + " -> " + raw);
            int added = preview ? 0 : count;
            if (batch) check(result.getInt("queued") == added, raw);
            else check(result.getBoolean("queued", false) == (added == 1), raw);
            check(queue.size == before.length + added, raw);
            for (int i = 0; i < before.length; i++) check(queue.get(i) == before[i], "old queue changed: " + raw);
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
