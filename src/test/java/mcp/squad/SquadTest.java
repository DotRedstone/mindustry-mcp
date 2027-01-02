package mcp.squad;

import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mindustry.ai.UnitCommand;
import mindustry.ai.UnitStance;
import mindustry.ai.types.LogicAI;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.game.Team;
import mindustry.gen.Groups;
import mindustry.gen.Unit;

import static mcp.RegressionSuite.reset;
import static mindustry.Vars.*;

/** [Test] 验证 list_units 统计过滤与 command_units 原版 v8 RTS 协议调度。 */
public final class SquadTest {
    private static final JsonReader JSON = new JsonReader();

    private SquadTest() {}

    public static void run() {
        reset();
        Groups.unit.clear();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().set(4 * tilesize, 4 * tilesize);
        player.unit().add();
        world.tile(2, 2).setBlock(Blocks.coreShard, player.team(), 0);
        world.tile(8, 8).setBlock(Blocks.airFactory, player.team(), 0);
        world.tile(22, 22).setBlock(Blocks.duo, Team.crux, 0);

        Unit poly = spawn(UnitTypes.poly, player.team(), 6, 6);
        Unit mono = spawn(UnitTypes.mono, player.team(), 7, 6);
        Unit dagger = spawn(UnitTypes.dagger, player.team(), 10, 6);
        Unit flare = spawn(UnitTypes.flare, player.team(), 12, 6);
        Unit logicFlare = spawn(UnitTypes.flare, player.team(), 14, 6);
        logicFlare.controller(new LogicAI());
        logicFlare.flag(777);
        poly.health = poly.maxHealth * 0.5f;
        Unit enemy = spawn(UnitTypes.dagger, Team.crux, 20, 18);

        testListUnits(logicFlare);
        testMoveAndFilter(poly, mono, dagger, flare, logicFlare);
        testAttack(dagger, enemy);
        testSetCommand(poly, mono, dagger);
        testSetStance(dagger);
        testSetRally();

        Groups.unit.clear();
        System.out.println("SquadTest OK");
    }

    private static Unit spawn(mindustry.type.UnitType type, Team team, int tx, int ty) {
        Unit u = type.create(team);
        u.set(tx * tilesize, ty * tilesize);
        u.add();
        return u;
    }

    private static Jval list(String json) {
        return Jval.read(SquadQuery.listUnits(JSON.parse(json)));
    }

    private static Jval cmd(String json) {
        return Jval.read(SquadCommands.command(JSON.parse(json)));
    }

    private static void testListUnits(Unit logicFlare) {
        Jval all = list("{}");
        check(all.getBool("ok", false), "list failed: " + all);
        check(all.getInt("total_units", -1) == 6, "expected 6 friendly units: " + all);
        check(all.get("factories").asArray().size == 1, "expected 1 factory: " + all);

        boolean sawFlareLogic = false;
        for (Jval u : all.get("units").asArray()) {
            if (u.getInt("id", -1) == logicFlare.id) {
                sawFlareLogic = u.getBool("logic_controlled", false) && Math.round(u.getDouble("flag", 0)) == 777;
            }
        }
        check(sawFlareLogic, "logic-controlled flare not marked: " + all);

        Jval filtered = list("{\"unit_type\":\"poly\"}");
        check(filtered.get("units").asArray().size == 1, "unit_type filter failed: " + filtered);

        Jval agg = list("{\"include_factories\":false}");
        check(agg.get("factories").asArray().size == 0, "include_factories=false ignored");
        boolean polyDamaged = false;
        for (Jval t : agg.get("by_type").asArray()) {
            if ("poly".equals(t.getString("type", ""))) {
                polyDamaged = t.getInt("damaged", 0) == 1 && t.getInt("avg_hp_pct", 0) == 50;
            }
        }
        check(polyDamaged, "poly damaged aggregation mismatch: " + agg);
    }

    private static void testMoveAndFilter(Unit poly, Unit mono, Unit dagger, Unit flare, Unit logicFlare) {
        Jval dry = cmd("{\"action\":\"move\",\"target_x\":16,\"target_y\":16,\"dry_run\":true}");
        check(dry.getBool("ok", false) && dry.getBool("dry_run", false) && !dry.getBool("applied", true), "dry_run move: " + dry);
        check(dry.getInt("selected_count", -1) == 4 && dry.getInt("skipped_count", -1) == 2,
            "should select 4 commandable non-logic non-player units: " + dry);
        check(dagger.command().targetPos == null, "dry_run moved dagger");

        Jval move = cmd("{\"action\":\"move\",\"unit_ids\":[" + dagger.id + "," + logicFlare.id + "," + player.unit().id
            + "],\"target_x\":18,\"target_y\":12}");
        check(move.getBool("ok", false) && move.getInt("selected_count", -1) == 1 && move.getInt("skipped_count", -1) == 2,
            "move filter failed: " + move);
        check(dagger.command().targetPos != null
            && Math.round(dagger.command().targetPos.x / tilesize) == 18
            && Math.round(dagger.command().targetPos.y / tilesize) == 12,
            "dagger targetPos mismatch");

        Jval queued = cmd("{\"action\":\"move\",\"unit_ids\":[" + dagger.id + "],\"target_x\":20,\"target_y\":14,\"queue\":true}");
        check(queued.getBool("ok", false) && dagger.command().commandQueue.size >= 1, "queued move failed: " + queued);

        check(poly.command().targetPos == null && mono.command().targetPos == null && flare.command().targetPos == null,
            "unselected units moved");
    }

