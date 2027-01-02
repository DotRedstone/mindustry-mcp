package mcp.construction;

import arc.math.geom.Point2;
import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mcp.RegressionSuite;
import mcp.core.BaselineGhosts;
import mcp.power.PowerLink;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.game.Teams.BlockPlan;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.distribution.Sorter.SorterBuild;
import mindustry.world.blocks.units.UnitFactory;
import mindustry.world.blocks.units.UnitFactory.UnitFactoryBuild;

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

    private static Building place(Block block, int x, int y, int rot) {
        world.tile(x, y).setBlock(block, player.team(), rot);
        return world.build(x, y);
    }

    private static void setup() {
        RegressionSuite.reset();
        player.team().data().plans.clear();
        place(Blocks.coreShard, 4, 25, 0);
        stock();
        player.unit().set(16 * tilesize, 16 * tilesize);
    }

    private static JsonValue nodeAt(JsonValue r, int x, int y) {
        for (var n : r.get("power_nodes")) if (n.getInt("x") == x && n.getInt("y") == y) return n;
        throw new AssertionError(r.toString());
    }

    private static String linkState(JsonValue result, int x, int y) {
        for (var link : nodeAt(result, 8, 9).get("original_links"))
            if (link.getInt("x") == x && link.getInt("y") == y) return link.getString("state");
        throw new AssertionError(result.toString());
    }

    private static void power() {
        setup();
        var source = place(Blocks.powerSource, 2, 9, 0);
        var node = place(Blocks.powerNode, 8, 9, 0);
        var gun = place(Blocks.lancer, 14, 9, 0);
        node.configured(null, source.pos());
        node.configured(null, gun.pos());
        gun.updateConsumption();
        source.power.graph.update();
        float demand = gun.power.graph.getPowerNeeded();
        check(demand > 0 && gun.power.status == 1 && gun.power.graph == source.power.graph, "initial delivery " + demand);
        node.kill();
        place(Blocks.powerNode, 8, 20, 0).kill();
        gun.power.graph.update();
        check(gun.power.status == 0 && gun.power.graph != source.power.graph, "broken delivery");
        var records = player.team().data().plans;
        check(records.size == 2 && records.first().config instanceof Point2[] empty && empty.length == 0,
            "missing empty Point2[]");
        var original = (Point2[])records.last().config;
        var snapshot = Arrays.toString(original);
        var r = preview("{}");
        var n = nodeAt(r, 8, 9);
        check(r.get("plans").size == 2 && !r.get("skip_reasons").has("invalid")
            && !n.getBoolean("links_replayed") && !n.getBoolean("power_verified") && n.getBoolean("links_recorded")
            && n.getBoolean("manual_link_may_be_required") && nodeAt(r, 8, 20).get("original_links").size == 0
            && nodeAt(r, 8, 20).getBoolean("links_recorded"), r.toString());
        Set<Integer> targets = new HashSet<>();
        for (var link : n.get("original_links")) {
            check(link.getInt("y") == 9 && link.getString("state").equals("present"), n.toString());
            targets.add(link.getInt("x"));
        }
        check(targets.equals(Set.of(2, 14)) && snapshot.equals(Arrays.toString(original))
            && source.power.links.size == 0 && gun.power.links.size == 0, "preview rewrote old links");
        build(r);
        source.power.graph.update();
        gun.updateConsumption();
        var audit = parse(PowerLink.plan(parse("{from_x:2,from_y:9,x:14,y:9}")));
        check(audit.getBoolean("connected") && audit.get("target").getString("delivery").equals("full")
            && audit.get("target").getFloat("needed") == demand && gun.efficiency == 1
            && gun.power.status == 1 && world.build(8, 9).power.links.size == 2, audit.toString());

        world.build(8, 9).kill();
        place(Blocks.plastaniumWall, 11, 9, 0);
        var blocked = preview("{}");
        check(linkState(blocked, 14, 9).equals("insulated"), blocked.toString());
        build(blocked);
        source.power.graph.update();
        gun.power.graph.update();
        gun.updateConsumption();
        var failed = parse(PowerLink.plan(parse("{from_x:2,from_y:9,x:14,y:9}")));
        check(!failed.getBoolean("connected") && failed.get("target").getString("delivery").equals("unpowered")
            && gun.power.status == 0 && gun.efficiency == 0 && !world.build(8, 9).power.links.contains(gun.pos()), failed.toString());
        world.tile(11, 9).setAir();
        var manual = parse(PowerLink.plan(parse("{from_x:2,from_y:9,x:14,y:9}")));
        check(manual.getString("repair").equals("manual_link"), manual.toString());
        world.build(8, 9).configured(null, gun.pos());
        source.power.graph.update();
        gun.updateConsumption();
        check(gun.power.status == 1 && gun.efficiency == 1 && gun.power.graph == source.power.graph, "manual recovery");
        world.build(8, 9).kill();
        gun.kill();
        check(linkState(preview("{}"), 14, 9).equals("planned"), "planned endpoint");
        check(linkState(preview("{x:8,y:9,radius:0}"), 14, 9).equals("missing"), "missing endpoint");
        records.clear();
        var unknown = nodeAt(preview("{plans:[{block:power-node,x:8,y:9}]}"), 8, 9);
        check(!unknown.getBoolean("links_recorded"), unknown.toString());
        System.out.println("RepairPlannerTest power nodes=2 demand=" + demand
            + " delivery=full/unpowered/full insulated=unpowered manual=full");
    }

    private static void beltConflicts() {
        setup();
        place(Blocks.copperWallLarge, 18, 14, 0).kill();
        place(Blocks.conveyor, 19, 15, 0).kill();
        var newer = preview("{}");
        check(newer.get("plans").size == 1 && newer.get("plans").get(0).getString("block").equals("conveyor")
            && newer.get("skipped").get(0).getString("detail").contains("newer record"), newer.toString());
        place(Blocks.copperWallLarge, 18, 14, 0).kill();
        var reverse = preview("{}");
        check(reverse.get("plans").size == 1 && reverse.get("plans").get(0).getString("block").equals("copper-wall-large")
            && reverse.get("skip_reasons").getInt("stale") == 1, reverse.toString());
        check(!preview("{x:19,y:15,radius:0}").getBoolean("ok"), "revived belt at region edge");
        check(!preview("{x:19,y:15,radius:0,plans:[{block:conveyor,x:19,y:15}]}").getBoolean("ok"),
            "old blueprint revived shadowed record");
        player.team().data().plans.clear();
        place(Blocks.conveyor, 11, 9, 1).kill();
        place(Blocks.conveyor, 10, 9, 0).kill();
        check(preview("{}").get("plans").size == 2, "safe adjacent turns");
        place(Blocks.graphitePress, 10, 10, 0);
        var feedback = preview("{allow_merge:true}");
        check(feedback.get("plans").size == 1 && feedback.get("skipped").get(0).getString("detail")
            .contains("factory feedback"), feedback.toString());
        player.team().data().plans.clear();
        for (int x = 13; x <= 14; x++) for (int y = 10; y <= 11; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        place(Blocks.mechanicalDrill, 13, 10, 0);
        for (int x = 10; x <= 13; x++) place(Blocks.conveyor, x, 9, 0);
        world.build(12, 9).kill();
        var mixed = preview("{allow_merge:true}");
        check(!mixed.getBoolean("ok") && mixed.get("skipped").get(0).getString("detail")
            .contains("mixed producer outputs"), mixed.toString());
        player.team().data().plans.clear();
        place(Blocks.conveyor, 15, 16, 0).kill();
        var queued = new BuildPlan(16, 16, 2, Blocks.conveyor);
        player.unit().addBuild(queued);
        var opposing = preview("{allow_merge:true}");
        check(!opposing.getBoolean("ok") && opposing.get("skipped").get(0).getString("detail").contains("opposing belts")
            && player.unit().plans.first() == queued, opposing.toString());
        player.unit().plans.removeFirst();
        place(Blocks.conveyor, 16, 16, 0);
        place(Blocks.conveyor, 16, 15, 1);
        var merge = preview("{}");
        check(!merge.getBoolean("ok") && merge.get("skipped").get(0).getString("detail").contains("multiple belt inputs")
            && preview("{allow_merge:true}").getBoolean("ok"), merge.toString());
        player.team().data().plans.clear();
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
        // 直接铺带跳过建造结束事件，保留不同锚点、占地相交的旧墙记录。
        place(Blocks.copperWallLarge, 70, 15, 0).kill();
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
        check(nativePlan.get("plans").size == holes.size() && nativePlan.get("skip_reasons").getInt("stale") == 1
            && nativePlan.get("validation").get("total_cost").getInt("copper") == 6, nativePlan.toString());
        build(nativePlan);
        int nativeDelivery = deliver();
        check(nativeDelivery >= initial * 0.9 && world.build(70, 15) == null, "failed native recovery");
        team.data().plans.clear();
        for (int x : holes) world.build(x, 16).kill();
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
        System.out.println("RepairPlannerTest OK belts=80 repaired=6 lead/60s=" + initial + "/" + stopped
            + "/" + nativeDelivery + " fallback=" + restored);
    }

    private static void hazards() {
        RegressionSuite.reset();
        var team = player.team();
        world.tile(8, 8).setBlock(Blocks.coreShard, team, 0);
        world.build(8, 8).health *= 0.6f;
        world.tile(10, 8).setBlock(Blocks.copperWall, team, 0);
        world.build(10, 8).health *= 0.5f;
        world.tile(12, 8).setBlock(Blocks.arc, team, 0);
        world.build(12, 8).power.status = 0f;
        world.tile(14, 8).setBlock(Blocks.duo, team, 0);
        world.tile(16, 8).setBlock(Blocks.steamGenerator, team, 0);
        // 无战损记录时仍应完整返回 hazards 综合体检。
        var r = preview("{x:12,y:8,radius:12}");
        check(r.getString("error").equals("no_data") && r.has("hazards"), r.toString());
        var h = r.get("hazards");
        check(h.getInt("critical_damaged_count") >= 2, h.toString());
        check(h.getInt("unpowered_turret_count") == 1, h.toString());
        check(h.getInt("empty_turret_count") == 1, h.toString());
        check(h.getInt("starved_generator_count") == 1, h.toString());
    }

    private static void factoriesAndProcessors() {
        setup();
        var team = player.team();
        var factory = place(Blocks.airFactory, 12, 12, 0);
        int flareIdx = ((UnitFactory) Blocks.airFactory).plans.indexOf(p -> p.unit == UnitTypes.flare);
        check(flareIdx >= 0, "missing flare plan");
        factory.configure(Integer.valueOf(flareIdx));
        var proc = place(Blocks.microProcessor, 20, 12, 0);
        var cfg = parse(BlockConfigTools.configure(parse(
            "{\"action\":\"set_logic_template\",\"x\":20,\"y\":12,\"logic_template\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"flag\":22056}}")));
        check(cfg.getBoolean("ok"), cfg.toString());

        factory.kill();
        proc.kill();
        var r = preview("{x:16,y:12,radius:12}");
        check(r.get("plans").size == 2 && !r.get("skip_reasons").has("invalid")
            && r.get("logic_processors").size == 1
            && r.get("logic_processors").get(0).getBoolean("reconfigure_required"), r.toString());
        JsonValue factoryPlan = null;
        for (var p : r.get("plans")) {
            if ("air-factory".equals(p.getString("block"))) factoryPlan = p;
        }
        check(factoryPlan != null && "flare".equals(factoryPlan.getString("config_unit")), r.toString());
        build(r);
        check(world.build(12, 12) instanceof UnitFactoryBuild ufb && ufb.currentPlan == flareIdx, "factory unit lost");

        // 无战损记录时，留一座完好参照物证实该历史蓝图属实，config_unit 和 config_logic 应完整保留并通过校验。
        team.data().plans.clear();
        world.tile(12, 12).setAir();
        world.tile(20, 12).setAir();
        place(Blocks.copperWall, 16, 12, 0);
        var hist = preview("{x:16,y:12,radius:12,plans:["
            + "{\"x\":16,\"y\":12,\"block\":\"copper-wall\"},"
            + "{\"x\":12,\"y\":12,\"block\":\"air-factory\",\"config_unit\":\"flare\"},"
            + "{\"x\":20,\"y\":12,\"block\":\"micro-processor\",\"config_logic\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"flag\":22056}}]}");
        check(hist.get("plans").size == 2, hist.toString());
        boolean sawLogic = false, sawUnit = false;
        for (var p : hist.get("plans")) {
            if ("air-factory".equals(p.getString("block")) && "flare".equals(p.getString("config_unit"))) sawUnit = true;
            if ("micro-processor".equals(p.getString("block")) && p.has("config_logic")
                && "retreat_repair".equals(p.get("config_logic").getString("template"))) sawLogic = true;
        }
        check(sawUnit && sawLogic, hist.toString());
        build(hist);
    }

    private static void derelictRepair() {
        setup();
        state.rules.derelictRepair = true;
        player.bestCore().items.clear();
        for (int ox = 12; ox <= 13; ox++) {
            for (int oy = 12; oy <= 13; oy++) world.tile(ox, oy).setOverlay(Blocks.oreCopper);
        }
        for (int ox = 16; ox <= 17; ox++) {
            for (int oy = 12; oy <= 13; oy++) world.tile(ox, oy).setOverlay(Blocks.oreLead);
        }
        world.tile(12, 12).setBlock(Blocks.mechanicalDrill, Team.derelict, 0);
        world.tile(14, 12).setBlock(Blocks.conveyor, Team.derelict, 0);
        world.tile(16, 12).setBlock(Blocks.pneumaticDrill, Team.derelict, 0);
        world.tile(20, 12).setBlock(Blocks.scatter, Team.derelict, 0);

        var disabled = preview("{x:16,y:12,radius:12,include_derelict:false}");
        check(disabled.getString("error").equals("no_data") && disabled.getInt("derelict_records") == 0,
            disabled.toString());

        place(Blocks.copperWall, 18, 12, 0).kill();
        var mixed = preview("{x:16,y:12,radius:12}");
        check(mixed.getString("source").equals("mixed") && mixed.has("hint")
            && mixed.getString("hint").contains("include_team=false"), mixed.toString());

        var r = preview("{x:16,y:12,radius:12,include_team:false}");
        check(r.getBoolean("ok") && r.getString("source").equals("derelict")
            && r.getInt("team_records") == 0
            && r.getInt("derelict_records") == 4 && r.get("plans").size == 4
            && r.get("validation").get("total_cost").size == 0, r.toString());
        for (var src : r.get("plan_sources")) {
            check("derelict".equals(src.asString()), r.toString());
        }
        build(r);
        for (int[] xy : new int[][]{{12, 12}, {14, 12}, {16, 12}, {20, 12}}) {
            check(world.build(xy[0], xy[1]) != null && world.build(xy[0], xy[1]).team == player.team(),
                "derelict not reclaimed at " + xy[0] + "," + xy[1]);
        }
        for (var item : content.items()) {
            check(player.bestCore().items.get(item) == 0, "expected zero resource cost for " + item.name);
        }
        player.team().data().plans.clear();
    }

    private static void baselineGhostsFiltered() {
        int oldWave = state.wave, oldEnemies = state.enemies;
        var records = player.team().data().plans;
        try {
            BaselineGhosts.reset();
            records.clear();
            world.tile(15, 15).setAir();
            world.tile(16, 15).setAir();
            stock();
            state.wave = 1;
            state.enemies = 0;
            records.addFirst(new BlockPlan(15, 15, (short) 0, Blocks.duo, null));
            BaselineGhosts.captureIfMatchStart();

            var none = preview("{x:15,y:15,radius:10,include_derelict:false}");
            check(!none.getBoolean("ok") && none.getInt("team_records") == 0,
                "baseline ghost leaked into plan_repairs: " + none);

            records.addFirst(new BlockPlan(16, 15, (short) 0, Blocks.duo, null));
            var real = preview("{x:15,y:15,radius:10,include_derelict:false}");
            check(real.getBoolean("ok") && real.getInt("team_records") == 1
                && real.get("plans").get(0).getInt("x") == 16,
                "real damage ghost should still be repaired: " + real);
        } finally {
            BaselineGhosts.reset();
            records.clear();
            state.wave = oldWave;
            state.enemies = oldEnemies;
        }
    }

    public static void run() {
        boolean ghostBlocks = state.rules.ghostBlocks;
        boolean derelictRepair = state.rules.derelictRepair;
        float delta = Time.delta, time = Time.time;
        double tick = state.tick;
        try {
            Time.delta = 1;
            state.rules.ghostBlocks = true;
            player.team().data().plans.clear();
            safety();
            bridges();
            power();
            beltConflicts();
            factoriesAndProcessors();
            derelictRepair();
            hazards();
            longLine();
            baselineGhostsFiltered();
        } finally {
            BaselineGhosts.reset();
            ConstructionTask.reset();
            player.team().data().plans.clear();
            state.rules.ghostBlocks = ghostBlocks;
            state.rules.derelictRepair = derelictRepair;
            Time.delta = delta;
            Time.time = time;
            state.tick = tick;
        }
    }
}
