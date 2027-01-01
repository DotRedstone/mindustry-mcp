package mcp.defense;

import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mcp.defense.EnemyRoutes.xy;
import static mindustry.Vars.*;

/** 沿行进轴保留入口、截面、出口三排，横轴低坐标侧和高坐标侧分别验炮。 */
final class FunnelGate {
    final Tile center;
    final int width;
    private final boolean alongX;
    private final int low, high;
    private final List<Tile> mouth = new ArrayList<>();
    private final Set<Tile> clear = new HashSet<>();
    private final Set<Tile> reserved;
    private final Jval fire = newObject();
    private final List<Integer> missing = new ArrayList<>();

    FunnelGate(Tile center, String axis, int width, Set<Tile> reserved) {
        this.center = center;
        this.width = width;
        this.reserved = reserved;
        alongX = axis.equals("x");
        low = -(width - 1) / 2;
        high = low + width - 1;
        for (int across = low; across <= high; across++) {
            for (int along = -1; along <= 1; along++) {
                Tile t = at(along, across);
                if (t == null || !GroundBattery.insideLimits(t) || t.solid() || t.dangerous()
                    || reserved.contains(t)) throw new IllegalArgumentException("gate_blocked");
                clear.add(t);
                if (along == 0) mouth.add(t);
            }
        }
        var coverage = new TurretCoverage(center.x, center.y, Math.max(1, high));
        var guns = read(coverage.report());
        var cells = newArray();
        for (Tile tile : mouth) {
            cells.add(newObject().put("at", xy(tile)).put("ready", coverage.ready(tile, false))
                .put("potential", coverage.potential(tile, false)));
        }
        fire.put("cells", cells).put("turrets", guns);
        for (int side : new int[]{-1, 1}) audit(side, guns);
        fire.put("crossfire_ready", mouth.stream().allMatch(t -> coverage.ready(t, false) >= 2)
            && fire.get("low").get("needs_fire").asArray().isEmpty()
            && fire.get("high").get("needs_fire").asArray().isEmpty());
    }

    private Tile at(int along, int across) {
        return world.tile(center.x + (alongX ? along : across), center.y + (alongX ? across : along));
    }

    private int depth(Tile t) {
        return alongX ? t.x - center.x : t.y - center.y;
    }

    boolean reserved(Tile t) {
        return clear.contains(t) || reserved.contains(t);
    }

    Set<Tile> clearance() {
        return Collections.unmodifiableSet(clear);
    }

    boolean ready() {
        return fire.getBool("crossfire_ready", false);
    }

    boolean support(Tile t) {
        return t == null || mouth.contains(t) || t.solid() && !reserved.contains(t);
    }

    // 允许斜着进入或沿截面走数格。仅贴边、在截面折返或从侧面擦过均不算穿口。
    Tile crossing(List<Tile> path) {
        for (int i = 1; i + 1 < path.size(); i++) {
            Tile entry = path.get(i - 1), middle = path.get(i);
            if (depth(entry) == 0 || !mouth.contains(middle)) continue;
            while (i + 1 < path.size() && mouth.contains(path.get(i + 1))) i++;
            if (i + 1 >= path.size()) break;
            Tile exit = path.get(i + 1);
            if (depth(entry) == -depth(exit)) return middle;
        }
        return null;
    }

    private void audit(int side, Jval guns) {
        var uncovered = new LinkedHashSet<>(mouth);
        var noGun = new LinkedHashSet<>(mouth);
        for (var gun : guns.asArray()) {
            if (!gun.getBool("target_ground", false)) continue;
            var b = world.build(gun.getInt("x", -1), gun.getInt("y", -1));
            float across = alongX ? b.y / tilesize - center.y : b.x / tilesize - center.x;
            if (side < 0 ? across >= low : across <= high) continue;
            double min = gun.getDouble("min_range", 0), range = gun.getDouble("range", 0);
            for (Tile t : mouth) {
                double d = b.dst(t) / tilesize;
                if (d < min) continue;
                if (d <= gun.getDouble("potential_range", 0)) noGun.remove(t);
                if (d <= range && gun.getBool("ready_ground", false)) uncovered.remove(t);
            }
        }
        var needs = newArray();
        for (Tile t : uncovered) needs.add(xy(t));
        if (!noGun.isEmpty()) missing.add(side);
        fire.put(side < 0 ? "low" : "high", newObject().put("needs_fire", needs)
            .put("needs_emplacement", !noGun.isEmpty()));
    }

    Jval report() {
        return newObject().put("center", xy(center)).put("axis", alongX ? "x" : "y").put("width", width)
            .put("first", xy(mouth.get(0))).put("last", xy(mouth.get(width - 1))).put("fire", fire);
    }

    private boolean besideOutput(Tile t) {
        for (int d = 0; d < 4; d++) {
            Tile n = t.nearby(d);
            if (n != null && (reserved.contains(n) || n.block().outputsItems())) return true;
        }
        return false;
    }

    // 缺炮的一侧至少要能留下一个覆盖全宽的双管炮位。只验证几何和可放置性，不加入墙单。
    boolean flanks(EnemyRoutes after, Set<Tile> unavailable, Jval sites) {
        if (missing.isEmpty()) return true;
        var avoid = new HashSet<>(unavailable);
        for (var route : after.routes) {
            for (Tile t : route.tiles()) {
                avoid.add(t);
                for (int d = 0; d < 4; d++) avoid.add(t.nearby(d));
            }
        }
        var duo = (ItemTurret)Blocks.duo;
        var bullet = duo.ammoTypes.get(Items.copper);
        float range = duo.range + bullet.rangeChange;
        for (int side : missing) {
            Tile site = null;
            search: for (int i = 1; i <= range / tilesize; i++) {
                int across = (side < 0 ? low : high) + i * side;
                for (int j = 0; j <= 2 * range / tilesize; j++) {
                    Tile t = at(j % 2 == 0 ? j / 2 : -(j + 1) / 2, across);
                    if (t == null || avoid.contains(t) || reserved(t)
                        || !t.within(mouth.get(side < 0 ? width - 1 : 0), range)
                        || besideOutput(t) || !GroundFunnel.buildable(t, duo)) continue;
                    site = t;
                    break search;
                }
            }
            if (site == null) return false;
            unavailable.add(site);
            sites.put(side < 0 ? "low" : "high", xy(site));
        }
        return true;
    }
}