    private static void testAttack(Unit dagger, Unit enemy) {
        Jval atkUnit = cmd("{\"action\":\"attack\",\"unit_ids\":[" + dagger.id + "],\"target_unit_id\":" + enemy.id + "}");
        check(atkUnit.getBool("ok", false) && dagger.command().attackTarget == enemy, "attack unit failed: " + atkUnit);

        Jval atkBuild = cmd("{\"action\":\"attack\",\"unit_ids\":[" + dagger.id + "],\"target_x\":22,\"target_y\":22}");
        check(atkBuild.getBool("ok", false) && "duo".equals(atkBuild.getString("target_building", ""))
            && dagger.command().attackTarget == world.build(22, 22), "attack building failed: " + atkBuild);

        check(!cmd("{\"action\":\"attack\",\"unit_ids\":[" + dagger.id + "],\"target_unit_id\":" + dagger.id + "}")
            .getBool("ok", false), "friendly target must fail");
    }

    private static void testSetCommand(Unit poly, Unit mono, Unit dagger) {
        Jval repair = cmd("{\"action\":\"set_command\",\"unit_ids\":[" + poly.id + "," + dagger.id + "],\"command\":\"repair\"}");
        check(repair.getBool("ok", false) && repair.getInt("selected_count", -1) == 1
            && repair.getInt("skipped_count", -1) == 1, "repair command filter: " + repair);
        check(poly.command().currentCommand() == UnitCommand.repairCommand, "poly not set to repair");

        Jval rebuild = cmd("{\"action\":\"set_command\",\"unit_ids\":[" + poly.id + "],\"command\":\"rebuild\"}");
        check(rebuild.getBool("ok", false) && poly.command().currentCommand() == UnitCommand.rebuildCommand,
            "poly not set to rebuild: " + rebuild);

        Jval mine = cmd("{\"action\":\"set_command\",\"unit_ids\":[" + mono.id + "],\"command\":\"mine\"}");
        check(mine.getBool("ok", false) && mono.command().currentCommand() == UnitCommand.mineCommand,
            "mono not set to mine: " + mine);
    }

    private static void testSetStance(Unit dagger) {
        Jval patrol = cmd("{\"action\":\"set_stance\",\"unit_ids\":[" + dagger.id + "],\"stance\":\"patrol\",\"enabled\":true}");
        check(patrol.getBool("ok", false) && dagger.command().hasStance(UnitStance.patrol), "patrol stance failed: " + patrol);

        Jval pursue = cmd("{\"action\":\"set_stance\",\"unit_ids\":[" + dagger.id + "],\"stance\":\"pursue_target\",\"enabled\":true}");
        check(pursue.getBool("ok", false) && dagger.command().hasStance(UnitStance.pursueTarget), "pursue_target stance failed: " + pursue);

        Jval holdFire = cmd("{\"action\":\"set_stance\",\"unit_ids\":[" + dagger.id + "],\"stance\":\"holdfire\",\"enabled\":true}");
        check(holdFire.getBool("ok", false) && dagger.command().hasStance(UnitStance.holdFire), "holdfire stance failed: " + holdFire);

        Jval off = cmd("{\"action\":\"set_stance\",\"unit_ids\":[" + dagger.id + "],\"stance\":\"patrol\",\"enabled\":false}");
        check(off.getBool("ok", false) && !dagger.command().hasStance(UnitStance.patrol), "disable stance failed: " + off);
    }

    private static void testSetRally() {
        Jval dry = cmd("{\"action\":\"set_rally\",\"factory_x\":8,\"factory_y\":8,\"target_x\":19,\"target_y\":15,\"dry_run\":true}");
        check(dry.getBool("ok", false) && !dry.getBool("applied", true), "dry_run rally: " + dry);
        check(world.build(8, 8).getCommandPosition() == null, "dry_run mutated rally");

        Jval set = cmd("{\"action\":\"set_rally\",\"factory_x\":8,\"factory_y\":8,\"target_x\":19,\"target_y\":15}");
        check(set.getBool("ok", false) && set.getBool("applied", false), "set_rally failed: " + set);
        Jval listed = list("{\"include_factories\":true}");
        Jval rally = listed.get("factories").asArray().get(0).get("rally");
        check(!rally.isNull() && rally.asArray().get(0).asInt() == 19 && rally.asArray().get(1).asInt() == 15,
            "rally not reflected in list_units: " + listed);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
