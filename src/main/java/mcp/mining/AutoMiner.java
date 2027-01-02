package mcp.mining;

import arc.math.geom.Position;
import arc.util.Time;
import arc.util.serialization.JsonValue;
import mindustry.game.Team;
import mindustry.gen.Call;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static mcp.core.JsonText.quote;
import static mindustry.Vars.*;

/** 玩家单位通过原版 mineTile 快照采矿，卸货只发送玩家请求，库存以服务器同步结果为准。 */
public final class AutoMiner {
    private final LongSupplier clock;
    private final Consumer<CoreBuild> deposit;
    private boolean enabled, attached;
    private MiningDemand demand = MiningDemand.defaults;
    private Item selected;
    private Tile ore, stalled;
    private Unit owner;
    private int ownerId;
    private long nextSearch, nextDeposit, retryAt, progressDeadline;
    private float bestDistance;
    private String phase = "off", reason = "off";

    public AutoMiner() {
        this(Time::millis, core -> Call.transferInventory(player, core));
    }

    AutoMiner(LongSupplier clock, Consumer<CoreBuild> deposit) {
        this.clock = clock;
        this.deposit = deposit;
    }

    public boolean enabled() {
        return enabled;
    }

    public String configure(JsonValue args) {
        if (args == null || !args.has("enabled") || !args.get("enabled").isBoolean()) {
            return "{\"ok\":false,\"error\":\"enabled must be a boolean\"}";
        }
        boolean on = args.getBoolean("enabled");
        if (on && (!state.isGame() || player == null || player.dead() || !capable(player.unit()))) {
            return "{\"ok\":false,\"error\":\"requires an active flying miner\"}";
        }
        MiningDemand parsed;
        try {
            parsed = MiningDemand.parse(args, on ? player.unit() : null);
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"error\":" + quote(e.getMessage()) + "}";
        }
        reset();
        if (on) {
            enabled = true;
            demand = parsed;
            phase = reason = "searching";
        }
        return "{\"ok\":true,\"auto_mine\":" + status() + "}";
    }

    public String status() {
        CoreBuild core = enabled && state.isGame() && player != null && !player.dead() ? ownCore(player.unit()) : null;
        return "{\"enabled\":" + enabled + ",\"phase\":" + quote(phase) + ",\"reason\":" + quote(reason)
            + demand.describe(core)
            + ",\"item\":" + quote(selected == null ? null : selected.name)
            + ",\"deposit_cooldown_ms\":" + Math.max(0L, nextDeposit - clock.getAsLong())
            + ",\"ore_tile\":" + (ore == null ? "null" : "[" + ore.x + "," + ore.y + "]") + "}";
    }

    public void reset() {
        respawn();
        enabled = false;
        demand = MiningDemand.defaults;
        phase = reason = "off";
    }

    // 请求限速按玩家计算，重生、切换矿种和重新启用都不能绕过冷却。
    public void respawn() {
        forget();
        owner = null;
        stalled = null;
        if (enabled) phase = reason = "respawning";
    }

    public void pause(String why) {
        if (!enabled) return;
        release();
        if (ore == null) nextSearch = 0;
        phase = reason = why;
    }

    private void release() {
        if (attached && owner.id == ownerId && owner.mineTile == ore) owner.mineTile = null;
        attached = false;
        progressDeadline = 0;
    }

    private void forget() {
        release();
        ore = null;
        selected = null;
        nextSearch = 0;
    }

    private static boolean capable(Unit u) {
        return u.type.flying && u.canMine() && u.type.itemCapacity > 0;
    }

    private static CoreBuild ownCore(Unit u) {
        if (u.team == Team.derelict || u.team != player.team()) return null;
        // 换图时阵营列表可能仍含同坐标的旧核心，单看 isValid 无法识别旧地图对象。
        CoreBuild closest = null;
        float distance = Float.POSITIVE_INFINITY;
        for (CoreBuild core : u.team.cores()) {
            if (core.team != u.team || core.items == null || !core.isValid()
                || world.build(core.tileX(), core.tileY()) != core) continue;
            float d = u.dst2(core);
            if (d < distance) {
                closest = core;
                distance = d;
            }
        }
        return closest;
    }

    private static boolean burns(CoreBuild core, Item item) {
        return !item.buildable && ((CoreBlock)core.block).incinerateNonBuildable;
    }

    private static boolean room(CoreBuild core, Item item, int amount, Unit u) {
        // acceptStack 也可能接受会被焚毁的溢出物品和非建材。
        return !burns(core, item) && core.storageCapacity - core.items.get(item) >= amount
            && core.acceptStack(item, amount, u) >= amount;
    }

    private boolean usable(Unit u, Tile tile, Item item) {
        return tile != null && tile != stalled && world.isInMapArea(tile.x, tile.y)
            && world.tile(tile.x, tile.y) == tile && tile.build == null && u.getMineResult(tile) == item;
    }

