package mcp.blueprint;

import arc.math.geom.Geometry;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.construction.LogicTemplateConfig;
import mcp.core.Args;
import mcp.core.GameGuards;
import mcp.core.Plans;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Schematic;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.logic.LogicBlock;
import mindustry.world.blocks.production.Pump;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.*;

import static mindustry.Vars.*;

/** [Tools] 统一 blueprint 工具：目录查询、只读预览与自动旋转选址。 */
public final class BlueprintTools {
    private BlueprintTools() {}

    private static final Set<String> FIELDS = Set.of(
        "action", "id", "schematic", "category", "product", "no_titanium",
        "x", "y", "rotation", "radius", "allow_merge", "dry_run", "execute", "auto_supply",
        "template", "processor", "unit", "item", "target_x", "target_y",
        "retreat_pct", "resume_pct", "repair_x", "repair_y", "flag"
    );
    private static final Set<String> CATEGORIES = Set.of("production", "power", "unit", "defense");
    private static final Set<String> LOGIC_WRAPPER_FIELDS = Set.of("action", "processor", "x", "y", "dry_run");
    private static final String INSUFFICIENT = "insufficient core resources";

    public static String handle(JsonValue args) {
        try {
            if (args != null) {
                Args.checkFields(args, FIELDS);
                Args.optBool(args, "dry_run", true);
            }
            String action = Args.optString(args, "action", "list").trim().toLowerCase(Locale.ROOT);
            return switch (action) {
                case "list" -> list(args);
                case "preview" -> preview(args);
                case "find_site" -> findSite(args);
                case "logic_template" -> logicTemplate(args);
                default -> error(action, "action must be list, preview, find_site or logic_template");
            };
        } catch (IllegalArgumentException e) {
            String action = args != null && args.isObject() && args.has("action") && args.get("action").isString()
                ? args.getString("action") : "list";
            return error(action, e.getMessage());
        }
    }

    private static String list(JsonValue args) {
        String category = args != null && args.has("category") ? Args.reqString(args, "category").trim().toLowerCase(Locale.ROOT) : null;
        if (category != null && !category.isEmpty() && !CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("category must be production, power, unit or defense");
        }
        String product = args != null && args.has("product") ? Args.reqString(args, "product") : null;
        Boolean noTitanium = args != null && args.has("no_titanium") ? Args.optBool(args, "no_titanium", false) : null;

        boolean inGame = GameGuards.inGame();
        float mult = inGame ? state.rules.buildCostMultiplier : 1f;
        CoreBuild core = inGame ? GameGuards.activeCore() : null;
        boolean infinite = inGame && state.rules.infiniteResources;

        Jval arr = Jval.newArray();
        List<BlueprintCatalog.Entry> entries = BlueprintCatalog.filter(category, product, noTitanium);
        for (BlueprintCatalog.Entry e : entries) {
            Schematic raw = BlueprintCodec.decodeBase64(e.base64());
            BlueprintCodec.Decoded decoded = BlueprintCodec.prepare(e.id(), e.name(), raw, e.ports(), 0);
            Map<String, Integer> cost = BlueprintCodec.cost(decoded, mult);
            List<String> banned = BlueprintCodec.bannedBlocks(decoded);

            Jval item = Jval.newObject()
                .put("id", e.id())
                .put("name", e.name())
                .put("category", e.category())
                .put("product", e.product())
                .put("width", decoded.width())
                .put("height", decoded.height())
                .put("tile_count", decoded.tiles().size())
                .put("requires_titanium", e.requiresTitanium())
                .put("requires_water", e.requiresWater())
                .put("power_net_per_sec", e.powerNetPerSec())
                .put("estimated_output", e.estimatedOutput())
                .put("notes", e.notes())
                .put("cost", toJvalMap(cost))
                .put("banned_blocks", toJvalList(banned))
                .put("ports", portsJval(decoded.ports(), 0, 0, false));
            if (!inGame) {
                item.put("affordable", Jval.NULL);
            } else {
                boolean affordable = banned.isEmpty() && (infinite || (core != null && canAfford(core, cost)));
                item.put("affordable", affordable);
            }
            arr.add(item);
        }

        return Plans.toJson(Jval.newObject()
            .put("ok", true)
            .put("action", "list")
            .put("in_game", inGame)
            .put("count", entries.size())
            .put("blueprints", arr)
            .put("logic_templates", LogicTemplateConfig.catalogJval()));
    }

