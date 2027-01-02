package mcp.logistics;

import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.ArrayList;
import java.util.List;

import static mindustry.Vars.*;

/** 选区与弹种白名单。扫描只读弹仓，不能用会调整弹序的 hasAmmo。 */
record RearmArea(int x, int y, int radius, List<Item> items, int reserve) {
    static RearmArea parse(JsonValue args) {
        int x = integer(args, "x", world.width() - 1);
        int y = integer(args, "y", world.height() - 1);
        int radius = args.has("radius") ? integer(args, "radius", 128) : 16;
        int reserve = args.has("reserve") ? integer(args, "reserve", Integer.MAX_VALUE) : 0;
        List<Item> items = new ArrayList<>();
        if (args.has("items")) {
            JsonValue names = args.get("items");
            if (args.has("item") || !names.isArray() || names.size < 1 || names.size > 16)
                throw new IllegalArgumentException("invalid_items");
            for (JsonValue name : names) add(items, name);
        } else {
            add(items, args.get("item"));
        }
        return new RearmArea(x, y, radius, List.copyOf(items), reserve);
    }

    private static void add(List<Item> items, JsonValue name) {
        Item item = name != null && name.isString() ? content.item(name.asString()) : null;
        if (item == null || items.contains(item) || !content.blocks().contains(b ->
            b instanceof ItemTurret t && t.ammoTypes.containsKey(item))) throw new IllegalArgumentException("invalid_item");
        items.add(item);
    }

    private static int integer(JsonValue args, String key, int max) {
        JsonValue v = args.get(key);
        if (v == null || !v.isNumber() || v.asDouble() != v.asInt() || v.asInt() < 0 || v.asInt() > max)
            throw new IllegalArgumentException("invalid_" + key);
        return v.asInt();
    }

    Jval describe() {
        Jval names = Jval.newArray();
        for (Item item : items) names.add(item.name);
        return Jval.newObject().put("x", x).put("y", y).put("radius", radius).put("items", names).put("reserve", reserve);
    }

    record Batch(ItemTurretBuild target, Item item, int amount, int stock, int id) {
        JsonValue order(int reserve) {
            JsonValue args = new JsonValue(JsonValue.ValueType.object);
            args.addChild("action", new JsonValue("start"));
            args.addChild("x", new JsonValue(target.tileX()));
            args.addChild("y", new JsonValue(target.tileY()));
            args.addChild("item", new JsonValue(item.name));
            args.addChild("amount", new JsonValue(amount));
            args.addChild("reserve", new JsonValue(reserve));
            return args;
        }

        Jval describe() {
            return Jval.newObject().put("x", target.tileX()).put("y", target.tileY()).put("block", target.block.name)
                .put("ammo", target.totalAmmo).put("max_ammo", ((ItemTurret)target.block).maxAmmo)
                .put("item", item.name).put("stock", stock).put("amount", amount);
        }
    }

    record Scan(int turrets, int empty, int needs, int available, Batch next) {
        Jval describe() {
            return Jval.newObject().put("turrets", turrets).put("empty", empty).put("needs", needs)
                .put("available", available).put("next", next == null ? Jval.NULL : next.describe());
        }
    }

    // 不用另一弹种覆盖现有装填。只允许空仓或同种弹药续装。
    static boolean compatible(ItemTurretBuild b, Item item) {
        if (!(b.block instanceof ItemTurret turret)) return false;
        var bullet = turret.ammoTypes.get(item);
        if (bullet == null || !(bullet.ammoMultiplier >= 1)) return false;
        for (var entry : b.ammo) {
            if (!(entry instanceof ItemTurret.ItemEntry e) || e.item != item) return false;
        }
        return true;
    }

    Scan scan(Unit u, CoreBuild core, int last) {
        int turrets = 0, empty = 0, needs = 0, available = 0;
        Batch next = null;
        double best = Double.POSITIVE_INFINITY;
        for (int tx = Math.max(x - radius, 0); tx <= Math.min(x + radius, world.width() - 1); tx++) {
            for (int ty = Math.max(y - radius, 0); ty <= Math.min(y + radius, world.height() - 1); ty++) {
                if ((tx - x) * (tx - x) + (ty - y) * (ty - y) > radius * radius) continue;
                if (!(world.build(tx, ty) instanceof ItemTurretBuild b) || b.tileX() != tx || b.tileY() != ty
                    || b.team != u.team || !b.isValid() || !b.enabled || b.items == null || !b.interactable(u.team)
                    || !b.allowDeposit()) continue;
                turrets++;
                if (b.totalAmmo == 0) empty++;
                boolean needsAmmo = false;
                for (Item item : items) {
                    if (!compatible(b, item)) continue;
                    int room = b.acceptStack(item, u.maxAccepted(item), u);
                    if (room <= 0) continue;
                    needsAmmo = true;
                    int stock = core.items.get(item);
                    if (stock <= reserve) continue;
                    available++;
                    // 空仓优先，再按装填比例排序。同等缺口轮转，避免一座速射炮反复占用机体。
                    double fill = (double)b.totalAmmo / ((ItemTurret)b.block).maxAmmo;
                    if (next == null || fill < best || fill == best && next.target.pos() <= last && b.pos() > last) {
                        best = fill;
                        next = new Batch(b, item, Math.min(room, stock - reserve), stock, b.id);
                    }
                    break;
                }
                if (needsAmmo) needs++;
            }
        }
        return new Scan(turrets, empty, needs, available, next);
    }
}
