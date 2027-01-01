package mcp.construction;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.game.Teams.BlockPlan;
import mindustry.gen.Building;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;

import java.util.*;

import static mindustry.Vars.*;

public final class RepairPlannerTest {
    private static JsonValue parse(String raw) {
        return new JsonReader().parse(raw);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static JsonValue preview(String raw) {
        var before = ConstructionTask.inspect(null);
        int queued = player.unit().plans.size, records = player.team().data().plans.size;
        var input = parse(raw);
        String snapshot = input.toString();
        var result = parse(RepairPlanner.plan(input));
        check(result.getBoolean("dry_run") && result.getInt("queued") == 0
            && player.unit().plans.size == queued && player.team().data().plans.size == records
            && snapshot.equals(input.toString()) && before.equals(ConstructionTask.inspect(null)), result.toString());
        if (result.getBoolean("ok")) {
            check(result.getBoolean("batch_ready") && result.get("plans").size > 0
                && parse(ConstructionTask.validate(result)).getBoolean("ok")
                && parse(BuildTools.batchBuild(result)).getBoolean("ok"), result.toString());
        } else check(result.get("plans").size == 0, result.toString());
        return result;
    }

    private static void build(JsonValue preview) {
        preview.get("dry_run").set(false);
        preview.addChild("batch_size", new JsonValue(2));
        var start = parse(ConstructionTask.execute(preview));
        check(start.getBoolean("ok"), start.toString());
        var unit = player.unit();
        for (int frame = 0; frame < 1200; frame++) {
            ConstructionTask.tick();
            if (unit.plans.isEmpty()) break;
            var next = unit.plans.first();
            check(!next.breaking, "unexpected demolition");
            // 飞行由驱动器单独测试，这里把机体移入施工范围。
            unit.set(next.x * tilesize, next.y * tilesize);
            unit.updateBuildLogic();
        }
        var report = parse(ConstructionTask.inspect(null));
        check(report.getString("state").equals("completed") && report.getInt("completed") == preview.get("plans").size
            && unit.plans.isEmpty(), report.toString());
        ConstructionTask.reset();
    }

    private static void stock() {
        var core = player.bestCore();
        core.storageCapacity = 4000;
        for (var item : content.items()) core.items.set(item, 1000);
    }

    private static void safety() {
        var unit = player.unit();
        unit.set(16 * tilesize, 16 * tilesize);
        check(preview("{plans:[{x:10,y:10,block:conveyor}]}").getString("error").equals("no_core"), "missing core");
        world.tile(5, 5).setBlock(Blocks.coreShard, unit.team, 0);
        stock();
        world.tile(10, 10).setBlock(Blocks.copperWall, unit.team, 0);
        world.build(10, 10).health /= 2;
        world.tile(12, 10).setBlock(Blocks.conveyor, unit.team, 2);
        world.tile(14, 10).setBlock(Blocks.conveyor, Team.crux, 0);
        world.tile(17, 10).setBlock(Blocks.router, unit.team, 0);
        var reserved = new BuildPlan(19, 10, 0, Blocks.conveyor);
        unit.addBuild(reserved);
        var records = unit.team.data().plans;
        var stale = new BlockPlan(21, 10, (short)0, Blocks.copperWall, null);
        stale.removed = true;
        records.addFirst(stale);
        check(preview("{}").getString("error").equals("no_data"), "stale record is not damage");
        check(preview("{plans:[{x:21,y:10,block:copper-wall}]}").getString("error").equals("no_data"), "revived stale plan");
        records.addFirst(new BlockPlan(22, 10, (short)0, Blocks.sorter, "unsupported"));
        var r = preview("{dry_run:false,plans:[{x:10,y:10,block:copper-wall},{x:12,y:10,block:conveyor},"
            + "{x:14,y:10,block:conveyor},{x:16,y:10,block:copper-wall-large},{x:19,y:10,block:conveyor},"
            + "{x:11,y:10,block:conveyor},{x:20,y:10,block:unknown},{x:24,y:10,block:conveyor,breaking:true}]}");
        var reasons = r.get("skip_reasons");
        check(!r.getBoolean("ok") && r.getInt("damaged_count") == 1 && reasons.getInt("damaged") == 1
            && reasons.getInt("occupied") == 3 && reasons.getInt("reserved") == 1 && reasons.getInt("stale") == 1
            && reasons.getInt("conflict") == 1 && reasons.getInt("invalid") == 3, r.toString());
        for (String invalid : List.of("{x:1}", "{x:0,y:0,radius:129}", "{limit:0}", "{limit:1.5}", "{limit:65}",
            "{allow_merge:1}", "{plans:null}", "{plans:[{x:0,y:0,block:router},{x:0,y:0,block:conveyor}]}"))
            check(!preview(invalid).getBoolean("ok"), invalid);
        check(unit.plans.first() == reserved && world.build(12, 10).rotation == 2 && world.build(14, 10).team == Team.crux
            && world.build(17, 10).block == Blocks.router && stale.removed && records.first().config.equals("unsupported"),
            "preview changed reservations, buildings or records");
        unit.plans.removeFirst();
        records.clear();

        var blank = preview("{plans:[{x:14,y:16,block:conveyor},{x:15,y:16,block:conveyor}]}");
        check(!blank.getBoolean("ok") && blank.get("skip_reasons").getInt("unconfirmed") == 2, blank.toString());
        world.tile(16, 14).setBlock(Blocks.router, unit.team, 0);
        String order = ",plans:[{x:16,y:14,block:router},{x:16,y:16,block:graphite-press},{x:14,y:16,block:conveyor,rot:1},"
            + "{x:20,y:16,block:duo},{x:25,y:16,block:copper-wall}]}";
        var limited = preview("{x:16,y:16,radius:5,limit:2" + order);
        check(limited.get("plans").size == 2 && limited.get("plans").get(0).getString("block").equals("duo")
            && limited.get("plans").get(1).getInt("rot") == 1 && limited.getInt("known_records") == 4
            && limited.get("skip_reasons").getInt("limit") == 1, limited.toString());
        player.bestCore().items.set(Items.copper, 1);
        var cheap = preview("{x:16,y:16,radius:5,limit:1" + order);
        check(cheap.get("plans").size == 1 && cheap.get("plans").get(0).getInt("x") == 14
            && cheap.get("skip_reasons").getInt("insufficient") == 1, cheap.toString());
        stock();
        build(limited);
        check(world.build(14, 16).rotation == 1 && world.build(20, 16).block == Blocks.duo, "direction or turret lost");
        world.build(14, 16).kill();
        var rotated = preview("{x:14,y:16,radius:0}");
        check(rotated.get("plans").get(0).getInt("rotation") == 1, rotated.toString());
        build(rotated);
        state.rules.ghostBlocks = false;
        world.build(14, 16).kill();
        check(preview("{x:14,y:16,radius:0}").getString("error").equals("no_data"), "ghost blocks disabled");
        state.rules.ghostBlocks = true;
        boolean fog = state.rules.fog;
        try {
            state.rules.fog = true;
            var hidden = preview("{plans:[{x:14,y:16,block:conveyor,rot:1}]}");
            check(hidden.get("skip_reasons").getInt("unseen") == 1, hidden.toString());
        } finally {
            state.rules.fog = fog;
        }
    }

    private static void bridges() {
        var team = player.team();
        var records = team.data().plans;
        for (int x : new int[]{12, 16, 20}) world.tile(x, 22).setBlock(Blocks.itemBridge, team, 0);
        for (int x : new int[]{12, 16}) ((ItemBridgeBuild)world.build(x, 22)).link = world.tile(x + 4, 22).pos();
        world.tile(24, 22).setBlock(Blocks.sorter, team, 0);
        ((SorterBuild)world.build(24, 22)).sortItem = Items.lead;
        for (int x : new int[]{12, 16, 20, 24}) world.build(x, 22).kill();
        check(records.size == 4, "expected original destruction records: " + records.size);
        var shortPlan = preview("{x:12,y:22,limit:1}");
        check(shortPlan.get("plans").size == 1 && shortPlan.get("plans").get(0).getInt("x") == 20, shortPlan.toString());
        var small = preview("{x:12,y:22,radius:4}");
        check(!small.getBoolean("ok") && small.get("skip_reasons").getInt("receiver") == 2, small.toString());
        var full = preview("{x:12,y:22,plans:[{x:12,y:22,block:copper-wall}]}");
        check(full.getString("source").equals("team") && full.get("plans").size == 4
            && full.get("plans").get(1).get("bridge_to").getInt(0) == 20, full.toString());
        build(full);
        check(world.build(24, 22).config() == Items.lead && ((ItemBridgeBuild)world.build(12, 22)).link == world.tile(16, 22).pos()
            && ((ItemBridgeBuild)world.build(16, 22)).link == world.tile(20, 22).pos(), "bridge and sorter recovery");
        records.clear();
        var unchanged = world.build(12, 22);
        world.tile(16, 22).setAir();
        var fallback = preview("{plans:[{x:12,y:22,block:bridge-conveyor,bridge_to:[16,22]},"
            + "{x:16,y:22,block:bridge-conveyor,bridge_to:[20,22]},{x:20,y:22,block:bridge-conveyor}]}");
        check(fallback.get("plans").size == 1 && fallback.get("plans").get(0).getInt("x") == 16, fallback.toString());
        build(fallback);
        check(world.build(12, 22) == unchanged && ((ItemBridgeBuild)world.build(16, 22)).link == world.tile(20, 22).pos(),
            "replaced sender or lost middle link");
        world.tile(20, 22).setAir();
        var receiver = preview("{plans:[{x:16,y:22,block:bridge-conveyor,bridge_to:[20,22]},"
            + "{x:20,y:22,block:bridge-conveyor}]}");
        check(receiver.get("plans").size == 1 && receiver.get("plans").get(0).getInt("x") == 20
            && receiver.get("skip_reasons").getInt("link_down") == 1, receiver.toString());
        build(receiver);
        var cycle = preview("{plans:[{x:16,y:14,block:router},{x:4,y:22,block:bridge-conveyor,bridge_to:[8,22]},"
            + "{x:8,y:22,block:bridge-conveyor,bridge_to:[4,22]}]}");
        check(!cycle.getBoolean("ok") && cycle.get("skip_reasons").getInt("receiver") == 2, cycle.toString());
    }

    private static int deliver() {
        var core = player.bestCore();
        int before = core.items.get(Items.lead);
        for (int tick = 0; tick < 7200; tick++) {
            if (tick == 3600) before = core.items.get(Items.lead);
            Time.time++;
            state.tick++;
            for (int x = 6; x <= 87; x++) {
                var b = world.build(x, 16);
                if (b == null || b.tileX() != x) continue;
                b.updateConsumption();
                b.updateTile();
            }
        }
        return core.items.get(Items.lead) - before;
    }

    private static void longLine() {
        var team = player.team();
        player.unit().remove();
        team.cores().clear();
        world.loadGenerator(96, 32, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor(Blocks.stone.asFloor());
                if (t.x >= 6 && t.x <= 7 && t.y >= 16 && t.y <= 17) t.setOverlay(Blocks.oreLead);
            }
        });
        player.unit(UnitTypes.alpha.create(team));
        player.unit().set(48 * tilesize, 16 * tilesize);
        player.unit().add();
        world.tile(89, 16).setBlock(Blocks.coreShard, team, 0);
        stock();
        world.tile(6, 16).setBlock(Blocks.mechanicalDrill, team, 0);
        Map<Integer, Building> survivors = new HashMap<>();
        var baseline = new StringJoiner(",", "{x:48,y:16,radius:48,plans:[", "]}");
        for (int x = 8; x <= 87; x++) {
            world.tile(x, 16).setBlock(Blocks.conveyor, team, 0);
            survivors.put(x, world.build(x, 16));
            baseline.add("{block:conveyor,x:" + x + ",y:16,rotation:0}");
        }
        int initial = deliver();
        var holes = Set.of(13, 14, 43, 70, 71, 72);
        for (int x : holes) survivors.remove(x).kill();
        int stopped = deliver();
        var nativePlan = preview("{x:48,y:16,radius:48}");
        check(nativePlan.get("plans").size == holes.size(), nativePlan.toString());
        team.data().plans.removeFirst();
        var mixed = preview(baseline.toString());
        check(mixed.getString("source").equals("mixed") && mixed.get("plans").size == holes.size()
            && mixed.getInt("team_records") == 5, mixed.toString());
        team.data().plans.clear();
        check(preview("{x:48,y:16,radius:48}").getString("error").equals("no_data"), "invented history");
        var fallback = preview(baseline.toString());
        Set<Integer> repair = new HashSet<>();
        for (var p : fallback.get("plans")) repair.add(p.getInt("x"));
        check(holes.equals(repair) && fallback.get("plans").size == holes.size()
            && fallback.get("validation").get("total_cost").getInt("copper") == 6, fallback.toString());
        build(fallback);
        survivors.forEach((x, b) -> check(world.build(x, 16) == b, "replaced surviving conveyor " + x));
        check(preview(baseline.toString()).get("skip_reasons").getInt("intact") == 80, "replayed line");
        int restored = deliver();
        check(initial > 0 && stopped == 0 && restored >= initial * 0.9, initial + "/" + stopped + "/" + restored);
        System.out.println("RepairPlannerTest OK belts=80 repaired=6 lead/60s=" + initial + "/" + stopped + "/" + restored);
    }

    public static void run() {
        boolean ghostBlocks = state.rules.ghostBlocks;
        float delta = Time.delta, time = Time.time;
        double tick = state.tick;
        try {
            Time.delta = 1;
            state.rules.ghostBlocks = true;
            player.team().data().plans.clear();
            safety();
            bridges();
            longLine();
        } finally {
            ConstructionTask.reset();
            player.team().data().plans.clear();
            state.rules.ghostBlocks = ghostBlocks;
            Time.delta = delta;
            Time.time = time;
            state.tick = tick;
        }
    }
}
