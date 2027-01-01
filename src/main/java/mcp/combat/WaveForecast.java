package mcp.combat;

import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Geometry;
import arc.math.geom.Vec2;
import arc.struct.Seq;
import arc.util.serialization.Jval;
import mindustry.ai.Pathfinder;
import mindustry.content.StatusEffects;
import mindustry.core.World;
import mindustry.game.Team;
import mindustry.type.UnitType;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 只推算当前同步规则中下一次 runWave 的敌对生成组，不调用生成器或创建单位。 */
final class WaveForecast {
    static final int MAX_MARKERS = 128;
    private static final int MAX_GROUPS = 512, MAX_CORES = 16, MAX_ROWS = 64;
    private record Origin(Tile tile, boolean core, Vec2 ground, Vec2 air) {}
    private record Kind(UnitType type, Team team) {}
    private record Batch(Kind kind, int spawn, int count) {}
    private final List<Origin> origins = new ArrayList<>();
    private final List<Batch> batches = new ArrayList<>();
    private final Jval details = newArray();
    private long ground, naval, air;
    private int rows;
    private boolean truncated;
    private String incomplete;

    static String report(Seq<Tile> markers) {
        return new WaveForecast().forecast(markers).toString(Jformat.plain);
    }

    private Jval forecast(Seq<Tile> markers) {
        var rules = state.rules;
        var out = newObject().put("source", "synced_rules_estimate").put("wave", state.wave);
        if (rules == null) return unknown(out.put("timer", NULL), "missing_rules");
        boolean reached = rules.winWave > 0 && state.wave >= rules.winWave;
        boolean waiting = logic.isWaitingWave();
        // 客户端无法确认服务器的 isSpawning 或结算时点，达到过关条件后不外推新一波。
        boolean finalWave = reached && rules.canGameOver && !state.isEditor() && !world.isInvalidMap()
            && (state.isCampaign() || !rules.attackMode);
        String stop = state.gameOver ? "game_over" : !rules.waves ? "waves_disabled"
            : finalWave ? "win_wave_pending" : null;
        out.put("timer", timer(stop, waiting, reached));
        if (stop != null) return out.put("status", "inactive").put("reason", stop).put("totals", NULL);
        if (rules.spawns == null || rules.spawns.isEmpty()) return unknown(out, "missing_groups");
        if (markers == null || rules.waveTeam == null || state.wave < 1) return unknown(out, "missing_wave_data");
        if (rules.spawns.size > MAX_GROUPS || markers.size > MAX_MARKERS) return unknown(out, "budget_exceeded");

        float multiplier = 1f;
        if (state.isCampaign()) {
            var planet = state.getPlanet();
            if (planet == null || planet.campaignRules == null || planet.campaignRules.difficulty == null) {
                return unknown(out, "missing_difficulty");
            }
            multiplier = planet.campaignRules.difficulty.enemySpawnMultiplier;
            if (!Float.isFinite(multiplier)) return unknown(out, "missing_difficulty");
            out.put("local_campaign_multiplier", multiplier);
        }

        for (int i = 0; i < markers.size; i++) {
            Tile tile = markers.get(i);
            if (tile == null || world.tile(tile.x, tile.y) != tile) {
                incomplete = "missing_marker";
                continue;
            }
            var center = new Vec2(tile.worldx(), tile.worldy());
            origins.add(new Origin(tile, false, center, rules.airUseSpawns ? center : airEdge(tile)));
        }
        if (rules.attackMode && rules.wavesSpawnAtCores) addCores();
        if (origins.isEmpty()) return unknown(out, incomplete == null ? "missing_origins" : incomplete);

        for (int i = 0; i < rules.spawns.size; i++) {
            var group = rules.spawns.get(i);
            if (group == null || group.type == null) {
                incomplete = "missing_unit_type";
                continue;
            }
            Team team = group.team == null ? rules.waveTeam : group.team;
            if (team == player.team() || team == Team.derelict) continue;
            // getSpawned 会把 spacing=0 改写为 1。副本只读共享的 type、effect 等引用。
            int n = group.copy().getSpawned(state.wave - 1);
            if (n == 0) continue;
            if (state.isCampaign()) {
                float scaled = n * multiplier;
                n = Math.max(1, group.effect == StatusEffects.boss ? (int)scaled : Mathf.round(scaled));
            }
            if (n <= 0) continue;
            batches.add(new Batch(new Kind(group.type, team), group.spawn, n));
            if (group.spawn != -1 && origins.stream().noneMatch(o -> o.tile.pos() == group.spawn)) {
                incomplete = "unmatched_spawn";
            }
        }
        for (var origin : origins) summarize(origin);
        out.put("air_use_spawns", rules.airUseSpawns).put("origins", details).put("truncated", truncated);
        if (incomplete != null) return unknown(out, incomplete);
        return out.put("status", "estimated").put("totals", newObject()
            .put("ground", ground).put("naval", naval).put("air", air));
    }

    private static Jval timer(String stop, boolean waiting, boolean reached) {
        var rules = state.rules;
        boolean finite = Float.isFinite(state.wavetime);
        float ticks = Math.max(0f, state.wavetime);
        boolean timed = stop == null && rules.waveTimer && finite;
        String status;
        if (state.gameOver || !rules.waves) status = stop;
        else if (waiting) status = "waiting_for_clear";
        else if (stop != null) status = stop;
        else if (state.isPaused()) status = "paused";
        else if (!rules.waveTimer) status = "timer_disabled";
        else if (!finite) status = "unknown";
        else status = ticks == 0f ? "due" : "counting_down";
        // Logic 在倒计时条件之外另查 wavetime <= 0，停表本身不能排除服务端立即出波。
        return newObject().put("status", status).put("running", status.equals("counting_down"))
            .put("ticks", timed ? valueOf(ticks) : NULL).put("seconds", timed ? valueOf(ticks / 60f) : NULL)
            .put("paused", state.isPaused()).put("enabled", rules.waveTimer).put("waiting_for_clear", waiting)
            .put("at_zero", finite && ticks == 0f).put("win_wave", rules.winWave).put("win_wave_reached", reached);
    }

