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
import mindustry.content.Items;
import mindustry.entities.units.BuildPlan;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.Junction;
import mindustry.world.blocks.distribution.OverflowGate;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.sandbox.ItemSource;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.blocks.storage.StorageBlock;
import mindustry.world.blocks.storage.Unloader;

import java.util.*;

import static arc.util.serialization.Jval.*;
import static mindustry.Vars.*;

/** 只读传送带驱动防线生成器：前线零回流拉链供弹炮阵与铅带顺挂防空。 */
public final class BeltedDefense {
    private static final Set<String> FIELDS = Set.of(
        "mode", "x", "y", "facing", "width", "turret", "wall_layers", "menders", "count", "side", "spread",
        "auto_supply_ammo", "segments", "snap_to_barrier", "block", "dry_run", "execute"
    );
    private static final Set<String> SEAL_FIELDS = Set.of("x1", "y1", "x2", "y2");

    private BeltedDefense() {}

    public static String plan(JsonValue args) {
        try {
            if (!GameGuards.inGame()) throw new IllegalArgumentException("not in game");
            Args.requireObject(args);
            Args.checkFields(args, FIELDS);
            Args.optBool(args, "dry_run", true);
            String mode = Args.reqString(args, "mode").trim().toLowerCase(Locale.ROOT);
            return switch (mode) {
                case "front_line" -> {
                    int x = Args.reqInt(args, "x"), y = Args.reqInt(args, "y");
                    if (world.tile(x, y) == null) throw new IllegalArgumentException("coordinates out of bounds");
                    yield frontLine(args, x, y).toString(Jformat.plain);
                }
                case "belt_aa" -> beltAa(args).toString(Jformat.plain);
                case "seal_wall" -> sealWall(args).toString(Jformat.plain);
                default -> throw new IllegalArgumentException("mode must be front_line, belt_aa or seal_wall");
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
        int wallLayers = Args.optInt(args, "wall_layers", 1, 0, 2);
        boolean wantMenders = Args.optBool(args, "menders", true);
        boolean mendersSkippedForLead = false;
        if (wantMenders && !state.rules.infiniteResources) {
            CoreBuild core = GameGuards.activeCore();
            if (core != null && core.items.get(Items.lead) < 25) {
                wantMenders = false;
                mendersSkippedForLead = true;
            }
        }

        boolean autoSupply = Args.optBool(args, "auto_supply_ammo", true);
        boolean requiresPower = turret == Blocks.arc;
        FrontAttempt chosen = tryFrontAt(ox, oy, facing, width, turret, wallLayers, wantMenders,
            mendersSkippedForLead, autoSupply, requiresPower);
        if (chosen == null || (autoSupply && !requiresPower && !chosen.ammoSupplied)) {
            int fx = Geometry.d4x(facing), fy = Geometry.d4y(facing);
            int bx = -fx, by = -fy;
            int sideRot = (facing + 1) % 4;
            int lx = Geometry.d4x(sideRot), ly = Geometry.d4y(sideRot);
            int[][] nudges = {
                {bx, by}, {2 * bx, 2 * by}, {3 * bx, 3 * by}, {4 * bx, 4 * by}, {5 * bx, 5 * by},
                {2 * bx + 2 * lx, 2 * by + 2 * ly}, {2 * bx - 2 * lx, 2 * by - 2 * ly},
                {4 * bx + 2 * lx, 4 * by + 2 * ly}, {4 * bx - 2 * lx, 4 * by - 2 * ly},
                {2 * lx, 2 * ly}, {-2 * lx, -2 * ly}, {4 * lx, 4 * ly}, {-4 * lx, -4 * ly},
                {-bx, -by}, {-2 * bx, -2 * by}
            };
            int minGoodGuns = turret == Blocks.scatter ? 3 : 4;
            for (int[] off : nudges) {
                int ax = ox + off[0], ay = oy + off[1];
                if (world.tile(ax, ay) == null) continue;
                FrontAttempt cand = tryFrontAt(ax, ay, facing, width, turret, wallLayers, wantMenders,
                    mendersSkippedForLead, autoSupply, requiresPower);
                if (cand == null) continue;
                if (chosen == null
                    || (cand.ammoSupplied && !chosen.ammoSupplied)
                    || (cand.ammoSupplied == chosen.ammoSupplied && cand.turretCount > chosen.turretCount)) {
                    chosen = cand;
                }
                if (!autoSupply || requiresPower || (chosen.ammoSupplied && chosen.turretCount >= minGoodGuns)) break;
            }
        }
        if (chosen == null) {
            return base().put("mode", "front_line").put("error", "no_valid_turret_site");
        }
        boolean failClosedAmmo = autoSupply && !requiresPower && !chosen.ammoSupplied;
        boolean wantExecute = !failClosedAmmo && Args.optBool(args, "execute", false);
        Jval out = finalizePreview(chosen.meta, chosen.goals, chosen.allowMerge, wantExecute);
        if (failClosedAmmo) {
            String msg = "ammo_supply_failed: " + (chosen.ammoReason == null ? "no_route" : chosen.ammoReason)
                + " (pass auto_supply_ammo=false only if wiring ammo manually)";
            out.put("ok", false).put("batch_ready", false).put("error", msg);
            out.get("errors").add(msg);
        }
        Plans.putNullable(out, "ammo_supply_reason", chosen.ammoReason);
        Plans.putNullable(out, "ammo_item", turret == Blocks.duo ? "copper"
            : turret == Blocks.hail ? "graphite" : turret == Blocks.scatter ? "lead" : null);
        if (mendersSkippedForLead) {
            out.get("warnings").add("menders skipped: core lead < 25; add menders after lead belt is online");
        }
        out.put("ammo_inlet", chosen.inlet == null ? NULL : newArray().add(chosen.inlet[0]).add(chosen.inlet[1]));
        return out;
    }

    private static FrontAttempt tryFrontAt(
        int ax, int ay, int facing, int width, Block turret, int wallLayers,
        boolean wantMenders, boolean mendersSkippedForLead, boolean autoSupply, boolean requiresPower
    ) {
        int primaryBeltRot = (facing + 1) % 4;
        int reverseBeltRot = (facing + 3) % 4;
        FrontAttempt first = frontLineAttempt(ax, ay, facing, width, turret, wallLayers, wantMenders,
            mendersSkippedForLead, autoSupply, primaryBeltRot);
        if (first == null) return null;
        FrontAttempt chosen = first;
        if (!requiresPower && ((autoSupply && !first.ammoSupplied) || !first.inletPlaced)) {
            FrontAttempt second = frontLineAttempt(ax, ay, facing, width, turret, wallLayers, wantMenders,
                mendersSkippedForLead, autoSupply, reverseBeltRot);
            if (second != null && (
                (second.ammoSupplied && !first.ammoSupplied)
                || (!autoSupply && second.inletPlaced && !first.inletPlaced)
            )) {
                chosen = second;
            }
        }
        return chosen;
    }

    private record FrontAttempt(
        Jval meta, List<BuildPlan> goals, boolean allowMerge,
        boolean ammoSupplied, boolean inletPlaced, String ammoReason, int[] inlet, int turretCount
    ) {}

    private static FrontAttempt frontLineAttempt(
        int ox, int oy, int facing, int width, Block turret, int wallLayers,
        boolean wantMenders, boolean mendersSkippedForLead, boolean autoSupply, int beltRot
    ) {
        int fx = Geometry.d4x(facing), fy = Geometry.d4y(facing);
        int bx = -fx, by = -fy;
        int lx = Geometry.d4x(beltRot), ly = Geometry.d4y(beltRot);

        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());
        Set<Tile> used = new HashSet<>();
        List<BuildPlan> goals = new ArrayList<>();
        int wallCount = 0, turretCount = 0, menderCount = 0;
        int[] inlet = null;
        boolean inletPlaced = false;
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

        // 2. 炮塔与供弹总线（遇障碍只落位最大连续连通段，避免断联孤立炮塔与死头尾带）
        boolean addInternalNodes = wantMenders && !state.rules.isBanned(Blocks.powerNode);
        if (turret == Blocks.duo || turret == Blocks.hail) {
            int r1 = wallLayers;
            int rMan = wallLayers + 1;
            int r2 = wallLayers + 2;
            List<List<Integer>> runs = new ArrayList<>();
            List<Integer> curRun = new ArrayList<>();
            int prevValidIdx = -999;
            for (int idx = 0; idx < width; idx += 2) {
                int k = startK + idx;
                int t1x = ox + bx * r1 + lx * k, t1y = oy + by * r1 + ly * k;
                int t2x = ox + bx * r2 + lx * k, t2y = oy + by * r2 + ly * k;
                int gx = ox + bx * rMan + lx * k, gy = oy + by * rMan + ly * k;
                boolean hasGun = canPlace(turret, t1x, t1y, used, reserved)
                    || canPlace(turret, t2x, t2y, used, reserved);
                boolean hasGate = canPlace(Blocks.underflowGate, gx, gy, used, reserved);
                if (!hasGun || !hasGate) continue;
                boolean linked = false;
                if (prevValidIdx == idx - 2) {
                    int ck = startK + idx - 1;
                    linked = canPlace(Blocks.conveyor, ox + bx * rMan + lx * ck, oy + by * rMan + ly * ck, used, reserved);
                }
                if (!linked) {
                    curRun = new ArrayList<>();
                    runs.add(curRun);
                }
                curRun.add(idx);
                prevValidIdx = idx;
            }
            List<Integer> bestRun = List.of();
            int bestRunGuns = 0;
            for (var run : runs) {
                int gCount = 0;
                for (int idx : run) {
                    int k = startK + idx;
                    if (canPlace(turret, ox + bx * r1 + lx * k, oy + by * r1 + ly * k, used, reserved)) gCount++;
                    if (canPlace(turret, ox + bx * r2 + lx * k, oy + by * r2 + ly * k, used, reserved)) gCount++;
                }
                if (gCount > bestRunGuns) {
                    bestRunGuns = gCount;
                    bestRun = run;
                }
            }
            int firstIdx = bestRun.isEmpty() ? 0 : bestRun.get(0);
            int lastIdx = bestRun.isEmpty() ? -1 : bestRun.get(bestRun.size() - 1);
            int firstGateK = startK + firstIdx, lastGateK = startK + lastIdx;
            List<Integer> menderIdxs = new ArrayList<>();
            for (int idx : bestRun) {
                int k = startK + idx;
                int t1x = ox + bx * r1 + lx * k, t1y = oy + by * r1 + ly * k;
                if (canPlace(turret, t1x, t1y, used, reserved)) {
                    goals.add(new BuildPlan(t1x, t1y, facing, turret));
                    claim(turret, t1x, t1y, used);
                    turretCount++;
                }
                int t2x = ox + bx * r2 + lx * k, t2y = oy + by * r2 + ly * k;
                if (canPlace(turret, t2x, t2y, used, reserved)) {
                    goals.add(new BuildPlan(t2x, t2y, facing, turret));
                    claim(turret, t2x, t2y, used);
                    turretCount++;
                }
                if (wantMenders && idx + 1 < width && idx + 1 < lastIdx && idx % 4 == 0) {
                    int mIdx = idx + 1;
                    int mk = startK + mIdx;
                    int mx = ox + bx * r1 + lx * mk, my = oy + by * r1 + ly * mk;
                    if (canPlace(Blocks.mender, mx, my, used, reserved)) {
                        goals.add(new BuildPlan(mx, my, 0, Blocks.mender));
                        claim(Blocks.mender, mx, my, used);
                        menderCount++;
                        menderIdxs.add(mIdx);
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
                    inletPlaced = true;
                } else {
                    inlet = new int[]{ox + bx * rMan + lx * firstGateK, oy + by * rMan + ly * firstGateK};
                }
            }
            if (addInternalNodes && menderIdxs.size() >= 2) {
                int maxMIdx = menderIdxs.get(menderIdxs.size() - 1);
                for (int nIdx : new int[]{3, 9}) {
                    if (nIdx == 9 && maxMIdx <= 5) continue;
                    int nk = startK + nIdx;
                    if (nk < startK || nk > endK) continue;
                    for (int row : new int[]{r2, r2 + 1}) {
                        int nx = ox + bx * row + lx * nk, ny = oy + by * row + ly * nk;
                        if (canPlace(Blocks.powerNode, nx, ny, used, reserved)) {
                            goals.add(new BuildPlan(nx, ny, 0, Blocks.powerNode));
                            claim(Blocks.powerNode, nx, ny, used);
                            break;
                        }
                    }
                }
            }
        } else if (turret == Blocks.scatter) {
            int rNear = wallLayers;
            int rFar = wallLayers + 1;
            int rMan = wallLayers + 2;
            int rSup = wallLayers + 3;
            List<List<Integer>> runs = new ArrayList<>();
            List<Integer> curRun = new ArrayList<>();
            int prevValidIdx = -999;
            for (int idx = 0; idx + 1 < width; idx += 2) {
                int k = startK + idx;
                int p1x = ox + bx * rNear + lx * k, p1y = oy + by * rNear + ly * k;
                int p2x = ox + bx * rFar + lx * (k + 1), p2y = oy + by * rFar + ly * (k + 1);
                int ax = Math.min(p1x, p2x), ay = Math.min(p1y, p2y);
                int gx = ox + bx * rMan + lx * k, gy = oy + by * rMan + ly * k;
                if (!canPlace(Blocks.scatter, ax, ay, used, reserved)
                    || !canPlace(Blocks.underflowGate, gx, gy, used, reserved)) continue;
                boolean linked = false;
                if (prevValidIdx == idx - 2) {
                    int ck = startK + idx - 1;
                    linked = canPlace(Blocks.conveyor, ox + bx * rMan + lx * ck, oy + by * rMan + ly * ck, used, reserved);
                }
                if (!linked) {
                    curRun = new ArrayList<>();
                    runs.add(curRun);
                }
                curRun.add(idx);
                prevValidIdx = idx;
            }
            List<Integer> bestRun = List.of();
            for (var run : runs) {
                if (run.size() > bestRun.size()) bestRun = run;
            }
            int firstK = Integer.MAX_VALUE, lastK = Integer.MIN_VALUE;
            List<Integer> menderIdxs = new ArrayList<>();
            for (int idx : bestRun) {
                int k = startK + idx;
                int p1x = ox + bx * rNear + lx * k, p1y = oy + by * rNear + ly * k;
                int p2x = ox + bx * rFar + lx * (k + 1), p2y = oy + by * rFar + ly * (k + 1);
                int ax = Math.min(p1x, p2x), ay = Math.min(p1y, p2y);
                if (canPlace(Blocks.scatter, ax, ay, used, reserved)) {
                    goals.add(new BuildPlan(ax, ay, facing, Blocks.scatter));
                    claim(Blocks.scatter, ax, ay, used);
                    turretCount++;
                    firstK = Math.min(firstK, k);
                    lastK = Math.max(lastK, k);
                    if (wantMenders && (idx / 2) % 2 == 0) {
                        int mx = ox + bx * rSup + lx * k, my = oy + by * rSup + ly * k;
                        if (canPlace(Blocks.mender, mx, my, used, reserved)) {
                            goals.add(new BuildPlan(mx, my, 0, Blocks.mender));
                            claim(Blocks.mender, mx, my, used);
                            menderCount++;
                            menderIdxs.add(idx);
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
                    inletPlaced = true;
                } else {
                    inlet = new int[]{ox + bx * rMan + lx * firstK, oy + by * rMan + ly * firstK};
                }
            }
            if (addInternalNodes && menderIdxs.size() >= 2) {
                for (int i = 0; i + 1 < menderIdxs.size(); i++) {
                    int midIdx = (menderIdxs.get(i) + menderIdxs.get(i + 1)) / 2;
                    int mk = startK + midIdx;
                    for (int row : new int[]{rSup, rSup + 1}) {
                        int nx = ox + bx * row + lx * mk, ny = oy + by * row + ly * mk;
                        if (canPlace(Blocks.powerNode, nx, ny, used, reserved)) {
                            goals.add(new BuildPlan(nx, ny, 0, Blocks.powerNode));
                            claim(Blocks.powerNode, nx, ny, used);
                            break;
                        }
                    }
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
            inletPlaced = true;
        }

        if (turretCount == 0 || goals.isEmpty()) return null;

        boolean allowMerge = false;
        boolean ammoSupplied = false;
        String ammoReason = autoSupply ? null : "disabled";
        int ammoDrills = 0, ammoCrafters = 0;
        if (autoSupply && !requiresPower && inlet != null) {
            var ammo = BeltedAmmoSupply.attach(turret, inlet, facing, beltRot, goals, used, reserved);
            ammoSupplied = ammo.supplied();
            ammoReason = ammo.reason();
            ammoDrills = ammo.drills();
            ammoCrafters = ammo.crafters();
            if (ammo.supplied()) {
                goals.addAll(ammo.extraPlans());
                allowMerge = ammo.allowMerge();
            }
        }
        Jval meta = base().put("mode", "front_line")
            .put("turret", turret.name)
            .put("facing", facing)
            .put("turret_count", turretCount)
            .put("wall_count", wallCount)
            .put("mender_count", menderCount)
            .put("ammo_supplied", ammoSupplied)
            .put("ammo_drills", ammoDrills)
            .put("ammo_crafters", ammoCrafters)
            .put("allow_merge", allowMerge)
            .put("requires_external_power", requiresPower);
        return new FrontAttempt(meta, goals, allowMerge, ammoSupplied, inletPlaced, ammoReason, inlet, turretCount);
    }

    private static Jval beltAa(JsonValue args) {
        boolean execute = Args.optBool(args, "execute", false);
        boolean spread = Args.optBool(args, "spread", false);
        int count = Args.optInt(args, "count", spread ? 8 : 3, 1, 16);
        String side = Args.optString(args, "side", "auto").trim().toLowerCase(Locale.ROOT);
        if (!side.equals("auto") && !side.equals("left") && !side.equals("right")) {
            throw new IllegalArgumentException("side must be auto, left or right");
        }
        if (args.has("x") != args.has("y")) {
            throw new IllegalArgumentException("expected both x and y");
        }
        var ammoTypes = ((ItemTurret) Blocks.scatter).ammoTypes;
        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());
        if (spread) {
            return spreadBeltAa(count, side, reserved, ammoTypes, execute);
        }
        boolean hasCoords = args.has("x");
        int refX = 0, refY = 0;
        if (hasCoords) {
            refX = Args.reqInt(args, "x");
            refY = Args.reqInt(args, "y");
            if (world.tile(refX, refY) == null) throw new IllegalArgumentException("coordinates out of bounds");
            // 若指定坐标 4 格内命中非防空弹药带（如铜/煤），保持严格报错。
            Tile strictAnchor = findNearestBelt(refX, refY, 4);
            if (strictAnchor != null) {
                int sRot = strictAnchor.build.rotation;
                Set<Item> sItems = detectBeltItems(collectBeltLine(strictAnchor, sRot));
                if (!sItems.isEmpty() && sItems.stream().noneMatch(ammoTypes::containsKey)) {
                    String bad = sItems.iterator().next().name;
                    return base().put("mode", "belt_aa").put("belt_anchor", EnemyRoutes.xy(strictAnchor))
                        .put("belt_rotation", sRot)
                        .put("error", "belt_carries_non_aa_ammo:" + bad
                            + " (scatter needs lead, metaglass or scrap; target a lead conveyor bus)");
                }
            }
        } else {
            var core = GameGuards.activeCore();
            refX = core != null ? core.tileX() : world.width() / 2;
            refY = core != null ? core.tileY() : world.height() / 2;
        }

        Tile anchor = hasCoords ? findNearestBelt(refX, refY, 12) : null;
        if (anchor != null) {
            int rot = anchor.build.rotation;
            List<Tile> line = collectBeltLine(anchor, rot);
            Set<Item> detectedItems = detectBeltItems(line);
            Item validAmmo = firstAaAmmo(detectedItems, ammoTypes);
            if (!detectedItems.isEmpty() && validAmmo == null) {
                String bad = detectedItems.iterator().next().name;
                return base().put("mode", "belt_aa").put("belt_anchor", EnemyRoutes.xy(anchor))
                    .put("belt_rotation", rot)
                    .put("error", "belt_carries_non_aa_ammo:" + bad
                        + " (scatter needs lead, metaglass or scrap; target a lead conveyor bus)");
            }
            var chosen = pickBeltAaSide(line, rot, count, side, reserved);
            if (chosen.count == 0) {
                return base().put("mode", "belt_aa").put("belt_anchor", EnemyRoutes.xy(anchor))
                    .put("belt_rotation", rot).put("error", "no_valid_scatter_site_along_belt");
            }
            Jval out = finalizePreview(base().put("mode", "belt_aa")
                .put("auto_selected_belt", false)
                .put("belt_anchor", EnemyRoutes.xy(anchor))
                .put("belt_rotation", rot)
                .put("chosen_side", chosen.side)
                .put("scatter_count", chosen.count), chosen.goals, false, execute);
            if (validAmmo != null) {
                out.put("belt_item", validAmmo.name);
            } else {
                out.get("warnings").add("target belt has no detected lead/metaglass/scrap source yet — ensure a lead drill feeds this belt");
            }
            return out;
        }

        // 未传坐标或附近 12 格无带时，自动扫描全图己方铅/玻璃/废料传送带主干。
        return autoSelectLeadBelt(refX, refY, count, side, reserved, ammoTypes, execute);
    }

    private record AaChoice(String side, List<BuildPlan> goals, int count) {}

    private static Item firstAaAmmo(Set<Item> items, arc.struct.ObjectMap<Item, ?> ammoTypes) {
        for (Item it : items) {
            if (ammoTypes.containsKey(it)) return it;
        }
        return null;
    }

    private static AaChoice pickBeltAaSide(
        List<Tile> line, int rot, int count, String side, Map<Tile, BuildPlan> reserved
    ) {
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
                    && isSafeUnderflowTap(b, rot, dir, reserved)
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
        return new AaChoice(bestSide, bestGoals, bestCount);
    }

    private record AirUnit(float x, float y, float range) {}
    private record AssetPoint(float x, float y, int weight, Building building) {}
    private record SpreadCand(Tile belt, int sx, int sy, int rot, String side, Item ammo, long lineKey) {}

    private static double pointToSegDist(double px, double py, double x1, double y1, double x2, double y2) {
        double vx = x2 - x1, vy = y2 - y1;
        double wx = px - x1, wy = py - y1;
        double c1 = vx * wx + vy * wy;
        if (c1 <= 0) return Math.hypot(px - x1, py - y1);
        double c2 = vx * vx + vy * vy;
        if (c2 <= c1) return Math.hypot(px - x2, py - y2);
        double t = c1 / c2;
        return Math.hypot(px - (x1 + t * vx), py - (y1 + t * vy));
    }

    private static List<AirUnit> scanReadyAirTurrets() {
        List<AirUnit> out = new ArrayList<>();
        TurretCoverage.scan((b, max) -> b.block instanceof mindustry.world.blocks.defense.turrets.Turret t
                && t.targetAir && max >= 20f,
            fire -> {
                if (fire.air()) {
                    var b = fire.build();
                    out.add(new AirUnit(b.x / tilesize, b.y / tilesize, fire.range()));
                }
            });
        return out;
    }

    private static List<AssetPoint> scanFriendlyAssets() {
        List<AssetPoint> out = new ArrayList<>();
        for (Building b : Groups.build) {
            if (b.team != player.team() || !b.isValid() || world.build(b.tileX(), b.tileY()) != b) continue;
            int w = b instanceof CoreBuild ? 10
                : b.block instanceof PowerGenerator ? 8
                : b.block instanceof GenericCrafter ? 6
                : b.block instanceof Drill ? 2 : 0;
            if (w > 0) out.add(new AssetPoint(b.x / tilesize, b.y / tilesize, w, b));
        }
        return out;
    }

    // 防止 underflow-gate 装在侧排拐角造成空炮，或对侧紧贴异物传送带/建筑造成串料。
    private static boolean isSafeUnderflowTap(Tile bt, int rot, int sideDir, Map<Tile, BuildPlan> reserved) {
        if (bt == null) return false;
        Tile up = bt.nearby((rot + 2) % 4);
        if (up == null || up.build == null || up.team() != player.team()) return false;
        Block ub = up.block();
        boolean validUp = (ub instanceof Conveyor && up.build.rotation == rot)
            || ub instanceof Junction
            || ub instanceof OverflowGate
            || ub instanceof ItemBridge
            || ub.outputsItems();
        if (!validUp) return false;
        if (ub instanceof Conveyor) {
            for (int d = 0; d < 4; d++) {
                if (d == rot || d == (rot + 2) % 4) continue;
                Tile sideOfUp = up.nearby(d);
                if (sideOfUp != null && sideOfUp.build != null && sideOfUp.team() == player.team()) {
                    Block sb = sideOfUp.block();
                    if (sb instanceof Conveyor && sideOfUp.build.rotation == (d + 2) % 4) return false;
                    if (sb.outputsItems() && !(sb instanceof Conveyor) && !(sb instanceof Junction)) return false;
                }
            }
        }

        Tile down = bt.nearby(rot);
        if (down == null || down.build == null || down.team() != player.team()) return false;
        Block db = down.block();
        boolean validDown = (db instanceof Conveyor && down.build.rotation != (rot + 2) % 4)
            || db instanceof Junction
            || db instanceof OverflowGate
            || db instanceof StorageBlock
            || down.build instanceof CoreBuild;
        if (!validDown) return false;

        Tile opp = bt.nearby((sideDir + 2) % 4);
        if (opp != null) {
            if (reserved.containsKey(opp)) return false;
            if (opp.build != null && opp.team() == player.team()) {
                Block ob = opp.block();
                if (ob.acceptsItems || ob.outputsItems() || ob.hasItems) return false;
            }
        }
        return true;
    }

    // 顺流追踪判断传送带是否专供加工厂，避免空袭期抢占窑炉/工厂进料。
    private static boolean feedsCrafter(List<Tile> line, int rot) {
        if (line.isEmpty()) return false;
        Tile cur = line.get(line.size() - 1);
        int dir = rot;
        Set<Integer> seen = new HashSet<>();
        for (int steps = 0; steps < 260 && cur != null; steps++) {
            Tile next = cur.nearby(dir);
            if (next == null || next.build == null || next.team() != player.team()) return false;
            if (!seen.add((next.pos() << 2) | (dir & 3))) return false;
            Block nb = next.block();
            if (nb instanceof GenericCrafter) return true;
            if (nb instanceof StorageBlock || next.build instanceof CoreBuild) return false;
            if (nb instanceof Conveyor) {
                if (next.build.rotation == (dir + 2) % 4) return false;
                dir = next.build.rotation;
                cur = next;
            } else if (nb instanceof Junction || nb instanceof OverflowGate) {
                cur = next;
            } else {
                return false;
            }
        }
        return false;
    }

    private static boolean hasAdjacentOverflowGate(Tile t) {
        for (int d = 0; d < 4; d++) {
            Tile adj = t.nearby(d);
            if (adj != null && adj.build != null && adj.team() == player.team()
                && (adj.block() == Blocks.underflowGate || adj.block() == Blocks.overflowGate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean coveredByAny(List<AirUnit> units, float x, float y, float cap) {
        for (AirUnit u : units) {
            if (Math.hypot(u.x - x, u.y - y) <= Math.min(u.range, cap)) return true;
        }
        return false;
    }

    private static Jval autoSelectLeadBelt(
        int refX, int refY, int count, String side, Map<Tile, BuildPlan> reserved,
        arc.struct.ObjectMap<Item, ?> ammoTypes, boolean execute
    ) {
        List<AirUnit> existingAir = scanReadyAirTurrets();
        List<AssetPoint> uncoveredAssets = new ArrayList<>();
        if (!existingAir.isEmpty()) {
            for (AssetPoint a : scanFriendlyAssets()) {
                if (!coveredByAny(existingAir, a.x, a.y, 26.0f)) uncoveredAssets.add(a);
            }
        }

        Set<Long> seenLines = new HashSet<>();
        AaChoice bestChoice = null;
        Tile bestAnchor = null;
        int bestRot = 0, bestLen = -1, bestAssetGain = -1;
        boolean bestSeparated = false, bestNonCrafter = false;
        double bestDist = Double.POSITIVE_INFINITY;
        Item bestItem = null;

        for (Building b : Groups.build) {
            if (b.team != player.team() || !(b.block instanceof Conveyor) || !GameGuards.visible(b.tile)) continue;
            int rot = b.rotation;
            List<Tile> line = collectBeltLine(b.tile, rot);
            if (line.isEmpty()) continue;
            long key = (((long) line.get(0).pos()) << 3) | rot;
            if (!seenLines.add(key)) continue;

            Item ammo = firstAaAmmo(detectBeltItems(line), ammoTypes);
            if (ammo == null) continue;
            boolean nonCrafter = !feedsCrafter(line, rot);
            AaChoice choice = pickBeltAaSide(line, rot, count, side, reserved);
            if (choice.count == 0) continue;

            Tile mid = line.get(line.size() / 2);
            double dist = Math.hypot(mid.x - refX, mid.y - refY);
            boolean separated = existingAir.isEmpty();
            int assetGain = 0;
            if (!existingAir.isEmpty()) {
                separated = true;
                for (AirUnit u : existingAir) {
                    if (Math.hypot(mid.x - u.x, mid.y - u.y) < 22.0) { separated = false; break; }
                }
                for (AssetPoint a : uncoveredAssets) {
                    for (BuildPlan bp : choice.goals) {
                        if (bp.block == Blocks.scatter && Math.hypot(bp.x + 0.5 - a.x, bp.y + 0.5 - a.y) <= 26.0) {
                            assetGain += a.weight;
                            break;
                        }
                    }
                }
            }

            boolean better;
            if (bestChoice == null) {
                better = true;
            } else if (nonCrafter != bestNonCrafter) {
                better = nonCrafter;
            } else if (!existingAir.isEmpty()) {
                better = (separated && !bestSeparated)
                    || (separated == bestSeparated && assetGain > bestAssetGain)
                    || (separated == bestSeparated && assetGain == bestAssetGain && choice.count > bestChoice.count)
                    || (separated == bestSeparated && assetGain == bestAssetGain && choice.count == bestChoice.count && line.size() > bestLen)
                    || (separated == bestSeparated && assetGain == bestAssetGain && choice.count == bestChoice.count && line.size() == bestLen && dist < bestDist);
            } else {
                better = choice.count > bestChoice.count
                    || (choice.count == bestChoice.count && line.size() > bestLen)
                    || (choice.count == bestChoice.count && line.size() == bestLen && dist < bestDist);
            }
            if (better) {
                bestChoice = choice;
                bestAnchor = mid;
                bestRot = rot;
                bestLen = line.size();
                bestDist = dist;
                bestItem = ammo;
                bestAssetGain = assetGain;
                bestSeparated = separated;
                bestNonCrafter = nonCrafter;
            }
        }

        if (bestChoice == null) {
            return base().put("mode", "belt_aa")
                .put("error", "no_friendly_lead_belt_found (build a lead conveyor to core via plan_production(product=lead) first)");
        }
        return finalizePreview(base().put("mode", "belt_aa")
            .put("auto_selected_belt", true)
            .put("belt_anchor", EnemyRoutes.xy(bestAnchor))
            .put("belt_rotation", bestRot)
            .put("belt_item", bestItem.name)
            .put("chosen_side", bestChoice.side)
            .put("scatter_count", bestChoice.count), bestChoice.goals, false, execute);
    }

    private static Jval spreadBeltAa(
        int count, String side, Map<Tile, BuildPlan> reserved,
        arc.struct.ObjectMap<Item, ?> ammoTypes, boolean execute
    ) {
        List<AirUnit> existingAir = scanReadyAirTurrets();
        List<AssetPoint> allAssets = scanFriendlyAssets();
        List<AssetPoint> uncoveredAssets = new ArrayList<>();
        for (AssetPoint a : allAssets) {
            if (!coveredByAny(existingAir, a.x, a.y, 26.0f)) uncoveredAssets.add(a);
        }
        record AirRay(float sx, float sy, float ax, float ay) {}
        List<AirRay> exposedRays = new ArrayList<>();
        if (spawner != null) {
            for (Tile sp : spawner.getSpawns()) {
                if (sp == null) continue;
                for (AssetPoint a : allAssets) {
                    boolean intercepted = false;
                    for (AirUnit u : existingAir) {
                        if (pointToSegDist(u.x, u.y, sp.x + 0.5, sp.y + 0.5, a.x, a.y) <= u.range) {
                            intercepted = true;
                            break;
                        }
                    }
                    if (!intercepted) exposedRays.add(new AirRay(sp.x + 0.5f, sp.y + 0.5f, a.x, a.y));
                }
            }
        }

        // 1. 扫描全图含 scatter 弹药（lead/metaglass/scrap）的传送带挂点（优先跳过工厂专用进料带）
        List<String> sides = side.equals("auto") ? List.of("left", "right") : List.of(side);
        Map<Long, Item> lineAmmoCache = new HashMap<>();
        Map<Long, Boolean> lineCrafterCache = new HashMap<>();
        List<SpreadCand> nonCrafterCands = new ArrayList<>();
        List<SpreadCand> crafterCands = new ArrayList<>();
        Set<Tile> seenBelts = new HashSet<>();

        for (Building b : Groups.build) {
            if (b.team != player.team() || !(b.block instanceof Conveyor) || !GameGuards.visible(b.tile)) continue;
            int rot = b.rotation;
            List<Tile> line = collectBeltLine(b.tile, rot);
            if (line.isEmpty()) continue;
            long lineKey = (((long) line.get(0).pos()) << 3) | rot;
            Item ammo;
            if (lineAmmoCache.containsKey(lineKey)) {
                ammo = lineAmmoCache.get(lineKey);
            } else {
                ammo = firstAaAmmo(detectBeltItems(line), ammoTypes);
                lineAmmoCache.put(lineKey, ammo);
            }
            if (ammo == null) continue;
            boolean toCrafter = lineCrafterCache.computeIfAbsent(lineKey, k -> feedsCrafter(line, rot));
            List<SpreadCand> bucket = toCrafter ? crafterCands : nonCrafterCands;

            for (Tile bt : line) {
                if (!seenBelts.add(bt)) continue;
                if (reserved.containsKey(bt) || inDropZone(bt) || hasAdjacentOverflowGate(bt)) continue;
                if (!Build.validPlace(Blocks.underflowGate, player.team(), bt.x, bt.y, 0)) continue;
                int fdX = Geometry.d4x(rot), fdY = Geometry.d4y(rot);
                for (String s : sides) {
                    int dir = s.equals("left") ? (rot + 1) % 4 : (rot + 3) % 4;
                    if (!isSafeUnderflowTap(bt, rot, dir, reserved)) continue;
                    int sdX = Geometry.d4x(dir), sdY = Geometry.d4y(dir);
                    int c1x = bt.x + sdX, c1y = bt.y + sdY;
                    int c2x = bt.x + sdX * 2 + fdX, c2y = bt.y + sdY * 2 + fdY;
                    int sx = Math.min(c1x, c2x), sy = Math.min(c1y, c2y);
                    if (canPlace(Blocks.scatter, sx, sy, Set.of(), reserved)) {
                        bucket.add(new SpreadCand(bt, sx, sy, rot, s, ammo, lineKey));
                    }
                }
            }
        }
        List<SpreadCand> cands = nonCrafterCands.isEmpty() ? crafterCands : nonCrafterCands;
        if (cands.isEmpty()) {
            return base().put("mode", "belt_aa").put("spread", true)
                .put("error", "no_friendly_lead_belt_found (build a lead conveyor to core via plan_production(product=lead) first)");
        }

        // 2. 贪心分布式布点：优先覆盖最多未保护资产与未拦截航线；全部覆盖后按 >=24 格间距均匀外扩
        BitSet coveredAssets = new BitSet(uncoveredAssets.size());
        BitSet coveredRays = new BitSet(exposedRays.size());
        List<SpreadCand> picked = new ArrayList<>();
        Set<Tile> usedTiles = new HashSet<>();
        Set<Tile> usedGates = new HashSet<>();
        Set<Long> usedLines = new LinkedHashSet<>();

        while (picked.size() < count) {
            SpreadCand best = null;
            int bestScore = 0;
            double bestTie = Double.NEGATIVE_INFINITY;

            for (SpreadCand c : cands) {
                if (!candFits(c, usedTiles, usedGates, reserved)) continue;
                double cx = c.sx + 0.5, cy = c.sy + 0.5;
                boolean farEnough = true;
                for (AirUnit u : existingAir) {
                    if (Math.hypot(cx - u.x, cy - u.y) < 18.0) { farEnough = false; break; }
                }
                if (farEnough) {
                    for (SpreadCand p : picked) {
                        if (Math.hypot(cx - (p.sx + 0.5), cy - (p.sy + 0.5)) < 18.0) { farEnough = false; break; }
                    }
                }
                if (!farEnough) continue;

                int score = 0;
                for (int i = 0; i < uncoveredAssets.size(); i++) {
                    if (coveredAssets.get(i)) continue;
                    AssetPoint a = uncoveredAssets.get(i);
                    if (Math.hypot(cx - a.x, cy - a.y) <= 26.0) score += a.weight;
                }
                for (int i = 0; i < exposedRays.size(); i++) {
                    if (coveredRays.get(i)) continue;
                    AirRay r = exposedRays.get(i);
                    if (pointToSegDist(cx, cy, r.sx, r.sy, r.ax, r.ay) <= 26.0) score += 5;
                }
                double tie = (c.ammo == Items.lead || c.ammo == Items.metaglass ? 1.0 : 0.0)
                    + (usedLines.contains(c.lineKey) ? 0.0 : 2.0);
                if (score > bestScore || (score == bestScore && score > 0 && tie > bestTie)) {
                    best = c;
                    bestScore = score;
                    bestTie = tie;
                }
            }

            if (best == null) {
                // 兜底：若当前资产均已覆盖或受限于间距，继续沿距现有防空 >=24 格的外围铅带均匀布点
                double bestSpreadDist = 0.0;
                for (SpreadCand c : cands) {
                    if (!candFits(c, usedTiles, usedGates, reserved)) continue;
                    double cx = c.sx + 0.5, cy = c.sy + 0.5;
                    double nearest = Double.POSITIVE_INFINITY;
                    for (AirUnit u : existingAir) nearest = Math.min(nearest, Math.hypot(cx - u.x, cy - u.y));
                    for (SpreadCand p : picked) nearest = Math.min(nearest, Math.hypot(cx - (p.sx + 0.5), cy - (p.sy + 0.5)));
                    if (nearest < 24.0) continue;
                    double totalBonus = (usedLines.contains(c.lineKey) ? 0.0 : 4.0)
                        + (c.ammo == Items.lead || c.ammo == Items.metaglass ? 1.0 : 0.0);
                    double metric = nearest + totalBonus;
                    if (metric > bestSpreadDist) {
                        bestSpreadDist = metric;
                        best = c;
                    }
                }
            }
            if (best == null) break;

            picked.add(best);
            usedGates.add(best.belt);
            usedTiles.add(best.belt);
            claim(Blocks.scatter, best.sx, best.sy, usedTiles);
            usedLines.add(best.lineKey);

            double bx = best.sx + 0.5, by = best.sy + 0.5;
            for (int i = 0; i < uncoveredAssets.size(); i++) {
                AssetPoint a = uncoveredAssets.get(i);
                if (Math.hypot(bx - a.x, by - a.y) <= 26.0) coveredAssets.set(i);
            }
            for (int i = 0; i < exposedRays.size(); i++) {
                AirRay r = exposedRays.get(i);
                if (pointToSegDist(bx, by, r.sx, r.sy, r.ax, r.ay) <= 26.0) coveredRays.set(i);
            }
        }

        if (picked.isEmpty()) {
            return base().put("mode", "belt_aa").put("spread", true)
                .put("error", "no_valid_spread_scatter_site_along_belts");
        }

        // 3. 若核心资源不足导致整批超预算，按贪心顺序自动截断至最大可负担数量
        List<SpreadCand> chosen = new ArrayList<>(picked);
        List<BuildPlan> goals = buildSpreadGoals(chosen);
        if (!state.rules.infiniteResources) {
            while (chosen.size() > 1) {
                BuildTools.BatchResult prev = BuildTools.previewPlans(goals, false);
                if (prev.ok()) break;
                boolean onlyInsufficient = !prev.errors().isEmpty()
                    && prev.errors().stream().allMatch(e -> e.contains("insufficient core resources"));
                if (!onlyInsufficient) break;
                chosen.remove(chosen.size() - 1);
                goals = buildSpreadGoals(chosen);
            }
        }

        Jval stations = newArray();
        Set<Long> finalLines = new HashSet<>();
        int assetsCovered = 0;
        for (SpreadCand c : chosen) {
            stations.add(newArray().add(c.sx).add(c.sy));
            finalLines.add(c.lineKey);
        }
        for (AssetPoint a : uncoveredAssets) {
            for (SpreadCand c : chosen) {
                if (Math.hypot(c.sx + 0.5 - a.x, c.sy + 0.5 - a.y) <= 26.0) {
                    assetsCovered++;
                    break;
                }
            }
        }
        Jval meta = base().put("mode", "belt_aa")
            .put("spread", true)
            .put("auto_selected_belt", true)
            .put("scatter_count", chosen.size())
            .put("belts_used", finalLines.size())
            .put("stations", stations)
            .put("covered_assets_added", assetsCovered);
        return finalizePreview(meta, goals, false, execute);
    }

    private static boolean candFits(SpreadCand c, Set<Tile> usedTiles, Set<Tile> usedGates, Map<Tile, BuildPlan> reserved) {
        if (usedTiles.contains(c.belt)) return false;
        for (int d = 0; d < 4; d++) {
            Tile adj = c.belt.nearby(d);
            if (adj != null && usedGates.contains(adj)) return false;
        }
        return canPlace(Blocks.scatter, c.sx, c.sy, usedTiles, reserved);
    }

    private static List<BuildPlan> buildSpreadGoals(List<SpreadCand> chosen) {
        List<BuildPlan> goals = new ArrayList<>(chosen.size() * 2);
        for (SpreadCand c : chosen) {
            goals.add(new BuildPlan(c.belt.x, c.belt.y, 0, Blocks.underflowGate));
            goals.add(new BuildPlan(c.sx, c.sy, c.rot, Blocks.scatter));
        }
        return goals;
    }

    private static Jval sealWall(JsonValue args) {
        JsonValue arr = args.get("segments");
        if (arr == null || !arr.isArray() || arr.size < 1 || arr.size > 24) {
            throw new IllegalArgumentException("segments must be an array of 1..24 {x1,y1,x2,y2} objects");
        }
        int wallLayers = Args.optInt(args, "wall_layers", 1, 0, 2);
        boolean snap = Args.optBool(args, "snap_to_barrier", true);
        String blockName = Args.optString(args, "block", "copper-wall").trim().toLowerCase(Locale.ROOT);
        Block wallBlock = switch (blockName) {
            case "copper-wall" -> Blocks.copperWall;
            case "copper-wall-large" -> Blocks.copperWallLarge;
            default -> throw new IllegalArgumentException("block must be copper-wall or copper-wall-large");
        };

        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());
        Set<Tile> used = new HashSet<>();
        List<BuildPlan> goals = new ArrayList<>();
        Jval snappedArr = newArray();
        int skippedDrop = 0;

        int w = world.width(), h = world.height();
        for (JsonValue item : arr) {
            Args.checkFields(item, SEAL_FIELDS);
            int x1 = Args.reqInt(item, "x1"), y1 = Args.reqInt(item, "y1");
            int x2 = Args.reqInt(item, "x2"), y2 = Args.reqInt(item, "y2");
            if (world.tile(x1, y1) == null || world.tile(x2, y2) == null) {
                throw new IllegalArgumentException("seal segment outside map");
            }
            if (snap) {
                int[] s1 = hitsBarrier(x1, y1) ? new int[]{x1, y1} : snapOut(x1, y1, x1 - x2, y1 - y2, w, h);
                int[] s2 = hitsBarrier(x2, y2) ? new int[]{x2, y2} : snapOut(x2, y2, x2 - x1, y2 - y1, w, h);
                x1 = s1[0]; y1 = s1[1];
                x2 = s2[0]; y2 = s2[1];
            }
            snappedArr.add(newObject().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2));
            int px = Math.abs(x2 - x1) >= Math.abs(y2 - y1) ? 0 : 1;
            int py = 1 - px;
            for (int layer = 0; layer < wallLayers; layer++) {
                int ox = px * layer * wallBlock.size;
                int oy = py * layer * wallBlock.size;
                for (int[] pt : bresenham(x1 + ox, y1 + oy, x2 + ox, y2 + oy)) {
                    int wx = pt[0], wy = pt[1];
                    Tile t = world.tile(wx, wy);
                    if (t == null || isNaturalBarrier(wx, wy)) continue;
                    if (inDropZone(t)) {
                        skippedDrop++;
                        continue;
                    }
                    if (canPlace(wallBlock, wx, wy, used, reserved)) {
                        goals.add(new BuildPlan(wx, wy, 0, wallBlock));
                        claim(wallBlock, wx, wy, used);
                    }
                }
            }
        }

        if (goals.isEmpty()) {
            return base().put("mode", "seal_wall")
                .put("wall_count", 0)
                .put("skipped_drop_zone", skippedDrop)
                .put("snapped_segments", snappedArr)
                .put("error", skippedDrop > 0 ? "all_wall_sites_in_drop_zone" : "no_wall_tiles_needed");
        }
        return finalizePreview(base().put("mode", "seal_wall")
            .put("block", wallBlock.name)
            .put("wall_layers", wallLayers)
            .put("wall_count", goals.size())
            .put("skipped_drop_zone", skippedDrop)
            .put("snapped_segments", snappedArr), goals, false, Args.optBool(args, "execute", false));
    }

    private static boolean hitsBarrier(int x, int y) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (isNaturalBarrier(x + dx, y + dy)) return true;
            }
        }
        return false;
    }

    private static int[] snapOut(int x, int y, int dirX, int dirY, int w, int h) {
        if (dirX == 0 && dirY == 0) return new int[]{x, y};
        double len = Math.hypot(dirX, dirY);
        double ux = dirX / len, uy = dirY / len;
        int bestX = x, bestY = y;
        for (int s = 1; s <= 8; s++) {
            int nx = Math.max(0, Math.min(w - 1, (int) Math.round(x + ux * s)));
            int ny = Math.max(0, Math.min(h - 1, (int) Math.round(y + uy * s)));
            bestX = nx;
            bestY = ny;
            if (hitsBarrier(nx, ny) || nx == 0 || ny == 0 || nx == w - 1 || ny == h - 1) break;
        }
        return new int[]{bestX, bestY};
    }

    private static List<int[]> bresenham(int x0, int y0, int x1, int y1) {
        List<int[]> out = new ArrayList<>();
        int dx = Math.abs(x1 - x0), dy = Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1, sy = y0 < y1 ? 1 : -1;
        int err = dx - dy, x = x0, y = y0;
        while (true) {
            out.add(new int[]{x, y});
            if (x == x1 && y == y1) break;
            int e2 = 2 * err;
            if (e2 > -dy) { err -= dy; x += sx; }
            if (e2 < dx) { err += dx; y += sy; }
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
        while (!q.isEmpty() && visited < 300) {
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
                } else if ((next.block() == Blocks.underflowGate || next.block() == Blocks.overflowGate) && seen.add(next.pos())) {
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
            boolean isGate = t.block() == Blocks.underflowGate || t.block() == Blocks.overflowGate;
            int backDir = cur.dir >= 0 ? (cur.dir + 2) % 4 : -1;
            for (int d = 0; d < 4; d++) {
                if (isGate) {
                    if (d == backDir) continue;
                } else if (d == t.build.rotation) {
                    continue;
                }
                Tile adj = t.nearby(d);
                if (adj == null || adj.build == null || adj.team() != player.team()) continue;
                int inward = (d + 2) % 4;
                if (adj.block() instanceof Conveyor) {
                    if (adj.build.rotation == inward && seen.add(adj.pos())) q.add(new Node(adj, d));
                } else if (adj.block() instanceof Junction || adj.block() == Blocks.underflowGate || adj.block() == Blocks.overflowGate) {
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

    private static Jval finalizePreview(Jval out, List<BuildPlan> goals, boolean allowMerge, boolean execute) {
        BuildTools.BatchResult preview = BuildTools.previewPlans(goals, allowMerge);
        Jval totalCost = newObject(), missingCost = newObject(), warnings = newArray(), errors = newArray();
        preview.totalCost().forEach(totalCost::put);
        preview.missingCost().forEach(missingCost::put);
        preview.errors().forEach(errors::add);

        boolean batchReady = false;
        if (preview.ok()) {
            if (GameGuards.activeBuilder()) {
                Jval check = ConstructionTask.validatePlans(goals, allowMerge);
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
        if (execute && ok && batchReady) ConstructionTask.attachExecution(out, goals, allowMerge);
        return out;
    }
}
