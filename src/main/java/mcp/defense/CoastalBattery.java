package mcp.defense;

import mcp.core.Plans;

import arc.math.geom.Geometry;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;

import java.util.*;

import static arc.util.serialization.Jval.newObject;
import static mindustry.Vars.*;

/** 每个阵位由临海铜墙、物品炮和背海补给口组成。只计算首批弹药，补给口留空。 */
record CoastalBattery(Gun gun, Tile anchor, List<Tile> walls, Tile port, List<Tile> footprint) {
    record Gun(ItemTurret block, Item ammo, int amount, float min, float max, Map<Item, Integer> cost) {
        static Gun of(Block block, Item ammo) {
            ItemTurret turret = (ItemTurret)block;
            var bullet = turret.ammoTypes.get(ammo);
            int amount = Math.min(8, (int)(turret.maxAmmo / bullet.ammoMultiplier));
            var cost = new LinkedHashMap<Item, Integer>();
            for (var req : turret.requirements) {
                cost.merge(req.item, Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
            }
            for (var req : Blocks.copperWall.requirements) {
                cost.merge(req.item, block.size * Math.round(req.amount * state.rules.buildCostMultiplier), Integer::sum);
            }
            cost.merge(ammo, amount, Integer::sum);
            return new Gun(turret, ammo, amount, turret.minRange + bullet.minRangeChange,
                turret.range + bullet.rangeChange, cost);
        }

        boolean affordable(Map<Item, Integer> spent) {
            var core = player.bestCore();
            if (core == null) return false;
            for (var entry : cost.entrySet()) {
                Item item = entry.getKey();
                int need = state.rules.infiniteResources ? (item == ammo ? amount : 0) : entry.getValue();
                if (core.items.get(item) < spent.getOrDefault(item, 0) + need) return false;
            }
            return true;
        }

        void reserve(Map<Item, Integer> spent) {
            if (state.rules.infiniteResources) spent.merge(ammo, amount, Integer::sum);
            else cost.forEach((i, n) -> spent.merge(i, n, Integer::sum));
        }
    }

    static List<Gun> options() {
        return List.of(Gun.of(Blocks.ripple, Items.graphite), Gun.of(Blocks.hail, Items.graphite),
            Gun.of(Blocks.scatter, Items.lead), Gun.of(Blocks.duo, Items.copper));
    }

    float distance2(Tile tile) {
        float dx = tile.worldx() - anchor.worldx() - gun.block.offset;
        float dy = tile.worldy() - anchor.worldy() - gun.block.offset;
        return dx * dx + dy * dy;
    }

    boolean covers(Tile tile) {
        float distance = distance2(tile);
        return distance >= gun.min * gun.min && distance <= gun.max * gun.max;
    }

    private static Jval plan(Tile t, Block block) {
        return newObject().put("x", t.x).put("y", t.y).put("block", block.name).put("rotation", 0);
    }

    Jval describe(Jval plans, List<BuildPlan> goals) {
        for (Tile t : walls) {
            goals.add(new BuildPlan(t.x, t.y, 0, Blocks.copperWall));
            plans.add(plan(t, Blocks.copperWall));
        }
        goals.add(new BuildPlan(anchor.x, anchor.y, 0, gun.block));
        Jval turret = plan(anchor, gun.block);
        plans.add(turret);
        return newObject().put("turret", turret).put("min_range_tiles", gun.min / tilesize)
            .put("range_tiles", gun.max / tilesize).put("target_naval", gun.block.targetGround)
            .put("target_air", gun.block.targetAir).put("feed_tile", newObject().put("x", port.x).put("y", port.y))
            .put("supply_items", newObject().put("action", "preview").put("item", gun.ammo.name)
                .put("amount", gun.amount).put("x", anchor.x).put("y", anchor.y));
    }

    static final class Sites {
        private final int x, y, radius;
        private final GroundRoutes ground;
        private final Set<Tile> queued = Plans.reservations(player.unit()).keySet();
        private final Map<Tile, Boolean> free = new HashMap<>();

        Sites(int x, int y, int radius, GroundRoutes ground) {
            this.ground = ground;
            this.x = x;
            this.y = y;
            this.radius = radius;
        }

        private boolean safe(Tile t) {
            if (Math.abs(t.x - x) > radius || Math.abs(t.y - y) > radius || t.block() != Blocks.air
                || !t.floor().hasSurface() || t.floor().isLiquid || queued.contains(t)
                || ground != null && ground.inCorridor(t)) return false;
            // 出生冲击波按世界单位计算。对每个占地格另留一格余量。
            for (Tile spawn : spawner.getSpawns()) {
                if (t.within(spawn, state.rules.dropZoneRadius + tilesize)) return false;
            }
            for (int d = 0; d < 4; d++) {
                Tile n = t.nearby(d);
                if (n != null && (queued.contains(n) || n.block().outputsItems())) return false;
            }
            return true;
        }

        // 从岸格向内陆试探，整块炮台和挡墙保持在同一片可用陆地上。
        CoastalBattery find(Tile shore, int inland, Gun gun) {
            int dx = Geometry.d4x(inland), dy = Geometry.d4y(inland), size = gun.block.size;
            outer: for (int depth = 0; depth <= 8; depth++) {
                int left = shore.x + dx * (depth + 1) - (dx < 0 ? size - 1 : 0) + (dx == 0 ? gun.block.sizeOffset : 0);
                int bottom = shore.y + dy * (depth + 1) - (dy < 0 ? size - 1 : 0) + (dy == 0 ? gun.block.sizeOffset : 0);
                Tile anchor = world.tile(left - gun.block.sizeOffset, bottom - gun.block.sizeOffset);
                if (anchor == null) continue;
                var used = new ArrayList<Tile>();
                var walls = new ArrayList<Tile>();
                Tile port = null;
                for (int i = -1; i <= size; i++) {
                    for (int j = 0; j < size; j++) {
                        if (i == size && j != -gun.block.sizeOffset) continue;
                        int along = (dx + dy > 0) ? i : size - 1 - i;
                        Tile t = world.tile(left + (dx == 0 ? j : along), bottom + (dy == 0 ? j : along));
                        if (t == null || !free.computeIfAbsent(t, this::safe)) continue outer;
                        used.add(t);
                        if (i == -1) {
                            if (!Build.validPlace(Blocks.copperWall, player.team(), t.x, t.y, 0)) continue outer;
                            walls.add(t);
                        } else if (i == size) {
                            if (!Build.validPlace(Blocks.conveyor, player.team(), t.x, t.y, 0)) continue outer;
                            port = t;
                        }
                    }
                }
                if (Build.validPlace(gun.block, player.team(), anchor.x, anchor.y, 0)) {
                    return new CoastalBattery(gun, anchor, walls, port, used);
                }
            }
            return null;
        }
    }
}
