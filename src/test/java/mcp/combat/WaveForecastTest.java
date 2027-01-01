package mcp.combat;

import arc.func.Floatc2;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.ai.WaveSpawner;
import mindustry.content.Blocks;
import mindustry.content.Planets;
import mindustry.content.StatusEffects;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Difficulty;
import mindustry.game.SpawnGroup;
import mindustry.gen.Groups;
import mindustry.type.UnitType;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.ArrayList;

import static mindustry.Vars.*;

/** 独立的规则与队伍数据，使用固定图原版出生点回调比对，不实际运行波次。 */
public final class WaveForecastTest {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static SpawnGroup add(UnitType type, int amount) {
        var group = new SpawnGroup(type);
        group.unitAmount = amount;
        state.rules.spawns.add(group);
        return group;
    }

    private static JsonValue next() {
        var reader = new JsonReader();
        return reader.parse(CombatTools.enemies(reader.parse("{x:0,y:0,radius:0,limit:1}"))).get("next_wave");
    }

    private static JsonValue unit(JsonValue origin, String name) {
        for (var u : origin.get("units")) if (u.getString("type").equals(name)) return u;
        throw new AssertionError(origin.toString());
    }

    private static void firstWave() {
        var marker = world.tile(3, 16);
        marker.setFloor(Blocks.water.asFloor());
        spawner.getSpawns().add(marker);
        var dagger = add(UnitTypes.dagger, 3);
        dagger.spacing = 0;
        var later = add(UnitTypes.risso, 9);
        later.begin = 1;
        state.wavetime = 150.5f;
        var plan = new BuildPlan(10, 10, 0, Blocks.copperWall);
        var bot = player.unit();
        bot.addBuild(plan);
        try {
            long a = Mathf.rand.seed0, b = Mathf.rand.seed1;
            int before = Groups.unit.size();
            String json = CombatTools.enemies(null);
            check(json.equals(CombatTools.enemies(null)), "unstable forecast");
            check(Mathf.rand.seed0 == a && Mathf.rand.seed1 == b, "advanced RNG");
            check(Groups.unit.size() == before && bot == player.unit() && bot.plans.first() == plan
                && bot.plans.size == 1 && marker.floor() == Blocks.water && spawner.getSpawns().first() == marker,
                "changed world, unit, markers or queue");
            var observed = new JsonReader().parse(json);
            var wave = observed.get("next_wave");
            check(observed.getInt("visible_units") == 0 && observed.getInt("wave_enemies") == 0
                && wave.getString("source").equals("synced_rules_estimate"), json);
            check(wave.getInt("wave") == 1 && wave.get("totals").getInt("ground") == 3
                && wave.get("totals").getInt("naval") == 0 && wave.get("origins").size == 1, json);
            var timer = wave.get("timer");
            check(timer.getBoolean("running") && timer.getFloat("ticks") == 150.5f
                && Math.abs(timer.getFloat("seconds") - 150.5f / 60f) < 0.0001f, json);
            check(dagger.spacing == 0 && dagger.copy().getSpawned(0) == 3 && state.wave == 1
                && state.wavetime == 150.5f, "modified rules or clock");
        } finally {
            bot.plans.remove(plan, true);
            marker.setFloor(Blocks.stone.asFloor());
        }
    }

