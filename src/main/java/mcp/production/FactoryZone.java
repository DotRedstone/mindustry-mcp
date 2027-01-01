package mcp.production;

import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.production.GenericCrafter;

import java.util.List;
import java.util.Map;

import static mindustry.Vars.world;

/** 从矿区朝交货点取主轴，沿垂直方向排厂。所有留白均为偏好，允许窄地回退。 */
final class FactoryZone {
    private final boolean eastWest;
    private final int axis, row, pitch;
    private final double center;

    FactoryZone(Map<Item, List<Tile>> ore, BuildPlan destination, GenericCrafter factory,
                int left, int bottom, int right, int top) {
        // 每种原料只计一次重心，避免大片沙地淹没另一种原料。
        double x = 0, y = 0;
        for (var patch : ore.values()) {
            x += patch.stream().mapToInt(t -> t.x).average().orElseThrow();
            y += patch.stream().mapToInt(t -> t.y).average().orElseThrow();
        }
        x /= ore.size();
        y /= ore.size();
        eastWest = Math.abs(destination.x - x) >= Math.abs(destination.y - y);
        center = eastWest ? x : y;
        int end = eastWest ? destination.x : destination.y;
        int side = eastWest ? destination.y : destination.x;
        int shift = factory.size / 2;
        axis = clamp((int) Math.floor((center + end) / 2) - shift,
            eastWest ? left : bottom, (eastWest ? right : top) - factory.size + 1);
        row = clamp((int) Math.round(((eastWest ? y : x) + side) / 2),
            eastWest ? bottom : left, (eastWest ? top : right) - factory.size + 1);
        pitch = factory.size + ore.size();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    int score(int x, int y, int size) {
        int depth = Math.abs((eastWest ? x : y) - axis);
        int offset = Math.abs((eastWest ? y : x) - row);
        // 同列有利于共用成品带。沿列按每种原料一格预留间隔，也允许错列。
        int score = 5 * depth + offset + (offset % pitch == 0 ? 0 : 24);
        for (int i = -2; i < size + 2; i++) {
            for (int j = -2; j < size + 2; j++) {
                Tile tile = world.tile(x + i, y + j);
                int gap = Math.max(Math.max(-i, i - size + 1), Math.max(-j, j - size + 1));
                if (tile == null) {
                    score++;
                } else if (tile.drop() != null) {
                    if (tile.drop() == Items.sand) {
                        if (gap <= 0) score += 4;
                    } else {
                        score += gap <= 0 ? 256 : gap == 1 ? 8 : 2;
                    }
                }
            }
        }
        return score;
    }

    // 首组多原料钻从矿区中部成排展开，给后续厂留出两侧出口。
    int alignment(Tile t) {
        return Math.abs((eastWest ? t.x : t.y) - (int) Math.round(center));
    }
}
