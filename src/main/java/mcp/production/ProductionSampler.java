package mcp.production;

import mcp.core.JsonText;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.type.Liquid;
import mindustry.world.Tile;
import mindustry.world.blocks.production.BurstDrill;
import mindustry.world.blocks.production.Drill.DrillBuild;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;
import mindustry.world.consumers.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static mindustry.Vars.*;

/** 单个游戏主线程采样窗口。只保留累计量，不存逐帧记录。 */
public final class ProductionSampler {
    private static final int INTERVAL = 15;
    private static final int MIN_SPAN = 120;
    private static Window current;

    private ProductionSampler() {}

    public static void reset() {
        current = null;
    }

    public static void tick() {
        checkWorld();
        if (current != null && current.running()) current.advance();
    }

    private static void checkWorld() {
        if (current != null && (state == null || !state.isGame() || player == null
            || player.team() != current.team || world == null || state.map != current.map
            || world.tile(current.center.x, current.center.y) != current.center
            || !Double.isFinite(state.tick) || state.tick < current.lastTick)) reset();
    }

    public static String sample(JsonValue args) {
        checkWorld();
        JsonValue action = args == null ? null : args.get("action");
        String op = action == null ? "status" : action.isString() ? action.asString() : "";
        switch (op) {
            case "start" -> {
                if (current != null && current.running()) return error("already_running");
                if (state == null || !state.isGame() || world == null || player == null
                    || !Double.isFinite(state.tick)) return error("no_game");
                int x = integer(args, "x", -1), y = integer(args, "y", -1);
                int radius = integer(args, "radius", 12);
                int duration = integer(args, "window_ticks", 1800);
                int limit = integer(args, "limit", 16);
                if (x < 0 || x >= world.width() || y < 0 || y >= world.height()
                    || world.tile(x, y) == null) return error("invalid_center");
                if (radius < 0 || radius > 48) return error("invalid_radius");
                if (duration < 60 || duration > 10800) return error("invalid_window_ticks");
                if (limit < 1 || limit > 32) return error("invalid_limit");
                Window next = new Window(world.tile(x, y), radius, duration, limit);
                if (next.targets.isEmpty()) return error("no_targets");
                current = next;
                tick();
            }
            case "stop" -> {
                if (current != null && current.running()) current.phase = "stopped";
            }
            case "status" -> {}
            default -> { return error("invalid_action"); }
        }
        return current == null ? "{\"ok\":true,\"status\":\"idle\"}"
            : current.report().toString(Jval.Jformat.plain);
    }

    private static int integer(JsonValue args, String key, int fallback) {
        JsonValue value = args.get(key);
        if (value == null) return fallback;
        return value.isNumber() && value.asDouble() == value.asInt() ? value.asInt() : -1;
    }

    private static String error(String reason) {
        return "{\"ok\":false,\"error\":" + JsonText.quote(reason) + "}";
    }

    private static final class Window {
        final Team team = player.team();
        final mindustry.maps.Map map = state.map;
        final Tile center;
        final int radius, duration;
        final List<Target> targets = new ArrayList<>();
        String phase = "running";
        int found, samples, nextSlot, missed;
        double lastTick = state.tick, elapsed, first, last;

