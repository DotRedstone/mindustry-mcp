package mcp.defense;

import arc.util.serialization.Jval;
import mindustry.entities.bullet.BulletType;
import mindustry.gen.Groups;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.defense.turrets.Turret.TurretBuild;
import mindustry.world.consumers.ConsumeLiquid;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import mcp.core.Plans;
import static mindustry.Vars.*;

/** 单次查询的炮塔补给及格心射程快照。就绪仅指有条件作战，不预测瞄准、装填、命中或持续供给。 */
final class TurretCoverage {
    private final int left, bottom, size;
    private final int[][] counts;
    private final Jval report = Jval.newArray();

    TurretCoverage(int x, int y, int radius) {
        left = x - radius;
        bottom = y - radius;
        size = 2 * radius + 1;
        counts = new int[5][size * size];
        scan((b, max) -> {
            float dx = Math.max(0, Math.abs(b.x / tilesize - x) - radius);
            float dy = Math.max(0, Math.abs(b.y / tilesize - y) - radius);
            return dx * dx + dy * dy <= max * max;
        }, fire -> {
            Turret t = (Turret) fire.build.block;
            float cx = fire.build.x / tilesize - left, cy = fire.build.y / tilesize - bottom;
            mark(cx, cy, t.minRange / tilesize, fire.max, t.targetGround, t.targetAir, 2);
            if (fire.ground || fire.air) mark(cx, cy, fire.min, fire.range, fire.ground, fire.air, 0);
            if (fire.groundWithoutPower) mark(cx, cy, fire.min, fire.range, true, false, 4);
            report.add(fire.report);
        });
        for (int[] layer : counts) {
            for (int row = 0; row < layer.length; row += size) {
                for (int i = row + 1; i < row + size; i++) layer[i] += layer[i - 1];
            }
        }
    }

    // 防空截线在连续坐标上求交，直接复用弹种和就绪判定，避免为分散的目标分配整图栅格。
    record Fire(TurretBuild build, float min, float range, float max, boolean ground, boolean air,
                boolean groundWithoutPower, Jval report) {}

    static void scan(BiPredicate<TurretBuild, Float> relevant, Consumer<Fire> visit) {
        // 原版远程炮可能位于选区之外，不按固定外扩圈裁切。
        Map<Turret, Float> ranges = new HashMap<>();
        for (var build : Groups.build) {
            if (!(build instanceof TurretBuild b) || b.team != player.team() || b.dead || b.health <= 0
                || world.build(b.tileX(), b.tileY()) != b) continue;
            Turret t = (Turret) b.block;
            float max = ranges.computeIfAbsent(t, TurretCoverage::maxRange);
            if (relevant.test(b, max)) visit.accept(inspect(b, t, max));
        }
    }

    int ready(Tile tile, boolean air) {
        return at(tile, air ? 1 : 0);
    }

    int potential(Tile tile, boolean air) {
        return at(tile, air ? 3 : 2);
    }

    boolean groundWithoutPower(Tile tile) {
        return at(tile, 4) > 0;
    }

    String report() {
        return Plans.toJson(report);
    }

    Jval reportJval() {
        return report;
    }

    private int at(Tile tile, int layer) {
        if (tile == null) return 0;
        int x = tile.x - left, y = tile.y - bottom;
        return x < 0 || x >= size || y < 0 || y >= size ? 0 : counts[layer][y * size + x];
    }

    // v160.9 原版同一炮型的弹种有最大射程差异，但最小射程与可攻击的空地类别一致。
    private static float maxRange(Turret t) {
        Iterable<BulletType> types;
        if (t instanceof ItemTurret it) types = it.ammoTypes.values();
        else if (t instanceof LiquidTurret lt) types = lt.ammoTypes.values();
        else if (t instanceof ContinuousLiquidTurret ct) types = ct.ammoTypes.values();
        else if (t instanceof PowerTurret pt) types = List.of(pt.shootType);
        else if (t instanceof ContinuousTurret ct) types = List.of(ct.shootType);
        else return t.range / tilesize;
        float max = 0;
        for (BulletType bullet : types) max = Math.max(max, t.range + bullet.rangeChange);
        return max / tilesize;
    }

    private record Load(BulletType bullet, String ammo, float amount, float cost, String problem) {}