    private static void mixed() {
        state.rules.spawns.clear();
        spawner.getSpawns().add(world.tile(27, 30));
        add(UnitTypes.risso, 2);
        add(UnitTypes.flare, 3);
        var extra = add(UnitTypes.flare, 1);
        extra.spawn = spawner.getSpawns().get(1).pos();
        add(UnitTypes.dagger, 5).team = player.team();
        add(UnitTypes.atrax, 1);
        add(UnitTypes.elude, 1);
        add(UnitTypes.nova, 1);
        for (boolean atMarkers : new boolean[]{false, true}) {
            state.rules.airUseSpawns = atMarkers;
            var wave = next();
            var totals = wave.get("totals");
            check(totals.getInt("ground") == 6 && totals.getInt("naval") == 4 && totals.getInt("air") == 7,
                wave.toString());
            var origins = wave.get("origins");
            var expected = airEntries(-1);
            check(origins.size == 2 && expected.size() == 2 && airEntries(extra.spawn).size() == 1
                && wave.getBoolean("air_use_spawns") == atMarkers, "spawn filter");
            for (int i = 0; i < origins.size; i++) {
                var row = origins.get(i);
                var xy = row.get("air_entry_world");
                check(xy.getFloat(0) == expected.get(i).x && xy.getFloat(1) == expected.get(i).y, row.toString());
                check(unit(row, "flare").getInt("count") == 3 + i && unit(row, "risso").getInt("count") == 2,
                    row.toString());
                check(unit(row, "atrax").getString("movement").equals("legs")
                    && unit(row, "elude").getString("movement").equals("hover")
                    && unit(row, "nova").getBoolean("can_boost"), row.toString());
            }
        }
    }

