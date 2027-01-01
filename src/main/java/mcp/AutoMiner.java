package mcp;

import arc.math.geom.Position;
import arc.util.Time;
import arc.util.serialization.JsonValue;
import mindustry.gen.Call;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 玩家单位通过原版 mineTile 快照采矿，卸货只发送玩家请求，库存以服务器同步结果为准。 */
final class AutoMiner {
    private boolean enabled;
    private Item requested, selected;
    private Tile ore;
    private Unit owner;
    private long nextSearch, nextDeposit;
    private String phase = "off";

    String configure(JsonValue args) {
        if (args == null || !args.has("enabled") || !args.get("enabled").isBoolean()) {
            return "{\"ok\":false,\"error\":\"enabled must be a boolean\"}";
        }
        boolean on = args.getBoolean("enabled");
        Item item = null;
        if (on) {
            if (!state.isGame() || player.dead() || !capable(player.unit())) {
                return "{\"ok\":false,\"error\":\"requires an active flying miner\"}";
            }
            if (args.has("item")) {
                String name = args.getString("item");
                item = content.items().find(i -> i.name.equalsIgnoreCase(name));
                if (item == null || !player.unit().canMine(item) || !(indexer.hasOre(item) || indexer.hasWallOre(item))) {
                    return "{\"ok\":false,\"error\":\"unknown or unsupported ore\"}";
                }
            }
        }
        reset();
        enabled = on;
        requested = item;
        if (on) phase = "searching";
        return "{\"ok\":true,\"auto_mine\":" + status() + "}";
    }

    String status() {
        return "{\"enabled\":" + enabled + ",\"phase\":" + quote(phase)
            + ",\"requested\":" + quote(requested == null ? null : requested.name)
            + ",\"item\":" + quote(selected == null ? null : selected.name)
            + ",\"ore_tile\":" + (ore == null ? "null" : "[" + ore.x + "," + ore.y + "]") + "}";
    }

    void reset() {
        pause("off");
        enabled = false;
        requested = selected = null;
        owner = null;
        ore = null;
        nextSearch = 0;
        phase = "off";
    }

    void pause(String reason) {
        if (!enabled) return;
        if (owner != null && owner.mineTile == ore) owner.mineTile = null;
        phase = reason;
    }

    private boolean capable(Unit u) {
        return u.type.flying && u.canMine() && u.type.itemCapacity > 0;
    }

    private boolean room(CoreBuild core, Item item, Unit u) {
        // 允许焚毁溢出物品时，getMaximumAccepted 可能远高于实际仓储上限。
        return core.items.get(item) < core.storageCapacity && core.acceptStack(item, 1, u) > 0;
    }

    private void choose(Unit u, CoreBuild core) {
        int lowest = Integer.MAX_VALUE;
        for (Item item : content.items()) {
            if (requested == null ? !u.type.mineItems.contains(item) : item != requested) continue;
            if (!u.canMine(item) || !room(core, item, u) || core.items.get(item) >= lowest) continue;
            Tile candidate = u.type.mineFloor ? indexer.findClosestOre(core.x, core.y, item) : null;
            if (candidate == null && u.type.mineWalls) candidate = indexer.findClosestWallOre(core.x, core.y, item);
            if (candidate == null || u.getMineResult(candidate) != item) continue;
            selected = item;
            ore = candidate;
            lowest = core.items.get(item);
        }
    }

    /** 返回自动飞行目标。手动指令及战斗期间由驱动器暂停调用。 */
    Position update(Unit u) {
        if (!enabled) return null;
        if (owner != u) {
            pause("searching");
            owner = u;
            ore = null;
            selected = null;
            nextSearch = 0;
        }
        CoreBuild core = u.closestCore();
        if (core == null || !capable(u) || state.isEditor() || !state.isPlaying()) {
            pause("waiting_for_core_or_miner");
            return null;
        }
        long now = Time.millis();
        if (ore != null && (u.getMineResult(ore) != selected || !room(core, selected, u))) {
            pause("searching");
            ore = null;
            selected = null;
        }
        if (u.stack.amount > 0 && (ore == null || !u.acceptsItem(selected) || u.stack.amount >= u.type.itemCapacity)) {
            pause("returning");
            ore = null;
            selected = null;
            if (!room(core, u.stack.item, u) || core.storageCapacity - core.items.get(u.stack.item) < u.stack.amount) {
                phase = "waiting_for_storage";
                return null;
            }
            if (!u.within(core, itemTransferRange * 0.8f)) return core;
            phase = "depositing";
            if (now >= nextDeposit) {
                nextDeposit = now + Math.max(1000L, (long)(state.rules.itemDepositCooldown * 1000f) + 200L);
                Call.transferInventory(player, core);
            }
            return null;
        }
        if (ore == null && now >= nextSearch) {
            nextSearch = now + 1500;
            choose(u, core);
        }
        if (ore == null) {
            phase = "waiting_for_ore_or_demand";
            return null;
        }
        if (!u.validMine(ore)) {
            pause("approaching_ore");
            return ore;
        }
        u.mineTile = ore;
        phase = "mining";
        return null;
    }
}