    private Jval unknown(Jval out, String reason) {
        return out.put("status", rows > 0 ? "partial" : "unknown").put("reason", reason).put("totals", NULL);
    }

    private void summarize(Origin origin) {
        var units = new LinkedHashMap<Kind, Long>();
        for (var batch : batches) {
            if (batch.spawn != -1 && batch.spawn != origin.tile.pos()) continue;
            var type = batch.kind.type;
            if (!type.flying && origin.ground == null) {
                incomplete = "core_ground_unavailable";
                continue;
            }
            if (type.flying) air += batch.count;
            else if (type.naval) naval += batch.count;
            else ground += batch.count;
            // 达到明细预算后仍累加总量和已展示兵种，避免同兵种的后续组被漏计。
            if (rows + units.size() < MAX_ROWS || units.containsKey(batch.kind)) {
                units.merge(batch.kind, (long)batch.count, Long::sum);
            } else {
                truncated = true;
            }
        }
        if (units.isEmpty()) return;
        rows += units.size();
        var list = newArray();
        boolean flying = false, surface = false;
        for (var entry : units.entrySet()) {
            var type = entry.getKey().type;
            flying |= type.flying;
            surface |= !type.flying;
            var row = newObject().put("type", type.name).put("team_id", entry.getKey().team.id)
                .put("domain", type.flying ? "air" : type.naval ? "naval" : "ground")
                .put("movement", movement(type)).put("count", entry.getValue());
            if (type.canBoost) row.put("can_boost", true);
            if (type.segments > 0) row.put("segments", type.segments);
            if (type.segmentUnits > 1) row.put("segment_units", type.segmentUnits);
            list.add(row);
        }
        var row = newObject().put("kind", origin.core ? "core" : "marker")
            .put("tile", newArray().add(origin.tile.x).add(origin.tile.y)).put("units", list);
        if (flying) row.put("air_entry_world", newArray().add(origin.air.x).add(origin.air.y));
        if (surface) row.put("surface_origin_world", newArray().add(origin.ground.x).add(origin.ground.y));
        details.add(row);
    }

    private static String movement(UnitType type) {
        if (type.flying) return "flying";
        if (type.naval) return "naval";
        return switch (type.flowfieldPathType) {
            case Pathfinder.costLegs -> "legs";
            case Pathfinder.costHover -> "hover";
            case Pathfinder.costNeoplasm -> "neoplasm";
            case Pathfinder.costGround -> "ground";
            default -> "other";
        };
    }

    // v160.9 的空军入口按世界坐标逐轴裁剪，右边和上边可能恰好等于地图宽、高。
    private static Vec2 airEdge(Tile tile) {
        int w = world.width(), h = world.height();
        float angle = Angles.angle(w / 2f, h / 2f, tile.x, tile.y);
        float distance = Math.max(w, h) * Mathf.sqrt2 * tilesize;
        return new Vec2(Mathf.clamp(w * tilesize / 2f + Angles.trnsx(angle, distance), 0f, w * tilesize),
            Mathf.clamp(h * tilesize / 2f + Angles.trnsy(angle, distance), 0f, h * tilesize));
    }

    private void addCores() {
        // Team.cores() 在数据缺失时会建表。这里只读取已同步的核心，不推断迷雾内的点位。
        var wave = state.teams.getOrNull(state.rules.waveTeam);
        if (wave == null || wave.cores.isEmpty() || !wave.active() || state.rules.fog) {
            incomplete = "core_data_unavailable";
            return;
        }
        if (wave.cores.size > MAX_CORES) {
            incomplete = "budget_exceeded";
            return;
        }
        var home = state.rules.defaultTeam == null ? null : state.teams.getOrNull(state.rules.defaultTeam);
        CoreBuild target = home == null ? null : home.cores.firstOpt();
        for (int i = 0; i < wave.cores.size; i++) {
            var core = wave.cores.get(i);
            if (core == null || !core.isValid()) {
                incomplete = "core_data_unavailable";
                continue;
            }
            var ground = target == null || !target.isValid() ? null : groundOrigin(core, target);
            if (ground != null && (!Float.isFinite(ground.x) || !Float.isFinite(ground.y))) ground = null;
            origins.add(new Origin(core.tile, true, ground, new Vec2(core.x, core.y)));
        }
    }

    private static Vec2 groundOrigin(CoreBuild core, CoreBuild target) {
        if (core.commandPos != null) return core.commandPos.cpy();
        // 每个核心只搜索一次。使用局部向量，避免 WaveSpawner 的共享 Tmp 和 any 字段。
        var delta = new Vec2().set(target).sub(core).limit(16f + core.block.size * tilesize / 2f * Mathf.sqrt2);
        boolean[] solid = new boolean[1];
        for (int step = 0; step < 30; step++) {
            solid[0] = false;
            Geometry.circle(World.toTile(core.x + delta.x), World.toTile(core.y + delta.y),
                world.width(), world.height(), 3, (x, y) -> {
                    if (world.solid(x, y)) solid[0] = true;
                });
            if (!solid[0]) return delta.add(core.x, core.y);
            delta.setLength(delta.len() + 8.8f);
        }
        return null;
    }
}
