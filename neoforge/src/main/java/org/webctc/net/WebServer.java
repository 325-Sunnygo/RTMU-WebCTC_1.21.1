package org.webctc.net;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** HTTP と WebSocket を 1 つの口で受ける。JDK の HttpServer は WebSocket へ切り替えられないので自前 */
public final class WebServer {
    /** WebSocket を受けるか決める */
    public interface Upgrader {
        /** 受けないなら null。protocols: クライアントが出した候補 */
        Listener accept(String path, Headers headers, List<String> protocols);
    }

    /** 1 本の WebSocket。呼び出しは接続ごとに 1 スレッドから */
    public interface Listener {
        /** 候補から選んだ物。選ばなければ null */
        default String protocol() {
            return null;
        }

        default void opened(Connection connection) {
        }

        void text(Connection connection, String message);

        default void closed(Connection connection) {
        }
    }

    private static final int MAX_HEAD = 64 * 1024, MAX_BODY = 16 * 1024 * 1024;
    private static final String WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final ServerSocket server;
    private final HttpHandler http;
    private final Upgrader upgrader;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();

    public WebServer(int port, HttpHandler http, Upgrader upgrader) throws IOException {
        this.server = new ServerSocket(port);
        this.http = http;
        this.upgrader = upgrader;
        Thread accept = new Thread(this::acceptLoop, "WebCTC");
        accept.setDaemon(true);
        accept.start();
    }

    public void stop() {
        try {
            this.server.close();
        } catch (IOException ignored) {
        }
        for (Socket socket : this.open) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void acceptLoop() {
        while (!this.server.isClosed()) {
            try {
                Socket socket = this.server.accept();
                this.open.add(socket);
                // 待つだけの接続が多いので、軽いスレッドを 1 本ずつ
                Thread.ofVirtual().name("WebCTC-connection").start(() -> this.serve(socket));
            } catch (IOException e) {
                if (!this.server.isClosed()) {
                    org.webctc.WebCTCCore.LOGGER.warn("WebCTC accept failed", e);
                }
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            while (true) {
                String requestLine = readLine(in);
                if (requestLine == null) {
                    return;
                }
                if (requestLine.isEmpty()) {
                    continue;
                }
                String[] parts = requestLine.split(" ");
                if (parts.length < 3) {
                    return;
                }
                Headers headers = new Headers();
                int size = requestLine.length();
                for (String line; (line = readLine(in)) != null && !line.isEmpty(); ) {
                    size += line.length();
                    int colon = line.indexOf(':');
                    if (colon <= 0 || size > MAX_HEAD) {
                        return;
                    }
                    headers.add(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
                }
                URI uri = URI.create(parts[1]);
                if ("websocket".equalsIgnoreCase(headers.getFirst("Upgrade"))) {
                    this.upgrade(socket, in, out, uri, headers);
                    return;
                }
                long length = headers.containsKey("Content-length") ? Long.parseLong(headers.getFirst("Content-length")) : 0;
                if (length < 0 || length > MAX_BODY) {
                    return;
                }
                byte[] body = in.readNBytes((int) length);
                if (body.length != length) {
                    return;
                }
                Exchange exchange = new Exchange(socket, parts[0], uri, parts[2], headers, body, out);
                try {
                    this.http.handle(exchange);
                } finally {
                    exchange.close();
                }
                if ("close".equalsIgnoreCase(headers.getFirst("Connection")) || "HTTP/1.0".equals(parts[2])) {
                    return;
                }
            }
        } catch (SocketException | EOFException closed) {
            // 相手が閉じた
        } catch (Exception e) {
            org.webctc.WebCTCCore.LOGGER.debug("WebCTC connection failed", e);
        } finally {
            this.open.remove(socket);
        }
    }

    /** CRLF まで。閉じられたら null */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        for (int c; (c = in.read()) >= 0; ) {
            if (c == '\n') {
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            if (c != '\r') {
                line.write(c);
            }
            if (line.size() > MAX_HEAD) {
                throw new IOException("Header line too long");
            }
        }
        return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
    }

    // ---- WebSocket (RFC 6455) ----

    private void upgrade(Socket socket, InputStream in, OutputStream out, URI uri, Headers headers) throws Exception {
        String key = headers.getFirst("Sec-websocket-key");
        List<String> offered = headers.getOrDefault("Sec-websocket-protocol", List.of()).stream()
            .flatMap(value -> java.util.Arrays.stream(value.split(","))).map(String::trim).toList();
        Listener listener = key == null ? null : this.upgrader.accept(uri.getPath(), headers, offered);
        if (listener == null) {
            out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }
        String accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).getBytes(StandardCharsets.ISO_8859_1)));
        StringBuilder reply = new StringBuilder("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
            .append("Sec-WebSocket-Accept: ").append(accept).append("\r\n");
        if (listener.protocol() != null) {
            reply.append("Sec-WebSocket-Protocol: ").append(listener.protocol()).append("\r\n");
        }
        out.write(reply.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        Connection connection = new Connection(socket, out);
        listener.opened(connection);
        try {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first = in.read(), second = in.read();
                if (second < 0) {
                    return;
                }
                long length = second & 127;
                if (length == 126) {
                    length = (in.read() << 8) | in.read();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = length << 8 | in.read();
                    }
                }
                if (length < 0 || message.size() + length > MAX_BODY) {
                    return;
                }
                byte[] mask = (second & 128) != 0 ? in.readNBytes(4) : new byte[4];
                byte[] payload = in.readNBytes((int) length);
                if (payload.length != length) {
                    return;
                }
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
                int opcode = first & 15;
                if (opcode == 8) {
                    connection.frame(8, payload.length >= 2 ? java.util.Arrays.copyOf(payload, 2) : new byte[0]);
                    return;
                } else if (opcode == 9) {
                    connection.frame(10, payload);
                } else if (opcode <= 2) {
                    message.write(payload);
                    if ((first & 128) != 0) {
                        String text = message.toString(StandardCharsets.UTF_8);
                        message.reset();
                        listener.text(connection, text);
                    }
                }
            }
        } finally {
            connection.closed = true;
            listener.closed(connection);
        }
    }