    private static Load load(TurretBuild b, Turret t) {
        if (t instanceof ItemTurret) {
            // TurretBuild.hasAmmo() 会交换弹仓。按相同次序挑选下一发，保留原队列。
            var entry = b.ammo.isEmpty() ? null : b.ammo.peek();
            if (entry != null && entry.amount < t.ammoPerShot) {
                for (int i = 0; i < b.ammo.size; i++) {
                    if (b.ammo.get(i).amount >= t.ammoPerShot) {
                        entry = b.ammo.get(i);
                        break;
                    }
                }
            }
            if (entry == null) return new Load(null, null, 0, t.ammoPerShot, "no_ammo");
            return new Load(entry.type(), entry instanceof ItemTurret.ItemEntry e ? e.item.name : null,
                entry.amount, t.ammoPerShot, entry.amount >= t.ammoPerShot || b.cheating() ? null : "insufficient_ammo");
        }
        BulletType bullet = b.peekAmmo();
        if (t instanceof LiquidTurret || t instanceof ContinuousLiquidTurret) {
            float amount = b.liquids.currentAmount();
            float cost = t instanceof LiquidTurret && bullet != null ? 1f / bullet.ammoMultiplier : 0;
            String issue = bullet == null || amount <= 0 ? "no_ammo" : amount < cost ? "insufficient_ammo" : null;
            // 该重载只读，额外检查连续液体炮的激活状态和正在发射的弹种。
            if (issue == null && b instanceof ContinuousLiquidTurret.ContinuousLiquidTurretBuild cb && !cb.hasAmmo()) {
                issue = "liquid_not_active";
            }
            return new Load(bullet, amount > 0 ? b.liquids.current().name : null, amount, cost, issue);
        }
        return new Load(bullet, null, 0, 0, bullet == null ? "no_ammo" : null);
    }

    private static Fire inspect(TurretBuild b, Turret t, float max) {
        Load load = load(b, t);
        float min = t.minRange / tilesize, range = t.range / tilesize;
        if (load.bullet != null) {
            range += load.bullet.rangeChange / tilesize;
            min = Math.max(0, min + load.bullet.minRangeChange / tilesize);
        }
        String missing = null;
        for (var c : t.nonOptionalConsumers) {
            if (c instanceof ConsumeLiquid l && b.liquids.get(l.liquid) <= 0) missing = l.liquid.name;
        }
        boolean powered = t.consPower == null || b.power != null && b.power.status > 0;
        String reason = !b.enabled ? "disabled" : !powered ? "no_power" : missing != null ? "no_liquid"
            : t.heatRequirement > 0 && b.heatReq <= 0 ? "no_heat" : load.problem;
        boolean ground = reason == null && t.targetGround && load.bullet.collidesGround;
        boolean air = reason == null && t.targetAir && load.bullet.collidesAir;
        // 断电演练只认有实弹或液体弹药的炮，豁免弹耗也须有足够一发的存量。
        boolean backup = ground && t.consPower == null && load.ammo != null && load.amount >= load.cost;
        Jval entry = Jval.newObject()
            .put("x", b.tileX()).put("y", b.tileY()).put("block", t.name)
            .put("target_ground", t.targetGround).put("target_air", t.targetAir)
            .put("ready_ground", ground).put("ready_air", air)
            .put("ready", reason == null);
        Plans.putNullable(entry, "reason", reason);
        Plans.putNullable(entry, "ammo", load.ammo);
        entry.put("ammo_amount", load.amount).put("ammo_per_shot", load.cost);
        Plans.putNullable(entry, "missing_liquid", missing);
        if (b.power == null) entry.put("power_pct", Jval.NULL);
        else entry.put("power_pct", Math.round(100 * b.power.status));
        entry.put("min_range", min).put("range", range).put("potential_range", max);
        return new Fire(b, min, range, max, ground, air, backup, entry);
    }

    // 各行记录射程圆的左右端点，再减去盲区内部，恰好位于最小射程上仍可命中。
    private void mark(float x, float y, float min, float max, boolean ground, boolean air, int base) {
        for (int row = Math.max(0, (int)Math.ceil(y - max)); row < size && row <= y + max; row++) {
            float dy2 = (row - y) * (row - y);
            double width = Math.sqrt(max * max - dy2);
            int start = (int)Math.ceil(x - width), end = (int)Math.floor(x + width);
            if (ground) span(counts[base], row, start, end, 1);
            if (air) span(counts[base + 1], row, start, end, 1);
            if (dy2 < min * min) {
                width = Math.sqrt(min * min - dy2);
                start = (int)Math.floor(x - width) + 1;
                end = (int)Math.ceil(x + width) - 1;
                if (ground) span(counts[base], row, start, end, -1);
                if (air) span(counts[base + 1], row, start, end, -1);
            }
        }
    }

    private void span(int[] layer, int row, int start, int end, int delta) {
        start = Math.max(start, 0);
        end = Math.min(end, size - 1);
        if (start > end) return;
        layer[row * size + start] += delta;
        if (end + 1 < size) layer[row * size + end + 1] -= delta;
    }
}