    private Tile find(Unit u, CoreBuild core, Item item) {
        Tile floor = u.type.mineFloor ? indexer.findClosestOre(core.x, core.y, item) : null;
        if (usable(u, floor, item)) return floor;
        Tile wall = u.type.mineWalls ? indexer.findClosestWallOre(core.x, core.y, item) : null;
        if (usable(u, wall, item)) return wall;
        // 索引只返回分区内的首格。首格失效时有限查找同一矿脉，避免每帧遍历地图。
        Tile anchor = floor != null ? floor : wall;
        if (anchor != null) {
            for (int x = anchor.x - 4; x <= anchor.x + 4; x++) {
                for (int y = anchor.y - 4; y <= anchor.y + 4; y++) {
                    Tile tile = world.tile(x, y);
                    if (usable(u, tile, item)) return tile;
                }
            }
        }
        return null;
    }

    private void choose(Unit u, CoreBuild core, long now) {
        boolean needed = false, available = false;
        Tile target = ore;
        Item choice = selected;
        // 有效目标在空载时保留半仓优势，避免库存小幅波动导致折返。
        long best = selected == null ? Long.MIN_VALUE : (long)demand.needed(core, selected) + Math.max(1, u.itemCapacity() / 2);
        for (Item item : demand.candidates(u)) {
            int gap = demand.needed(core, item);
            if (gap == 0) continue;
            needed = true;
            if (!room(core, item, 1, u)) continue;
            available = true;
            long score = demand.targets().isEmpty() ? -core.items.get(item) : gap;
            if (item == selected || score <= best || !u.canMine(item)) continue;
            Tile candidate = find(u, core, item);
            if (candidate == null) continue;
            choice = item;
            target = candidate;
            best = score;
        }
        if (choice != selected) {
            release();
            selected = choice;
            ore = target;
        }
        nextSearch = now + 1500;
        if (ore == null) {
            phase = !needed ? "targets_met" : available ? "waiting_for_ore_or_demand" : "waiting_for_storage";
            reason = available ? (stalled == null ? "no_usable_ore" : "ore_unreachable") : phase;
        }
    }

    private Position deliver(Unit u, CoreBuild core, long now) {
        forget();
        if (!core.allowDeposit() || !core.interactable(u.team)) {
            phase = "waiting_for_storage";
            reason = "deposit_disabled";
            return null;
        }
        if (!room(core, u.stack.item, u.stack.amount, u)) {
            phase = "waiting_for_storage";
            reason = burns(core, u.stack.item) ? "would_incinerate" : "insufficient_space";
            return null;
        }
        if (!u.within(core, itemTransferRange * 0.8f)) {
            phase = reason = "returning";
            return core;
        }
        phase = "depositing";
        if (now < nextDeposit) {
            reason = "deposit_cooldown";
        } else if (!player.within(core, itemTransferRange)) {
            reason = "waiting_for_player_position";
        } else {
            nextDeposit = now + Math.max(1000L, (long)(state.rules.itemDepositCooldown * 1000f) + 200L);
            reason = "deposit_requested";
            deposit.accept(core);
        }
        return null;
    }

    /** 返回世界坐标的自动飞行目标。手动指令及战斗期间由驱动器暂停调用。 */
    public Position update(Unit u) {
        if (!enabled) return null;
        if (player == null || player.dead() || u != player.unit()) {
            respawn();
            return null;
        }
        if (owner != u || ownerId != u.id) {
            respawn();
            owner = u;
            ownerId = u.id;
        }
        if (u.buildPlan() != null || (u.mineTile != null && (!attached || u.mineTile != ore))) {
            pause("manual");
            return null;
        }
        CoreBuild core = ownCore(u);
        if (core == null || !capable(u) || state.isEditor() || !state.isPlaying()) {
            forget();
            phase = "waiting_for_core_or_miner";
            reason = core == null ? "no_friendly_core" : !capable(u) ? "unsupported_unit" : "not_playing";
            return null;
        }
        long now = clock.getAsLong();
        if (now >= retryAt) stalled = null;
        if (ore != null && !usable(u, ore, selected)) forget();
        int load = u.stack.amount;
        if (load > 0 && (ore == null || !u.validMine(ore) || !u.acceptsItem(selected) || demand.needed(core, selected) <= load
            || !room(core, selected, load + 1, u))) return deliver(u, core, now);

        if (ore != null && (demand.needed(core, selected) == 0 || !room(core, selected, 1, u))) forget();
        if (load == 0 && now >= nextSearch && (ore == null || !demand.targets().isEmpty())) choose(u, core, now);
        if (ore == null) return null;
        if (u.validMine(ore)) {
            progressDeadline = 0;
            u.mineTile = ore;
            attached = true;
            phase = reason = "mining";
            return null;
        }
        if (attached) release();
        float distance = u.dst(ore);
        if (progressDeadline == 0 || distance < bestDistance - tilesize) {
            bestDistance = distance;
            progressDeadline = now + 5000;
        } else if (now >= progressDeadline) {
            stalled = ore;
            retryAt = now + 15000;
            forget();
            phase = "waiting_for_ore_or_demand";
            reason = "ore_unreachable";
            return null;
        }
        phase = reason = "approaching_ore";
        return ore;
    }
}
