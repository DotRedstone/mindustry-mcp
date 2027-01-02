package mcp.logistics;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.type.UnitType;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.Separator;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.units.Reconstructor;
import mindustry.world.blocks.units.UnitFactory;

import static mindustry.Vars.*;

/** 在主线程选定一次实体。之后只查固定格，不跟随重生或同格重建。 */
final class SupplyOrder {
    final Player owner = player;
    final Unit unit = player.unit();
    final int playerId = owner.id, unitId = unit.id;
    final UnitType type = unit.type;
    final Team team = unit.team;
    final CoreBuild core;
    final Building target;
    final Item item;
    final int x, y, coreX, coreY, requestedAmount, amount, reserve, initialStock, firstBatch;
    final boolean cappedToCapacity;
    final String block;

    SupplyOrder(JsonValue args) {
        x = integer(args, "x", 0, world.width() - 1);
        y = integer(args, "y", 0, world.height() - 1);
        requestedAmount = integer(args, "amount", 1, Integer.MAX_VALUE);
        reserve = args.has("reserve") ? integer(args, "reserve", 0, Integer.MAX_VALUE) : 0;
        JsonValue name = args.get("item");
        item = name != null && name.isString() ? content.item(name.asString()) : null;
        if (item == null) throw new IllegalArgumentException("invalid_item");
        if (!type.flying || unit.itemCapacity() <= 0 || team != owner.team() || unit.controller() != owner) {
            throw new IllegalArgumentException("invalid_unit");
        }
        // transferInventory 无数量参数，即使已有同种物品也不能与本单混装。
        if (unit.stack.amount != 0) throw new IllegalArgumentException("cargo_not_empty");
        core = unit.closestCore();
        if (core == null || !usable(core)) throw new IllegalArgumentException("no_core");
        coreX = core.tileX();
        coreY = core.tileY();
        target = world.build(x, y);
        if (target == null || !usable(target) || !(target.block instanceof GenericCrafter
            || target.block instanceof Separator || target.block instanceof UnitFactory
            || target.block instanceof Reconstructor || target.block instanceof ItemTurret)) {
            throw new IllegalArgumentException("invalid_target");
        }
        block = target.block.name;
        initialStock = core.items.get(item);
        if (initialStock <= reserve) throw new IllegalArgumentException("insufficient_stock");
        int availableRoom = room(requestedAmount);
        if (availableRoom <= 0) throw new IllegalArgumentException("target_rejected");
        amount = Math.min(requestedAmount, availableRoom);
        cappedToCapacity = amount < requestedAmount;
        firstBatch = batch(amount);
        if (firstBatch <= 0) throw new IllegalArgumentException("target_rejected");
    }

    private static int integer(JsonValue args, String key, int min, int max) {
        JsonValue v = args.get(key);
        if (v == null || !v.isNumber() || v.asDouble() != v.asInt() || v.asInt() < min || v.asInt() > max) {
            throw new IllegalArgumentException("invalid_" + key);
        }
        return v.asInt();
    }

    private boolean usable(Building b) {
        return b.team == team && b.isValid() && b.items != null && b.interactable(team);
    }

    String invalid(Unit current) {
        if (owner != player || player.id != playerId || player.dead() || player.team() != team
            || current != unit || player.unit() != unit || unit.id != unitId || unit.team != team
            || unit.type != type || unit.controller() != owner) return "unit_changed";
        if (world.build(coreX, coreY) != core || !usable(core)) return "core_changed";
        if (world.build(x, y) != target || !usable(target)) return "target_changed";
        return null;
    }

    int room(int count) {
        return target.allowDeposit() ? Math.min(count, target.acceptStack(item, count, unit)) : 0;
    }

    int batch(int remaining) {
        int stock = core.items.get(item);
        if (stock <= reserve) return 0;
        return room(Math.min(remaining, Math.min(stock - reserve, unit.maxAccepted(item))));
    }

    // 物品炮台将弹药计入专属弹匣，普通 items 不能作为收货依据。
    int receivedStock() {
        if (target instanceof ItemTurretBuild turret) {
            for (var entry : turret.ammo) {
                if (entry instanceof ItemTurret.ItemEntry ammo && ammo.item == item) return ammo.amount;
            }
            return 0;
        }
        return target.items.get(item);
    }

    boolean received(int before, int count) {
        int multiplier = target.block instanceof ItemTurret t ? (int)t.ammoTypes.get(item).ammoMultiplier : 1;
        return multiplier > 0 && receivedStock() - before >= (long)count * multiplier;
    }

    Jval describe() {
        return Jval.newObject().put("x", x).put("y", y).put("block", block)
            .put("core_x", coreX).put("core_y", coreY).put("unit_id", unitId)
            .put("item", item.name).put("requested_amount", requestedAmount).put("amount", amount)
            .put("capped_to_capacity", cappedToCapacity).put("reserve", reserve)
            .put("initial_stock", initialStock).put("first_batch", firstBatch);
    }
}
