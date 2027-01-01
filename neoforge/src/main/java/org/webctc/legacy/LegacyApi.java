package org.webctc.legacy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import jp.ngt.rtm.entity.train.EntityTrainBase;
import jp.ngt.rtm.entity.train.util.Formation;
import jp.ngt.rtm.entity.train.util.FormationEntry;
import jp.ngt.rtm.entity.train.util.FormationManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import org.webctc.AuthRouter;
import org.webctc.HttpUtil;
import org.webctc.WayPointData;
import org.webctc.WebCTCCore;
import org.webctc.graphql.Json;
import org.webctc.graphql.Positions;
import org.webctc.graphql.WorldStates;
import org.webctc.net.WebServer;
import org.webctc.railgroup.RailGroupData;
import org.webctc.railgroup.RailGroupData.RailGroup;
import org.webctc.railgroup.RailGroupData.RailGroupFolder;
import org.webctc.tecon.TeConData;
import org.webctc.tecon.TeConRuntimeManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 本家の旧 API (/api 以下の REST と WebSocket)。道順・状態コード・JSON の形を本家の adapter/legacy に合わせる。
 * 書き込みはログインが要り、していなければ /login へ回す。見つからない時と形の違う要求は、中身の無い答え
 */
public final class LegacyApi {
    private static final String JSON = "application/json; charset=UTF-8";
    private static final Reply OK = status(200), BAD_REQUEST = status(400), NOT_FOUND = status(404), METHOD_NOT_ALLOWED = status(405),
        LOGIN = new Reply(302, null, null, "/login");

    private record Reply(int status, String type, String body, String location) {
        static Reply json(Object value) {
            return json(200, value);
        }

        static Reply json(int status, Object value) {
            return new Reply(status, JSON, Json.write(value), null);
        }
    }

    private static Reply status(int status) {
        return new Reply(status, null, null, null);
    }

    /** 答えを決めて、そこで処理をやめる */
    private static final class Stop extends RuntimeException {
        final Reply reply;

        Stop(Reply reply) {
            super(null, null, false, false);
            this.reply = reply;
        }
    }

    private LegacyApi() {
    }

    // ---- REST ----

    /** /api 以下の要求。ここの道でなければ false */
    public static boolean handle(HttpExchange exchange, String path, MinecraftServer server) throws IOException {
        String[] at = path.equals("/api") ? new String[0] : path.substring(5).split("/", -1);
        Reply reply;
        try {
            reply = route(exchange, HttpUtil.method(exchange), at, server);
        } catch (Stop stop) {
            reply = stop.reply;
        } catch (RuntimeException e) {
            // 数や UUID として読めない道は 500 (本家)
            reply = status(500);
        }
        if (reply == null) {
            return false;
        }
        if (reply.location != null) {
            exchange.getResponseHeaders().set("Location", reply.location);
        }
        if (reply.body == null) {
            exchange.sendResponseHeaders(reply.status, -1);
            return true;
        }
        byte[] bytes = reply.body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", reply.type);
        exchange.sendResponseHeaders(reply.status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return true;
    }

    private static Reply route(HttpExchange exchange, String method, String[] at, MinecraftServer server) throws IOException {
        if (at.length == 0) {
            return read(method, () -> index(exchange));
        }
        return switch (at[0]) {
            case "openapi.json" -> at.length == 1 ? read(method, LegacyApi::openApi) : null;
            case "swagger" -> at.length == 1 ? read(method, () -> new Reply(302, null, null, "/swagger/index.html")) : null;
            case "formations" -> formations(method, at, server);
            case "trains" -> trains(method, at, server);
            case "rails" -> rails(exchange, method, at, server);
            case "signals" -> signals(exchange, method, at);
            case "railgroups" -> railGroups(exchange, method, at, server);
            case "tecons" -> teCons(exchange, method, at, server);
            case "waypoints" -> wayPoints(exchange, method, at, server);
            default -> null;
        };
    }

    private static Reply read(String method, Supplier<Reply> reply) {
        return method.equals("GET") ? reply.get() : METHOD_NOT_ALLOWED;
    }

    /** 世界の物はサーバーのスレッドで読む */
    private static Reply world(MinecraftServer server, Supplier<Reply> work) {
        if (server == null || !server.isRunning()) {
            return status(503);
        }
        try {
            return server.submit(work).get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Stop stop) {
                return stop.reply;
            }
            WebCTCCore.LOGGER.debug("WebCTC request failed", e.getCause());
            return status(500);
        } catch (TimeoutException e) {
            return status(503);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return status(503);
        }
    }

