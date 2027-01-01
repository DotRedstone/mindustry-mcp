package mcp;

import arc.*;
import arc.backend.headless.*;
import arc.graphics.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import com.sun.net.httpserver.*;
import mindustry.*;
import mindustry.core.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.net.Net;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.storage.CoreBlock.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static mindustry.Vars.*;
import static mcp.JsonText.quote;

/**
 * Pure headless Mindustry v160.9 client + Streamable HTTP MCP server.
 *
 * Environment variables:
 *   MCP_HOST          Bind address (default: 127.0.0.1)
 *   MCP_PORT          HTTP port (default: 8765)
 *   MCP_TOKEN         Optional Bearer token for Authorization header
 *   BOT_NAME          Default in-game bot name (default: GeminiBot)
 *   AUTO_CONNECT_HOST Optional server IP/domain to auto-join on boot
 *   AUTO_CONNECT_PORT Optional server port (default: 6567)
 *   EXTRA_MODS        Optional comma-separated client mod strings (e.g. zoom+:1.0)
 */
public class MindustryMcpServer implements ApplicationListener {
    private final String bindHost;
    private final int mcpPort;
    private final String authToken;
    private final String defaultBotName;
    private final String autoConnectHost;
    private final int autoConnectPort;
    private final List<String> defaultExtraMods;

    private final CopyOnWriteArrayList<String> chatLog = new CopyOnWriteArrayList<>();
    private final BotDriver driver = new BotDriver();
    private final String sessionId = UUID.randomUUID().toString();
    private HttpServer httpServer;

    public MindustryMcpServer(
        String bindHost, int mcpPort, String authToken,
        String defaultBotName, String autoConnectHost, int autoConnectPort,
        List<String> defaultExtraMods
    ) {
        this.bindHost = bindHost;
        this.mcpPort = mcpPort;
        this.authToken = authToken == null ? "" : authToken.trim();
        this.defaultBotName = defaultBotName;
        this.autoConnectHost = autoConnectHost == null ? "" : autoConnectHost.trim();
        this.autoConnectPort = autoConnectPort;
        this.defaultExtraMods = defaultExtraMods == null ? Collections.emptyList() : new ArrayList<>(defaultExtraMods);
    }

    public static void main(String[] args) {
        String bindHost = env("MCP_HOST", "127.0.0.1");
        int mcpPort = Integer.parseInt(env("MCP_PORT", "8765"));
        String authToken = env("MCP_TOKEN", "");
        String botName = env("BOT_NAME", "GeminiBot");
        String autoHost = env("AUTO_CONNECT_HOST", args.length > 0 ? args[0] : "");
        int autoPort = Integer.parseInt(env("AUTO_CONNECT_PORT", args.length > 1 ? args[1] : "6567"));
        List<String> extraMods = parseModCsv(env("EXTRA_MODS", ""));

        Vars.platform = new Platform() {};
        Vars.net = new Net(platform.getNet());

        new HeadlessApplication(
            new MindustryMcpServer(bindHost, mcpPort, authToken, botName, autoHost, autoPort, extraMods),
            t -> Log.err("Unhandled headless client exception", t)
        );
    }

