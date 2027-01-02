package mcp.defense;

import arc.math.geom.Geometry;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.DrillOre;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.sandbox.ItemSource;
import mindustry.world.blocks.storage.Unloader;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 只读传送带驱动防线生成器：前线零回流拉链供弹炮阵与铅带顺挂防空。 */
public final class BeltedDefense {
    private static final Set<String> FIELDS = Set.of(
        "mode", "x", "y", "facing", "width", "turret", "wall_layers", "menders", "count", "side", "dry_run"
    );

    private BeltedDefense() {}

    public static String plan(JsonValue args) {
        try {
            if (!GameGuards.inGame()) throw new IllegalArgumentException("not in game");
            Args.requireObject(args);
            Args.checkFields(args, FIELDS);
            Args.optBool(args, "dry_run", true);
            String mode = Args.reqString(args, "mode").trim().toLowerCase(Locale.ROOT);
            int x = Args.reqInt(args, "x");
            int y = Args.reqInt(args, "y");
            if (world.tile(x, y) == null) throw new IllegalArgumentException("coordinates out of bounds");
            return switch (mode) {
                case "front_line" -> frontLine(args, x, y).toString(Jformat.plain);
                case "belt_aa" -> beltAa(args, x, y).toString(Jformat.plain);
                default -> throw new IllegalArgumentException("mode must be front_line or belt_aa");
            };
        } catch (IllegalArgumentException e) {
            return base().put("error", e.getMessage()).toString(Jformat.plain);
        }
    }

    private static Jval base() {
        return newObject()
            .put("ok", false)
            .put("dry_run", true)
            .put("queued", 0)
            .put("batch_ready", false)
            .put("allow_merge", false)
            .put("plans", newArray());
    }

    private static boolean inDropZone(Tile t) {
        if (t == null || spawner == null) return false;
        float limit = state.rules.dropZoneRadius + tilesize;
        for (Tile sp : spawner.getSpawns()) {
            if (sp != null && t.within(sp, limit)) return true;
        }
        return false;
    }

