package mcp.power;

import arc.util.serialization.Jval;
import mindustry.gen.Building;

/** 按 v160.9 PowerGraph.add 的角色累加，同一座发电机也可能需要输入电力。 */
final class PowerReading {
    double produced, needed, stored, capacity;
    int generators, batteries, consumers;

    static boolean consumer(Building b) {
        return b.block.consumesPower && b.block.consPower != null && !b.block.consPower.buffered;
    }

    static String delivery(Building b) {
        return !consumer(b) ? "not_measured" : b.power.status <= 0 ? "unpowered"
            : b.power.status < 0.999f ? "low_supply" : "full";
    }

    // 图的两个 getter 已乘 Building.delta()。直接取每 tick 的输入，零帧长也保留超速和减速。
    double add(Building b) {
        var block = b.block;
        if (block.outputsPower && block.consumesPower && block.consPower != null && block.consPower.buffered) {
            batteries++;
            if (b.enabled) {
                capacity += block.consPower.capacity;
                stored += (double)b.power.status * block.consPower.capacity;
            }
            return 0;
        }
        double scale = 60d * b.timeScale();
        if (block.outputsPower) {
            generators++;
            produced += b.getPowerProduction() * scale;
        }
        if (consumer(b)) consumers++;
        if (!block.consumesPower || block.consPower == null || !b.shouldConsumePower) return 0;
        double request = block.consPower.requestedPower(b) * scale;
        needed += request;
        return request;
    }

    String supply() {
        return produced <= 0 ? (stored > 0 ? "battery_only" : "no_generation")
            : produced < needed ? "deficit" : "generation_available";
    }

    Jval appendTo(Jval out) {
        return out.put("produced_per_sec", produced).put("needed_per_sec", needed)
            .put("deficit_per_sec", Math.max(0, needed - produced))
            .put("stored", stored).put("capacity", capacity).put("supply", supply());
    }
}