    private static List<String> parseModCsv(String raw) {
        List<String> list = new ArrayList<>();
        if (raw == null || raw.isBlank()) return list;
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) list.add(t);
        }
        return list;
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? def : v;
    }

    @Override
    public void init() {
        Core.settings.setDataDirectory(Core.files.local("bot-config"));
        loadLocales = false;
        headless = true;

        Vars.loadSettings();
        Vars.init();

        Log.info("[Bot] Mindustry Version: type=@ build=@.@ modifier=@",
            Version.type, Version.build, Version.revision, Version.modifier);

        UI.loadColors();
        Fonts.loadContentIconsHeadless();

        content.createBaseContent();
        content.init();
        bases.load();

        HeadlessStubs.install(chatLog);
        HeadlessStubs.headlessMods.setExtraMods(defaultExtraMods);
        Vars.player = Player.create();
        Vars.player.name = defaultBotName;
        Vars.player.color.set(Color.valueOf("4285F4"));
        Core.settings.put("name", defaultBotName);
        Core.settings.put("color-0", Vars.player.color.rgba());

        Core.app.addListener(new ApplicationListener() { public void update() { asyncCore.begin(); } });
        Core.app.addListener(new ApplicationListener() {
            public void update() {
                driver.beforeLogic();
                ConstructionTask.tick();
            }
        });
        Core.app.addListener(logic = new Logic());
        netServer = new NetServer();
        Core.app.addListener(netClient = new NetClient());
        Core.app.addListener(driver);
        Core.app.addListener(new ApplicationListener() { public void update() { asyncCore.end(); } });

        Events.on(WorldLoadEvent.class, e -> driver.reset());
        Events.on(PlayerChatEvent.class, e -> {
            if (e.player != null) {
                Log.info("[ChatEvent] @: @", e.player.plainName(), e.message);
            }
        });

        startMcpHttpServer();
        if (!autoConnectHost.isEmpty()) {
            connectToServer(autoConnectHost, autoConnectPort, defaultBotName, null);
        } else {
            Log.info("[Bot] Standby mode. Call MCP tool 'connect' to join a server.");
        }
    }

    private void connectToServer(String targetHost, int targetPort, String name, List<String> modsOverride) {
        driver.reset();
        if (net.active()) {
            netClient.disconnectQuietly();
            logic.reset();
        }
        if (name != null && !name.isBlank()) {
            Vars.player.name = name.trim();
            Core.settings.put("name", Vars.player.name);
        }
        if (HeadlessStubs.headlessMods != null) {
            HeadlessStubs.headlessMods.setExtraMods(modsOverride != null ? modsOverride : defaultExtraMods);
        }
        HeadlessStubs.lastUiMessage = "";
        Log.info("[Bot] Connecting to @:@ as @ (mods=@) ...", targetHost, targetPort, Vars.player.name, Vars.mods.getModStrings());
        netClient.beginConnecting();
        net.connect(targetHost, targetPort, () -> {
            Log.info("[Bot] TCP/UDP socket connected to @:@", targetHost, targetPort);
        });
    }

    private void startMcpHttpServer() {
        try {
            httpServer = HttpServer.create(new InetSocketAddress(bindHost, mcpPort), 0);
            httpServer.createContext("/mcp", this::handleMcpRequest);
            httpServer.createContext("/health", ex -> {
                sendJson(ex, 200, "{\"ok\":true,\"version\":\"0.2.9-dev-v160.9\"}");
            });
            httpServer.setExecutor(Executors.newCachedThreadPool());
            httpServer.start();
            Log.info("[MCP] Streamable HTTP listening on http://@:@/mcp (auth=@)",
                bindHost, mcpPort, authToken.isEmpty() ? "DISABLED" : "Bearer");
        } catch (IOException e) {
            throw new RuntimeException("Failed to start MCP HTTP server", e);
        }
    }

    private void handleMcpRequest(HttpExchange ex) throws IOException {
        addCorsHeaders(ex);
        String httpMethod = ex.getRequestMethod();

        if ("OPTIONS".equalsIgnoreCase(httpMethod)) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        if (!authToken.isEmpty()) {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.equals("Bearer " + authToken)) {
                sendJson(ex, 401, "{\"error\":\"Unauthorized\"}");
                return;
            }
        }
        if ("DELETE".equalsIgnoreCase(httpMethod)) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        if ("GET".equalsIgnoreCase(httpMethod)) {
            sendJson(ex, 405, "{\"error\":\"SSE stream not enabled; use POST /mcp for JSON-RPC\"}");
            return;
        }
        if (!"POST".equalsIgnoreCase(httpMethod)) {
            sendJson(ex, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }

        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonValue req;
        try {
            req = new JsonReader().parse(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}");
            return;
        }

        String method = req.getString("method", "");
        JsonValue idVal = req.get("id");
        String idJson = idVal == null ? "null" : (idVal.isString() ? quote(idVal.asString()) : idVal.asString());

        String reqSession = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        ex.getResponseHeaders().set("Mcp-Session-Id", (reqSession != null && !reqSession.isBlank()) ? reqSession : sessionId);

        try {
            if ("initialize".equals(method)) {
                String res = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{"
                    + "\"protocolVersion\":\"2025-03-26\","
                    + "\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"mindustry-mcp\",\"version\":\"0.2.9-dev-v160.9\"}"
                    + "}}";
                sendJson(ex, 200, res);
                return;
            }
            if ("notifications/initialized".equals(method) || method.startsWith("notifications/")) {
                ex.sendResponseHeaders(202, -1);
                ex.close();
                return;
            }
            if ("ping".equals(method)) {
                sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{}}");
                return;
            }
            if ("tools/list".equals(method)) {
                sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{\"tools\":["
                    + toolDef("connect", "Connect headless bot to a Mindustry v160.9 server (supports optional client mod strings like ['zoom+:1.0'])",
                        "{\"host\":{\"type\":\"string\"},\"port\":{\"type\":\"integer\"},\"bot_name\":{\"type\":\"string\"},\"mods\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}") + ","
                    + toolDef("disconnect", "Disconnect from the current Mindustry server", "{}") + ","
                    + toolDef("get_status", "Get connection status, wave, map, bot & all players' real-time coordinates/cursor, core items, power summary, and build queue size", "{}") + ","
                    + toolDef("get_enemies", "List client-visible enemies nearest to the bot or tile (x,y), with domain (naval, air, ground), weapon range, target types and tile/world coordinates. Optional radius in tiles. Wave count is separate.",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\",\"minimum\":0},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100},\"include_buildings\":{\"type\":\"boolean\"}}") + ","
                    + AutonomyTools.definitions() + ","
                    + toolDef("find_ores", "Find ore clusters on the map (copper, lead, coal, titanium, thorium, scrap, sand), sorted by distance to (x,y) or Core",
                        "{\"item\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"},\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}") + ","
                    + toolDef("inspect_region", "Inspect ASCII grid and terrain including shallow and deep water, logistics symbols, bridge endpoints and item filters",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\"},\"include_items\":{\"type\":\"boolean\"}}") + ","
                    + toolDef("predict_enemy_routes", "Trace static wave-team ground or naval flow from visible units and hypothetical spawn offsets. Optional coordinate pairs override start or destination. No aircraft, crowd avoidance or live damage simulation.",
                        """
                        {"domain":{"type":"string","enum":["naval","ground"],"default":"naval"},
                         "from_x":{"type":"integer"},"from_y":{"type":"integer"},
                         "to_x":{"type":"integer"},"to_y":{"type":"integer"}}
                        """) + ","
                    + toolDef("plan_coastal_defense", "Prioritize projected naval routes, inspect first covered tiles and audit the coast before building. Compare ready naval and air coverage over water with gaps. Plan guns, seaward walls and initial ammo deliveries outside known drop zones. Preview only. Load each turret after building and audit again.",
                        """
                        {"action":{"type":"string","enum":["plan","audit"],"default":"plan"},
                         "x":{"type":"integer"},"y":{"type":"integer"},
                         "radius":{"type":"integer","minimum":6,"maximum":40,"default":24},
                         "use_routes":{"type":"boolean","default":true},
                         "max_turrets":{"type":"integer","minimum":1,"maximum":12,"default":6}}
                        """, "x", "y") + ","
                    + toolDef("analyze_logistics", "Inspect nearby item flow and possible conflicts. Optional plans overlay only, without queuing.",
                        "{" + FLOW_FIELDS + ",\"radius\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":32,\"default\":10}}", "x", "y") + ","
                    + toolDef("trace_item_flow", "Trace possible outputs from a friendly building, optionally for a specific item. Does not measure throughput.",
                        "{" + FLOW_FIELDS + ",\"item\":{\"type\":\"string\"}}", "x", "y") + ","
                    + toolDef("get_recipes", "Get v160.9 base rates and costs. Use filter=logistics for routing rules, instant transfer flags and bridge ranges",
                        "{\"filter\":{\"type\":\"string\"}}") + ","
                    + toolDef("analyze_capacity", "Estimate steady-state output, bottlenecks and backlog from total rates per second. Omitted supplies are unknown. Does not measure live production.",
                        """
                        {"product":{"type":"string","enum":["silicon","graphite","metaglass","copper","lead"]},
                         "target_per_sec":{"type":"number","exclusiveMinimum":0},
                         "factory_count":{"type":"integer","minimum":1,"maximum":2147483647},
                         "supply":{"type":"object","description":"Total raw item rates per second, keyed by recipe input name.",
                                   "additionalProperties":{"type":"number","minimum":0}},
                         "power_available_per_sec":{"type":"number","minimum":0}}
                        """, "product", "target_per_sec") + ","
                    + toolDef("audit_production", "Check ore_patches for underdeveloped mines even when drills run at 100%. Audit efficiency, power, missing inputs, blocked outputs and core leaks.", "{}") + ","
                    + toolDef("sample_production", "Observe drills and crafters over game ticks. Start requires x,y. Default status reads the current window. Samples reflect activity and stock, not measured throughput.",
                        """
                        {"action":{"type":"string","enum":["start","status","stop"]},
                         "x":{"type":"integer"},"y":{"type":"integer"},
                         "radius":{"type":"integer","minimum":0,"maximum":48,"default":12},
                         "window_ticks":{"type":"integer","minimum":60,"maximum":10800,"default":1800},
                         "limit":{"type":"integer","minimum":1,"maximum":32,"default":16}}
                        """) + ","
                    + toolDef("plan_production", "For ore extraction without an explicit rate, omit target_per_sec to cover the field with drills and dedicated capacity-limited lines to core/storage. Review uncovered tiles, lanes and allow_merge. For a specified rate use copper, lead or a crafted product. Preview only.",
                        """
                        {"product":{"type":"string","enum":["silicon","graphite","metaglass","copper","lead","coal","titanium","thorium","scrap","sand"]},
                         "target_per_sec":{"type":"number","exclusiveMinimum":0,"maximum":24,"description":"Required for crafted products. Omit to expand ore production."},
                         "drill":{"type":"string","enum":["mechanical-drill","pneumatic-drill","laser-drill"],"description":"Ore field only."},
                         "max_drills":{"type":"integer","minimum":1,"maximum":24,"default":24,"description":"Ore field only."},
                         "x":{"type":"integer"},"y":{"type":"integer"},
                         "radius":{"type":"integer","minimum":1,"maximum":40,"default":18},
                         "to_x":{"type":"integer"},"to_y":{"type":"integer"}}
                        """, "x", "y", "product") + ","
                    + toolDef("pack_drills", "Pack drill sites, including edge tiles. Check uncovered_ore_tiles and limit_reached. Does not build belts. Prefer plan_production without target_per_sec for routed field extraction.",
                        """
                        {"item":{"type":"string"},"drill":{"type":"string"},"x":{"type":"integer"},"y":{"type":"integer"},
                         "radius":{"type":"integer","minimum":0,"maximum":35,"default":18},
                         "max_drills":{"type":"integer","minimum":0,"default":12},"require_exit":{"type":"boolean","default":true},
                         "avoid_core":{"type":"boolean"},"auto_build":{"type":"boolean","default":false},"dry_run":{"type":"boolean"}}
                        """) + ","
                    + toolDef("queue_build", "Validate and queue one plan. Specify either bridge_to (absolute tile) or config_item when applicable.",
                        SINGLE_PROPS, "x", "y", "block") + ","
                    + toolDef("batch_build", "Check placement, cost and belt inputs before queuing. Use allow_merge only for intentional merges. Each plan accepts either bridge_to or config_item.",
                        BATCH_PROPS, "plans") + ","
                    + toolDef("validate_plan", "Check placement, costs and first construction batch without queuing. Skips matching buildings.", TASK_PROPS, "plans") + ","
                    + toolDef("execute_plan", "Build in batches and verify each batch. Resubmit original plans to resume. dry_run only previews.", TASK_PROPS, "plans") + ","
                    + toolDef("inspect_task", "Check current or last construction task, progress and conflicts.", TASK_ID_PROPS) + ","
                    + toolDef("cancel_task", "Cancel pending construction for this task. Built structures remain. Pass task_id to guard against stale requests.", TASK_ID_PROPS) + ","
                    + toolDef("queue_deconstruct", "Queue deconstruction of a tile",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}") + ","
                    + toolDef("route_conveyor", "Route from a free pickup tile or an existing belt (keeps direction). Target a building to feed it, or an empty tile to end there. Avoid side inputs and queued plans. dry_run previews plans. allow_junctions defaults to true for straight crossings. Enable allow_bridges for at most one new pair of item bridges.",
                        "{\"from_x\":{\"type\":\"integer\"},\"from_y\":{\"type\":\"integer\"},\"to_x\":{\"type\":\"integer\"},\"to_y\":{\"type\":\"integer\"},\"dry_run\":{\"type\":\"boolean\"},\"allow_junctions\":{\"type\":\"boolean\"},\"allow_bridges\":{\"type\":\"boolean\",\"default\":false}}") + ","
                    + toolDef("move_to", "Fly the bot unit smoothly to a tile coordinate",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}") + ","
                    + toolDef("send_chat", "Send an in-game chat message",
                        "{\"message\":{\"type\":\"string\"}}")
                    + "]}}");
                return;
            }
            if ("tools/call".equals(method)) {
                JsonValue params = req.get("params");
                String toolName = params.getString("name");
                JsonValue args = params.get("arguments");
                String toolOutput = runOnMainThread(() -> executeTool(toolName, args));
                String res = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":" + quote(toolOutput) + "}]}}";
                sendJson(ex, 200, res);
                return;
            }
            sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32601,\"message\":\"Method not found: " + method + "\"}}");
        } catch (Exception e) {
            sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32000,\"message\":" + quote(e.toString()) + "}}");
        }
    }

    private <T> T runOnMainThread(Callable<T> task) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        Core.app.post(() -> {
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future.get(10, TimeUnit.SECONDS);
    }

    private String executeTool(String name, JsonValue args) {
        switch (name) {
            case "connect": return toolConnect(args);
            case "disconnect": return toolDisconnect();
            case "get_status": return toolGetStatus();
            case "get_enemies": return CombatTools.enemies(args);
            case "control_autonomy": return driver.controlAutonomy(args);
            case "set_guard": return driver.duty.guard(args);
            case "set_patrol": return driver.duty.patrol(args);
            case "set_auto_retreat": return driver.retreat.configure(args);
            case "supply_items": return driver.supply.command(args);
            case "set_auto_target": return driver.combat.configure(args);
            case "set_auto_mine": return driver.miner.configure(args);
            case "salvage_ruins": return driver.salvage.command(args);
            case "find_ores": return WorldTools.findOres(args);
            case "inspect_region": return WorldTools.inspectRegion(args);
            case "predict_enemy_routes": return EnemyRoutes.predict(args);
            case "plan_coastal_defense": return CoastalDefense.plan(args);
            case "analyze_logistics": return FlowAnalysis.analyze(args);
            case "trace_item_flow": return FlowAnalysis.trace(args);
            case "get_recipes": return ProductionTools.getRecipes(args);
            case "analyze_capacity": return CapacityAnalysis.analyze(args);
            case "audit_production": return ProductionTools.auditProduction(args);
            case "sample_production": return ProductionSampler.sample(args);
            case "plan_production": return ProductionPlanner.plan(args);
            case "pack_drills": return ProductionTools.packDrills(args);
            case "queue_build": return BuildTools.queueBuild(args);
            case "batch_build": return BuildTools.batchBuild(args);
            case "validate_plan": return ConstructionTask.validate(args);
            case "execute_plan": return ConstructionTask.execute(args);
            case "inspect_task": return ConstructionTask.inspect(args);
            case "cancel_task": return ConstructionTask.cancel(args);
            case "queue_deconstruct": return BuildTools.queueDeconstruct(args);
            case "route_conveyor": return ConveyorRouter.route(args);
            case "move_to": return toolMoveTo(args);
            case "send_chat": return toolSendChat(args);
            default: return "{\"error\":\"unknown tool\"}";
        }
    }

    private String toolConnect(JsonValue args) {
        String h = args != null ? args.getString("host", "") : "";
        int p = args != null ? args.getInt("port", 6567) : 6567;
        String bname = args != null ? args.getString("bot_name", defaultBotName) : defaultBotName;
        List<String> modsOverride = null;
        if (args != null && args.has("mods")) {
            JsonValue mv = args.get("mods");
            modsOverride = new ArrayList<>();
            if (mv.isArray()) {
                for (JsonValue item = mv.child; item != null; item = item.next) {
                    if (item.isString() && !item.asString().isBlank()) modsOverride.add(item.asString().trim());
                }
            } else if (mv.isString()) {
                modsOverride.addAll(parseModCsv(mv.asString()));
            }
        }
        if (h.isBlank()) return "{\"ok\":false,\"error\":\"host is required\"}";
        connectToServer(h.trim(), p, bname, modsOverride);
        StringBuilder modsJson = new StringBuilder("[");
        Seq<String> activeMods = Vars.mods.getModStrings();
        for (int i = 0; i < activeMods.size; i++) {
            if (i > 0) modsJson.append(",");
            modsJson.append(quote(activeMods.get(i)));
        }
        modsJson.append("]");
        return "{\"ok\":true,\"connecting\":true,\"host\":" + quote(h.trim()) + ",\"port\":" + p
            + ",\"bot_name\":" + quote(Vars.player.name) + ",\"declared_mods\":" + modsJson + "}";
    }

    private String toolDisconnect() {
        driver.reset();
        netClient.disconnectQuietly();
        logic.reset();
        return "{\"ok\":true,\"disconnected\":true}";
    }

    private String toolGetStatus() {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"connected\":").append(net.client() && state.isGame());
        sb.append(",\"connecting\":").append(netClient.isConnecting());
        sb.append(",\"state\":").append(quote(state.getState().name()));
        sb.append(",\"wave\":").append(state.wave);
        sb.append(",\"map\":").append(quote(state.map != null ? state.map.plainName() : "none"));
        sb.append(",\"map_size\":[").append(world.width()).append(",").append(world.height()).append("]");
        sb.append(",\"team\":").append(quote(player.team().name));
        sb.append(",\"wave_enemies\":").append(state.enemies);
        sb.append(",\"autonomy\":").append(driver.autonomy.status());
        sb.append(",\"duty\":").append(driver.duty.status());
        sb.append(",\"auto_retreat\":").append(driver.retreat.status());
        sb.append(",\"supply\":").append(driver.supply.status());
        sb.append(",\"salvage\":").append(driver.salvage.status());
        sb.append(",\"auto_mine\":").append(driver.miner.status());
        sb.append(",\"auto_target\":").append(driver.combat.status());
        sb.append(",\"driver_action\":").append(quote(driver.lastAction));

        Unit u = player.unit();
        if (u != null && !player.dead()) {
            sb.append(",\"unit\":{");
            sb.append("\"type\":").append(quote(u.type.name));
            sb.append(",\"tile_x\":").append(u.tileX());
            sb.append(",\"tile_y\":").append(u.tileY());
            sb.append(",\"cargo\":{\"item\":").append(u.stack.amount > 0 ? quote(u.stack.item.name) : "null")
              .append(",\"amount\":").append(u.stack.amount).append(",\"capacity\":").append(u.type.itemCapacity).append("}");
            sb.append(",\"weapon_range_tiles\":").append(u.range() / tilesize);
            sb.append(",\"build_range_tiles\":").append(Math.round(u.type.buildRange / tilesize));
            sb.append(",\"plans_queued\":").append(u.plans.size);
            sb.append("}");
        }

        CoreBuild core = player.bestCore();
        if (core != null) {
            sb.append(",\"core\":{\"tile_x\":").append(core.tileX()).append(",\"tile_y\":").append(core.tileY()).append(",\"items\":{");
            boolean first = true;
            for (Item item : content.items()) {
                int amt = core.items.get(item);
                if (amt > 0) {
                    if (!first) sb.append(",");
                    sb.append(quote(item.name)).append(":").append(amt);
                    first = false;
                }
            }
            sb.append("}}");
        }

        float produced = 0f, needed = 0f;
        int graphs = 0;
        ObjectSet<PowerGraph> seen = new ObjectSet<>();
        for (Building b : Groups.build) {
            if (b.team == player.team() && b.power != null && b.power.graph != null && seen.add(b.power.graph)) {
                graphs++;
                produced += b.power.graph.getPowerProduced() * 60f;
                needed += b.power.graph.getPowerNeeded() * 60f;
            }
        }
        sb.append(",\"power\":{\"grids\":").append(graphs)
          .append(",\"produced_per_sec\":").append(Math.round(produced))
          .append(",\"needed_per_sec\":").append(Math.round(needed)).append("}");
        sb.append(",\"players\":[");
        boolean firstPlayer = true;
        for (Player pl : Groups.player) {
            if (!firstPlayer) sb.append(",");
            firstPlayer = false;
            Unit pu = pl.unit();
            sb.append("{")
              .append("\"name\":").append(quote(pl.plainName()))
              .append(",\"team\":").append(quote(pl.team().name))
              .append(",\"is_self\":").append(pl == Vars.player)
              .append(",\"tile_x\":").append(pl.tileX())
              .append(",\"tile_y\":").append(pl.tileY())
              .append(",\"mouse_x\":").append(Math.round(pl.mouseX / tilesize))
              .append(",\"mouse_y\":").append(Math.round(pl.mouseY / tilesize))
              .append(",\"unit\":").append(quote(pu != null && !pl.dead() ? pu.type.name : "none"))
              .append("}");
        }
        sb.append("]");
        sb.append(",\"recent_chat\":[");
        int start = Math.max(0, chatLog.size() - 5);
        for (int i = start; i < chatLog.size(); i++) {
            if (i > start) sb.append(",");
            sb.append(quote(chatLog.get(i)));
        }
        sb.append("]");
        sb.append(",\"declared_mods\":[");
        Seq<String> activeMods = Vars.mods.getModStrings();
        for (int i = 0; i < activeMods.size; i++) {
            if (i > 0) sb.append(",");
            sb.append(quote(activeMods.get(i)));
        }
        sb.append("]");
        if (HeadlessStubs.lastUiMessage != null && !HeadlessStubs.lastUiMessage.isEmpty()) {
            sb.append(",\"last_disconnect_reason\":").append(quote(HeadlessStubs.lastUiMessage));
        }
        sb.append("}");
        return sb.toString();
    }

    private String toolSendChat(JsonValue args) {
        String msg = args != null ? args.getString("message", "") : "";
        msg = msg.replace("\n", " ").trim();
        if (msg.isEmpty()) return "{\"error\":\"empty message\"}";
        Call.sendChatMessage(msg);
        return "{\"sent\":true,\"message\":" + quote(msg) + "}";
    }

    private String toolMoveTo(JsonValue args) {
        int x = args.getInt("x");
        int y = args.getInt("y");
        if (!state.isGame() || player.dead() || world.tile(x, y) == null) {
            return "{\"moving\":false,\"error\":\"no active unit or target out of bounds\"}";
        }
        driver.setMoveTargetTile(x, y);
        return "{\"moving\":true,\"target\":[" + x + "," + y + "]}";
    }

    private static final String TASK_ID_PROPS = "{\"task_id\":{\"type\":\"integer\",\"minimum\":1}}";
    private static final String PLAN_FIELDS = """
        "x":{"type":"integer"},"y":{"type":"integer"},"block":{"type":"string"},
        "rotation":{"type":"integer","minimum":0,"maximum":3},"rot":{"type":"integer","minimum":0,"maximum":3},
        "bridge_to":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
        "config_item":{"type":"string"}
        """;
    private static final String PLAN_ITEM = "{\"type\":\"object\",\"required\":[\"x\",\"y\",\"block\"],\"properties\":{" + PLAN_FIELDS + "}}";
    private static final String FLOW_FIELDS = "\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},"
        + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":128,\"default\":96},"
        + "\"max_nodes\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":256,\"default\":256},"
        + "\"plans\":{\"type\":\"array\",\"maxItems\":512,\"items\":" + PLAN_ITEM + "}";
    private static final String BUILD_FLAGS = "\"allow_merge\":{\"type\":\"boolean\"},\"dry_run\":{\"type\":\"boolean\"}";
    private static final String SINGLE_PROPS = "{" + PLAN_FIELDS + "," + BUILD_FLAGS + "}";
    private static final String BATCH_PROPS = "{\"plans\":{\"type\":\"array\",\"items\":" + PLAN_ITEM + "}," + BUILD_FLAGS + "}";
    private static final String TASK_PROPS = "{\"plans\":{\"type\":\"array\",\"minItems\":1,\"maxItems\":1024,\"items\":" + PLAN_ITEM
        + "},\"batch_size\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":64,\"default\":8}," + BUILD_FLAGS + "}";

    static String toolDef(String name, String desc, String propsJson, String... required) {
        return "{\"name\":" + quote(name) + ",\"description\":" + quote(desc)
            + ",\"inputSchema\":{\"type\":\"object\",\"properties\":" + propsJson
            + (required.length == 0 ? "" : ",\"required\":" + JsonText.strArray(List.of(required))) + "}}";
    }

    private static void addCorsHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, GET, DELETE, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, Mcp-Session-Id");
        ex.getResponseHeaders().set("Access-Control-Expose-Headers", "Mcp-Session-Id");
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