    private static String logicTemplate(JsonValue args) {
        if (!GameGuards.inGame()) return error("logic_template", "not in game");
        Args.requireObject(args);
        int x = Args.reqInt(args, "x");
        int y = Args.reqInt(args, "y");
        if (world.tile(x, y) == null) return error("logic_template", "coordinates out of bounds");
        String procName = Args.optString(args, "processor", "micro-processor").trim().toLowerCase(Locale.ROOT);
        Block procBlock = switch (procName) {
            case "micro-processor" -> Blocks.microProcessor;
            case "logic-processor" -> Blocks.logicProcessor;
            default -> throw new IllegalArgumentException("processor must be micro-processor or logic-processor");
        };
        if (state.rules.isBanned(procBlock)) return error("logic_template", "banned block: " + procBlock.name);

        var compiled = LogicTemplateConfig.compile(args, procBlock, x, y, LOGIC_WRAPPER_FIELDS);
        BuildPlan bp = new BuildPlan(x, y, 0, procBlock, compiled.configBytes());
        BuildTools.BatchResult preview = BuildTools.previewPlans(List.of(bp), false);
        List<String> errors = new ArrayList<>(preview.errors());
        boolean batchReady = false;
        if (preview.ok()) {
            if (GameGuards.activeBuilder()) {
                Jval taskCheck = ConstructionTask.validatePlans(List.of(bp), false);
                if (taskCheck.getBool("ok", false)) batchReady = true;
                else errors.add(taskCheck.getString("error", "construction validation failed"));
            }
        }
        Jval planObj = Jval.newObject()
            .put("x", x)
            .put("y", y)
            .put("block", procBlock.name)
            .put("rotation", 0)
            .put("config_logic", compiled.descriptor());
        Jval out = Jval.newObject()
            .put("ok", errors.isEmpty())
            .put("action", "logic_template")
            .put("dry_run", true)
            .put("queued", 0)
            .put("template", compiled.template())
            .put("processor", procBlock.name)
            .put("flag", compiled.flag())
            .put("instruction_count", compiled.instructionCount())
            .put("ipt", ((LogicBlock) procBlock).instructionsPerTick)
            .put("batch_ready", batchReady)
            .put("total_cost", toJvalMap(preview.totalCost()))
            .put("missing_cost", toJvalMap(preview.missingCost()))
            .put("errors", toJvalList(errors))
            .put("plans", Jval.newArray().add(planObj));
        return Plans.toJson(out);
    }

    private static String preview(JsonValue args) {
        if (!GameGuards.inGame()) return error("preview", "not in game");
        Args.requireObject(args);
        ResolvedInput input = resolveInput(args);
        int ox = Args.reqInt(args, "x");
        int oy = Args.reqInt(args, "y");
        int rotation = Args.optInt(args, "rotation", 0, 0, 3);
        boolean allowMerge = Args.optBool(args, "allow_merge", false);
        boolean execute = Args.optBool(args, "execute", false);

        BlueprintCodec.Decoded decoded = BlueprintCodec.prepare(
            input.id, input.name, input.schematic, input.ports, rotation
        );
        return Plans.toJson(evaluatePlacement(decoded, ox, oy, rotation, allowMerge, "preview", null, 0, execute, null, false));
    }