    /** 開いている WebSocket。送信はどのスレッドからでもよい */
    public static final class Connection {
        private final Socket socket;
        private final OutputStream out;
        private volatile boolean closed;
        /** 受け手が自由に使う物 */
        public final Map<String, Object> attributes = new ConcurrentHashMap<>();

        private Connection(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        public boolean isOpen() {
            return !this.closed && !this.socket.isClosed();
        }

        /** 送れなければ false */
        public boolean send(String text) {
            return this.frame(1, text.getBytes(StandardCharsets.UTF_8));
        }

        public void close(int code, String reason) {
            byte[] text = reason.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[2 + text.length];
            payload[0] = (byte) (code >> 8);
            payload[1] = (byte) code;
            System.arraycopy(text, 0, payload, 2, text.length);
            this.frame(8, payload);
            try {
                this.socket.close();
            } catch (IOException ignored) {
            }
        }

        private synchronized boolean frame(int opcode, byte[] payload) {
            if (this.closed) {
                return false;
            }
            try {
                this.out.write(128 | opcode);
                if (payload.length < 126) {
                    this.out.write(payload.length);
                } else if (payload.length < 65536) {
                    this.out.write(126);
                    this.out.write(payload.length >> 8);
                    this.out.write(payload.length);
                } else {
                    this.out.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        this.out.write((int) ((long) payload.length >> shift));
                    }
                }
                this.out.write(payload);
                this.out.flush();
                return true;
            } catch (IOException e) {
                this.closed = true;
                return false;
            }
        }
    }

    // ---- HTTP ----

    /** 既存の処理がそのまま使えるよう、JDK の HttpExchange の形で渡す */
    private static final class Exchange extends HttpExchange {
        private final Socket socket;
        private final String method, protocol;
        private final URI uri;
        private final Headers requestHeaders, responseHeaders = new Headers();
        private final InputStream requestBody;
        private final OutputStream out;
        private final Map<String, Object> attributes = new HashMap<>();
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private int status = -1;
        /** 長さを先に決めずに書く時 */
        private boolean buffered;
        private boolean finished;

        Exchange(Socket socket, String method, URI uri, String protocol, Headers headers, byte[] body, OutputStream out) {
            this.socket = socket;
            this.method = method.toUpperCase(Locale.ROOT);
            this.uri = uri;
            this.protocol = protocol;
            this.requestHeaders = headers;
            this.requestBody = new ByteArrayInputStream(body);
            this.out = out;
        }

        @Override
        public Headers getRequestHeaders() {
            return this.requestHeaders;
        }

        @Override
        public Headers getResponseHeaders() {
            return this.responseHeaders;
        }

        @Override
        public URI getRequestURI() {
            return this.uri;
        }

        @Override
        public String getRequestMethod() {
            return this.method;
        }

        @Override
        public HttpContext getHttpContext() {
            return null;
        }

        @Override
        public InputStream getRequestBody() {
            return this.requestBody;
        }

        @Override
        public OutputStream getResponseBody() {
            return this.buffered ? this.pending : this.out;
        }

        /** length: 正なら本文の長さ、-1 なら本文なし、0 なら閉じる時に決める */
        @Override
        public void sendResponseHeaders(int code, long length) throws IOException {
            this.status = code;
            if (length == 0) {
                this.buffered = true;
            } else {
                this.writeHead(Math.max(0, length));
            }
        }

        private void writeHead(long length) throws IOException {
            StringBuilder head = new StringBuilder("HTTP/1.1 ").append(this.status).append(" ").append(reason(this.status)).append("\r\n");
            this.responseHeaders.forEach((name, values) -> {
                if (!name.equalsIgnoreCase("Content-length")) {
                    values.forEach(value -> head.append(name).append(": ").append(value).append("\r\n"));
                }
            });
            head.append("Content-Length: ").append(length).append("\r\n\r\n");
            this.out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        }

        @Override
        public void close() {
            if (this.finished) {
                return;
            }
            this.finished = true;
            try {
                if (this.status < 0) {
                    this.status = 500;
                    this.writeHead(0);
                } else if (this.buffered) {
                    this.writeHead(this.pending.size());
                    this.pending.writeTo(this.out);
                }
                this.out.flush();
            } catch (IOException ignored) {
            }
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return (InetSocketAddress) this.socket.getRemoteSocketAddress();
        }

        @Override
        public int getResponseCode() {
            return this.status;
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return (InetSocketAddress) this.socket.getLocalSocketAddress();
        }

        @Override
        public String getProtocol() {
            return this.protocol;
        }

        @Override
        public Object getAttribute(String name) {
            return this.attributes.get(name);
        }

        @Override
        public void setAttribute(String name, Object value) {
            this.attributes.put(name, value);
        }

        @Override
        public void setStreams(InputStream in, OutputStream out) {
            throw new UnsupportedOperationException();
        }

        @Override
        public HttpPrincipal getPrincipal() {
            return null;
        }

        private static String reason(int status) {
            return switch (status) {
                case 200 -> "OK";
                case 201 -> "Created";
                case 204 -> "No Content";
                case 302 -> "Found";
                case 304 -> "Not Modified";
                case 400 -> "Bad Request";
                case 401 -> "Unauthorized";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 409 -> "Conflict";
                default -> status >= 500 ? "Server Error" : "Status";
            };
        }
    }
}
