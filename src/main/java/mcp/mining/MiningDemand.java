package mcp.mining;

import arc.util.serialization.JsonValue;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 先完整解析，再由 AutoMiner 一次替换当前配置。 */
record MiningDemand(Item requested, Map<Item, Integer> targets) {
    static final MiningDemand defaults = new MiningDemand(null, Map.of());

    static MiningDemand parse(JsonValue args, Unit unit) {
        if (args.has("item") && args.has("targets")) {
            throw new IllegalArgumentException("item and targets are mutually exclusive");
        }
        if (args.has("item")) {
            if (!args.get("item").isString()) throw new IllegalArgumentException("expected item name");
            return new MiningDemand(ore(args.getString("item"), unit), Map.of());
        }
        if (!args.has("targets")) return defaults;
        JsonValue values = args.get("targets");
        if (!values.isObject() || values.size == 0 || values.size > content.items().size) {
            throw new IllegalArgumentException("expected a non-empty targets object");
        }
        Map<Item, Integer> targets = new LinkedHashMap<>();
        for (JsonValue value : values) {
            if (!value.isLong() || value.asLong() < 1 || value.asLong() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("expected positive 32-bit integer targets");
            }
            if (targets.put(ore(value.name, unit), value.asInt()) != null) {
                throw new IllegalArgumentException("duplicate target item");
            }
        }
        return new MiningDemand(null, targets);
    }

    private static Item ore(String name, Unit unit) {
        Item item = content.items().find(i -> i.name.equalsIgnoreCase(name));
        if (item == null || (unit != null && (!unit.canMine(item)
            || !(unit.type.mineFloor && indexer.hasOre(item) || unit.type.mineWalls && indexer.hasWallOre(item))))) {
            throw new IllegalArgumentException("unknown or unsupported ore");
        }
        return item;
    }

    Iterable<Item> candidates(Unit u) {
        if (requested != null) return List.of(requested);
        return targets.isEmpty() ? u.type.mineItems : targets.keySet();
    }

    int needed(CoreBuild core, Item item) {
        if (targets.isEmpty()) return Integer.MAX_VALUE;
        return Math.max(0, targets.get(item) - core.items.get(item));
    }

    String describe(CoreBuild core) {
        StringJoiner goals = new StringJoiner(",", "{", "}");
        StringJoiner gaps = new StringJoiner(",", "{", "}");
        targets.forEach((item, goal) -> {
            goals.add(quote(item.name) + ":" + goal);
            if (core != null) gaps.add(quote(item.name) + ":" + needed(core, item));
        });
        return ",\"requested\":" + quote(requested == null ? null : requested.name)
            + ",\"targets\":" + goals + ",\"deficits\":" + (core == null ? "null" : gaps);
    }
}