    private static boolean canPlace(Block block, int x, int y, Set<Tile> used, Map<Tile, BuildPlan> reserved) {
        Tile anchor = world.tile(x, y);
        if (anchor == null || !Build.validPlace(block, player.team(), x, y, 0)) return false;
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t == null || !GameGuards.insideLimits(t) || !GameGuards.visible(t)
                    || inDropZone(t) || reserved.containsKey(t) || used.contains(t)) return false;
            }
        }
        return true;
    }

    private static void claim(Block block, int x, int y, Set<Tile> used) {
        int off = block.sizeOffset;
        for (int dy = off; dy < off + block.size; dy++) {
            for (int dx = off; dx < off + block.size; dx++) {
                Tile t = world.tile(x + dx, y + dy);
                if (t != null) used.add(t);
            }
        }
    }

    private static boolean isNaturalBarrier(int x, int y) {
        Tile t = world.tile(x, y);
        return t == null || t.solid() || (t.block() != Blocks.air && t.build == null) || t.floor().isDeep();
    }

    private static Jval frontLine(JsonValue args, int ox, int oy) {
        int facing = Args.reqInt(args, "facing");
        if (facing < 0 || facing > 3) throw new IllegalArgumentException("facing must be 0..3");
        int width = Args.optInt(args, "width", 8, 3, 16);
        String turretName = Args.optString(args, "turret", "duo").trim().toLowerCase(Locale.ROOT);
        Block turret = switch (turretName) {
            case "duo" -> Blocks.duo;
            case "hail" -> Blocks.hail;
            case "scatter" -> Blocks.scatter;
            case "arc" -> Blocks.arc;
            default -> throw new IllegalArgumentException("turret must be duo, hail, scatter or arc");
        };
        int wallLayers = Args.optInt(args, "wall_layers", 1, 1, 2);
        boolean wantMenders = Args.optBool(args, "menders", true);

        int fx = Geometry.d4x(facing), fy = Geometry.d4y(facing);
        int bx = -fx, by = -fy;
        int beltRot = (facing + 1) % 4;
        int lx = Geometry.d4x(beltRot), ly = Geometry.d4y(beltRot);

        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());
        Set<Tile> used = new HashSet<>();
        List<BuildPlan> goals = new ArrayList<>();
        int wallCount = 0, turretCount = 0, menderCount = 0;
        int[] inlet = null;
        boolean requiresPower = turret == Blocks.arc;

        int half = width / 2;
        int startK = -half;
        int endK = startK + width - 1;

        // 1. 前墙层（跳过天然山体/深水）
        for (int layer = 0; layer < wallLayers; layer++) {
            for (int k = startK; k <= endK; k++) {
                int wx = ox + bx * layer + lx * k;
                int wy = oy + by * layer + ly * k;
                if (isNaturalBarrier(wx, wy)) continue;
                if (canPlace(Blocks.copperWall, wx, wy, used, reserved)) {
                    goals.add(new BuildPlan(wx, wy, 0, Blocks.copperWall));
                    claim(Blocks.copperWall, wx, wy, used);
                    wallCount++;
                }
            }
        }

        // 2. 炮塔与供弹总线
        if (turret == Blocks.duo || turret == Blocks.hail) {
            int r1 = wallLayers;
            int rMan = wallLayers + 1;
            int r2 = wallLayers + 2;
            int lastGateK = Integer.MIN_VALUE;
            int firstGateK = Integer.MAX_VALUE;
            for (int idx = 0; idx < width; idx++) {
                int k = startK + idx;
                if (idx % 2 == 0) {
                    boolean anyTurret = false;
                    int t1x = ox + bx * r1 + lx * k, t1y = oy + by * r1 + ly * k;
                    if (canPlace(turret, t1x, t1y, used, reserved)) {
                        goals.add(new BuildPlan(t1x, t1y, facing, turret));
                        claim(turret, t1x, t1y, used);
                        turretCount++;
                        anyTurret = true;
                    }
                    int t2x = ox + bx * r2 + lx * k, t2y = oy + by * r2 + ly * k;
                    if (canPlace(turret, t2x, t2y, used, reserved)) {
                        goals.add(new BuildPlan(t2x, t2y, facing, turret));
                        claim(turret, t2x, t2y, used);
                        turretCount++;
                        anyTurret = true;
                    }
                    if (anyTurret) {
                        firstGateK = Math.min(firstGateK, k);
                        lastGateK = Math.max(lastGateK, k);
                    }
                } else if (wantMenders && idx % 4 == 1) {
                    int mx = ox + bx * r1 + lx * k, my = oy + by * r1 + ly * k;
                    if (canPlace(Blocks.mender, mx, my, used, reserved)) {
                        goals.add(new BuildPlan(mx, my, 0, Blocks.mender));
                        claim(Blocks.mender, mx, my, used);
                        menderCount++;
                    }
                }
            }
            if (turretCount > 0 && firstGateK <= lastGateK) {
                for (int k = firstGateK; k <= lastGateK; k++) {
                    int idx = k - startK;
                    int gx = ox + bx * rMan + lx * k, gy = oy + by * rMan + ly * k;
                    Block blk = idx % 2 == 0 ? Blocks.underflowGate : Blocks.conveyor;
                    int rot = blk == Blocks.conveyor ? beltRot : 0;
                    if (canPlace(blk, gx, gy, used, reserved)) {
                        goals.add(new BuildPlan(gx, gy, rot, blk));
                        claim(blk, gx, gy, used);
                    }
                }
                int ix = ox + bx * rMan + lx * (firstGateK - 1);
                int iy = oy + by * rMan + ly * (firstGateK - 1);
                if (canPlace(Blocks.conveyor, ix, iy, used, reserved)) {
                    goals.add(new BuildPlan(ix, iy, beltRot, Blocks.conveyor));
                    claim(Blocks.conveyor, ix, iy, used);
                    inlet = new int[]{ix, iy};
                } else {
                    inlet = new int[]{ox + bx * rMan + lx * firstGateK, oy + by * rMan + ly * firstGateK};
                }
            }
        } else if (turret == Blocks.scatter) {
            int rNear = wallLayers;
            int rFar = wallLayers + 1;
            int rMan = wallLayers + 2;
            int rSup = wallLayers + 3;
            int firstK = Integer.MAX_VALUE, lastK = Integer.MIN_VALUE;
            for (int idx = 0; idx + 1 < width; idx += 2) {
                int k = startK + idx;
                int p1x = ox + bx * rNear + lx * k, p1y = oy + by * rNear + ly * k;
                int p2x = ox + bx * rFar + lx * (k + 1), p2y = oy + by * rFar + ly * (k + 1);
                int ax = Math.min(p1x, p2x), ay = Math.min(p1y, p2y);
                if (canPlace(Blocks.scatter, ax, ay, used, reserved)) {
                    goals.add(new BuildPlan(ax, ay, facing, Blocks.scatter));
                    claim(Blocks.scatter, ax, ay, used);
                    turretCount++;
                    firstK = Math.min(firstK, k);
                    lastK = Math.max(lastK, k + 1);
                    if (wantMenders && (idx / 2) % 2 == 0) {
                        int mx = ox + bx * rSup + lx * k, my = oy + by * rSup + ly * k;
                        if (canPlace(Blocks.mender, mx, my, used, reserved)) {
                            goals.add(new BuildPlan(mx, my, 0, Blocks.mender));
                            claim(Blocks.mender, mx, my, used);
                            menderCount++;
                        }
                    }
                }
            }
            if (turretCount > 0 && firstK <= lastK) {
                for (int k = firstK; k <= lastK; k++) {
                    int idx = k - startK;
                    int gx = ox + bx * rMan + lx * k, gy = oy + by * rMan + ly * k;
                    Block blk = idx % 2 == 0 ? Blocks.underflowGate : Blocks.conveyor;
                    int rot = blk == Blocks.conveyor ? beltRot : 0;
                    if (canPlace(blk, gx, gy, used, reserved)) {
                        goals.add(new BuildPlan(gx, gy, rot, blk));
                        claim(blk, gx, gy, used);
                    }
                }
                int ix = ox + bx * rMan + lx * (firstK - 1);
                int iy = oy + by * rMan + ly * (firstK - 1);
                if (canPlace(Blocks.conveyor, ix, iy, used, reserved)) {
                    goals.add(new BuildPlan(ix, iy, beltRot, Blocks.conveyor));
                    claim(Blocks.conveyor, ix, iy, used);
                    inlet = new int[]{ix, iy};
                } else {
                    inlet = new int[]{ox + bx * rMan + lx * firstK, oy + by * rMan + ly * firstK};
                }
            }
        } else {
            // arc 电炮排 + 维修器 + 间距 <= 5 的电杆
            int rTur = wallLayers;
            int rSup = wallLayers + 1;
            for (int idx = 0; idx < width; idx++) {
                int k = startK + idx;
                int tx = ox + bx * rTur + lx * k, ty = oy + by * rTur + ly * k;
                if (canPlace(Blocks.arc, tx, ty, used, reserved)) {
                    goals.add(new BuildPlan(tx, ty, facing, Blocks.arc));
                    claim(Blocks.arc, tx, ty, used);
                    turretCount++;
                }
                if (idx % 5 == 0 || idx == width - 1) {
                    int nx = ox + bx * rSup + lx * k, ny = oy + by * rSup + ly * k;
                    if (canPlace(Blocks.powerNode, nx, ny, used, reserved)) {
                        goals.add(new BuildPlan(nx, ny, 0, Blocks.powerNode));
                        claim(Blocks.powerNode, nx, ny, used);
                    }
                } else if (wantMenders && idx % 3 == 1) {
                    int mx = ox + bx * rSup + lx * k, my = oy + by * rSup + ly * k;
                    if (canPlace(Blocks.mender, mx, my, used, reserved)) {
                        goals.add(new BuildPlan(mx, my, 0, Blocks.mender));
                        claim(Blocks.mender, mx, my, used);
                        menderCount++;
                    }
                }
            }
        }

        if (turretCount == 0 || goals.isEmpty()) {
            return base().put("mode", "front_line").put("error", "no_valid_turret_site");
        }

        Jval out = finalizePreview(base().put("mode", "front_line")
            .put("turret", turret.name)
            .put("facing", facing)
            .put("turret_count", turretCount)
            .put("wall_count", wallCount)
            .put("mender_count", menderCount)
            .put("requires_external_power", requiresPower), goals);
        Plans.putNullable(out, "ammo_item", turret == Blocks.duo ? "copper"
            : turret == Blocks.hail ? "graphite" : turret == Blocks.scatter ? "lead" : null);
        out.put("ammo_inlet", inlet == null ? NULL : newArray().add(inlet[0]).add(inlet[1]));
        return out;
    }

    private static Jval beltAa(JsonValue args, int ox, int oy) {
        int count = Args.optInt(args, "count", 3, 1, 6);
        String side = Args.optString(args, "side", "auto").trim().toLowerCase(Locale.ROOT);
        if (!side.equals("auto") && !side.equals("left") && !side.equals("right")) {
            throw new IllegalArgumentException("side must be auto, left or right");
        }

        Tile anchor = findNearestBelt(ox, oy, 12);
        if (anchor == null) {
            return base().put("mode", "belt_aa").put("error", "no_friendly_conveyor_nearby");
        }
        int rot = anchor.build.rotation;
        List<Tile> line = collectBeltLine(anchor, rot);
        Set<Item> detectedItems = detectBeltItems(line);
        var ammoTypes = ((ItemTurret) Blocks.scatter).ammoTypes;
        Item validAmmo = null;
        if (!detectedItems.isEmpty()) {
            for (Item it : detectedItems) {
                if (ammoTypes.containsKey(it)) {
                    validAmmo = it;
                    break;
                }
            }
            if (validAmmo == null) {
                String bad = detectedItems.iterator().next().name;
                return base().put("mode", "belt_aa").put("belt_anchor", EnemyRoutes.xy(anchor))
                    .put("belt_rotation", rot)
                    .put("error", "belt_carries_non_aa_ammo:" + bad
                        + " (scatter needs lead, metaglass or scrap; target a lead conveyor bus)");
            }
        }
        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());

        List<String> candidates = side.equals("auto") ? List.of("left", "right") : List.of(side);
        String bestSide = null;
        List<BuildPlan> bestGoals = List.of();
        int bestCount = 0;

        for (String s : candidates) {
            int dir = s.equals("left") ? (rot + 1) % 4 : (rot + 3) % 4;
            int sdX = Geometry.d4x(dir), sdY = Geometry.d4y(dir);
            int fdX = Geometry.d4x(rot), fdY = Geometry.d4y(rot);
            Set<Tile> used = new HashSet<>();
            List<BuildPlan> goals = new ArrayList<>();
            int placed = 0;

            for (int i = 0; i < line.size() && placed < count; ) {
                Tile b = line.get(i);
                int c1x = b.x + sdX, c1y = b.y + sdY;
                int c2x = b.x + sdX * 2 + fdX, c2y = b.y + sdY * 2 + fdY;
                int sx = Math.min(c1x, c2x), sy = Math.min(c1y, c2y);
                if (!used.contains(b) && !reserved.containsKey(b) && !inDropZone(b)
                    && Build.validPlace(Blocks.underflowGate, player.team(), b.x, b.y, 0)
                    && canPlace(Blocks.scatter, sx, sy, used, reserved)) {
                    goals.add(new BuildPlan(b.x, b.y, 0, Blocks.underflowGate));
                    goals.add(new BuildPlan(sx, sy, rot, Blocks.scatter));
                    used.add(b);
                    claim(Blocks.scatter, sx, sy, used);
                    placed++;
                    // 相邻 underflow-gate 间至少保留 1 格原传送带，并避开 2×2 scatter 占地
                    i += 3;
                } else {
                    i++;
                }
            }
            if (placed > bestCount) {
                bestCount = placed;
                bestSide = s;
                bestGoals = goals;
            }
        }

        if (bestCount == 0) {
            return base().put("mode", "belt_aa").put("belt_anchor", EnemyRoutes.xy(anchor))
                .put("belt_rotation", rot).put("error", "no_valid_scatter_site_along_belt");
        }

        Jval out = finalizePreview(base().put("mode", "belt_aa")
            .put("belt_anchor", EnemyRoutes.xy(anchor))
            .put("belt_rotation", rot)
            .put("chosen_side", bestSide)
            .put("scatter_count", bestCount), bestGoals);
        if (validAmmo != null) {
            out.put("belt_item", validAmmo.name);
        } else {
            out.get("warnings").add("target belt has no detected lead/metaglass/scrap source yet — ensure a lead drill feeds this belt");
        }
        return out;
    }

    private static Set<Item> detectBeltItems(List<Tile> line) {
        record Node(Tile tile, int dir) {}
        Set<Item> items = new LinkedHashSet<>();
        Set<Integer> seen = new HashSet<>();
        ArrayDeque<Node> q = new ArrayDeque<>();
        for (Tile t : line) {
            if (t.build != null && t.build.items != null) {
                t.build.items.each((item, count) -> {
                    if (count > 0) items.add(item);
                });
            }
        }
        if (!line.isEmpty()) {
            Tile head = line.get(0);
            seen.add(head.pos());
            q.add(new Node(head, -1));
        }
        int visited = 0;
        while (!q.isEmpty() && visited < 64) {
            Node cur = q.remove();
            Tile t = cur.tile;
            if (t.build == null) continue;
            visited++;
            if (t.block() instanceof Junction) {
                Tile next = t.nearby(cur.dir);
                if (next == null || next.build == null || next.team() != player.team()) continue;
                int inward = (cur.dir + 2) % 4;
                if (next.block() instanceof Conveyor && next.build.rotation == inward && seen.add(next.pos())) {
                    q.add(new Node(next, cur.dir));
                } else if (next.block() instanceof Junction && seen.add(next.pos())) {
                    q.add(new Node(next, cur.dir));
                } else if (next.block().outputsItems()) {
                    addProducerItem(next.build, items);
                }
                continue;
            }
            if (t.build.items != null) {
                t.build.items.each((item, count) -> {
                    if (count > 0) items.add(item);
                });
            }
            for (int d = 0; d < 4; d++) {
                if (d == t.build.rotation) continue;
                Tile adj = t.nearby(d);
                if (adj == null || adj.build == null || adj.team() != player.team()) continue;
                int inward = (d + 2) % 4;
                if (adj.block() instanceof Conveyor) {
                    if (adj.build.rotation == inward && seen.add(adj.pos())) q.add(new Node(adj, d));
                } else if (adj.block() instanceof Junction) {
                    if (seen.add(adj.pos())) q.add(new Node(adj, d));
                } else if (adj.block().outputsItems()) {
                    addProducerItem(adj.build, items);
                }
            }
        }
        return items;
    }

    private static void addProducerItem(Building b, Set<Item> items) {
        if (b instanceof Drill.DrillBuild db) {
            if (db.dominantItem != null) items.add(db.dominantItem);
            else {
                var ore = DrillOre.scan((Drill) db.block, db.tile);
                if (ore != null) items.add(ore.item());
            }
        } else if (b instanceof GenericCrafter.GenericCrafterBuild cb) {
            GenericCrafter c = (GenericCrafter) cb.block;
            if (c.outputItems != null) {
                for (var s : c.outputItems) items.add(s.item);
            } else if (c.outputItem != null) {
                items.add(c.outputItem.item);
            }
        } else if (b instanceof Unloader.UnloaderBuild ub && ub.sortItem != null) {
            items.add(ub.sortItem);
        } else if (b instanceof ItemSource.ItemSourceBuild sb && sb.outputItem != null) {
            items.add(sb.outputItem);
        }
    }

    private static Tile findNearestBelt(int ox, int oy, int radius) {
        Tile best = null;
        int bestD2 = Integer.MAX_VALUE;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                Tile t = world.tile(ox + dx, oy + dy);
                if (t == null || t.build == null || t.team() != player.team()
                    || !(t.block() instanceof Conveyor)) continue;
                int d2 = dx * dx + dy * dy;
                if (d2 < bestD2) {
                    bestD2 = d2;
                    best = t;
                }
            }
        }
        return best;
    }

    private static List<Tile> collectBeltLine(Tile anchor, int rot) {
        int fx = Geometry.d4x(rot), fy = Geometry.d4y(rot);
        LinkedList<Tile> line = new LinkedList<>();
        line.add(anchor);
        for (int s = 1; s <= 32; s++) {
            Tile t = world.tile(anchor.x - fx * s, anchor.y - fy * s);
            if (t != null && t.build != null && t.team() == player.team()
                && t.block() instanceof Conveyor && t.build.rotation == rot) line.addFirst(t);
            else break;
        }
        for (int s = 1; s <= 32; s++) {
            Tile t = world.tile(anchor.x + fx * s, anchor.y + fy * s);
            if (t != null && t.build != null && t.team() == player.team()
                && t.block() instanceof Conveyor && t.build.rotation == rot) line.addLast(t);
            else break;
        }
        return line;
    }

    private static Jval finalizePreview(Jval out, List<BuildPlan> goals) {
        BuildTools.BatchResult preview = BuildTools.previewPlans(goals, false);
        Jval totalCost = newObject(), missingCost = newObject(), warnings = newArray(), errors = newArray();
        preview.totalCost().forEach(totalCost::put);
        preview.missingCost().forEach(missingCost::put);
        preview.errors().forEach(errors::add);

        boolean batchReady = false;
        if (preview.ok()) {
            if (GameGuards.activeBuilder()) {
                Jval check = ConstructionTask.validatePlans(goals, false);
                if (check.getBool("ok", false)) batchReady = true;
                else errors.add(check.getString("error", "construction validation failed"));
            } else {
                warnings.add("no active builder; validate_plan skipped");
            }
        }
        Jval arr = newArray();
        for (BuildPlan bp : goals) arr.add(Plans.toJval(bp));
        boolean ok = errors.asArray().size == 0;
        out.put("ok", ok)
            .put("batch_ready", batchReady)
            .put("total_cost", totalCost)
            .put("missing_cost", missingCost)
            .put("warnings", warnings)
            .put("errors", errors)
            .put("plans", arr);
        if (!ok && errors.asArray().size > 0) out.put("error", errors.asArray().get(0).asString());
        return out;
    }
}