    /** ログインしていなければ /login へ */
    private static void login(HttpExchange exchange) {
        if (AuthRouter.session(exchange.getRequestHeaders()) == null) {
            throw new Stop(LOGIN);
        }
    }

    /** JSON の本文。JSON として送られていなければ 415、読めなければ 400 (本家) */
    private static Map<String, Object> body(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.trim().toLowerCase().startsWith("application/json")) {
            throw new Stop(status(415));
        }
        try {
            return Objects.requireNonNull(Json.object(Json.plain(JsonParser.parseString(HttpUtil.readBody(exchange)))));
        } catch (RuntimeException e) {
            throw new Stop(BAD_REQUEST);
        }
    }

    private static <T> T found(T value) {
        if (value == null) {
            throw new Stop(NOT_FOUND);
        }
        return value;
    }

    private static Integer integer(HttpExchange exchange, String name) {
        try {
            return Integer.valueOf(HttpUtil.queryParam(exchange, name));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String uuid(String text) {
        return UUID.fromString(text).toString();
    }

    private static Reply index(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null) {
            host = "localhost:" + exchange.getLocalAddress().getPort();
        }
        String base = "http://" + (host.endsWith(":80") ? host.substring(0, host.length() - 3) : host) + exchange.getRequestURI();
        return new Reply(200, "text/plain; charset=UTF-8", String.join("\n", "This is WebCTC API. ", base, base + "/formations",
            base + "/formations/<formationId>", base + "/formations/<formationId>/trains", base + "/trains", base + "/trains/<entityId>",
            base + "/rails", base + "/rails/rail?x=<x>&y=<y>&z=<z>", base + "/signals", base + "/signals/signal?x=<x>&y=<y>&z=<z>"), null);
    }

    private static Reply openApi() {
        try (InputStream input = LegacyApi.class.getResourceAsStream("/assets/webctc/html/openapi.json")) {
            return input == null ? NOT_FOUND : new Reply(200, "application/json", new String(input.readAllBytes(), StandardCharsets.UTF_8), null);
        } catch (IOException e) {
            return NOT_FOUND;
        }
    }

    private static Reply formations(String method, String[] at, MinecraftServer server) {
        if (at.length > 3 || at.length == 3 && !at[2].equals("trains")) {
            return null;
        }
        if (!method.equals("GET")) {
            return METHOD_NOT_ALLOWED;
        }
        FormationManager manager = FormationManager.getInstance(false);
        if (at.length == 1) {
            return world(server, () -> Reply.json(manager.getFormations().values().stream().filter(Objects::nonNull).map(LegacyJson::formation).toList()));
        }
        long id = Long.parseLong(at[1]);
        return world(server, () -> {
            Formation formation = found(manager.getFormation(id));
            if (at.length == 2) {
                return Reply.json(LegacyJson.formation(formation));
            }
            List<Object> trains = new ArrayList<>();
            for (FormationEntry entry : found(formation.entries)) {
                if (entry != null && entry.train != null) {
                    trains.add(LegacyJson.train(entry.train));
                }
            }
            return Reply.json(trains);
        });
    }

    private static Reply trains(String method, String[] at, MinecraftServer server) {
        if (at.length > 2) {
            return null;
        }
        if (!method.equals("GET")) {
            return METHOD_NOT_ALLOWED;
        }
        if (at.length == 1) {
            return world(server, () -> Reply.json(server.overworld().getEntities(EntityTypeTest.forClass(EntityTrainBase.class), train -> true)
                .stream().map(LegacyJson::train).toList()));
        }
        int id = Integer.parseInt(at[1]);
        return world(server, () -> {
            Entity entity = found(server.overworld().getEntity(id));
            // 列車でない物の番号なら 500 (本家)
            return Reply.json(LegacyJson.train((EntityTrainBase) entity));
        });
    }

    private static Reply rails(HttpExchange exchange, String method, String[] at, MinecraftServer server) {
        if (at.length == 1) {
            return read(method, () -> Reply.json(WorldStates.cachedRails().values().stream().map(LegacyJson::rail).toList()));
        }
        if (at.length != 2 || !at[1].equals("rail")) {
            return null;
        }
        if (!method.equals("GET")) {
            return METHOD_NOT_ALLOWED;
        }
        Integer x = integer(exchange, "x"), y = integer(exchange, "y"), z = integer(exchange, "z");
        if (x == null || y == null || z == null) {
            return NOT_FOUND;
        }
        // 覚えている物ではなく、今そこにあるレール
        return world(server, () -> Reply.json(LegacyJson.rail(found(WorldStates.rail(server.overworld(), new WorldStates.Pos(x, y, z))))));
    }

    private static Reply signals(HttpExchange exchange, String method, String[] at) {
        if (at.length > 2) {
            return null;
        }
        if (!method.equals("GET")) {
            return METHOD_NOT_ALLOWED;
        }
        Map<WorldStates.Pos, Map<String, Object>> signals = WorldStates.cachedSignals();
        if (at.length == 1) {
            return Reply.json(signals.values().stream().map(LegacyJson::signal).toList());
        }
        WorldStates.Pos pos;
        if (at[1].equals("signal")) {
            Integer x = integer(exchange, "x"), y = integer(exchange, "y"), z = integer(exchange, "z");
            if (x == null || y == null || z == null) {
                return BAD_REQUEST;
            }
            pos = new WorldStates.Pos(x, y, z);
        } else {
            // 1 つの数にまとめた位置。上から x 26 ビット、y 12 ビット、z 26 ビット
            long packed;
            try {
                packed = Long.parseLong(at[1]);
            } catch (NumberFormatException e) {
                return BAD_REQUEST;
            }
            pos = new WorldStates.Pos((int) (packed >> 38), (int) (packed << 26 >> 52), (int) (packed << 38 >> 38));
        }
        return Reply.json(LegacyJson.signal(found(signals.get(pos))));
    }

    private static Map<String, Object> railGroup(RailGroup group) {
        return LegacyJson.railGroup(Json.object(Json.plain(group)));
    }

    private static Map<String, Object> folder(RailGroupFolder folder) {
        return LegacyJson.folder(Json.object(Json.plain(folder)));
    }

    private static Reply railGroups(HttpExchange exchange, String method, String[] at, MinecraftServer server) throws IOException {
        if (at.length == 1) {
            return switch (method) {
                case "GET" -> world(server, () -> Reply.json(RailGroupData.railGroupList.stream().map(LegacyApi::railGroup).toList()));
                case "POST" -> {
                    login(exchange);
                    yield world(server, () -> {
                        RailGroup group = new RailGroup();
                        RailGroupData.railGroupList.add(group);
                        RailGroupData.markDirty();
                        return Reply.json(railGroup(group));
                    });
                }
                default -> METHOD_NOT_ALLOWED;
            };
        }
        if (at[1].equals("folders")) {
            return at.length == 2 ? folders(exchange, method, server) : at.length == 3 ? folder(exchange, method, at[2], server) : null;
        }
        if (at.length != 2) {
            // 位置を送る WebSocket は、ログインしていなければ /login へ
            if (at.length == 3 && at[1].equals("ws") && (at[2].equals("block") || at[2].equals("signal"))
                && "websocket".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Upgrade"))) {
                login(exchange);
            }
            return null;
        }
        switch (method) {
            case "GET": {
                String id = uuid(at[1]);
                return world(server, () -> Reply.json(railGroup(found(RailGroupData.findRailGroup(id)))));
            }
            case "PUT": {
                login(exchange);
                String id = uuid(at[1]);
                found(RailGroupData.findRailGroup(id));
                RailGroup updated = parsed(body(exchange), RailGroup.class);
                if (updated.name == null || hasNull(updated.railPosList) || hasNull(updated.rsPosList) || hasNull(updated.nextRailGroupList)
                    || hasNull(updated.displayPosList) || hasNull(updated.switchSettings)) {
                    return BAD_REQUEST;
                }
                return world(server, () -> {
                    found(RailGroupData.findRailGroup(id)).updateBy(updated);
                    RailGroupData.markDirty();
                    // 答えは保存した物ではなく、送られて来た物 (本家)
                    return Reply.json(railGroup(updated));
                });
            }
            case "DELETE": {
                login(exchange);
                String id = uuid(at[1]);
                return world(server, () -> {
                    RailGroupData.railGroupList.remove(found(RailGroupData.findRailGroup(id)));
                    RailGroupData.markDirty();
                    return OK;
                });
            }
            default:
                return METHOD_NOT_ALLOWED;
        }
    }

    private static <T> T parsed(Map<String, Object> body, Class<T> type) {
        try {
            return Objects.requireNonNull(Json.bean(body, type));
        } catch (RuntimeException e) {
            throw new Stop(BAD_REQUEST);
        }
    }

    private static boolean hasNull(List<?> list) {
        return list == null || list.contains(null);
    }

    private static Reply folders(HttpExchange exchange, String method, MinecraftServer server) {
        return switch (method) {
            case "GET" -> world(server, () -> Reply.json(RailGroupData.folderList.stream().map(LegacyApi::folder).toList()));
            case "POST" -> {
                login(exchange);
                yield world(server, () -> {
                    RailGroupFolder folder = new RailGroupFolder();
                    RailGroupData.folderList.add(folder);
                    RailGroupData.markDirty();
                    return Reply.json(folder(folder));
                });
            }
            default -> METHOD_NOT_ALLOWED;
        };
    }

    private static Reply folder(HttpExchange exchange, String method, String text, MinecraftServer server) throws IOException {
        if (!method.equals("PUT") && !method.equals("DELETE")) {
            return METHOD_NOT_ALLOWED;
        }
        login(exchange);
        String id = uuid(text);
        found(RailGroupData.findFolder(id));
        if (method.equals("PUT")) {
            RailGroupFolder updated = parsed(body(exchange), RailGroupFolder.class);
            if (updated.name == null) {
                return BAD_REQUEST;
            }
            return world(server, () -> {
                RailGroupFolder folder = found(RailGroupData.findFolder(id));
                folder.name = updated.name;
                folder.parentUuid = updated.parentUuid;
                RailGroupData.markDirty();
                return Reply.json(folder(folder));
            });
        }
        return world(server, () -> {
            // 中の物は 1 つ上のフォルダへ移す
            RailGroupFolder folder = found(RailGroupData.findFolder(id));
            RailGroupData.folderList.forEach(other -> {
                if (folder.uuid.equals(other.parentUuid)) {
                    other.parentUuid = folder.parentUuid;
                }
            });
            RailGroupData.railGroupList.forEach(group -> {
                if (folder.uuid.equals(group.folderUuid)) {
                    group.folderUuid = folder.parentUuid;
                }
            });
            RailGroupData.folderList.remove(folder);
            RailGroupData.markDirty();
            return OK;
        });
    }

    private static Reply teCons(HttpExchange exchange, String method, String[] at, MinecraftServer server) throws IOException {
        if (at.length == 1) {
            return switch (method) {
                case "GET" -> world(server, () -> Reply.json(TeConData.teConList.values().stream().map(LegacyJson::teCon).toList()));
                case "POST" -> {
                    login(exchange);
                    yield world(server, () -> {
                        JsonObject teCon = TeConData.create();
                        TeConData.markDirty();
                        return Reply.json(LegacyJson.teCon(teCon));
                    });
                }
                default -> METHOD_NOT_ALLOWED;
            };
        }
        if (at.length == 3 && at[2].equals("runtime")) {
            if (!method.equals("GET")) {
                return METHOD_NOT_ALLOWED;
            }
            String id = uuid(at[1]);
            return world(server, () -> Reply.json(LegacyJson.runtime(WorldStates.runtime(found(TeConData.teConList.get(id))))));
        }
        if (at.length == 3 && at[2].equals("operate")) {
            if (!method.equals("POST")) {
                return METHOD_NOT_ALLOWED;
            }
            login(exchange);
            String id = uuid(at[1]);
            found(TeConData.teConList.get(id));
            Map<String, Object> request = body(exchange);
            String leverId = Json.text(request.get("leverId")), side = Json.text(request.get("side")), actionType = Json.text(request.get("actionType"));
            if (leverId == null || !("L".equals(side) || "R".equals(side)) || !("REQUEST".equals(actionType) || "RETURN".equals(actionType))) {
                return BAD_REQUEST;
            }
            return world(server, () -> {
                JsonObject result = JsonParser.parseString(TeConRuntimeManager.operate(found(TeConData.teConList.get(id)), leverId, side,
                    Json.text(request.get("routeId")), actionType)).getAsJsonObject();
                boolean ok = result.get("ok").getAsBoolean();
                Map<String, Object> response = Json.map("ok", ok), state = LegacyJson.runtime(Json.object(Json.plain(result.get("runtimeState"))));
                if (!result.get("message").getAsString().isEmpty()) {
                    response.put("message", result.get("message").getAsString());
                }
                if (!state.isEmpty()) {
                    response.put("runtimeState", state);
                }
                return Reply.json(ok ? 200 : 409, response);
            });
        }
        if (at.length != 2) {
            return null;
        }
        switch (method) {
            case "GET": {
                String id = uuid(at[1]);
                return world(server, () -> Reply.json(LegacyJson.teCon(found(TeConData.teConList.get(id)))));
            }
            case "PUT": {
                login(exchange);
                String id = uuid(at[1]);
                found(TeConData.teConList.get(id));
                Map<String, Object> updated = body(exchange);
                JsonArray parts;
                try {
                    parts = Json.tree(LegacyJson.storedParts(updated.get("parts"))).getAsJsonArray();
                } catch (RuntimeException e) {
                    return BAD_REQUEST;
                }
                if (!(updated.getOrDefault("name", "Default Name") instanceof String name)) {
                    return BAD_REQUEST;
                }
                return world(server, () -> {
                    JsonObject teCon = found(TeConData.teConList.get(id));
                    teCon.addProperty("name", name);
                    teCon.add("parts", parts);
                    TeConData.markDirty();
                    return OK;
                });
            }
            case "DELETE": {
                login(exchange);
                String id = uuid(at[1]);
                return world(server, () -> {
                    found(TeConData.teConList.get(id));
                    TeConData.delete(id);
                    TeConData.markDirty();
                    return OK;
                });
            }
            default:
                return METHOD_NOT_ALLOWED;
        }
    }

    @SuppressWarnings("unchecked")
    private static Reply wayPoints(HttpExchange exchange, String method, String[] at, MinecraftServer server) throws IOException {
        if (at.length == 1) {
            return read(method, () -> world(server, () -> Reply.json(WayPointData.all(server).stream()
                .map(stored -> LegacyJson.wayPoint((Map<String, Object>) Json.plain(stored))).toList())));
        }
        if (at.length == 2) {
            if (!method.equals("PATCH")) {
                return METHOD_NOT_ALLOWED;
            }
            login(exchange);
            Map<String, Object> wayPoint = body(exchange);
            if (!(wayPoint.get("identifyName") instanceof String)) {
                return BAD_REQUEST;
            }
            Map<String, Object> stored = LegacyJson.storedWayPoint(wayPoint);
            return world(server, () -> {
                WayPointData.put(server, at[1], Json.tree(stored).getAsJsonObject());
                return Reply.json(LegacyJson.wayPoint(stored));
            });
        }
        if (at.length == 3 && at[2].equals("delete")) {
            if (!method.equals("DELETE")) {
                return METHOD_NOT_ALLOWED;
            }
            login(exchange);
            return world(server, () -> {
                WayPointData.remove(server, at[1]);
                return OK;
            });
        }
        return null;
    }

    // ---- WebSocket ----

    /** 1 本の接続。送信は順番を守って別のスレッドで (サーバーの tick を待たせない) */
    private static final class Client {
        /** 受け取りの遅い相手にためておく数。あふれたら切る */
        private static final int QUEUE = 1024;

        final WebServer.Connection connection;
        private final ThreadPoolExecutor sender;

        Client(WebServer.Connection connection) {
            this.connection = connection;
            this.sender = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(QUEUE), Thread.ofVirtual().factory(),
                (task, pool) -> connection.close(1008, "Too slow"));
        }

        void send(String json) {
            this.send(json, null);
        }

        /** then: 送れた後にすること */
        void send(String json, Runnable then) {
            this.sender.execute(() -> {
                if (this.connection.send(json) && then != null) {
                    then.run();
                }
            });
        }

        void close() {
            this.sender.shutdownNow();
        }
    }

    /** 見張る物ごとに、前に送った状態を覚えておく */
    private static final class Watch<K> {
        private final Client client;
        private final Map<K, Map<String, Object>> last = new LinkedHashMap<>();

        Watch(Client client, List<K> keys) {
            this.client = client;
            keys.forEach(key -> this.last.put(key, null));
        }

        /** state: 見張る物 → 今の状態。変わった物だけ送る */
        void update(Function<K, Map<String, Object>> state) {
            for (Map.Entry<K, Map<String, Object>> entry : this.last.entrySet()) {
                Map<String, Object> now = state.apply(entry.getKey());
                if (!now.equals(entry.setValue(now))) {
                    this.client.send(Json.write(now));
                }
            }
        }
    }

    private static final List<Client> railClients = new CopyOnWriteArrayList<>();
    private static final List<Watch<WorldStates.Pos>> signalWatches = new CopyOnWriteArrayList<>();
    private static final List<Watch<String>> railGroupWatches = new CopyOnWriteArrayList<>();
    private static final Map<Positions.Tool, Map<UUID, Client>> positionClients = new EnumMap<>(Map.of(
        Positions.Tool.BLOCK, new ConcurrentHashMap<>(), Positions.Tool.SIGNAL, new ConcurrentHashMap<>()));

    /** 旧 API の WebSocket。ここの道でなければ (位置の道でログインしていなければ) null。player: ログインしている人 */
    public static WebServer.Listener socket(String path, UUID player, MinecraftServer server) {
        return switch (path) {
            case "/api/rails/ws" -> new Socket() {
                @Override
                public void opened(WebServer.Connection connection) {
                    super.opened(connection);
                    railClients.add(this.client);
                }

                @Override
                void release() {
                    railClients.remove(this.client);
                }
            };
            case "/api/signals/state/ws" -> new Socket() {
                private Watch<WorldStates.Pos> watch;

                @Override
                void first(List<Object> keys) {
                    List<WorldStates.Pos> signals = new ArrayList<>();
                    for (Object key : keys) {
                        Map<String, Object> pos = Objects.requireNonNull(Json.object(key));
                        WorldStates.Pos signal = new WorldStates.Pos(((Number) pos.get("x")).intValue(), ((Number) pos.get("y")).intValue(),
                            ((Number) pos.get("z")).intValue());
                        if (WorldStates.cachedSignals().containsKey(signal) && !signals.contains(signal)) {
                            signals.add(signal);
                        }
                    }
                    signalWatches.add(this.watch = new Watch<>(this.client, signals));
                }

                @Override
                void release() {
                    signalWatches.remove(this.watch);
                }
            };
            case "/api/railgroups/state/ws" -> new Socket() {
                private Watch<String> watch;

                @Override
                void first(List<Object> keys) {
                    List<String> groups = new ArrayList<>();
                    for (Object key : keys) {
                        String id = uuid((String) key);
                        if (RailGroupData.findRailGroup(id) != null && !groups.contains(id)) {
                            groups.add(id);
                        }
                    }
                    railGroupWatches.add(this.watch = new Watch<>(this.client, groups));
                }

                @Override
                void release() {
                    railGroupWatches.remove(this.watch);
                }
            };
            case "/api/railgroups/ws/block" -> player == null ? null : position(player, Positions.Tool.BLOCK, server);
            case "/api/railgroups/ws/signal" -> player == null ? null : position(player, Positions.Tool.SIGNAL, server);
            default -> null;
        };
    }

    /** 届く物は 1 通目だけ読む (見張る物の配列)。読めなければ切る */
    private abstract static class Socket implements WebServer.Listener {
        Client client;
        private boolean started;

        @Override
        public void opened(WebServer.Connection connection) {
            this.client = new Client(connection);
        }

        @Override
        public void text(WebServer.Connection connection, String message) {
            if (this.started) {
                return;
            }
            this.started = true;
            try {
                this.first(Json.list(Json.plain(JsonParser.parseString(message).getAsJsonArray())));
            } catch (RuntimeException e) {
                connection.close(1011, "Internal error");
            }
        }

        void first(List<Object> keys) {
        }

        abstract void release();

        @Override
        public void closed(WebServer.Connection connection) {
            this.release();
            this.client.close();
        }
    }

    /** その人に道具を渡して、ゲームの中でクリックした位置を送る。1 人に 1 本で、後からつないだ方が受け取る */
    private static WebServer.Listener position(UUID player, Positions.Tool tool, MinecraftServer server) {
        Map<UUID, Client> clients = positionClients.get(tool);
        return new Socket() {
            @Override
            public void opened(WebServer.Connection connection) {
                super.opened(connection);
                boolean ready;
                try {
                    ready = server.submit(() -> Positions.prepare(player, tool, false)).get(5, TimeUnit.SECONDS);
                } catch (InterruptedException | ExecutionException | TimeoutException e) {
                    ready = false;
                }
                if (ready) {
                    clients.put(player, this.client);
                } else {
                    connection.close(1000, "");
                }
            }

            @Override
            void release() {
                clients.remove(player, this.client);
            }
        };
    }

    /** 変わったレール (1 秒ごと)。サーバーのスレッドから */
    public static void rails(List<Map<String, Object>> changed) {
        if (!changed.isEmpty() && !railClients.isEmpty()) {
            String json = Json.write(changed.stream().map(LegacyJson::rail).toList());
            railClients.forEach(client -> client.send(json));
        }
    }

    /** 信号機とレールグループの状態 (毎 tick)。groups: 今のレールグループの状態 */
    public static void tick(Map<String, Map<String, Object>> groups) {
        if (!signalWatches.isEmpty()) {
            Map<WorldStates.Pos, Map<String, Object>> signals = WorldStates.cachedSignals();
            signalWatches.forEach(watch -> watch.update(pos -> {
                Map<String, Object> signal = signals.get(pos);
                return Json.map("pos", pos.graph(), "level", signal == null ? 0 : signal.get("signalLevel"));
            }));
        }
        railGroupWatches.forEach(watch -> watch.update(id -> {
            Map<String, Object> state = groups.get(id);
            // 消されたレールグループは、何も無い状態
            return state != null ? state : Json.map("uuid", id, "locked", false, "reserved", false, "trainOnRail", false, "trainName", null);
        }));
    }

    /** ゲームの中でクリックした位置。旧 API の画面がつながっていれば送って true。sent: 送れた後に呼ぶ (送信のスレッドから) */
    public static boolean position(UUID player, Positions.Tool tool, WorldStates.Pos position, Runnable sent) {
        Client client = positionClients.get(tool).get(player);
        if (client == null) {
            return false;
        }
        client.send(Json.write(position.graph()), sent);
        return true;
    }

    public static void reset() {
        railClients.clear();
        signalWatches.clear();
        railGroupWatches.clear();
        positionClients.values().forEach(Map::clear);
    }
}