    private static String findSite(JsonValue args) {
        if (!GameGuards.inGame()) return error("find_site", "not in game");
        Args.requireObject(args);
        ResolvedInput input = resolveInput(args);
        if ("defense".equals(input.category)) {
            if (!args.has("x") || !args.has("y")) {
                throw new IllegalArgumentException(
                    "defense blueprints require explicit front-line x,y coordinates (never default to core)");
            }
            if (!args.has("rotation")) {
                throw new IllegalArgumentException(
                    "defense blueprints require explicit rotation (0=east, 1=north, 2=west, 3=south) facing enemy approach");
            }
        }

        int cx, cy;
        if (args.has("x") || args.has("y")) {
            cx = Args.reqInt(args, "x");
            cy = Args.reqInt(args, "y");
            if (world.tile(cx, cy) == null) throw new IllegalArgumentException("coordinates outside map");
        } else {
            CoreBuild core = GameGuards.activeCore();
            if (core != null) {
                cx = core.tileX();
                cy = core.tileY();
            } else if (player.unit() != null) {
                cx = player.unit().tileX();
                cy = player.unit().tileY();
            } else {
                throw new IllegalArgumentException("x and y required when no core or unit is available");
            }
        }
        int radius = Args.optInt(args, "radius", 24, 1, 40);
        boolean allowMerge = Args.optBool(args, "allow_merge", false);
        boolean execute = Args.optBool(args, "execute", false);
        boolean isCoalWaterPower = input.id != null && input.id.startsWith("steam_coal_");
        boolean autoSupply = Args.optBool(args, "auto_supply", isCoalWaterPower);
        boolean autoSelectedSite = false;
        int[] rotations = args.has("rotation")
            ? new int[]{Args.optInt(args, "rotation", 0, 0, 3)}
            : new int[]{0, 1, 2, 3};

        List<PreparedRot> variants = new ArrayList<>(rotations.length);
        for (int rot : rotations) {
            BlueprintCodec.Decoded d = BlueprintCodec.prepare(input.id, input.name, input.schematic, input.ports, rot);
            List<String> banned = BlueprintCodec.bannedBlocks(d);
            if (!banned.isEmpty()) {
                return error("find_site", "banned or unbuildable block(s): " + String.join(", ", banned));
            }
            variants.add(new PreparedRot(rot, d));
        }

        Map<Tile, BuildPlan> reserved = Plans.reservations(player.unit());
        List<Tile> spawns = spawner == null ? List.of() : collectTiles(spawner.getSpawns());
        boolean hasBuilder = GameGuards.activeBuilder();
        int checked = 0;

        if (isCoalWaterPower && !args.has("x") && !args.has("y")) {
            autoSelectedSite = true;
            List<int[]> waterAnchors = findSafeCoalWaterAnchors(spawns);
            SiteCandidate bestPartialFuel = null;
            SiteCandidate bestWaterOnly = null;
            for (int[] anchor : waterAnchors) {
                for (PreparedRot v : variants) {
                    BlueprintCodec.Decoded d = v.decoded;
                    int ox = anchor[0] - d.width() / 2;
                    int oy = anchor[1] - d.height() / 2;
                    if (!boundsOk(ox, oy, d.width(), d.height())) continue;
                    checked++;
                    if (!fastCheck(d, ox, oy, reserved, spawns)) continue;
                    if (portTier(d, ox, oy) != 0) continue;

                    List<BuildPlan> worldPlans = BlueprintCodec.toWorldPlans(d, ox, oy);
                    if (autoSupply) {
                        BlueprintFuelSupply.Result fuel = BlueprintFuelSupply.attachCoal(d, ox, oy, worldPlans, reserved);
                        if (fuel.supplied()) {
                            List<BuildPlan> combined = new ArrayList<>(worldPlans.size() + fuel.extraPlans().size());
                            combined.addAll(worldPlans);
                            combined.addAll(fuel.extraPlans());
                            boolean effMerge = allowMerge || fuel.allowMerge();
                            BuildTools.BatchResult preview = BuildTools.previewPlans(combined, effMerge);
                            if (isAcceptableForSite(preview)) {
                                if (!hasBuilder || !preview.ok() || ConstructionTask.validatePlans(combined, effMerge).getBool("ok", false)) {
                                    SiteCandidate hit = new SiteCandidate(d, ox, oy, v.rotation, preview, fuel);
                                    if (fuel.fullFuel()) {
                                        return Plans.toJson(evaluateCandidate(hit, effMerge, checked, false, execute, true));
                                    }
                                    if (bestPartialFuel == null || fuel.coalRate() > bestPartialFuel.fuel.coalRate()) {
                                        bestPartialFuel = hit;
                                    }
                                }
                            }
                        }
                    }
                    if (bestWaterOnly == null) {
                        BuildTools.BatchResult preview = BuildTools.previewPlans(worldPlans, allowMerge);
                        if (isAcceptableForSite(preview)
                            && (!hasBuilder || !preview.ok() || ConstructionTask.validatePlans(worldPlans, allowMerge).getBool("ok", false))) {
                            bestWaterOnly = new SiteCandidate(d, ox, oy, v.rotation, preview, null);
                        }
                    }
                }
            }
            if (bestPartialFuel != null) {
                boolean effMerge = allowMerge || bestPartialFuel.fuel.allowMerge();
                Jval res = evaluateCandidate(bestPartialFuel, effMerge, checked, false, execute, true);
                res.get("warnings").asArray().add(Jval.valueOf(
                    "partial coal supply: " + Math.round(bestPartialFuel.fuel.coalRate() * 100.0) / 100.0
                        + "/" + Math.round(bestPartialFuel.fuel.targetRate() * 100.0) / 100.0 + " coal/s"));
                return Plans.toJson(res);
            }
            if (bestWaterOnly != null) {
                return Plans.toJson(evaluateCandidate(bestWaterOnly, allowMerge, checked, false, execute, true));
            }
        }

        int r2 = radius * radius;
        // 预生成按中心距离递增的相对偏移，保证首个 Tier 0 命中即最近可行解。
        List<int[]> offsets = new ArrayList<>((2 * radius + 1) * (2 * radius + 1));
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dy * dy <= r2) offsets.add(new int[]{dx, dy});
            }
        }
        offsets.sort(Comparator.comparingInt(o -> o[0] * o[0] + o[1] * o[1]));

        SiteCandidate fallback = null;
        for (int[] off : offsets) {
            int centerTx = cx + off[0];
            int centerTy = cy + off[1];
            for (PreparedRot v : variants) {
                BlueprintCodec.Decoded d = v.decoded;
                int ox = centerTx - d.width() / 2;
                int oy = centerTy - d.height() / 2;
                if (!boundsOk(ox, oy, d.width(), d.height())) continue;
                checked++;
                if (!fastCheck(d, ox, oy, reserved, spawns)) continue;
                int tier = portTier(d, ox, oy);
                if (tier < 0) continue;

                List<BuildPlan> worldPlans = BlueprintCodec.toWorldPlans(d, ox, oy);
                BuildTools.BatchResult preview = BuildTools.previewPlans(worldPlans, allowMerge);
                if (!isAcceptableForSite(preview)) continue;
                if (hasBuilder && preview.ok()) {
                    Jval taskCheck = ConstructionTask.validatePlans(worldPlans, allowMerge);
                    if (!taskCheck.getBool("ok", false)) continue;
                }
                BlueprintFuelSupply.Result fuel = null;
                boolean effMerge = allowMerge;
                if (autoSupply && isCoalWaterPower) {
                    BlueprintFuelSupply.Result attempt = BlueprintFuelSupply.attachCoal(d, ox, oy, worldPlans, reserved);
                    fuel = attempt;
                    if (attempt.supplied()) {
                        List<BuildPlan> combined = new ArrayList<>(worldPlans.size() + attempt.extraPlans().size());
                        combined.addAll(worldPlans);
                        combined.addAll(attempt.extraPlans());
                        effMerge = allowMerge || attempt.allowMerge();
                        preview = BuildTools.previewPlans(combined, effMerge);
                    }
                }
                SiteCandidate hit = new SiteCandidate(d, ox, oy, v.rotation, preview, fuel);
                if (tier == 0) {
                    return Plans.toJson(evaluateCandidate(hit, effMerge, checked, false, execute, autoSelectedSite));
                }
                if (fallback == null) fallback = hit;
            }
        }

        if (fallback != null) {
            boolean effMerge = allowMerge || (fallback.fuel != null && fallback.fuel.allowMerge());
            return Plans.toJson(evaluateCandidate(fallback, effMerge, checked, true, execute, autoSelectedSite));
        }
        return Plans.toJson(Jval.newObject()
            .put("ok", false)
            .put("action", "find_site")
            .put("dry_run", true)
            .put("queued", 0)
            .put("site_found", false)
            .put("batch_ready", false)
            .put("candidates_checked", checked)
            .put("plans", Jval.newArray())
            .put("error", "no valid site found within radius " + radius));
    }

    private static List<int[]> findSafeCoalWaterAnchors(List<Tile> spawns) {
        int w = world.width(), h = world.height();
        CoreBuild core = GameGuards.activeCore();
        int refX = core != null ? core.tileX() : w / 2;
        int refY = core != null ? core.tileY() : h / 2;
        boolean[] seen = new boolean[w * h];
        List<int[]> coals = new ArrayList<>();
        int[] dx4 = {1, -1, 0, 0}, dy4 = {0, 0, 1, -1};
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                if (seen[idx]) continue;
                Tile st = world.tile(x, y);
                if (st == null || st.overlay() != Blocks.oreCoal || st.solid()) continue;
                seen[idx] = true;
                ArrayDeque<Tile> q = new ArrayDeque<>();
                q.add(st);
                long sx = 0, sy = 0;
                int cnt = 0;
                while (!q.isEmpty()) {
                    Tile c = q.remove();
                    cnt++; sx += c.x; sy += c.y;
                    for (int d = 0; d < 4; d++) {
                        int nx = c.x + dx4[d], ny = c.y + dy4[d];
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                        int ni = ny * w + nx;
                        if (seen[ni]) continue;
                        Tile nt = world.tile(nx, ny);
                        if (nt != null && nt.overlay() == Blocks.oreCoal && !nt.solid()) {
                            seen[ni] = true;
                            q.add(nt);
                        }
                    }
                }
                if (cnt >= 6) {
                    int mx = (int) Math.round((double) sx / cnt), my = (int) Math.round((double) sy / cnt);
                    Tile mt = world.tile(mx, my);
                    if (mt != null && !inDropZone(mt, spawns)) coals.add(new int[]{mx, my});
                }
            }
        }
        // 陆地与浅水步行距离场：区分真正近核安全岸线与隔海直距近但需长途绕行的敌侧海岸。
        List<int[]> coreSeeds = new ArrayList<>();
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                int sx = refX + dx, sy = refY + dy;
                if (sx >= 0 && sy >= 0 && sx < w && sy < h && walkPassable(sx, sy)) {
                    coreSeeds.add(new int[]{sx, sy});
                }
            }
        }
        int[] walkCore = walkBfs(coreSeeds, w, h);
        List<int[]> spawnSeeds = new ArrayList<>();
        for (Tile sp : spawns) {
            if (sp == null) continue;
            if (walkPassable(sp.x, sp.y)) {
                spawnSeeds.add(new int[]{sp.x, sp.y});
            } else {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int sx = sp.x + dx, sy = sp.y + dy;
                        if (sx >= 0 && sy >= 0 && sx < w && sy < h && walkPassable(sx, sy)) {
                            spawnSeeds.add(new int[]{sx, sy});
                        }
                    }
                }
            }
        }
        int[] walkSpawn = walkBfs(spawnSeeds, w, h);

        record Cand(int x, int y, double score) {}
        List<Cand> cands = new ArrayList<>();
        Set<Long> added = new HashSet<>();
        for (int[] co : coals) {
            int minX = Math.max(0, co[0] - 36), maxX = Math.min(w - 1, co[0] + 36);
            int minY = Math.max(0, co[1] - 36), maxY = Math.min(h - 1, co[1] + 36);
            for (int y = minY; y <= maxY; y += 2) {
                for (int x = minX; x <= maxX; x += 2) {
                    Tile t = world.tile(x, y);
                    if (t == null || t.solid() || t.floor().isDeep() || t.floor().liquidDrop != Liquids.water) continue;
                    if (!GameGuards.insideLimits(t) || !GameGuards.visible(t) || inDropZone(t, spawns)) continue;
                    int idx = y * w + x;
                    int dcWalk = walkCore[idx];
                    if (dcWalk < 0) continue;
                    double dc = Math.hypot(x - co[0], y - co[1]);
                    if (dc > 36.0) continue;
                    long k = ((long) y << 16) | x;
                    if (!added.add(k)) continue;
                    double penalty = (!spawns.isEmpty() && walkSpawn[idx] >= 0 && walkSpawn[idx] < dcWalk + 20)
                        ? 500.0 : 0.0;
                    cands.add(new Cand(x, y, dc * 1.5 + dcWalk * 0.8 + penalty));
                }
            }
        }
        cands.sort(Comparator.comparingDouble(Cand::score));
        List<int[]> out = new ArrayList<>(Math.min(48, cands.size()));
        for (int i = 0; i < Math.min(48, cands.size()); i++) out.add(new int[]{cands.get(i).x, cands.get(i).y});
        return out;
    }

    private static boolean walkPassable(int x, int y) {
        Tile t = world.tile(x, y);
        return !(t == null || t.solid() || (t.block() != Blocks.air && t.build == null) || t.floor().isDeep());
    }

    private static int[] walkBfs(List<int[]> seeds, int w, int h) {
        int[] dist = new int[w * h];
        Arrays.fill(dist, -1);
        if (seeds.isEmpty()) return dist;
        int[] q = new int[w * h];
        int head = 0, tail = 0;
        for (int[] s : seeds) {
            int p = s[1] * w + s[0];
            if (dist[p] == -1) {
                dist[p] = 0;
                q[tail++] = p;
            }
        }
        int[] dx4 = {1, -1, 0, 0}, dy4 = {0, 0, 1, -1};
        while (head < tail) {
            int cur = q[head++];
            int ux = cur % w, uy = cur / w;
            int nd = dist[cur] + 1;
            for (int d = 0; d < 4; d++) {
                int nx = ux + dx4[d], ny = uy + dy4[d];
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int np = ny * w + nx;
                if (dist[np] != -1 || !walkPassable(nx, ny)) continue;
                dist[np] = nd;
                q[tail++] = np;
            }
        }
        return dist;
    }

    private static Jval evaluatePlacement(
        BlueprintCodec.Decoded d,
        int ox,
        int oy,
        int rotation,
        boolean allowMerge,
        String action,
        BuildTools.BatchResult cachedPreview,
        int candidatesChecked,
        boolean execute,
        BlueprintFuelSupply.Result fuel,
        boolean autoSelectedSite
    ) {
        List<String> warnings = new ArrayList<>(d.warnings());
        List<String> errors = new ArrayList<>();
        List<String> banned = BlueprintCodec.bannedBlocks(d);
        if (!banned.isEmpty()) {
            errors.add("banned or unbuildable block(s): " + String.join(", ", banned));
        }

        List<BuildPlan> worldPlans = BlueprintCodec.toWorldPlans(d, ox, oy);
        if (fuel != null && fuel.supplied()) {
            worldPlans = new ArrayList<>(worldPlans);
            worldPlans.addAll(fuel.extraPlans());
        }
        List<Tile> spawns = spawner == null ? List.of() : collectTiles(spawner.getSpawns());
        boolean outOfBounds = false;
        boolean outsideLimits = false;
        boolean invisible = false;
        int dropZoneTiles = 0;
        int dryPumps = 0;

        for (BuildPlan plan : worldPlans) {
            Tile anchor = world.tile(plan.x, plan.y);
            if (anchor == null) {
                outOfBounds = true;
                continue;
            }
            boolean isPump = plan.block instanceof Pump;
            int off = plan.block.sizeOffset;
            int endOff = off + plan.block.size - 1;
            for (int dy = off; dy <= endOff; dy++) {
                for (int dx = off; dx <= endOff; dx++) {
                    Tile t = world.tile(plan.x + dx, plan.y + dy);
                    if (t == null) {
                        outOfBounds = true;
                        continue;
                    }
                    if (!GameGuards.insideLimits(t)) outsideLimits = true;
                    if (!GameGuards.visible(t)) invisible = true;
                    if (inDropZone(t, spawns)) dropZoneTiles++;
                    if (isPump && (t.floor().liquidDrop != Liquids.water || t.floor().isDeep())) {
                        dryPumps++;
                    }
                }
            }
        }
        if (outOfBounds) errors.add("blueprint extends outside map");
        if (outsideLimits) errors.add("blueprint extends outside map limits");
        if (invisible) errors.add("blueprint covers fogged or hidden tiles");
        if (dropZoneTiles > 0) warnings.add(dropZoneTiles + " tile(s) inside enemy drop zone");
        if (dryPumps > 0) warnings.add(dryPumps + " pump tile(s) not on shallow water");
        boolean coalSupplied = fuel != null && fuel.supplied();
        int inputPortsToConnect = 0;
        for (BlueprintCatalog.Port p : d.ports()) {
            if ("input".equals(p.role())) {
                if (coalSupplied && "coal".equals(p.resource()) && "item".equals(p.kind())) continue;
                inputPortsToConnect++;
            }
        }
        if (inputPortsToConnect > 0) {
            warnings.add(inputPortsToConnect
                + " input port(s) require immediate conveyor/conduit/power connection before this blueprint operates");
        }

        Map<String, Integer> totalCost = BlueprintCodec.cost(d, state.rules.buildCostMultiplier);
        Map<String, Integer> missingCost = new LinkedHashMap<>();
        boolean batchReady = false;
        if (errors.isEmpty()) {
            BuildTools.BatchResult preview = cachedPreview != null
                ? cachedPreview : BuildTools.previewPlans(worldPlans, allowMerge);
            totalCost = preview.totalCost();
            missingCost = preview.missingCost();
            errors.addAll(preview.errors());
            if (preview.ok()) {
                if (GameGuards.activeBuilder()) {
                    Jval taskCheck = ConstructionTask.validatePlans(worldPlans, allowMerge);
                    if (taskCheck.getBool("ok", false)) {
                        batchReady = true;
                    } else {
                        errors.add(taskCheck.getString("error", "construction validation failed"));
                    }
                } else {
                    warnings.add("no active builder; validate_plan skipped");
                }
            }
        }

        Jval plansArr = Jval.newArray();
        for (BuildPlan bp : worldPlans) plansArr.add(Plans.toJval(bp));

        Jval bounds = Jval.newObject()
            .put("min_x", ox)
            .put("min_y", oy)
            .put("max_x", ox + d.width() - 1)
            .put("max_y", oy + d.height() - 1);

        boolean ok = errors.isEmpty();
        Jval out = Jval.newObject()
            .put("ok", ok)
            .put("action", action)
            .put("dry_run", true)
            .put("queued", 0);
        Plans.putNullable(out, "id", d.id());
        out.put("name", d.name())
            .put("x", ox)
            .put("y", oy)
            .put("rotation", rotation)
            .put("width", d.width())
            .put("height", d.height())
            .put("bounds", bounds)
            .put("allow_merge", allowMerge)
            .put("batch_ready", batchReady)
            .put("dry_pumps", dryPumps)
            .put("drop_zone_tiles", dropZoneTiles)
            .put("input_ports_to_connect", inputPortsToConnect)
            .put("warnings", toJvalList(warnings))
            .put("errors", toJvalList(errors))
            .put("total_cost", toJvalMap(totalCost))
            .put("missing_cost", toJvalMap(missingCost))
            .put("ports", portsJval(d.ports(), ox, oy, true))
            .put("plans", plansArr);
        if ("find_site".equals(action)) {
            out.put("site_found", true).put("candidates_checked", candidatesChecked);
            if (autoSelectedSite) out.put("auto_selected_site", true);
            if (fuel != null) {
                out.put("coal_supplied", fuel.supplied()).put("coal_drills", fuel.drills())
                    .put("coal_rate_per_sec", Math.round(fuel.coalRate() * 100.0) / 100.0)
                    .put("coal_full_supply", fuel.fullFuel());
                if (fuel.drillBlock() != null) out.put("coal_drill_block", fuel.drillBlock());
                if (fuel.reason() != null) out.put("coal_supply_reason", fuel.reason());
            }
            if (ok) {
                Jval nextSteps = Jval.newArray();
                for (BlueprintCatalog.Port p : d.ports()) {
                    if (!"input".equals(p.role())) continue;
                    if (coalSupplied && "coal".equals(p.resource()) && "item".equals(p.kind())) continue;
                    int px = ox + p.x(), py = oy + p.y();
                    int tx = px + Geometry.d4x(p.dir()), ty = py + Geometry.d4y(p.dir());
                    if ("liquid".equals(p.kind())) {
                        nextSteps.add("route_conduit(from_x=<pump_x>,from_y=<pump_y>,to_x=" + tx + ",to_y=" + ty + ",allow_bridges=true)");
                    } else if ("item".equals(p.kind())) {
                        nextSteps.add("route_conveyor(from_x=<" + p.resource() + "_source_x>,from_y=<" + p.resource() + "_source_y>,to_x=" + tx + ",to_y=" + ty + ",allow_bridges=true)");
                    } else if ("power".equals(p.kind())) {
                        nextSteps.add("plan_power_link(x=" + tx + ",y=" + ty + ")");
                    }
                }
                if (d.id() != null && d.id().startsWith("unit_")) {
                    nextSteps.add("after unit spawns, call command_units(action=set_command,command=mine for mono or rebuild for poly)");
                }
                out.put("next_steps", nextSteps);
            }
        }
        if (execute && ok && batchReady) ConstructionTask.attachExecution(out, worldPlans, allowMerge);
        return out;
    }

    private static Jval evaluateCandidate(
        SiteCandidate hit, boolean allowMerge, int checked, boolean partialPorts, boolean execute, boolean autoSelectedSite
    ) {
        Jval out = evaluatePlacement(
            hit.decoded, hit.ox, hit.oy, hit.rotation, allowMerge, "find_site", hit.preview, checked, execute, hit.fuel, autoSelectedSite
        );
        if (partialPorts) {
            out.get("warnings").asArray().add(Jval.valueOf("only a subset of output ports are unobstructed"));
        }
        return out;
    }

    private static boolean boundsOk(int ox, int oy, int w, int h) {
        if (world == null) return false;
        if (ox < 0 || oy < 0 || ox + w > world.width() || oy + h > world.height()) return false;
        for (int y = oy; y < oy + h; y++) {
            for (int x = ox; x < ox + w; x++) {
                Tile t = world.tile(x, y);
                if (t == null || !GameGuards.insideLimits(t)) return false;
            }
        }
        return true;
    }

    private static boolean fastCheck(
        BlueprintCodec.Decoded d,
        int ox,
        int oy,
        Map<Tile, BuildPlan> reserved,
        List<Tile> spawns
    ) {
        for (BlueprintCodec.TileSpec spec : d.tiles()) {
            int wx = ox + spec.x();
            int wy = oy + spec.y();
            if (!Build.validPlace(spec.block(), player.team(), wx, wy, spec.rotation())) return false;
            boolean isPump = spec.block() instanceof Pump;
            int off = spec.block().sizeOffset;
            int endOff = off + spec.block().size - 1;
            for (int dy = off; dy <= endOff; dy++) {
                for (int dx = off; dx <= endOff; dx++) {
                    Tile t = world.tile(wx + dx, wy + dy);
                    if (t == null || !GameGuards.visible(t) || reserved.containsKey(t) || inDropZone(t, spawns)
                        || (t.build != null && t.team() == player.team())) {
                        return false;
                    }
                    if (isPump && (t.floor().liquidDrop != Liquids.water || t.floor().isDeep())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static int portTier(BlueprintCodec.Decoded d, int ox, int oy) {
        if (d.ports().isEmpty()) return 0;
        boolean allClear = true;
        boolean hasOutput = false;
        boolean anyOutputClear = false;
        for (BlueprintCatalog.Port p : d.ports()) {
            Tile t = world.tile(ox + p.x(), oy + p.y());
            boolean clear = t != null && GameGuards.insideLimits(t) && !t.solid() && !t.floor().isDeep();
            if ("output".equals(p.role())) {
                hasOutput = true;
                if (clear) anyOutputClear = true;
                else allClear = false;
            } else {
                if (!clear) return -1;
            }
        }
        if (allClear) return 0;
        return hasOutput && anyOutputClear ? 1 : -1;
    }

    private static boolean isAcceptableForSite(BuildTools.BatchResult preview) {
        if (preview.ok()) return true;
        return preview.errors().size() == 1 && INSUFFICIENT.equals(preview.errors().get(0));
    }

    private static boolean inDropZone(Tile t, List<Tile> spawns) {
        float limit = state.rules.dropZoneRadius + tilesize;
        for (Tile spawn : spawns) {
            if (t.within(spawn, limit)) return true;
        }
        return false;
    }

    private static List<Tile> collectTiles(Iterable<Tile> seq) {
        if (seq == null) return List.of();
        List<Tile> out = new ArrayList<>();
        for (Tile t : seq) if (t != null) out.add(t);
        return out;
    }

    private static boolean canAfford(CoreBuild core, Map<String, Integer> cost) {
        for (var entry : cost.entrySet()) {
            Item item = content.items().find(i -> i.name.equals(entry.getKey()));
            if (item == null || core.items.get(item) < entry.getValue()) return false;
        }
        return true;
    }

    private static ResolvedInput resolveInput(JsonValue args) {
        boolean hasId = args.has("id");
        boolean hasSchem = args.has("schematic");
        if (hasId == hasSchem) {
            throw new IllegalArgumentException("specify exactly one of id or schematic");
        }
        if (hasId) {
            String id = Args.reqString(args, "id");
            BlueprintCatalog.Entry entry = BlueprintCatalog.find(id);
            if (entry == null) throw new IllegalArgumentException("unknown blueprint id: " + id);
            return new ResolvedInput(entry.id(), entry.name(), entry.category(),
                BlueprintCodec.decodeBase64(entry.base64()), entry.ports());
        }
        String raw = Args.reqString(args, "schematic");
        Schematic schematic = BlueprintCodec.decodeBase64(raw);
        return new ResolvedInput(null, schematic.name(), null, schematic, List.of());
    }

    private static Jval portsJval(List<BlueprintCatalog.Port> ports, int ox, int oy, boolean worldCoords) {
        Jval arr = Jval.newArray();
        for (BlueprintCatalog.Port p : ports) {
            int px = ox + p.x();
            int py = oy + p.y();
            Jval obj = Jval.newObject()
                .put("role", p.role())
                .put("resource", p.resource())
                .put("kind", p.kind())
                .put("x", px)
                .put("y", py)
                .put("dir", p.dir());
            if (worldCoords && "input".equals(p.role())) {
                obj.put("target_x", px + Geometry.d4x(p.dir()))
                    .put("target_y", py + Geometry.d4y(p.dir()));
            }
            arr.add(obj);
        }
        return arr;
    }

    private static Jval toJvalMap(Map<String, Integer> map) {
        Jval obj = Jval.newObject();
        map.forEach(obj::put);
        return obj;
    }

    private static Jval toJvalList(List<String> list) {
        Jval arr = Jval.newArray();
        list.forEach(arr::add);
        return arr;
    }

    private static String error(String action, String message) {
        Jval out = Jval.newObject()
            .put("ok", false)
            .put("action", action)
            .put("dry_run", true)
            .put("queued", 0)
            .put("batch_ready", false)
            .put("plans", Jval.newArray());
        Plans.putNullable(out, "error", message);
        return Plans.toJson(out);
    }

    private record ResolvedInput(String id, String name, String category, Schematic schematic, List<BlueprintCatalog.Port> ports) {}
    private record PreparedRot(int rotation, BlueprintCodec.Decoded decoded) {}
    private record SiteCandidate(
        BlueprintCodec.Decoded decoded, int ox, int oy, int rotation,
        BuildTools.BatchResult preview, BlueprintFuelSupply.Result fuel
    ) {}
}
