package mcp;

import mcp.construction.ConstructionTask;
import mcp.core.Args;
import mcp.core.Plans;
import mcp.power.PowerAudit;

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
import mindustry.world.blocks.storage.CoreBlock.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static mindustry.Vars.*;
import static mcp.core.JsonText.quote;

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
    private static final String VERSION = "0.2.10-dev-v160.9";
    private static final int MAX_REQUEST_BYTES = 2 * 1024 * 1024;
    private final String bindHost;
    private final int mcpPort;
    private final String authToken;
    private final String defaultBotName;
    private final String autoConnectHost;
    private final int autoConnectPort;
    private final List<String> defaultExtraMods;

    private final CopyOnWriteArrayList<String> chatLog = new CopyOnWriteArrayList<>();
    private final BotDriver driver = new BotDriver();
    private final MatchOutcome outcome = new MatchOutcome();
    private final ToolRegistry tools;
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
        this.tools = ToolCatalog.create(this, driver);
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
            }
        });
        Core.app.addListener(logic = new Logic());
        netServer = new NetServer();
        Core.app.addListener(netClient = new NetClient());
        outcome.install();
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
                sendJson(ex, 200, "{\"ok\":true,\"version\":" + quote(VERSION) + "}");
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
            byte[] expected = ("Bearer " + authToken).getBytes(StandardCharsets.UTF_8);
            byte[] actual = auth == null ? new byte[0] : auth.getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(actual, expected)) {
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

        byte[] raw = readRequestBody(ex.getRequestBody());
        if (raw == null) {
            sendJson(ex, 413, "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
            return;
        }
        String body = new String(raw, StandardCharsets.UTF_8);
        JsonValue req;
        try {
            req = new JsonReader().parse(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}");
            return;
        }
        if (req == null || !req.isObject()) {
            sendJson(ex, 400, "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"Invalid Request\"}}");
            return;
        }

        String method = req.has("method") && req.get("method").isString() ? req.getString("method") : "";
        JsonValue idVal = req.get("id");
        String idJson = idVal == null || idVal.isNull() ? "null"
            : (idVal.isString() ? quote(idVal.asString()) : idVal.asString());

        String reqSession = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        ex.getResponseHeaders().set("Mcp-Session-Id", (reqSession != null && !reqSession.isBlank()) ? reqSession : sessionId);

        try {
            if ("initialize".equals(method)) {
                String res = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{"
                    + "\"protocolVersion\":\"2025-03-26\","
                    + "\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"mindustry-mcp\",\"version\":" + quote(VERSION) + "}"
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
                sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                    + ",\"result\":{\"tools\":" + tools.definitions() + "}}");
                return;
            }
            if ("tools/call".equals(method)) {
                JsonValue params = req.get("params");
                if (params == null || !params.isObject() || !params.has("name") || !params.get("name").isString()) {
                    sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32602,\"message\":\"Invalid params\"}}");
                    return;
                }
                JsonValue args = params.get("arguments");
                if (args != null && !args.isNull() && !args.isObject()) {
                    sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32602,\"message\":\"Tool arguments must be an object\"}}");
                    return;
                }
                String toolName = params.getString("name");
                String toolOutput = runOnMainThread(() -> tools.call(toolName, args != null && args.isNull() ? null : args));
                String res = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":" + quote(toolOutput) + "}]}}";
                sendJson(ex, 200, res);
                return;
            }
            sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32601,\"message\":" + quote("Method not found: " + method) + "}}");
        } catch (Exception e) {
            sendJson(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"error\":{\"code\":-32000,\"message\":" + quote(e.toString()) + "}}");
        }
    }

    private static byte[] readRequestBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0, read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_REQUEST_BYTES) return null;
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private <T> T runOnMainThread(Callable<T> task) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Core.app.post(() -> {
            if (cancelled.get()) return;
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            cancelled.set(true);
            throw e;
        }
    }

    String toolConnect(JsonValue args) {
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

    String toolDisconnect() {
        driver.reset();
        netClient.disconnectQuietly();
        logic.reset();
        return "{\"ok\":true,\"disconnected\":true}";
    }

    String toolGetStatus() {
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
        sb.append(",\"rearm\":").append(driver.rearm.status());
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

        CoreBuild core = outcome.appendTo(sb);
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

        sb.append(",\"power\":").append(PowerAudit.status());
        sb.append(",\"power_alert\":").append(PowerAudit.alertSummary());
        sb.append(",\"construction_task\":").append(ConstructionTask.statusSummary());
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

    String toolSendChat(JsonValue args) {
        String msg;
        try {
            msg = Args.reqString(args, "message").replace("\n", " ").trim();
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"sent\":false,\"error\":" + quote(e.getMessage()) + "}";
        }
        if (msg.isEmpty()) return "{\"ok\":false,\"sent\":false,\"error\":\"empty message\"}";
        Call.sendChatMessage(msg);
        return "{\"sent\":true,\"message\":" + quote(msg) + "}";
    }

    String toolMoveTo(JsonValue args) {
        int x, y;
        try {
            x = Args.reqInt(args, "x");
            y = Args.reqInt(args, "y");
        } catch (IllegalArgumentException e) {
            return "{\"ok\":false,\"moving\":false,\"error\":" + quote(e.getMessage()) + "}";
        }
        if (!state.isGame() || player.dead() || world.tile(x, y) == null) {
            return "{\"ok\":false,\"moving\":false,\"error\":\"no active unit or target out of bounds\"}";
        }
        driver.setMoveTargetTile(x, y);
        return "{\"moving\":true,\"target\":[" + x + "," + y + "]}";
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
