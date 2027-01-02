package mcp.blueprint;

import arc.math.geom.Geometry;
import arc.math.geom.Point2;
import arc.struct.Seq;
import arc.struct.StringMap;
import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.game.Schematic;
import mindustry.game.Schematic.Stile;
import mindustry.game.Schematics;
import mindustry.gen.Groups;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.GenericCrafter.GenericCrafterBuild;

import java.util.*;

import static mindustry.Vars.*;

/** [Test] 校验内置 16 套蓝图四向合法性、端口对齐、自定义 Base64 清洗、选址与真实无头仿真。 */
public final class BlueprintTest {
    private BlueprintTest() {}

    private static final JsonReader JSON = new JsonReader();

    public static void run() {
        testCatalogAndFilters();
        testAllBlueprintsAllRotations();
        testCustomBase64AndSafety();
        testFindSiteCoastAndObstacles();
        testSteamCoalAutoSupply();
        testSteamCoalPrefersFullFuelSite();
        testSimulations();
        System.out.println("BlueprintTest OK");
    }

    private static void setupFlat(int w, int h, boolean water) {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(w, h, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor((water ? Blocks.water : Blocks.stone).asFloor());
        });
        state.set(GameState.State.playing);
        state.rules.infiniteResources = false;
        state.rules.limitMapArea = false;
        state.rules.fog = false;
        world.tile(2, 2).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 4000);
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private static void setupCoastline() {
        if (!player.dead()) player.unit().remove();
        player.team().cores().clear();
        world.loadGenerator(44, 44, tiles -> {
            tiles.fill();
            for (var t : tiles) {
                t.setFloor((t.y <= 14 ? Blocks.water : Blocks.stone).asFloor());
            }
        });
        state.set(GameState.State.playing);
        state.rules.infiniteResources = false;
        state.rules.limitMapArea = false;
        state.rules.fog = false;
        world.tile(2, 20).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 4000);
        spawner.reset();
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private static Jval call(String json) {
        return Jval.read(BlueprintTools.handle(JSON.parse(json)));
    }

    private static void testCatalogAndFilters() {
        Jval all = call("{\"action\":\"list\"}");
        check(all.getBool("ok", false) && all.getInt("count", -1) == 21, "expected 21 blueprints: " + all);

        Jval noTi = call("{\"action\":\"list\",\"no_titanium\":true}");
        check(noTi.getBool("ok", false) && noTi.getInt("count", -1) == 14, "expected 14 no-titanium blueprints: " + noTi);
        for (Jval bp : noTi.get("blueprints").asArray()) {
            check(!bp.getBool("requires_titanium", true), "titanium blueprint leaked into no_titanium filter: " + bp);
        }

        Jval power = call("{\"action\":\"list\",\"category\":\"power\"}");
        check(power.getBool("ok", false) && power.getInt("count", -1) == 3, "expected 3 power blueprints: " + power);

        Jval units = call("{\"action\":\"list\",\"category\":\"unit\"}");
        check(units.getBool("ok", false) && units.getInt("count", -1) == 3, "expected 3 unit blueprints: " + units);

        Jval defense = call("{\"action\":\"list\",\"category\":\"defense\"}");
        check(defense.getBool("ok", false) && defense.getInt("count", -1) == 2, "expected 2 defense blueprints: " + defense);

        Jval silicon = call("{\"action\":\"list\",\"product\":\"silicon\"}");
        check(silicon.getBool("ok", false) && silicon.getInt("count", -1) == 4, "expected 4 silicon blueprints: " + silicon);
        Set<String> ids = new HashSet<>();
        for (Jval bp : silicon.get("blueprints").asArray()) ids.add(bp.getString("id", ""));
        check(ids.equals(Set.of("silicon_2", "silicon_4", "silicon_6", "silicon_8")), "bad silicon ids: " + ids);

        Jval badCat = call("{\"action\":\"list\",\"category\":\"invalid\"}");
        check(!badCat.getBool("ok", false), "invalid category must fail");
    }

    private static void testAllBlueprintsAllRotations() {
        for (BlueprintCatalog.Entry entry : BlueprintCatalog.all()) {
            for (int rot = 0; rot < 4; rot++) {
                setupFlat(48, 48, entry.requiresWater());
                Jval res = call("{\"action\":\"preview\",\"id\":\"" + entry.id()
                    + "\",\"x\":14,\"y\":14,\"rotation\":" + rot + ",\"dry_run\":false}");
                String ctx = entry.id() + " rot=" + rot + " -> " + res;
                check(res.getBool("ok", false), "preview failed: " + ctx);
                check(res.getBool("dry_run", false), "must stay dry_run: " + ctx);
                check(res.getInt("queued", -1) == 0, "must not queue: " + ctx);
                check(res.getBool("batch_ready", false), "must be batch_ready: " + ctx);
                check(res.getInt("dry_pumps", -1) == 0, "unexpected dry pumps: " + ctx);
                check(res.get("plans").asArray().size > 0, "empty plans: " + ctx);
                check(player.unit().plans.isEmpty(), "preview mutated builder queue: " + ctx);

                Jval bounds = res.get("bounds");
                int minX = bounds.getInt("min_x", -1);
                int minY = bounds.getInt("min_y", -1);
                int maxX = bounds.getInt("max_x", -1);
                int maxY = bounds.getInt("max_y", -1);
                int w = res.getInt("width", 0);
                int h = res.getInt("height", 0);
                check(maxX - minX + 1 == w && maxY - minY + 1 == h, "bounds mismatch: " + ctx);

                // 验证每个端口紧贴蓝图外缘且方向严格指向内/外。
                for (Jval p : res.get("ports").asArray()) {
                    String role = p.getString("role", "");
                    int px = p.getInt("x", -999);
                    int py = p.getInt("y", -999);
                    int dir = p.getInt("dir", -1);
                    check(dir >= 0 && dir <= 3, "bad port dir: " + ctx);
                    int dx = Geometry.d4x(dir), dy = Geometry.d4y(dir);
                    int adjX = "input".equals(role) ? px + dx : px - dx;
                    int adjY = "input".equals(role) ? py + dy : py - dy;
                    check(adjX >= minX && adjX <= maxX && adjY >= minY && adjY <= maxY,
                        "port detached from bounds (" + px + "," + py + " dir=" + dir + "): " + ctx);
                    check(px < minX || px > maxX || py < minY || py > maxY,
                        "port overlapped inside bounds (" + px + "," + py + "): " + ctx);
                    if ("input".equals(role)) {
                        check(p.getInt("target_x", -999) == adjX && p.getInt("target_y", -999) == adjY,
                            "input target mismatch: " + ctx);
                    }
                }
            }
        }
    }

    private static void testCustomBase64AndSafety() {
        setupFlat(40, 40, false);

        // 带留言板与未连接接收桥的自定义蓝图应自动清洗并可通过预览。
        Seq<Stile> tiles = new Seq<>();
        tiles.add(new Stile(Blocks.conveyor, 0, 0, null, (byte) 0));
        tiles.add(new Stile(Blocks.itemBridge, 1, 0, new Point2(-209, -380), (byte) 0));
        tiles.add(new Stile(Blocks.message, 0, 1, "author-note", (byte) 0));
        String validB64 = new Schematics().writeBase64(new Schematic(tiles, new StringMap(), 2, 2));
        Jval ok = call("{\"action\":\"preview\",\"schematic\":\"" + validB64 + "\",\"x\":12,\"y\":12}");
        check(ok.getBool("ok", false) && ok.getBool("batch_ready", false), "custom preview failed: " + ok);
        check(ok.get("plans").asArray().size == 2, "message block should be stripped: " + ok);
        check(ok.get("id").isNull(), "custom schematic id should be null: " + ok);
        check(!ok.get("plans").asArray().get(1).has("bridge_to"), "invalid bridge offset should be stripped: " + ok);

        // 非法 Base64、超长串与 sandboxOnly 方块均须被拦截。
        check(!call("{\"action\":\"preview\",\"schematic\":\"not-base64\",\"x\":10,\"y\":10}").getBool("ok", false),
            "invalid base64 must fail");
        String tooLong = "A".repeat(BlueprintCodec.MAX_BASE64_LEN + 1);
        check(!call("{\"action\":\"preview\",\"schematic\":\"" + tooLong + "\",\"x\":10,\"y\":10}").getBool("ok", false),
            "oversized base64 must fail");

        Seq<Stile> badTiles = new Seq<>();
        badTiles.add(new Stile(Blocks.itemSource, 0, 0, Items.copper, (byte) 0));
        String badB64 = new Schematics().writeBase64(new Schematic(badTiles, new StringMap(), 1, 1));
        Jval rejected = call("{\"action\":\"preview\",\"schematic\":\"" + badB64 + "\",\"x\":10,\"y\":10}");
        check(!rejected.getBool("ok", false) && rejected.getString("error", "").contains("disallowed"),
            "sandbox block must be rejected: " + rejected);

        check(!call("{\"action\":\"preview\",\"id\":\"silicon_2\",\"schematic\":\"" + validB64 + "\",\"x\":10,\"y\":10}")
            .getBool("ok", false), "id and schematic must be mutually exclusive");
    }

    private static void testFindSiteCoastAndObstacles() {
        // 北陆南浅水岸线：steam_coal_2 应自动找到泵贴浅水、发电在岸上且 dry_pumps == 0 的方向。
        setupCoastline();
        Jval coastSite = call("{\"action\":\"find_site\",\"id\":\"steam_coal_2\",\"x\":20,\"y\":15,\"radius\":12}");
        check(coastSite.getBool("ok", false) && coastSite.getBool("site_found", false)
            && coastSite.getBool("batch_ready", false) && coastSite.getInt("dry_pumps", -1) == 0,
            "steam_coal_2 coastline find_site failed: " + coastSite);
        check(coastSite.getBool("dry_run", false) && coastSite.getInt("queued", -1) == 0, "find_site must be read-only");
        for (Jval p : coastSite.get("plans").asArray()) {
            if ("mechanical-pump".equals(p.getString("block", ""))) {
                var tile = world.tile(p.getInt("x", -1), p.getInt("y", -1));
                check(tile != null && tile.floor().liquidDrop == Liquids.water && !tile.floor().isDeep(),
                    "pump placed off shallow water: " + p);
            }
        }

        // 在中心放障碍墙与刷怪冲击区，silicon_4 应避开两者并保持端口通畅。
        setupFlat(56, 56, false);
        for (int y = 24; y <= 32; y++) {
            for (int x = 24; x <= 32; x++) {
                world.tile(x, y).setBlock(Blocks.stoneWall);
            }
        }
        world.tile(18, 28).setOverlay(Blocks.spawn);
        state.rules.dropZoneRadius = 5f * tilesize;
        spawner.reset();

        Jval siSite = call("{\"action\":\"find_site\",\"id\":\"silicon_4\",\"x\":28,\"y\":28,\"radius\":20}");
        check(siSite.getBool("ok", false) && siSite.getBool("site_found", false)
            && siSite.getBool("batch_ready", false) && siSite.getInt("drop_zone_tiles", -1) == 0,
            "silicon_4 obstacle/spawn find_site failed: " + siSite);
        for (Jval p : siSite.get("ports").asArray()) {
            var tile = world.tile(p.getInt("x", -1), p.getInt("y", -1));
            check(tile != null && !tile.solid(), "chosen site has blocked port: " + p);
        }

        // 防御蓝图必须显式指定前线坐标与朝向，且需提醒立即连接输入端口。
        Jval defNoXY = call("{\"action\":\"find_site\",\"id\":\"defense_hail_4\"}");
        check(!defNoXY.getBool("ok", true) && defNoXY.getString("error", "").contains("front-line x,y"),
            "defense find_site without x,y must fail: " + defNoXY);
        Jval defNoRot = call("{\"action\":\"find_site\",\"id\":\"defense_hail_4\",\"x\":28,\"y\":28}");
        check(!defNoRot.getBool("ok", true) && defNoRot.getString("error", "").contains("rotation"),
            "defense find_site without rotation must fail: " + defNoRot);
        Jval defOk = call("{\"action\":\"find_site\",\"id\":\"defense_hail_4\",\"x\":28,\"y\":28,\"rotation\":0,\"radius\":12}");
        check(defOk.getBool("ok", false) && defOk.getBool("site_found", false)
            && defOk.getInt("input_ports_to_connect", 0) == 1,
            "defense find_site explicit failed: " + defOk);
        boolean sawPortWarn = false;
        for (Jval w : defOk.get("warnings").asArray()) {
            if (w.asString().contains("input port")) sawPortWarn = true;
        }
        check(sawPortWarn, "missing input port warning: " + defOk);

        // find_site 不得通过原版快换覆盖己方已有传送带。
        setupFlat(48, 48, false);
        for (int x = 16; x <= 32; x++) {
            world.tile(x, 24).setBlock(Blocks.conveyor, player.team(), 0);
        }
        Jval avoidBelt = call("{\"action\":\"find_site\",\"id\":\"silicon_2\",\"x\":24,\"y\":24,\"radius\":12}");
        check(avoidBelt.getBool("ok", false) && avoidBelt.getBool("site_found", false),
            "silicon_2 avoid belt find_site failed: " + avoidBelt);
        for (Jval p : avoidBelt.get("plans").asArray()) {
            var tile = world.tile(p.getInt("x", -1), p.getInt("y", -1));
            check(tile == null || tile.build == null || tile.team() != player.team(),
                "find_site overwrote existing friendly build: " + p);
        }
    }

    private static void testSteamCoalAutoSupply() {
        setupCoastline();
        for (int x = 18; x <= 23; x++) {
            for (int y = 20; y <= 24; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        Jval site = call("{\"action\":\"find_site\",\"id\":\"steam_coal_2\"}");
        check(site.getBool("ok", false) && site.getBool("auto_selected_site", false)
            && site.getBool("coal_supplied", false) && site.getInt("coal_drills", 0) >= 2
            && site.getBool("coal_full_supply", false)
            && site.getBool("batch_ready", false) && site.getInt("dry_pumps", -1) == 0,
            "steam_coal_2 auto-supply failed: " + site);
        placePreview(site);
        step(3600);
        int gens = 0, full = 0;
        for (var b : Groups.build) {
            if (b instanceof PowerGenerator.GeneratorBuild gb && gb.block == Blocks.steamGenerator) {
                gens++;
                if (gb.productionEfficiency >= 0.99f) full++;
            }
        }
        check(gens == 2 && full == 2, "steam_coal_2 auto-supplied generators full=" + full + "/" + gens);
    }

    private static void testSteamCoalPrefersFullFuelSite() {
        setupCoastline();
        // 近核只有 2x2 小煤块（单钻不足满供），稍远处有 6x6 大煤块（满供 2 台蒸汽机）。
        world.tile(18, 20).setOverlay(Blocks.oreCoal);
        world.tile(19, 20).setOverlay(Blocks.oreCoal);
        world.tile(18, 21).setOverlay(Blocks.oreCoal);
        world.tile(19, 21).setOverlay(Blocks.oreCoal);
        world.tile(20, 20).setOverlay(Blocks.oreCoal);
        world.tile(20, 21).setOverlay(Blocks.oreCoal);
        for (int x = 32; x <= 37; x++) {
            for (int y = 20; y <= 24; y++) world.tile(x, y).setOverlay(Blocks.oreCoal);
        }
        Jval site = call("{\"action\":\"find_site\",\"id\":\"steam_coal_2\"}");
        check(site.getBool("ok", false) && site.getBool("coal_full_supply", false)
            && site.getInt("coal_drills", 0) >= 3 && site.getFloat("coal_rate_per_sec", 0f) >= 1.34f,
            "expected steam_coal_2 to tap distant coal for full fuel supply: " + site);
        placePreview(site);
        step(3600);
        int gens = 0, full = 0;
        for (var b : Groups.build) {
            if (b instanceof PowerGenerator.GeneratorBuild gb && gb.block == Blocks.steamGenerator) {
                gens++;
                if (gb.productionEfficiency >= 0.99f) full++;
            }
        }
        check(gens == 2 && full == 2, "preferred full-fuel steam_coal_2 full=" + full + "/" + gens);
    }

    private static void placePreview(Jval preview) {
        for (Jval p : preview.get("plans").asArray()) {
            int x = p.getInt("x", -1), y = p.getInt("y", -1);
            int rot = p.getInt("rotation", 0);
            var block = content.blocks().find(b -> b.name.equals(p.getString("block")));
            world.tile(x, y).setBlock(block, player.team(), rot);
            var build = world.build(x, y);
            if (p.has("config_item")) {
                build.configureAny(content.items().find(i -> i.name.equals(p.getString("config_item"))));
            } else if (p.has("bridge_to")) {
                var arr = p.get("bridge_to").asArray();
                build.configureAny(Point2.pack(arr.get(0).asInt(), arr.get(1).asInt()));
            } else if (p.has("config_unit") && block instanceof mindustry.world.blocks.units.UnitFactory uf) {
                String uName = p.getString("config_unit");
                for (int i = 0; i < uf.plans.size; i++) {
                    if (uf.plans.get(i).unit.name.equals(uName)) {
                        build.configureAny(Integer.valueOf(i));
                        break;
                    }
                }
            }
        }
    }

    private static void linkAllPower(boolean source) {
        world.tile(8, 8).setBlock(source ? Blocks.powerSource : Blocks.powerNode, player.team(), 0);
        var node = world.build(8, 8);
        for (var b : Groups.build) {
            if (b.team == player.team() && b != node && b.power != null
                && !(b.block instanceof mindustry.world.blocks.storage.CoreBlock)) {
                node.power.links.addUnique(b.pos());
                b.power.links.addUnique(node.pos());
                node.power.graph.addGraph(b.power.graph);
            }
        }
    }

    private static void wirePorts(Jval preview) {
        for (Jval p : preview.get("ports").asArray()) {
            int x = p.getInt("x", -1), y = p.getInt("y", -1);
            String role = p.getString("role");
            String resource = p.getString("resource");
            String kind = p.getString("kind");
            if ("input".equals(role)) {
                if ("item".equals(kind)) {
                    Item it = content.items().find(i -> i.name.equals(resource));
                    world.tile(x, y).setBlock(Blocks.itemSource, player.team(), 0);
                    world.build(x, y).configureAny(it);
                } else {
                    Liquid liq = content.liquids().find(l -> l.name.equals(resource));
                    world.tile(x, y).setBlock(Blocks.liquidSource, player.team(), 0);
                    world.build(x, y).configureAny(liq);
                }
            } else {
                world.tile(x, y).setBlock("item".equals(kind) ? Blocks.itemVoid : Blocks.liquidVoid, player.team(), 0);
            }
        }
    }

    private static void step(int ticks) {
        Time.delta = 1f;
        for (int t = 0; t < ticks; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
        }
    }

    private static double simCrafter(String id, int rotation) {
        setupFlat(48, 48, false);
        Jval preview = call("{\"action\":\"preview\",\"id\":\"" + id + "\",\"x\":14,\"y\":14,\"rotation\":" + rotation + "}");
        check(preview.getBool("ok", false), "sim preview failed for " + id + " rot=" + rotation);
        placePreview(preview);
        linkAllPower(true);
        wirePorts(preview);
        step(1800);
        Map<GenericCrafterBuild, Double> totals = new LinkedHashMap<>();
        for (var b : Groups.build) if (b instanceof GenericCrafterBuild cb) totals.put(cb, 0.0);
        check(!totals.isEmpty(), "no crafters built for " + id);
        Time.delta = 1f;
        for (int t = 0; t < 1800; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
            for (var cb : totals.keySet()) totals.merge(cb, (double) cb.efficiency, Double::sum);
        }
        double sum = 0;
        for (double v : totals.values()) sum += 100.0 * v / 1800.0;
        return sum / totals.size();
    }

    private static void testSimulations() {
        double si2Rot0 = simCrafter("silicon_2", 0);
        double si2Rot1 = simCrafter("silicon_2", 1);
        double si6 = simCrafter("silicon_6", 0);
        double plast3 = simCrafter("plastanium_3", 0);
        check(si2Rot0 >= 95.0, "silicon_2 rot=0 avg too low: " + si2Rot0);
        check(si2Rot1 >= 95.0, "silicon_2 rot=1 avg too low: " + si2Rot1);
        check(si6 >= 95.0, "silicon_6 avg too low: " + si6);
        check(plast3 >= 95.0, "plastanium_3 avg too low: " + plast3);

        // steam_coal_2 实测 660/s
        setupFlat(40, 40, true);
        Jval coal2 = call("{\"action\":\"preview\",\"id\":\"steam_coal_2\",\"x\":14,\"y\":14,\"rotation\":0}");
        check(coal2.getBool("ok", false), "steam_coal_2 preview failed");
        placePreview(coal2);
        linkAllPower(false);
        wirePorts(coal2);
        step(2400);
        double coalProd = 0;
        for (var b : Groups.build) {
            if (b instanceof PowerGenerator.GeneratorBuild gb && b.team == player.team()) {
                coalProd += ((PowerGenerator) gb.block).powerProduction * gb.productionEfficiency * 60.0;
            }
        }
        check(coalProd >= 659.0, "steam_coal_2 power too low: " + coalProd);

        // steam_water_1 断掉启动电源后仍可自持净发电 > 200/s
        setupFlat(40, 40, true);
        Jval water1 = call("{\"action\":\"preview\",\"id\":\"steam_water_1\",\"x\":14,\"y\":14,\"rotation\":0}");
        check(water1.getBool("ok", false), "steam_water_1 preview failed");
        placePreview(water1);
        linkAllPower(false);
        world.tile(7, 8).setBlock(Blocks.powerSource, player.team(), 0);
        var boot = world.build(7, 8);
        var node = world.build(8, 8);
        node.power.links.addUnique(boot.pos());
        boot.power.links.addUnique(node.pos());
        node.power.graph.addGraph(boot.power.graph);
        step(300);
        world.tile(7, 8).setAir();
        step(2400);
        double prodSum = 0, needSum = 0;
        Time.delta = 1f;
        for (int t = 0; t < 2400; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
            var sg = (PowerGenerator.GeneratorBuild) world.build(14, 15);
            prodSum += ((PowerGenerator) sg.block).powerProduction * sg.productionEfficiency * 60.0;
            needSum += Blocks.cultivator.consPower.usage * 60.0;
        }
        double netPower = (prodSum - needSum) / 2400.0;
        check(netPower > 200.0, "steam_water_1 net power too low: " + netPower);

        // unit_poly_1 实放仿真产出真实 Poly
        setupFlat(48, 48, false);
        Groups.unit.clear();
        state.rules.unitCap = 100;
        Jval poly1 = call("{\"action\":\"preview\",\"id\":\"unit_poly_1\",\"x\":14,\"y\":14,\"rotation\":0}");
        check(poly1.getBool("ok", false), "unit_poly_1 preview failed");
        placePreview(poly1);
        linkAllPower(true);
        wirePorts(poly1);
        Time.delta = 1f;
        for (int t = 0; t < 3600; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
            Groups.unit.update();
        }
        int polys = 0;
        for (var u : Groups.unit) if (u.team == player.team() && u.type == UnitTypes.poly) polys++;
        check(polys >= 1, "unit_poly_1 did not spawn poly: " + polys);
        Groups.unit.clear();

        // defense_hail_4 实放仿真 4/4 hail 全部装弹
        setupFlat(48, 48, false);
        Jval hail4 = call("{\"action\":\"preview\",\"id\":\"defense_hail_4\",\"x\":14,\"y\":14,\"rotation\":0}");
        check(hail4.getBool("ok", false), "defense_hail_4 preview failed");
        placePreview(hail4);
        wirePorts(hail4);
        step(1200);
        int hailTotal = 0, hailLoaded = 0;
        for (var b : Groups.build) {
            if (b instanceof ItemTurretBuild tb && b.team == player.team()) {
                hailTotal++;
                if (tb.totalAmmo > 0) hailLoaded++;
            }
        }
        check(hailTotal == 4 && hailLoaded == 4, "defense_hail_4 loaded=" + hailLoaded + "/" + hailTotal);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
