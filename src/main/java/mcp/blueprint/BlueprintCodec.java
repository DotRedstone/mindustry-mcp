package mcp.blueprint;

import arc.math.geom.Point2;
import mcp.core.GameGuards;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Schematic;
import mindustry.game.Schematic.Stile;
import mindustry.game.Schematics;
import mindustry.type.Item;
import mindustry.type.ItemStack;
import mindustry.type.UnitType;
import mindustry.world.Block;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.logic.MessageBlock;
import mindustry.world.blocks.power.PowerNode;
import mindustry.world.blocks.units.UnitFactory;
import mindustry.world.meta.BuildVisibility;

import java.util.*;

import static mindustry.Vars.state;

/** [Codec] 原生 Base64 蓝图解码、旋转归一化、配置清洗与桥拓扑排序。 */
public final class BlueprintCodec {
    private BlueprintCodec() {}

    static final int MAX_BASE64_LEN = 65_536;
    static final int MAX_DIM = 64;
    static final int MAX_TILES = 512;

    public record TileSpec(Block block, int x, int y, int rotation, Object config) {}

    public record Decoded(
        String id,
        String name,
        int width,
        int height,
        List<TileSpec> tiles,
        List<BlueprintCatalog.Port> ports,
        List<String> warnings
    ) {}

