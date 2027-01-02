package org.webctc.graphql;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import net.minecraft.server.MinecraftServer;
import org.webctc.HttpUtil;
import org.webctc.PlayerSessionManager.PlayerData;
import org.webctc.net.WebServer;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/** /graphql の受け口 (本家 GraphQLRouter)。取得と変更は HTTP、配信は WebSocket (graphql-transport-ws) */
public final class GraphEndpoint {
    public static final String PATH = "/graphql";
    private static final String PROTOCOL = "graphql-transport-ws";
    /** 1 本の接続で同時に動かせる数 (本家) */
    private static final int MAX_OPERATIONS = 32;
    private static final int RAILS_PER_FRAME = 256;
    private static final long INIT_TIMEOUT = 10_000L;

    private record Request(GraphQL.Document document, GraphQL.Operation operation, Map<String, Object> variables) {
    }

    private GraphEndpoint() {
    }

    // ---- HTTP ----

    public static void post(HttpExchange exchange, MinecraftServer server, PlayerData session) throws IOException {
        if (!HttpUtil.method(exchange).equals("POST")) {
            HttpUtil.sendJson(exchange, 405, "");
            return;
        }
        if (!sameOrigin(exchange.getRequestHeaders())) {
            HttpUtil.sendJson(exchange, 403, "");
            return;
        }
        String type = exchange.getRequestHeaders().getFirst("Content-type");
        if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            HttpUtil.sendJson(exchange, 415, "");
            return;
        }
        Request request;
        try {
            request = parse(JsonParser.parseString(HttpUtil.readBody(exchange)));
        } catch (RuntimeException invalid) {
            request = null;
        }
        if (request == null || request.operation.kind().equals("subscription")) {
            HttpUtil.sendJson(exchange, 400, "");
            return;
        }
        HttpUtil.sendJson(exchange, 200, Json.write(execute(request, session, true, server)));
    }

    /** {query, variables, operationName}。読めなければ例外 */
    private static Request parse(JsonElement json) {
        JsonObject body = json.getAsJsonObject();
        GraphQL.Document document = GraphQL.parse(body.get("query").getAsString());
        String name = body.has("operationName") && !body.get("operationName").isJsonNull() ? body.get("operationName").getAsString() : null;
        Map<String, Object> variables = body.has("variables") ? Json.object(Json.plain(body.get("variables"))) : null;
        return new Request(document, document.operation(name), variables == null ? Map.of() : variables);
    }

    /** 取得か変更を 1 回。ゲームのスレッドで順に動かす */
    private static Map<String, Object> execute(Request request, PlayerData session, boolean editor, MinecraftServer server) {
        try {
            return server.submit(() -> {
                Map<String, Object> data = new LinkedHashMap<>();
                boolean mutation = request.operation.kind().equals("mutation");
                String root = mutation ? "Mutation" : "Query";
                for (GraphQL.Field field : request.document.rootFields(request.operation)) {
                    Map<String, Object> args = request.document.arguments(field, request.operation, request.variables);
                    Object value = field.name().equals("__typename") ? root
                        : mutation ? GraphApi.mutation(field.name(), args, session, editor, server) : GraphApi.query(field.name(), args, server);
                    data.put(field.key(), request.document.select(value, field.selections(), Schema.type(root, field.name())));
                }
                return Json.map("data", data);
            }).join();
        } catch (RuntimeException failure) {
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            return Json.map("errors", List.of(Json.map("message", String.valueOf(cause.getMessage()))), "data", null);
        }
    }

    /** Origin が無いか、自分と同じ所から */
    private static boolean sameOrigin(Headers headers) {
        String origin = headers.getFirst("Origin");
        if (origin == null) {
            return true;
        }
        try {
            URI uri = new URI(origin);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getRawAuthority() != null && uri.getRawAuthority().equalsIgnoreCase(headers.getFirst("Host"));
        } catch (Exception invalid) {
            return false;
        }
    }

    // ---- WebSocket ----

    /** 受けないなら null */
    public static WebServer.Listener socket(Headers headers, List<String> protocols, MinecraftServer server, PlayerData session) {
        return protocols.contains(PROTOCOL) ? new Socket(server, session, sameOrigin(headers)) : null;
    }

    private static final class Socket implements WebServer.Listener {
        private final MinecraftServer server;
        private final PlayerData session;
        private final boolean sameOrigin;
        /** id → 止める処理 */
        private final Map<String, Runnable> operations = new ConcurrentHashMap<>();
        private volatile boolean initialised;

        Socket(MinecraftServer server, PlayerData session, boolean sameOrigin) {
            this.server = server;
            this.session = session;
            this.sameOrigin = sameOrigin;
        }

        @Override
        public String protocol() {
            return PROTOCOL;
        }

        @Override
        public void opened(WebServer.Connection connection) {
            if (!this.sameOrigin) {
                connection.close(4403, "Origin forbidden");
                return;
            }
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(INIT_TIMEOUT);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (!this.initialised && connection.isOpen()) {
                    connection.close(4408, "Connection initialisation timeout");
                }
            });
        }

        @Override
        public void text(WebServer.Connection connection, String text) {
            JsonObject message;
            String type;
            try {
                message = JsonParser.parseString(text).getAsJsonObject();
                type = message.get("type").getAsString();
            } catch (RuntimeException invalid) {
                connection.close(4400, "Invalid message");
                return;
            }
            String id = message.has("id") && message.get("id").isJsonPrimitive() ? message.get("id").getAsString() : null;
            switch (type) {
                case "ping" -> send(connection, "pong", null, message.get("payload"));
                case "pong" -> {
                }
                case "connection_init" -> {
                    if (this.initialised) {
                        connection.close(4429, "Too many initialisation requests");
                    } else {
                        this.initialised = true;
                        send(connection, "connection_ack", null, null);
                    }
                }
                case "complete" -> {
                    Runnable cancel = id == null ? null : this.operations.remove(id);
                    if (cancel != null) {
                        cancel.run();
                    }
                }
                case "subscribe" -> {
                    if (!this.initialised) {
                        connection.close(4401, "Connection not initialised");
                        return;
                    }
                    Request request;
                    try {
                        request = parse(message.get("payload"));
                    } catch (RuntimeException invalid) {
                        request = null;
                    }
                    if (id == null || id.isEmpty() || request == null) {
                        connection.close(4400, "Invalid subscribe message");
                    } else if (this.operations.containsKey(id)) {
                        connection.close(4409, "Subscriber already exists");
                    } else if (this.operations.size() >= MAX_OPERATIONS) {
                        send(connection, "error", id, Json.tree(List.of(Json.map("message", "Too many active operations"))));
                    } else {
                        this.start(connection, id, request);
                    }
                }
                default -> connection.close(this.initialised ? 4400 : 4401, this.initialised ? "Unknown message type" : "Connection not initialised");
            }
        }

        @Override
        public void closed(WebServer.Connection connection) {
            this.operations.values().forEach(Runnable::run);
            this.operations.clear();
        }

        private void start(WebServer.Connection connection, String id, Request request) {
            if (!request.operation.kind().equals("subscription")) {
                this.operations.put(id, () -> {
                });
                Thread.ofVirtual().start(() -> {
                    send(connection, "next", id, Json.tree(execute(request, this.session, false, this.server)));
                    this.finish(connection, id);
                });
                return;
            }
            try {
                List<GraphQL.Field> fields = request.document.rootFields(request.operation);
                if (fields.size() != 1) {
                    throw new IllegalArgumentException("A subscription has exactly one field");
                }
                GraphQL.Field field = fields.get(0);
                Map<String, Object> args = request.document.arguments(field, request.operation, request.variables);
                Consumer<Object> emit = value -> {
                    Map<String, Object> data = Json.map(field.key(), request.document.select(value, field.selections(), Schema.type("Subscription", field.name())));
                    if (!send(connection, "next", id, Json.tree(Json.map("data", data)))) {
                        Runnable cancel = this.operations.remove(id);
                        if (cancel != null) {
                            cancel.run();
                        }
                    }
                };
                Feed<?> feed = this.feed(field.name(), args, emit);
                this.operations.put(id, feed::cancel);
                feed.begin();
            } catch (RuntimeException failure) {
                send(connection, "error", id, Json.tree(List.of(Json.map("message", String.valueOf(failure.getMessage())))));
            }
        }

        private void finish(WebServer.Connection connection, String id) {
            if (this.operations.remove(id) != null) {
                send(connection, "complete", id, null);
            }
        }

        /** 配信 1 本。schema の Subscription の欄ごと */
        private Feed<?> feed(String name, Map<String, Object> args, Consumer<Object> emit) {
            Map<String, Object> request = Json.object(args.get("request"));
            switch (name) {
                case "rails":
                    return new Feed<>(WorldStates.rails, positions(request, true), null,
                        batch -> emit.accept(batch(batch, WorldStates.Pos::graph)));
                case "railFrames":
                    return new Feed<>(WorldStates.rails, positions(request, true), null, batch -> {
                        // 最初の全部は 256 本ずつに分ける
                        int offset = 0;
                        do {
                            int end = offset + Math.min(RAILS_PER_FRAME, batch.entries().size() - offset);
                            emit.accept(Json.map("epoch", batch.epoch(), "snapshotOffset", batch.snapshot() ? (Object) offset : null,
                                "snapshotComplete", batch.snapshot() && end == batch.entries().size(),
                                "entries", entries(batch.entries().subList(offset, end), WorldStates.Pos::graph)));
                            offset = end;
                        } while (offset < batch.entries().size());
                    });
                case "signals":
                    return new Feed<>(WorldStates.signals, positions(request, true), null,
                        batch -> emit.accept(batch(batch, WorldStates.Pos::graph)));
                case "formations":
                    return new Feed<>(WorldStates.formations, request(request, key -> ((Number) key).longValue()), null,
                        batch -> emit.accept(batch(batch, key -> key)));
                case "railGroups":
                    return new Feed<>(WorldStates.railGroups, request(request, GraphApi::uuid), null,
                        batch -> emit.accept(batch(batch, key -> key)));
                case "teConRuntime": {
                    String target = GraphApi.uuid(args.get("target"));
                    Map<String, Long> cursors = new HashMap<>();
                    if (args.get("seq") != null) {
                        cursors.put(target, ((Number) args.get("seq")).longValue());
                    }
                    return new Feed<>(WorldStates.teConRuntime, new StateStream.Request<>(Set.of(target), Json.text(args.get("epoch")), cursors), null,
                        batch -> {
                            List<Object> entries = new ArrayList<>();
                            batch.entries().forEach(entry -> entries.add(Json.map("seq", entry.seq(),
                                "leverStates", entry.value() == null ? null : entry.value().get("leverStates"))));
                            emit.accept(Json.map("target", target, "epoch", batch.epoch(), "snapshot", batch.snapshot(), "entries", entries));
                        });
                }
                case "positions": {
                    if (this.session == null) {
                        throw new IllegalStateException("Authentication required");
                    }
                    StateStream.Request<WorldStates.Pos> state = positions(request, false);
                    Positions.Selection selection = Positions.open(this.session.uuid(), Positions.Tool.valueOf(Json.text(args.get("tool"))),
                        GraphApi.uuid(args.get("target")), state.epoch() != null);
                    if (selection == null) {
                        throw new IllegalStateException("Start the position selection first");
                    }
                    return new Feed<>(selection.stream, state, () -> Positions.close(selection),
                        batch -> emit.accept(batch(batch, WorldStates.Pos::graph)));
                }
                default:
                    throw new IllegalArgumentException("Unknown field " + name);
            }
        }
    }

    private static boolean send(WebServer.Connection connection, String type, String id, JsonElement payload) {
        JsonObject message = new JsonObject();
        message.addProperty("type", type);
        if (id != null) {
            message.addProperty("id", id);
        }
        if (payload != null) {
            message.add("payload", payload);
        }
        return connection.send(message.toString());
    }

    /** {keys, epoch, cursors: [{key, seq}]} */
    private static <K> StateStream.Request<K> request(Map<String, Object> request, Function<Object, K> key) {
        Set<K> keys = null;
        if (request.get("keys") != null) {
            keys = new HashSet<>();
            for (Object item : Json.list(request.get("keys"))) {
                keys.add(key.apply(item));
            }
        }
        Map<K, Long> cursors = new HashMap<>();
        for (Object item : Json.list(request.get("cursors"))) {
            Map<String, Object> cursor = Json.object(item);
            cursors.put(key.apply(cursor.get("key")), ((Number) cursor.get("seq")).longValue());
        }
        return new StateStream.Request<>(keys, Json.text(request.get("epoch")), cursors);
    }

    private static StateStream.Request<WorldStates.Pos> positions(Map<String, Object> request, boolean withKeys) {
        StateStream.Request<WorldStates.Pos> parsed = request(request, item -> {
            Map<String, Object> pos = Json.object(item);
            return new WorldStates.Pos(Json.number(pos.get("x"), 0), Json.number(pos.get("y"), 0), Json.number(pos.get("z"), 0));
        });
        return withKeys ? parsed : new StateStream.Request<>(null, parsed.epoch(), parsed.cursors());
    }

    private static <K, V> Map<String, Object> batch(StateStream.Batch<K, V> batch, Function<K, Object> key) {
        return Json.map("epoch", batch.epoch(), "snapshot", batch.snapshot(), "entries", entries(batch.entries(), key));
    }

    private static <K, V> List<Object> entries(List<StateStream.Entry<K, V>> entries, Function<K, Object> key) {
        List<Object> out = new ArrayList<>(entries.size());
        entries.forEach(entry -> out.add(Json.map("key", key.apply(entry.key()), "seq", entry.seq(), "value", entry.value())));
        return out;
    }

    /** 1 人の受け手へ、続きを順に送る */
    private static final class Feed<K> {
        private final StateStream<K, ?> stream;
        private final StateStream.Cursor<K> cursor;
        private final StateStream.Request<K> request;
        private final Runnable onCancel;
        private final Consumer<StateStream.Batch<K, ?>> emit;
        private final Runnable wake = () -> Thread.ofVirtual().start(this::pump);
        private boolean cancelled;

        @SuppressWarnings("unchecked")
        <V> Feed(StateStream<K, V> stream, StateStream.Request<K> request, Runnable onCancel, Consumer<StateStream.Batch<K, V>> emit) {
            this.stream = stream;
            this.request = request;
            this.cursor = new StateStream.Cursor<>(request);
            this.onCancel = onCancel;
            this.emit = batch -> emit.accept((StateStream.Batch<K, V>) batch);
        }

        synchronized void begin() {
            StateStream.Batch<K, ?> first = this.cursor.sent(this.stream.subscribe(this.request, this.wake));
            if (first != null) {
                this.emit.accept(first);
            }
        }

        private synchronized void pump() {
            while (!this.cancelled) {
                StateStream.Batch<K, ?> batch = this.cursor.next(this.stream);
                if (batch == null) {
                    return;
                }
                this.emit.accept(batch);
            }
        }

        synchronized void cancel() {
            if (!this.cancelled) {
                this.cancelled = true;
                this.stream.unsubscribe(this.wake);
                if (this.onCancel != null) {
                    this.onCancel.run();
                }
            }
        }
    }
}