        Window(Tile center, int radius, int duration, int limit) {
            this.center = center;
            this.radius = radius;
            this.duration = duration;
            // 仅在开始时扫描圆内锚格，避免遍历全图和重复记录多格建筑。
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (dx * dx + dy * dy > radius * radius) continue;
                    Tile tile = world.tile(center.x + dx, center.y + dy);
                    Building b = tile == null ? null : tile.build;
                    if (b == null || b.tile != tile || b.team != team
                        || !(b instanceof DrillBuild || b instanceof GenericCrafterBuild)) continue;
                    found++;
                    if (found <= limit) targets.add(new Target(b));
                }
            }
        }

        boolean running() {
            return phase.equals("running");
        }

        void advance() {
            double delta = state.tick - lastTick;
            lastTick = state.tick;
            if (state.isPaused()) return;
            elapsed = Math.min(duration, elapsed + delta);
            if (elapsed >= duration) {
                missed += (duration + INTERVAL - 1) / INTERVAL - nextSlot;
                phase = "completed";
                return;
            }
            // 每个时间段只采一次。跳过的时间段没有历史快照，不用当前值填充。
            int slot = (int)(elapsed / INTERVAL);
            if (slot < nextSlot) return;
            boolean gap = slot > nextSlot;
            missed += slot - nextSlot;
            nextSlot = slot + 1;
            boolean observed = false;
            for (Target target : targets) {
                if (target.lost) continue;
                Building b = world.build(target.x, target.y);
                if (b != target.build || b.team != team || b.id != target.id || b.dead) {
                    target.lost = true;
                    continue;
                }
                target.observe(elapsed, gap);
                observed = true;
            }
            if (!observed) {
                phase = "targets_lost";
                return;
            }
            if (++samples == 1) first = elapsed;
            last = elapsed;
        }

        Jval report() {
            Jval buildings = Jval.newArray();
            for (Target target : targets) buildings.add(target.report());
            return Jval.newObject().put("ok", true).put("status", phase)
                .put("x", center.x).put("y", center.y).put("radius", radius)
                .put("found", found).put("truncated", found > targets.size())
                .put("window_ticks", duration).put("interval_ticks", INTERVAL)
                .put("elapsed_ticks", round(elapsed)).put("covered_ticks", round(last - first))
                .put("covered_seconds", round((last - first) / 60))
                .put("samples", samples).put("missed_slots", missed)
                .put("insufficient_samples", insufficient(samples, last - first))
                .put("evidence", "client_snapshots").put("measured_output_per_sec", Jval.NULL)
                .put("buildings", buildings);
        }
    }

    private static final class Target {
        final Building build;
        final int x, y, id;
        final String block;
        final Map<String, Stock> inputs = new LinkedHashMap<>(), outputs = new LinkedHashMap<>();
        boolean lost, partialInputs, sawFedFull;
        int samples, active, full, missing, lowPower, blocked, disabled, noOre;
        double first, last;

        Target(Building build) {
            this.build = build;
            x = build.tileX();
            y = build.tileY();
            id = build.id;
            block = build.block.name;
        }

        void observe(double now, boolean gap) {
            if (++samples == 1) first = now;
            last = now;
            boolean barren = build instanceof DrillBuild d && (d.dominantItem == null || d.dominantItems == 0);
            boolean working = build.enabled && !barren && build.efficiency > 0;
            boolean underpowered = build.block.consPower != null && build.power != null && build.power.status < 0.999f;
            boolean jam = observeOutputs();
            if (barren) noOre++;
            if (!build.enabled) disabled++;
            if (working) active++;
            if (working && build.efficiency >= 0.999f) full++;
            if (underpowered) lowPower++;
            if (jam) blocked++;

            boolean shortage = false;
            for (Consume c : build.block.nonOptionalConsumers) {
                if (c instanceof ConsumeItems items) {
                    float scale = items.multiplier.get(build);
                    for (var stack : items.items) {
                        int count = build.items.get(stack.item);
                        shortage |= input(stack.item.name, count, count < Math.round(stack.amount * scale));
                    }
                } else if (c instanceof ConsumeLiquid liquid) {
                    shortage |= liquidInput(liquid.liquid);
                } else if (c instanceof ConsumeLiquids liquids) {
                    for (var stack : liquids.liquids) shortage |= liquidInput(stack.liquid);
                } else if (!(c instanceof ConsumePower)) {
                    partialInputs = true;
                }
            }
            if (shortage) missing++;
            // 缺料前必须实际看见原料够用的满效率样本。跨采样空洞不能推断缓存耗尽。
            if (gap) sawFedFull = false;
            if (working && build.efficiency >= 0.999f && !shortage && !jam && !underpowered) sawFedFull = true;
            boolean idle = build.enabled && !working && !jam && !underpowered && !barren;
            for (Stock stock : inputs.values()) {
                stock.observeTail(now, gap, idle);
            }
        }

        private boolean liquidInput(Liquid liquid) {
            float amount = build.liquids.get(liquid);
            return input(liquid.name, amount, amount <= 0);
        }

        private boolean input(String name, float amount, boolean shortfall) {
            Stock stock = inputs.computeIfAbsent(name, key -> new Stock());
            stock.observe(amount);
            stock.shortfall = shortfall;
            if (shortfall) stock.missing++;
            return shortfall;
        }

        private boolean observeOutputs() {
            if (build instanceof DrillBuild d) {
                if (d.dominantItem != null) {
                    outputs.computeIfAbsent(d.dominantItem.name, key -> new Stock()).observe(d.items.get(d.dominantItem));
                }
                int batch = d.block instanceof BurstDrill ? d.dominantItems : 1;
                return d.items.total() + batch > d.block.itemCapacity;
            }
            GenericCrafter c = (GenericCrafter)build.block;
            GenericCrafterBuild crafter = (GenericCrafterBuild)build;
            // 对齐原版 GenericCrafterBuild.shouldConsume 的批量与溢流规则，避免把禁用或缺热算作堵塞。
            boolean jam = false;
            if (c.outputItems != null) {
                for (var stack : c.outputItems) {
                    int count = build.items.get(stack.item);
                    outputs.computeIfAbsent(stack.item.name, key -> new Stock()).observe(count);
                    jam |= count + crafter.scaleOutput(stack.amount) > c.itemCapacity;
                }
            }
            if (c.outputLiquids != null) {
                int filled = 0;
                for (var stack : c.outputLiquids) {
                    float amount = build.liquids.get(stack.liquid);
                    outputs.computeIfAbsent(stack.liquid.name, key -> new Stock()).observe(amount);
                    if (amount >= c.liquidCapacity - 0.001f) filled++;
                }
                jam |= !c.ignoreLiquidFullness && filled > 0 && (!c.dumpExtraLiquid || filled == c.outputLiquids.length);
            }
            return jam;
        }

        Jval report() {
            Jval in = Jval.newObject(), out = Jval.newObject();
            inputs.forEach((name, stock) -> in.put(name, stock.inputReport(samples, sawFedFull)));
            outputs.forEach((name, stock) -> out.put(name, stock.report()));
            return Jval.newObject().put("block", block).put("x", x).put("y", y)
                .put("target_lost", lost).put("samples", samples).put("covered_ticks", round(last - first))
                .put("insufficient_samples", insufficient(samples, last - first)).put("partial_inputs", partialInputs)
                .put("active_pct", pct(active, samples)).put("full_efficiency_pct", pct(full, samples))
                .put("missing_input_pct", pct(missing, samples)).put("low_power_pct", pct(lowPower, samples))
                .put("output_blocked_pct", pct(blocked, samples)).put("disabled_pct", pct(disabled, samples))
                .put("no_ore_pct", pct(noOre, samples)).put("inputs", in).put("outputs", out);
        }
    }

    private static final class Stock {
        int count, missing, tail;
        float first, last;
        double tailStart, tailSpan;
        boolean shortfall;

        void observe(float amount) {
            if (++count == 1) first = amount;
            last = amount;
        }

        void observeTail(double now, boolean gap, boolean idle) {
            if (!idle || !shortfall) {
                tail = 0;
                tailSpan = 0;
                return;
            }
            if (gap) tail = 0;
            if (tail == 0) tailStart = now;
            tail++;
            tailSpan = now - tailStart;
        }

        Jval report() {
            return Jval.newObject().put("first", round(first)).put("last", round(last)).put("delta", round(last - first));
        }

        Jval inputReport(int samples, boolean sawFull) {
            boolean sustained = !insufficient(tail, tailSpan);
            return report().put("missing_pct", pct(missing, samples)).put("idle_missing_tail_ticks", round(tailSpan))
                .put("sustained_shortage", sustained).put("full_then_starved", sawFull && sustained);
        }
    }

    private static boolean insufficient(int count, double span) {
        return count < MIN_SPAN / INTERVAL + 1 || span < MIN_SPAN;
    }

    private static Jval pct(int count, int samples) {
        return samples == 0 ? Jval.NULL : Jval.valueOf(round(100.0 * count / samples));
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