    public static Schematic decodeBase64(String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalArgumentException("schematic base64 must not be empty");
        }
        String trimmed = base64.trim();
        if (trimmed.length() > MAX_BASE64_LEN) {
            throw new IllegalArgumentException("schematic base64 exceeds limit " + MAX_BASE64_LEN);
        }
        try {
            return Schematics.readBase64(trimmed);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid schematic base64");
        }
    }

    public static Decoded prepare(
        String id,
        String name,
        Schematic raw,
        List<BlueprintCatalog.Port> basePorts,
        int rotation
    ) {
        if (raw == null || raw.tiles == null) throw new IllegalArgumentException("invalid schematic");
        if (rotation < 0 || rotation > 3) throw new IllegalArgumentException("rotation must be 0..3");
        if (raw.width < 1 || raw.height < 1 || raw.width > MAX_DIM || raw.height > MAX_DIM) {
            throw new IllegalArgumentException("schematic dimensions must be 1.." + MAX_DIM);
        }

        boolean custom = id == null;
        List<String> warnings = new ArrayList<>();
        String resolvedName = name;
        if (resolvedName == null || resolvedName.isBlank()) {
            resolvedName = raw.name();
        }
        if (resolvedName == null || resolvedName.isBlank()) {
            resolvedName = custom ? "Custom Schematic" : id;
        }

        // Schematics.rotate 复用静态 tmpSchem/tmpSchem2，必须立即拷贝所需字段。
        Schematic rotated = rotation == 0 ? raw : Schematics.rotate(raw, rotation);
        List<RawTile> kept = new ArrayList<>();
        int skippedMessages = 0;
        for (Stile st : rotated.tiles) {
            Block b = st.block;
            if (b instanceof MessageBlock) {
                skippedMessages++;
                continue;
            }
            if (b == null || b == Blocks.air || !b.isPlaceable()
                || b.buildVisibility == BuildVisibility.sandboxOnly
                || b.buildVisibility == BuildVisibility.editorOnly
                || b.buildVisibility == BuildVisibility.hidden) {
                String blockName = b == null ? "null" : b.name;
                throw new IllegalArgumentException("disallowed block in schematic: " + blockName);
            }
            kept.add(new RawTile(b, st.x, st.y, b.rotate ? Math.floorMod(st.rotation, 4) : 0, copyConfig(st.config)));
        }
        if (skippedMessages > 0 && custom) {
            warnings.add("stripped " + skippedMessages + " message block(s)");
        }
        if (kept.isEmpty()) throw new IllegalArgumentException("schematic has no placeable blocks");
        if (kept.size() > MAX_TILES) throw new IllegalArgumentException("schematic exceeds tile limit " + MAX_TILES);

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for (RawTile rt : kept) {
            int off = rt.block.sizeOffset;
            int endOff = off + rt.block.size - 1;
            minX = Math.min(minX, rt.x + off);
            maxX = Math.max(maxX, rt.x + endOff);
            minY = Math.min(minY, rt.y + off);
            maxY = Math.max(maxY, rt.y + endOff);
        }
        int outW = maxX - minX + 1;
        int outH = maxY - minY + 1;
        if (outW > MAX_DIM || outH > MAX_DIM) {
            throw new IllegalArgumentException("schematic dimensions exceed " + MAX_DIM);
        }

        // 先收集归一化坐标映射，再清洗桥相对链接。
        Map<Long, RawTile> byPos = new HashMap<>();
        List<RawTile> shifted = new ArrayList<>(kept.size());
        for (RawTile rt : kept) {
            RawTile s = new RawTile(rt.block, rt.x - minX, rt.y - minY, rt.rotation, rt.config);
            shifted.add(s);
            byPos.put(key(s.x, s.y), s);
        }

        List<TileSpec> nonSenders = new ArrayList<>();
        List<TileSpec> senders = new ArrayList<>();
        int strippedConfigs = 0;
        for (RawTile rt : shifted) {
            Object cfg = null;
            if (rt.config instanceof Item item) {
                if (rt.block.configurations.containsKey(Item.class)) {
                    cfg = item;
                } else if (custom) {
                    strippedConfigs++;
                }
            } else if (rt.config instanceof Point2 pt && rt.block instanceof ItemBridge br) {
                int tx = rt.x + pt.x;
                int ty = rt.y + pt.y;
                RawTile target = byPos.get(key(tx, ty));
                if (target != null && target.block == rt.block && br.positionsValid(rt.x, rt.y, tx, ty)) {
                    cfg = new Point2(pt.x, pt.y);
                }
            } else if (rt.config instanceof Point2[] && rt.block instanceof PowerNode) {
                cfg = null;
            } else if (rt.block instanceof UnitFactory uf) {
                if (rt.config instanceof Integer idx && idx >= 0 && idx < uf.plans.size) {
                    cfg = idx;
                } else if (rt.config instanceof UnitType ut) {
                    for (int i = 0; i < uf.plans.size; i++) {
                        if (uf.plans.get(i).unit == ut) {
                            cfg = Integer.valueOf(i);
                            break;
                        }
                    }
                } else if (rt.config != null && custom) {
                    strippedConfigs++;
                }
            } else if (rt.config != null && custom) {
                strippedConfigs++;
            }
            TileSpec spec = new TileSpec(rt.block, rt.x, rt.y, rt.rotation, cfg);
            if (cfg instanceof Point2) senders.add(spec);
            else nonSenders.add(spec);
        }
        if (strippedConfigs > 0) {
            warnings.add("stripped " + strippedConfigs + " unsupported block config(s)");
        }

        List<TileSpec> ordered = new ArrayList<>(shifted.size());
        ordered.addAll(nonSenders);
        ordered.addAll(sortSenders(senders));

        List<BlueprintCatalog.Port> rotatedPorts = rotatePorts(basePorts, raw.width, raw.height, rotation, minX, minY);
        return new Decoded(id, resolvedName, outW, outH, List.copyOf(ordered), rotatedPorts, List.copyOf(warnings));
    }

    private static List<TileSpec> sortSenders(List<TileSpec> senders) {
        if (senders.size() <= 1) return senders;
        Map<Long, TileSpec> senderByPos = new HashMap<>();
        for (TileSpec s : senders) senderByPos.put(key(s.x, s.y), s);

        List<TileSpec> out = new ArrayList<>(senders.size());
        Map<Long, Integer> mark = new HashMap<>();
        for (TileSpec s : senders) {
            dfsSender(s, senderByPos, mark, out);
        }
        return out;
    }

    private static void dfsSender(
        TileSpec node,
        Map<Long, TileSpec> senderByPos,
        Map<Long, Integer> mark,
        List<TileSpec> out
    ) {
        long k = key(node.x, node.y);
        int state = mark.getOrDefault(k, 0);
        if (state == 2) return;
        if (state == 1) throw new IllegalArgumentException("cyclic bridge link in schematic");
        mark.put(k, 1);
        Point2 pt = (Point2) node.config;
        TileSpec receiver = senderByPos.get(key(node.x + pt.x, node.y + pt.y));
        if (receiver != null) dfsSender(receiver, senderByPos, mark, out);
        mark.put(k, 2);
        out.add(node);
    }

    private static List<BlueprintCatalog.Port> rotatePorts(
        List<BlueprintCatalog.Port> basePorts,
        int rawW,
        int rawH,
        int rotation,
        int minX,
        int minY
    ) {
        if (basePorts == null || basePorts.isEmpty()) return List.of();
        List<BlueprintCatalog.Port> out = new ArrayList<>(basePorts.size());
        for (BlueprintCatalog.Port p : basePorts) {
            int px = p.x();
            int py = p.y();
            int dir = p.dir();
            int w = rawW;
            int h = rawH;
            // 与 Schematics.rotated 的逆时针 90° 坐标变换保持一致。
            for (int i = 0; i < rotation; i++) {
                int ox = w / 2;
                int oy = h / 2;
                int nx = -(py - oy) + ox;
                int ny = (px - ox) + oy;
                px = nx;
                py = ny;
                dir = (dir + 1) & 3;
                int tmp = w;
                w = h;
                h = tmp;
            }
            out.add(new BlueprintCatalog.Port(p.role(), p.resource(), p.kind(), px - minX, py - minY, dir));
        }
        return List.copyOf(out);
    }

    public static List<BuildPlan> toWorldPlans(Decoded d, int ox, int oy) {
        List<BuildPlan> plans = new ArrayList<>(d.tiles.size());
        for (TileSpec t : d.tiles) {
            BuildPlan bp = new BuildPlan(ox + t.x, oy + t.y, t.rotation, t.block);
            if (t.config instanceof Point2 pt) bp.config = new Point2(pt.x, pt.y);
            else bp.config = t.config;
            plans.add(bp);
        }
        return plans;
    }

    public static Map<String, Integer> cost(Decoded d, float multiplier) {
        Map<String, Integer> total = new LinkedHashMap<>();
        for (TileSpec t : d.tiles) {
            for (ItemStack req : t.block.requirements) {
                total.merge(req.item.name, Math.round(req.amount * multiplier), Integer::sum);
            }
        }
        return total;
    }

    public static List<String> bannedBlocks(Decoded d) {
        if (!GameGuards.inGame()) return List.of();
        Set<String> banned = new LinkedHashSet<>();
        for (TileSpec t : d.tiles) {
            if (state.rules.isBanned(t.block) || !t.block.environmentBuildable()) {
                banned.add(t.block.name);
            }
        }
        return List.copyOf(banned);
    }

    private static Object copyConfig(Object cfg) {
        if (cfg instanceof Point2 pt) return new Point2(pt.x, pt.y);
        return cfg;
    }

    private static long key(int x, int y) {
        return (((long) x) << 32) | (y & 0xffffffffL);
    }

    private record RawTile(Block block, int x, int y, int rotation, Object config) {}
}
