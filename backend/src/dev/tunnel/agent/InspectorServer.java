package dev.tunnel.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local HTTP + RFC 6455 WebSocket server (default :4040) for the Live Traffic Inspector UI.
 * Serves the React frontend, pushes live captured HTTP exchanges over WebSockets,
 * and handles Modify & Replay requests straight to the local service.
 */
public final class InspectorServer implements AutoCloseable {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final int port;
    private final int localTargetPort;
    private final TrafficStore trafficStore;
    private final Path webRoot;
    private final Supplier<String> statusJsonSupplier;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<WsClient> wsClients = ConcurrentHashMap.newKeySet();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile boolean running = true;
    private ServerSocket serverSocket;

    public InspectorServer(
            int port,
            int localTargetPort,
            TrafficStore trafficStore,
            Path webRoot,
            Supplier<String> statusJsonSupplier
    ) {
        this.port = port;
        this.localTargetPort = localTargetPort;
        this.trafficStore = trafficStore;
        this.webRoot = webRoot;
        this.statusJsonSupplier = statusJsonSupplier;

        this.trafficStore.subscribe(entry -> {
            String msg = "{\"type\":\"traffic_event\",\"entry\":" + entry.toJson() + "}";
            broadcastWs(msg);
        });
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket(port);
        System.out.printf("[Inspector] Web UI & WebSocket server listening on http://localhost:%d%n", port);
        executor.submit(() -> {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    executor.submit(() -> handleConnection(client));
                } catch (IOException e) {
                    if (running) System.err.println("[Inspector] Accept error: " + e.getMessage());
                }
            }
        });
        executor.submit(() -> {
            while (running) {
                try {
                    Thread.sleep(2000);
                    if (!wsClients.isEmpty()) {
                        broadcastWs("{\"type\":\"tunnel_status\",\"status\":" + statusJsonSupplier.get() + "}");
                    }
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        });
    }

    public int port() {
        return serverSocket != null ? serverSocket.getLocalPort() : port;
    }

    private void handleConnection(Socket socket) {
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            byte[] headBytes = readHttpHead(in);
            if (headBytes.length == 0) {
                socket.close();
                return;
            }
            String head = new String(headBytes, StandardCharsets.ISO_8859_1);
            String[] lines = head.split("\r?\n");
            if (lines.length == 0) {
                socket.close();
                return;
            }
            String[] reqLine = lines[0].split(" ");
            String method = reqLine.length > 0 ? reqLine[0] : "GET";
            String rawPath = reqLine.length > 1 ? reqLine[1] : "/";
            String path = rawPath.contains("?") ? rawPath.substring(0, rawPath.indexOf('?')) : rawPath;

            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(),
                            lines[i].substring(colon + 1).trim());
                }
            }

            if ("websocket".equalsIgnoreCase(headers.get("upgrade")) && "/ws".equals(path)) {
                handleWebSocket(socket, in, out, headers.get("sec-websocket-key"));
                return;
            }

            int contentLength = 0;
            if (headers.containsKey("content-length")) {
                try { contentLength = Integer.parseInt(headers.get("content-length")); } catch (NumberFormatException ignored) {}
            }
            byte[] bodyBytes = contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendJson(out, 204, "");
                socket.close();
                return;
            }

            if ("GET".equalsIgnoreCase(method) && "/api/status".equals(path)) {
                sendJson(out, 200, statusJsonSupplier.get());
            } else if ("GET".equalsIgnoreCase(method) && "/api/requests".equals(path)) {
                sendJson(out, 200, trafficStore.toJsonArray());
            } else if ("POST".equalsIgnoreCase(method) && "/api/clear".equals(path)) {
                trafficStore.clear();
                broadcastWs("{\"type\":\"traffic_cleared\"}");
                sendJson(out, 200, "{\"ok\":true}");
            } else if ("POST".equalsIgnoreCase(method) && "/api/replay".equals(path)) {
                String reqJson = new String(bodyBytes, StandardCharsets.UTF_8);
                TrafficStore.TrafficEntry replayed = executeReplay(reqJson);
                trafficStore.add(replayed);
                sendJson(out, 200, replayed.toJson());
            } else {
                serveStatic(out, path);
            }
            socket.close();
        } catch (Exception e) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out, String wsKey) throws Exception {
        if (wsKey == null) {
            socket.close();
            return;
        }
        String accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1))
        );
        String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(handshake.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        WsClient client = new WsClient(socket, out);
        wsClients.add(client);

        // Send initial snapshot + status
        client.sendText("{\"type\":\"tunnel_status\",\"status\":" + statusJsonSupplier.get() + "}");
        client.sendText("{\"type\":\"traffic_snapshot\",\"entries\":" + trafficStore.toJsonArray() + "}");

        try {
            // Read loop to handle client close/ping frames
            while (running && !socket.isClosed()) {
                int b1 = in.read();
                if (b1 == -1) break;
                int b2 = in.read();
                if (b2 == -1) break;
                int opcode = b1 & 0x0F;
                boolean masked = (b2 & 0x80) != 0;
                long len = b2 & 0x7F;
                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    byte[] ext = in.readNBytes(8);
                    len = 0;
                    for (byte b : ext) len = (len << 8) | (b & 0xFF);
                }
                if (masked) in.readNBytes(4);
                if (len > 0 && len < 1024 * 1024) in.readNBytes((int) len);
                if (opcode == 0x8) break; // Close
            }
        } catch (IOException ignored) {
        } finally {
            wsClients.remove(client);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void broadcastWs(String text) {
        for (WsClient client : wsClients) {
            if (!client.sendText(text)) {
                wsClients.remove(client);
            }
        }
    }

    private TrafficStore.TrafficEntry executeReplay(String reqJson) throws Exception {
        String method = extractJsonString(reqJson, "method", "GET");
        String path = extractJsonString(reqJson, "path", "/");
        if (!path.startsWith("/")) path = "/" + path;
        String body = extractJsonString(reqJson, "body", "");
        Map<String, String> headers = extractJsonHeaders(reqJson);

        URI targetUri = URI.create("http://127.0.0.1:" + localTargetPort + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofSeconds(15));

        for (var entry : headers.entrySet()) {
            String k = entry.getKey();
            if (k.equalsIgnoreCase("host") || k.equalsIgnoreCase("content-length")
                    || k.equalsIgnoreCase("connection") || k.equalsIgnoreCase("transfer-encoding")) {
                continue;
            }
            try {
                builder.header(k, entry.getValue());
            } catch (IllegalArgumentException ignored) {}
        }

        HttpRequest.BodyPublisher publisher = (body == null || body.isEmpty() || "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        builder.method(method.toUpperCase(), publisher);

        long start = System.nanoTime();
        HttpResponse<byte[]> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        double totalMs = Math.round(((System.nanoTime() - start) / 1_000_000.0) * 100.0) / 100.0;

        Map<String, String> respHeaders = new LinkedHashMap<>();
        resp.headers().map().forEach((k, v) -> respHeaders.put(k, String.join(", ", v)));
        String respBody = new String(resp.body(), StandardCharsets.UTF_8);

        return new TrafficStore.TrafficEntry(
                java.util.UUID.randomUUID().toString(),
                0,
                java.time.Instant.now().toString(),
                method.toUpperCase(),
                path,
                headers,
                body,
                resp.statusCode(),
                "",
                respHeaders,
                respBody,
                totalMs,
                totalMs,
                body.getBytes(StandardCharsets.UTF_8).length,
                resp.body().length,
                true
        );
    }

    private void serveStatic(OutputStream out, String path) throws IOException {
        if (webRoot == null || !Files.exists(webRoot)) {
            sendHtml(out, 200, "<html><body style='background:#090b10;color:#e2e8f0;font-family:sans-serif;padding:2rem'>"
                    + "<h2>Tunnel Inspector API Running</h2><p>Build the frontend (`frontend/dist`) to view the dashboard.</p></body></html>");
            return;
        }
        String rel = path.equals("/") ? "index.html" : path.replaceFirst("^/+", "");
        Path resolved = webRoot.resolve(rel).normalize();
        if (!resolved.startsWith(webRoot) || !Files.exists(resolved) || Files.isDirectory(resolved)) {
            resolved = webRoot.resolve("index.html");
        }
        if (!Files.exists(resolved)) {
            sendJson(out, 404, "{\"error\":\"Not Found\"}");
            return;
        }
        byte[] content = Files.readAllBytes(resolved);
        String mime = guessMime(resolved.getFileName().toString());
        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + content.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(content);
        out.flush();
    }

    private static String guessMime(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        String resp = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: application/json\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static void sendHtml(OutputStream out, int code, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        String resp = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static byte[] readHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int prev3 = -1, prev2 = -1, prev1 = -1;
        int b;
        while (buf.size() < 64 * 1024 && (b = in.read()) != -1) {
            buf.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
            if (prev1 == '\n' && b == '\n') break;
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
        return buf.toByteArray();
    }

    private static String extractJsonString(String json, String key, String fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(json);
        if (!m.find()) return fallback;
        return unescapeJson(m.group(1));
    }

    private static Map<String, String> extractJsonHeaders(String json) {
        Map<String, String> map = new LinkedHashMap<>();
        Pattern block = Pattern.compile("\"headers\"\\s*:\\s*\\{([^}]*)\\}");
        Matcher bm = block.matcher(json);
        if (!bm.find()) return map;
        Pattern kv = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher kvm = kv.matcher(bm.group(1));
        while (kvm.find()) {
            map.put(unescapeJson(kvm.group(1)), unescapeJson(kvm.group(2)));
        }
        return map;
    }

    private static String unescapeJson(String s) {
        return s.replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }

    @Override
    public void close() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        wsClients.forEach(WsClient::closeQuietly);
        wsClients.clear();
        executor.shutdownNow();
    }

    private static final class WsClient {
        private final Socket socket;
        private final OutputStream out;

        WsClient(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized boolean sendText(String text) {
            try {
                byte[] payload = text.getBytes(StandardCharsets.UTF_8);
                ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 10);
                frame.write(0x81); // FIN + text opcode
                if (payload.length <= 125) {
                    frame.write(payload.length);
                } else if (payload.length <= 65535) {
                    frame.write(126);
                    frame.write((payload.length >> 8) & 0xFF);
                    frame.write(payload.length & 0xFF);
                } else {
                    frame.write(127);
                    for (int i = 7; i >= 0; i--) {
                        frame.write((int) ((payload.length >> (8 * i)) & 0xFF));
                    }
                }
                frame.write(payload);
                out.write(frame.toByteArray());
                out.flush();
                return true;
            } catch (IOException e) {
                closeQuietly();
                return false;
            }
        }

        void closeQuietly() {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
