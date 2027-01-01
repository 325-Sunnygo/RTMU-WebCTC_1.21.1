package org.webctc;

import com.sun.net.httpserver.HttpExchange;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.webctc.graphql.GraphEndpoint;
import org.webctc.legacy.LegacyApi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 本家 WebCTC の Web サーバー。画面のファイル、ログイン、GraphQL、旧 API を出す */
public final class WebCTCServer {
    private static org.webctc.net.WebServer webServer;
    private static MinecraftServer minecraftServer;

    private WebCTCServer() {
    }

    public static void onServerStarted(ServerStartedEvent event) {
        minecraftServer = event.getServer();
        stop();
        try {
            int port = WebCTCConfig.getPortNumber();
            webServer = new org.webctc.net.WebServer(port, WebCTCServer::handle, WebCTCServer::upgrade);
            WebCTCCore.LOGGER.info("WebCTC server started on http://127.0.0.1:{}/ (access: {})",
                    port, WebCTCConfig.origin());
        } catch (IOException e) {
            WebCTCCore.LOGGER.warn("Failed to start WebCTC server", e);
        }
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        stop();
        minecraftServer = null;
    }

    private static void stop() {
        if (webServer != null) {
            webServer.stop();
            webServer = null;
        }
        PlayerSessionManager.clear();
    }

    /** WebSocket へ切り替える要求。受けないなら null */
    private static org.webctc.net.WebServer.Listener upgrade(String path, com.sun.net.httpserver.Headers headers, List<String> protocols) {
        if (minecraftServer == null) {
            return null;
        }
        PlayerSessionManager.PlayerData session = AuthRouter.session(headers);
        if (GraphEndpoint.PATH.equals(path)) {
            return GraphEndpoint.socket(headers, protocols, minecraftServer, session);
        }
        return LegacyApi.socket(path, session == null ? null : session.uuid(), minecraftServer);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (AuthRouter.reject(exchange, path)) {
            return;
        }
        if (GraphEndpoint.PATH.equals(path)) {
            GraphEndpoint.post(exchange, minecraftServer, AuthRouter.session(exchange.getRequestHeaders()));
        } else if (path.equals("/api") || path.startsWith("/api/")) {
            // 旧 API に無い道は、読むだけなら画面へ (本家)
            if (!LegacyApi.handle(exchange, path, minecraftServer)) {
                if (HttpUtil.method(exchange).equals("GET")) {
                    sendStatic(exchange, path);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        } else if (path.startsWith("/auth/")) {
            AuthRouter.handle(exchange, path, minecraftServer);
        } else {
            sendStatic(exchange, path);
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        sendBytes(exchange, status, contentType, bytes);
    }

    private static void sendStatic(HttpExchange exchange, String path) throws IOException {
        String safePath = path == null || path.equals("/") || path.isBlank() ? "/index.html" : path;
        if (safePath.contains("..")) {
            send(exchange, 400, "text/plain; charset=utf-8", "bad path");
            return;
        }
        String resourcePath = "/assets/webctc/html" + safePath;
        try (InputStream input = WebCTCServer.class.getResourceAsStream(resourcePath)) {
            if (input != null) {
                sendBytes(exchange, 200, contentType(safePath), input.readAllBytes());
                return;
            }
        }
        //SPA ルーティング: 拡張子なしは index.html へ
        try (InputStream input = WebCTCServer.class.getResourceAsStream("/assets/webctc/html/index.html")) {
            if (input != null) {
                sendBytes(exchange, 200, "text/html; charset=utf-8", input.readAllBytes());
                return;
            }
        }
        send(exchange, 404, "text/plain; charset=utf-8", "not found");
    }

    private static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static String contentType(String path) {
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }
}
