package mcp.world;

import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mcp.logistics.Logistics;

import arc.struct.ObjectSet;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;
import static mcp.core.JsonText.quote;

/** 地图与矿脉的只读查询。 */
public final class WorldTools {
    private WorldTools() {}

    public static String findOres(JsonValue args) {
        if (!GameGuards.inGame()) return Plans.errorJson("not in game");
        String itemName;
        int limit;
        Integer refXArg = null, refYArg = null;
        try {
            if (args != null) Args.requireObject(args);
            itemName = Args.optString(args, "item", "copper");
            limit = Args.optInt(args, "limit", 5);
            if (limit < 1) throw new IllegalArgumentException("limit must be >= 1");
            if (args != null && (args.has("x") || args.has("y"))) {
                refXArg = Args.reqInt(args, "x");
                refYArg = Args.reqInt(args, "y");
            }
        } catch (IllegalArgumentException e) {
            return Plans.errorJson(e.getMessage());
        }
        Item target = content.items().find(i -> i.name.equalsIgnoreCase(itemName));
        if (target == null) return Plans.errorJson("unknown item: " + itemName);

        int w = world.width(), h = world.height();
        boolean[][] visited = new boolean[w][h];
        List<int[]> clusters = new ArrayList<>();
        int[] dx = {1, -1, 0, 0};
        int[] dy = {0, 0, 1, -1};

        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                if (visited[x][y]) continue;
                Tile t = world.tile(x, y);
                if (t == null || t.drop() != target || t.block() != Blocks.air) continue;
                ArrayDeque<Integer> q = new ArrayDeque<>();
                q.add(x + y * w);
                visited[x][y] = true;
                int sumX = 0, sumY = 0, cnt = 0;
                while (!q.isEmpty()) {
                    int p = q.poll();
                    int cx = p % w, cy = p / w;
                    sumX += cx; sumY += cy; cnt++;
                    for (int d = 0; d < 4; d++) {
                        int nx = cx + dx[d], ny = cy + dy[d];
                        if (nx >= 0 && nx < w && ny >= 0 && ny < h && !visited[nx][ny]) {
                            Tile nt = world.tile(nx, ny);
                            if (nt != null && nt.drop() == target && nt.block() == Blocks.air) {
                                visited[nx][ny] = true;
                                q.add(nx + ny * w);
                            }
                        }
                    }
                }
                clusters.add(new int[]{sumX / cnt, sumY / cnt, cnt});
            }
        }
        CoreBuild core = player.bestCore();
        int defaultX = core != null ? core.tileX() : (player.unit() != null ? player.unit().tileX() : 0);
        int defaultY = core != null ? core.tileY() : (player.unit() != null ? player.unit().tileY() : 0);
        int refX = refXArg != null ? refXArg : defaultX;
        int refY = refYArg != null ? refYArg : defaultY;
        clusters.sort(Comparator.comparingInt(c -> (c[0] - refX) * (c[0] - refX) + (c[1] - refY) * (c[1] - refY)));

        StringBuilder sb = new StringBuilder("{\"item\":").append(quote(target.name)).append(",\"clusters\":[");
        int n = Math.min(limit, clusters.size());
        for (int i = 0; i < n; i++) {
            int[] c = clusters.get(i);
            if (i > 0) sb.append(",");
            sb.append("{\"x\":").append(c[0]).append(",\"y\":").append(c[1]).append(",\"tiles\":").append(c[2]).append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String inspectRegion(JsonValue args) {
        if (!GameGuards.inGame()) return Plans.errorJson("not in game");
        int cx, cy, r;
        boolean includeItems;
        try {
            cx = Args.reqInt(args, "x");
            cy = Args.reqInt(args, "y");
            r = Math.min(Args.optInt(args, "radius", 10), 18);
            if (r < 0) throw new IllegalArgumentException("radius must be >= 0");
            includeItems = Args.optBool(args, "include_items", false);
        } catch (IllegalArgumentException e) {
            return Plans.errorJson(e.getMessage());
        }
        StringJoiner terrain = new StringJoiner(",", "[", "]");
        StringBuilder rows = new StringBuilder("[");
        StringBuilder blds = new StringBuilder("[");
        ObjectSet<Building> seen = new ObjectSet<>();
        boolean firstRow = true, firstB = true;
        for (int y = cy + r; y >= cy - r; y--) {
            if (!firstRow) rows.append(",");
            firstRow = false;
            StringBuilder line = new StringBuilder(), ground = new StringBuilder();
            for (int x = cx - r; x <= cx + r; x++) {
                Tile t = world.tile(x, y);
                if (t == null) { line.append('?'); ground.append('?'); continue; }
                ground.append(t.solid() ? '#' : CoastSurvey.water(t) ? (t.floor().isDeep() ? '~' : 'w')
                    : t.floor().isLiquid ? '!' : '.');
                if (t.build != null) {
                    if (seen.add(t.build)) {
                        if (!firstB) blds.append(",");
                        firstB = false;
                        blds.append("{\"block\":").append(quote(t.build.block.name))
                            .append(",\"x\":").append(t.build.tileX())
                            .append(",\"y\":").append(t.build.tileY())
                            .append(",\"rot\":").append(t.build.rotation)
                            .append(",\"team\":").append(quote(t.build.team.name));
                        Logistics.appendConfig(blds, t.build);
                        if (includeItems && t.build.team == player.team() && t.build.items != null) {
                            var items = new StringJoiner(",", "{", "}");
                            t.build.items.each((item, count) -> items.add(quote(item.name) + ":" + count));
                            blds.append(",\"items\":").append(items);
                        }
                        blds.append("}");
                    }
                    String bn = t.build.block.name;
                    var part = Logistics.part(bn);
                    if (part != null) line.append(part.symbol() == '>' ? ">^<v".charAt(t.build.rotation & 3) : part.symbol());
                    else if (t.build.block instanceof CoreBlock) line.append('K');
                    else if (bn.contains("drill")) line.append('D');
                    else line.append('B');
                } else if (t.solid()) {
                    line.append('#');
                } else if (t.drop() != null) {
                    line.append(switch (t.drop().name) {
                        case "coal" -> 'o';
                        case "copper" -> 'c';
                        case "lead" -> 'l';
                        case "sand" -> 's';
                        case "titanium" -> 't';
                        case "scrap" -> 'r';
                        case "thorium" -> 'h';
                        default -> '?';
                    });
                } else {
                    line.append('.');
                }
            }
            terrain.add(quote(ground.toString()));
            rows.append(quote(line.toString()));
        }
        rows.append("]");
        blds.append("]");
        return "{\"center\":[" + cx + "," + cy + "],\"radius\":" + r + ",\"terrain\":" + terrain
            + ",\"terrain_legend\":\"~=deep water,w=shallow water,!=other liquid,#=solid,.=land,?=outside\""
            + ",\"legend\":\"K=core,D=drill,>^<v=conveyor,R=router,A=distributor,+=junction,O=overflow,U=underflow,S=sorter,I=inverted-sorter,H=bridge,M=mass-driver,L=unloader,B=building,#=wall,c=copper,l=lead,o=coal,s=sand,t=titanium,r=scrap,h=thorium,?=other or outside\",\"grid\":" + rows + ",\"buildings\":" + blds + "}";
    }
}