    private static ArrayList<Vec2> airEntries(int pos) {
        var result = new ArrayList<Vec2>();
        try {
            var method = WaveSpawner.class.getDeclaredMethod("eachFlyerSpawn", int.class, Floatc2.class);
            method.setAccessible(true);
            method.invoke(spawner, pos, (Floatc2)(x, y) -> result.add(new Vec2(x, y)));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return result;
    }

    private static void intervals() {
        state.rules.spawns.clear();
        var group = add(UnitTypes.dagger, 2);
        group.begin = 1;
        group.end = 9;
        group.unitScaling = 0.5f;
        group.max = 5;
        for (int spacing : new int[]{0, 2, 3}) {
            group.spacing = spacing;
            var reference = group.copy();
            for (int wave = 1; wave <= 12; wave++) {
                state.wave = wave;
                int expected = 2 * reference.getSpawned(wave - 1);
                var result = next();
                check(result.get("totals").getInt("ground") == expected && group.spacing == spacing, result.toString());
            }
        }
        state.wave = 1;
    }

    private static void timer(String status) {
        var timer = next().get("timer");
        check(timer.getString("status").equals(status) && timer.getBoolean("waiting_for_clear") == logic.isWaitingWave(),
            timer.toString());
    }

    private static void clock() {
        var rules = state.rules;
        state.set(GameState.State.paused);
        timer("paused");
        state.set(GameState.State.playing);
        rules.waveTimer = false;
        timer("timer_disabled");
        check(next().get("timer").get("seconds").isNull(), "disabled ETA");
        state.wavetime = 0;
        check(next().get("timer").getBoolean("at_zero"), "zero check independent of waveTimer");
        state.wavetime = 60;
        rules.waveTimer = true;
        rules.waitEnemies = true;
        state.enemies = 2;
        timer("waiting_for_clear");
        rules.waitEnemies = false;
        timer("counting_down");
        rules.winWave = state.wave;
        rules.canGameOver = true;
        timer("waiting_for_clear");
        check(next().getString("status").equals("inactive"), "victory threshold");
        state.enemies = 0;
        timer("win_wave_pending");
        rules.canGameOver = false;
        timer("counting_down");
        state.wavetime = 0;
        timer("due");
        state.wavetime = Float.NaN;
        timer("unknown");
        state.wavetime = 600;
        state.gameOver = true;
        timer("game_over");
        state.gameOver = false;
        rules.waves = false;
        timer("waves_disabled");
        rules.waves = true;
        rules.winWave = 0;
    }

    private static void campaign() {
        state.rules.spawns.clear();
        state.rules.sector = Planets.serpulo.sectors.first();
        var local = state.getPlanet().campaignRules;
        var original = local.difficulty;
        try {
            local.difficulty = Difficulty.hard;
            add(UnitTypes.dagger, 3);
            add(UnitTypes.flare, 3).effect = StatusEffects.boss;
            var totals = next().get("totals");
            check(totals.getInt("ground") == 10 && totals.getInt("air") == 8, totals.toString());
        } finally {
            local.difficulty = original;
            state.rules.sector = null;
        }
    }

    private static void cores() {
        spawner.getSpawns().clear();
        state.rules.attackMode = true;
        state.rules.wavesSpawnAtCores = true;
        var enemy = world.tile(6, 6);
        var home = world.tile(24, 24);
        try {
            home.setBlock(Blocks.coreShard, state.rules.defaultTeam);
            enemy.setBlock(Blocks.coreShard, state.rules.waveTeam);
            var core = (CoreBuild)enemy.build;
            for (Vec2 command : new Vec2[]{null, new Vec2(120, 104)}) {
                core.commandPos = command;
                var row = next().get("origins").get(0);
                var surface = row.get("surface_origin_world");
                var points = new ArrayList<Vec2>();
                spawner.eachGroundSpawn((x, y) -> points.add(new Vec2(x, y)));
                check(points.size() == 1 && points.get(0).x == Math.round(surface.getFloat(0) / tilesize)
                    && points.get(0).y == Math.round(surface.getFloat(1) / tilesize), row.toString());
                check(row.get("air_entry_world").getFloat(0) == airEntries(-1).get(0).x, row.toString());
            }
            state.rules.fog = true;
            check(next().get("totals").isNull() && !next().has("origins"), "hidden core");
        } finally {
            enemy.setAir();
            home.setAir();
            state.rules.fog = false;
            state.rules.attackMode = false;
        }
    }

    private static void missingAndBudget() {
        check(next().get("totals").isNull() && next().getString("reason").equals("missing_origins"), "no markers");
        state.rules.spawns.clear();
        spawner.getSpawns().add(world.tile(1, 1));
        check(next().getString("reason").equals("missing_groups") && next().get("totals").isNull(), "no groups");
        var g = add(UnitTypes.dagger, 3);
        var groups = state.rules.spawns;
        state.rules.spawns = null;
        check(next().get("totals").isNull(), "absent rule groups");
        state.rules.spawns = groups;
        g.spawn = world.tile(20, 20).pos();
        check(next().getString("status").equals("unknown"), "missing target");
        g.spawn = -1;
        add(null, 2);
        check(next().getString("status").equals("partial") && next().get("totals").isNull(), "unknown type");
        state.rules.spawns.pop();
        for (int i = 0; i < 90; i++) spawner.getSpawns().add(world.tiles.geti(i + 100));
        var result = next();
        check(result.getBoolean("truncated") && result.get("totals").getInt("ground") == 273
            && result.get("origins").size == 64, "detail budget");
        add(UnitTypes.dagger, 1);
        check(unit(next().get("origins").get(63), "dagger").getInt("count") == 4, "last merged row");
        for (int i = 0; i < 40; i++) spawner.getSpawns().add(world.tiles.geti(i + 200));
        var raw = new JsonReader().parse(CombatTools.enemies(null));
        check(raw.getBoolean("spawn_tiles_truncated") && raw.get("spawn_tiles").size == WaveForecast.MAX_MARKERS
            && raw.get("next_wave").get("totals").isNull(), "marker budget");
        spawner.getSpawns().clear().add(world.tile(1, 1));
        for (int i = 0; i < 512; i++) add(UnitTypes.flare, 1);
        check(next().getString("reason").equals("budget_exceeded"), "group budget");
    }

    public static void run() {
        var original = state;
        var markers = spawner.getSpawns().copy();
        try {
            state = new GameState();
            state.set(GameState.State.playing);
            state.rules.waves = true;
            spawner.getSpawns().clear();
            firstWave();
            mixed();
            intervals();
            clock();
            campaign();
            cores();
            missingAndBudget();
        } finally {
            state = original;
            spawner.getSpawns().clear().addAll(markers);
        }
        System.out.println("WaveForecastTest OK");
    }
}
