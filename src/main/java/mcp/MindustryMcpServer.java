package mcp;

import arc.*;
import arc.backend.headless.*;
import arc.graphics.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import com.sun.net.httpserver.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.entities.units.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.net.Net;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.storage.CoreBlock.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static mindustry.Vars.*;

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
        Core.app.addListener(logic = new Logic());
        netServer = new NetServer();
        Core.app.addListener(netClient = new NetClient());
        Core.app.addListener(driver);
        Core.app.addListener(new ApplicationListener() { public void update() { asyncCore.end(); } });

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
        driver.clearMoveTarget();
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
                sendJson(ex, 200, "{\"ok\":true,\"version\":\"0.2.3-v160.9\"}");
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
                    + "\"serverInfo\":{\"name\":\"mindustry-mcp\",\"version\":\"0.2.3-v160.9\"}"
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
                    + toolDef("find_ores", "Find ore clusters on the map (copper, lead, coal, titanium, thorium, scrap, sand), sorted by distance to (x,y) or Core",
                        "{\"item\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"},\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}") + ","
                    + toolDef("inspect_region", "Inspect tiles, ores, walls, and buildings in a region as a compact ASCII grid",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\"}}") + ","
                    + toolDef("get_recipes", "Get exact v160.9 drill rates, crafter inputs/outputs, conveyor speed, power usage, and build costs",
                        "{\"filter\":{\"type\":\"string\"}}") + ","
                    + toolDef("audit_production", "Audit live efficiency, power status, missing inputs, blocked outputs, and core leaks for all player buildings", "{}") + ","
                    + toolDef("pack_drills", "Phase-aligned max-coverage drill packing solver with exit-tile guarantee, ore coverage %, and estimated items/sec",
                        "{\"item\":{\"type\":\"string\"},\"drill\":{\"type\":\"string\"},\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\"},\"max_drills\":{\"type\":\"integer\"},\"require_exit\":{\"type\":\"boolean\"},\"avoid_core\":{\"type\":\"boolean\"},\"auto_build\":{\"type\":\"boolean\"}}") + ","
                    + toolDef("queue_build", "Validate and queue a single block build plan",
                        "{\"block\":{\"type\":\"string\"},\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"rotation\":{\"type\":\"integer\"},\"dry_run\":{\"type\":\"boolean\"}}") + ","
                    + toolDef("batch_build", "Validate (overlap & cost) and queue BuildPlans atomically; supports optional bridge_to:[tx,ty] and config_item per plan",
                        "{\"plans\":{\"type\":\"array\"},\"dry_run\":{\"type\":\"boolean\"}}") + ","
                    + toolDef("queue_deconstruct", "Queue deconstruction of a tile",
                        "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}") + ","
                    + toolDef("route_conveyor", "Auto-route and queue a conveyor belt from (from_x,from_y) to (to_x,to_y); avoids existing belts/buildings and auto-places junctions on perpendicular crossings",
                        "{\"from_x\":{\"type\":\"integer\"},\"from_y\":{\"type\":\"integer\"},\"to_x\":{\"type\":\"integer\"},\"to_y\":{\"type\":\"integer\"}}") + ","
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
            case "find_ores": return toolFindOres(args);
            case "inspect_region": return toolInspectRegion(args);
            case "get_recipes": return ProductionTools.getRecipes(args);
            case "audit_production": return ProductionTools.auditProduction(args);
            case "pack_drills": return ProductionTools.packDrills(args);
            case "queue_build": return toolQueueBuild(args);
            case "batch_build": return ProductionTools.batchBuild(args);
            case "queue_deconstruct": return toolQueueDeconstruct(args);
            case "route_conveyor": return toolRouteConveyor(args);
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
        netClient.disconnectQuietly();
        logic.reset();
        driver.clearMoveTarget();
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
        sb.append(",\"driver_action\":").append(quote(driver.lastAction));

        Unit u = player.unit();
        if (u != null && !player.dead()) {
            sb.append(",\"unit\":{");
            sb.append("\"type\":").append(quote(u.type.name));
            sb.append(",\"tile_x\":").append(u.tileX());
            sb.append(",\"tile_y\":").append(u.tileY());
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

    private String toolFindOres(JsonValue args) {
        String itemName = args != null ? args.getString("item", "copper") : "copper";
        int limit = args != null ? args.getInt("limit", 5) : 5;
        Item target = content.items().find(i -> i.name.equalsIgnoreCase(itemName));
        if (target == null) return "{\"error\":\"unknown item: " + itemName + "\"}";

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
        int refX = (args != null && args.has("x")) ? args.getInt("x") : defaultX;
        int refY = (args != null && args.has("y")) ? args.getInt("y") : defaultY;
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

    private String toolInspectRegion(JsonValue args) {
        int cx = args.getInt("x");
        int cy = args.getInt("y");
        int r = Math.min(args.getInt("radius", 10), 18);
        StringBuilder rows = new StringBuilder("[");
        StringBuilder blds = new StringBuilder("[");
        ObjectSet<Building> seen = new ObjectSet<>();
        boolean firstRow = true, firstB = true;
        for (int y = cy + r; y >= cy - r; y--) {
            if (!firstRow) rows.append(",");
            firstRow = false;
            StringBuilder line = new StringBuilder();
            for (int x = cx - r; x <= cx + r; x++) {
                Tile t = world.tile(x, y);
                if (t == null) { line.append('?'); continue; }
                if (t.build != null) {
                    if (seen.add(t.build)) {
                        if (!firstB) blds.append(",");
                        firstB = false;
                        blds.append("{\"block\":").append(quote(t.build.block.name))
                            .append(",\"x\":").append(t.build.tileX())
                            .append(",\"y\":").append(t.build.tileY())
                            .append(",\"rot\":").append(t.build.rotation)
                            .append(",\"team\":").append(quote(t.build.team.name)).append("}");
                    }
                    String bn = t.build.block.name;
                    if (bn.contains("core")) line.append('K');
                    else if (bn.contains("drill")) line.append('D');
                    else if (bn.contains("conveyor")) line.append(">^<v".charAt(t.build.rotation & 3));
                    else line.append('B');
                } else if (t.solid()) {
                    line.append('#');
                } else if (t.drop() != null) {
                    String oname = t.drop().name;
                    char oc = oname.equals("coal") ? 'o' : oname.equals("copper") ? 'c' : oname.equals("lead") ? 'l' : oname.equals("sand") ? 's' : oname.equals("titanium") ? 't' : '?';
                    line.append(oc);
                } else {
                    line.append('.');
                }
            }
            rows.append(quote(line.toString()));
        }
        rows.append("]");
        blds.append("]");
        return "{\"center\":[" + cx + "," + cy + "],\"radius\":" + r + ",\"legend\":\"K=core,D=drill,>^<v=conveyor,B=building,#=wall,c=copper,l=lead,o=coal,s=sand,t=titanium\",\"grid\":" + rows + ",\"buildings\":" + blds + "}";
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
        driver.setMoveTargetTile(x, y);
        return "{\"moving\":true,\"target\":[" + x + "," + y + "]}";
    }

    private String toolQueueBuild(JsonValue args) {
        String blockName = args.getString("block");
        int x = args.getInt("x");
        int y = args.getInt("y");
        int rot = args.getInt("rotation", 0);
        boolean dryRun = args.getBoolean("dry_run", false);

        Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(blockName));
        if (block == null) return "{\"ok\":false,\"error\":\"unknown block: " + blockName + "\"}";

        boolean valid = Build.validPlace(block, player.team(), x, y, rot);
        if (dryRun || !valid) {
            return "{\"ok\":" + valid + ",\"dry_run\":" + dryRun + ",\"valid_place\":" + valid + ",\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + "}";
        }
        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        u.addBuild(new BuildPlan(x, y, rot, block));
        return "{\"ok\":true,\"queued\":true,\"block\":" + quote(block.name) + ",\"x\":" + x + ",\"y\":" + y + ",\"plans_queued\":" + u.plans.size + "}";
    }

    private String toolQueueDeconstruct(JsonValue args) {
        int x = args.getInt("x");
        int y = args.getInt("y");
        boolean valid = Build.validBreak(player.team(), x, y);
        if (!valid) return "{\"ok\":false,\"valid_break\":false}";
        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"bot unit cannot build\"}";
        u.addBuild(new BuildPlan(x, y));
        return "{\"ok\":true,\"queued\":true,\"x\":" + x + ",\"y\":" + y + "}";
    }

    private String toolRouteConveyor(JsonValue args) {
        int sx = args.getInt("from_x"), sy = args.getInt("from_y");
        int tx = args.getInt("to_x"), ty = args.getInt("to_y");
        Block belt = Blocks.conveyor;
        int w = world.width(), h = world.height();
        if (sx < 0 || sx >= w || sy < 0 || sy >= h || tx < 0 || tx >= w || ty < 0 || ty >= h) {
            return "{\"ok\":false,\"error\":\"coordinates out of bounds\"}";
        }
        Tile startTile = world.tile(sx, sy);
        Tile targetTile = world.tile(tx, ty);
        if (startTile == null || targetTile == null) return "{\"ok\":false,\"error\":\"invalid tile\"}";
        if (startTile.build != null && !(startTile.build.block instanceof Conveyor)) {
            return "{\"ok\":false,\"error\":\"start tile occupied by non-conveyor building\"}";
        }
        boolean targetIsOccupied = targetTile.build != null;

        int[] dx = {1, 0, -1, 0};
        int[] dy = {0, 1, 0, -1};
        int[][] dist = new int[w][h];
        int[][] prev = new int[w][h];
        for (int[] row : dist) Arrays.fill(row, Integer.MAX_VALUE);
        for (int[] row : prev) Arrays.fill(row, -1);

        // Dijkstra state: {cost, idx, incomingDir}
        PriorityQueue<int[]> pq = new PriorityQueue<>(Comparator.comparingInt(a -> a[0]));
        int start = sx + sy * w;
        dist[sx][sy] = 0;
        prev[sx][sy] = start;
        pq.add(new int[]{0, start, -1});

        int reached = -1;
        int limit = 80000, visited = 0;
        while (!pq.isEmpty() && visited++ < limit) {
            int[] top = pq.poll();
            int cost = top[0], cur = top[1], inDir = top[2];
            int x = cur % w, y = cur / w;
            if (cost > dist[x][y]) continue;
            if (targetIsOccupied) {
                if (Math.abs(x - tx) + Math.abs(y - ty) == 1 || (x == tx && y == ty)) {
                    reached = cur;
                    break;
                }
            } else {
                if (x == tx && y == ty) {
                    reached = cur;
                    break;
                }
            }

            for (int d = 0; d < 4; d++) {
                int nx = x + dx[d], ny = y + dy[d];
                if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                Tile nt = world.tile(nx, ny);
                if (nt == null) continue;
                int turnPen = (inDir != -1 && d != inDir) ? 1 : 0;

                // Case 1: Empty buildable tile
                if (nt.build == null) {
                    if (targetIsOccupied && nx == tx && ny == ty) continue;
                    if (Build.validPlace(belt, player.team(), nx, ny, d)) {
                        int hugPen = 0;
                        if (Math.abs(nx - sx) + Math.abs(ny - sy) > 1 && Math.abs(nx - tx) + Math.abs(ny - ty) > 1) {
                            for (int ad = 0; ad < 4; ad++) {
                                Tile adj = world.tile(nx + dx[ad], ny + dy[ad]);
                                if (adj != null && adj.build != null
                                    && (adj.build.block instanceof Drill || adj.build.block instanceof GenericCrafter)) {
                                    hugPen = 6;
                                    break;
                                }
                            }
                        }
                        int nc = cost + 1 + turnPen + hugPen;
                        if (nc < dist[nx][ny]) {
                            dist[nx][ny] = nc;
                            prev[nx][ny] = cur;
                            pq.add(new int[]{nc, nx + ny * w, d});
                        }
                    }
                    continue;
                }

                // Case 2: Perpendicular crossing over 1..2 existing Conveyor tiles -> auto-place Junction(s)
                if (nt.build.block instanceof Conveyor && (nt.build.rotation % 2) != (d % 2)) {
                    for (int k = 1; k <= 2; k++) {
                        int cx = x + dx[d] * k, cy = y + dy[d] * k;
                        if (cx < 0 || cx >= w || cy < 0 || cy >= h) break;
                        Tile ct = world.tile(cx, cy);
                        if (ct == null || ct.build == null || !(ct.build.block instanceof Conveyor)
                            || (ct.build.rotation % 2) == (d % 2)
                            || !Build.validPlace(Blocks.junction, player.team(), cx, cy, 0)) {
                            break;
                        }
                        int ax = x + dx[d] * (k + 1), ay = y + dy[d] * (k + 1);
                        if (ax < 0 || ax >= w || ay < 0 || ay >= h) break;
                        Tile at = world.tile(ax, ay);
                        if (at == null) break;
                        boolean landIsTarget = (ax == tx && ay == ty);
                        if ((at.build == null && Build.validPlace(belt, player.team(), ax, ay, d)) || (targetIsOccupied && landIsTarget)) {
                            int nc = cost + 25 * k + 1 + turnPen;
                            if (nc < dist[ax][ay]) {
                                dist[ax][ay] = nc;
                                prev[ax][ay] = cur;
                                pq.add(new int[]{nc, ax + ay * w, d});
                            }
                            break;
                        }
                    }
                }
            }
        }
        if (reached == -1) return "{\"ok\":false,\"error\":\"no path found\"}";

        List<int[]> waypoints = new ArrayList<>();
        int cur = reached;
        while (true) {
            int x = cur % w, y = cur / w;
            waypoints.add(new int[]{x, y});
            if (cur == start) break;
            cur = prev[x][y];
        }
        Collections.reverse(waypoints);

        Unit u = player.unit();
        if (u == null || !u.canBuild()) return "{\"ok\":false,\"error\":\"unit cannot build\"}";

        int builtCount = 0;
        int junctionCount = 0;
        for (int i = 0; i < waypoints.size(); i++) {
            int x = waypoints.get(i)[0], y = waypoints.get(i)[1];
            boolean isLast = (i + 1 >= waypoints.size());
            if (targetIsOccupied && x == tx && y == ty) break;

            int nx, ny;
            if (!isLast) {
                nx = waypoints.get(i + 1)[0];
                ny = waypoints.get(i + 1)[1];
            } else if (targetIsOccupied) {
                nx = tx; ny = ty;
            } else {
                // Empty target tile: orient into adjacent team Core if present, else continue arrival dir
                int coreDir = -1;
                for (int d = 0; d < 4; d++) {
                    Tile adj = world.tile(x + dx[d], y + dy[d]);
                    if (adj != null && adj.build instanceof CoreBuild && adj.build.team == player.team()) {
                        coreDir = d; break;
                    }
                }
                if (coreDir != -1) {
                    nx = x + dx[coreDir]; ny = y + dy[coreDir];
                } else if (i > 0) {
                    int px = waypoints.get(i - 1)[0], py = waypoints.get(i - 1)[1];
                    nx = x + Integer.signum(x - px); ny = y + Integer.signum(y - py);
                } else {
                    nx = x + 1; ny = y;
                }
            }

            int stepX = Integer.signum(nx - x), stepY = Integer.signum(ny - y);
            int rot = stepX > 0 ? 0 : stepY > 0 ? 1 : stepX < 0 ? 2 : 3;
            u.addBuild(new BuildPlan(x, y, rot, belt));
            builtCount++;

            if (!isLast) {
                int gap = Math.abs(nx - x) + Math.abs(ny - y);
                for (int k = 1; k < gap; k++) {
                    int jx = x + stepX * k, jy = y + stepY * k;
                    u.addBuild(new BuildPlan(jx, jy, 0, Blocks.junction));
                    junctionCount++;
                    builtCount++;
                }
            }
        }
        return "{\"ok\":true,\"length\":" + builtCount + ",\"junctions\":" + junctionCount
            + ",\"start\":[" + sx + "," + sy + "],\"end\":[" + tx + "," + ty + "]}";
    }

    private static String toolDef(String name, String desc, String propsJson) {
        return "{\"name\":" + quote(name) + ",\"description\":" + quote(desc)
            + ",\"inputSchema\":{\"type\":\"object\",\"properties\":" + propsJson + "}}";
    }

    private static String quote(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\"";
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
