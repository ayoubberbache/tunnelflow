package dev.tunnel.edge;

import dev.tunnel.protocol.Frame;
import dev.tunnel.protocol.FrameCodec;
import dev.tunnel.protocol.FrameType;
import dev.tunnel.protocol.MuxSession;
import dev.tunnel.security.JwtAuth;
import dev.tunnel.security.TlsContextFactory;
import dev.tunnel.security.TokenBucketLimiter;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Public Edge Relay Server:
 *  - Control Plane (default :7000, TLS 1.3): authenticates tunnel agents via JWT/API-key and holds persistent MuxSessions.
 *  - Public HTTP (:8080 or :80) & HTTPS (:8443 or :443, TLS 1.3): routes incoming traffic by TLS SNI or HTTP Host header
 *    (with X-Tunnel-Subdomain and --default-subdomain fallback) into virtual streams over the matching MuxSession.
 */
public final class EdgeServer implements AutoCloseable {
    private static final int IO_CHUNK = 32 * 1024;
    private static final int MAX_HTTP_HEAD = 64 * 1024;

    private final int httpPort;
    private final int httpsPort;
    private final int controlPort;
    private final String bindHost;
    private final String baseDomain;
    private final String defaultSubdomain;
    private final JwtAuth jwtAuth;
    private final TokenBucketLimiter rateLimiter;
    private final TunnelRegistry registry = new TunnelRegistry();
    private final SSLContext sslContext;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private volatile boolean running = true;
    private ServerSocket httpServer;
    private SSLServerSocket httpsServer;
    private SSLServerSocket controlServer;

    public EdgeServer(
            int httpPort,
            int httpsPort,
            int controlPort,
            String baseDomain,
            JwtAuth jwtAuth,
            TokenBucketLimiter rateLimiter,
            Path keystorePath,
            String keystorePassword
    ) throws Exception {
        this("0.0.0.0", httpPort, httpsPort, controlPort, baseDomain, null, jwtAuth, rateLimiter, keystorePath, keystorePassword);
    }

    public EdgeServer(
            int httpPort,
            int httpsPort,
            int controlPort,
            String baseDomain,
            String defaultSubdomain,
            JwtAuth jwtAuth,
            TokenBucketLimiter rateLimiter,
            Path keystorePath,
            String keystorePassword
    ) throws Exception {
        this("0.0.0.0", httpPort, httpsPort, controlPort, baseDomain, defaultSubdomain, jwtAuth, rateLimiter, keystorePath, keystorePassword);
    }

    public EdgeServer(
            String bindHost,
            int httpPort,
            int httpsPort,
            int controlPort,
            String baseDomain,
            String defaultSubdomain,
            JwtAuth jwtAuth,
            TokenBucketLimiter rateLimiter,
            Path keystorePath,
            String keystorePassword
    ) throws Exception {
        this.bindHost = bindHost;
        this.httpPort = httpPort;
        this.httpsPort = httpsPort;
        this.controlPort = controlPort;
        this.baseDomain = baseDomain;
        this.defaultSubdomain = defaultSubdomain;
        this.jwtAuth = jwtAuth;
        this.rateLimiter = rateLimiter;
        this.sslContext = TlsContextFactory.createServerContext(keystorePath, keystorePassword);
    }

    public void start() throws IOException {
        InetAddress bindAddr = InetAddress.getByName(bindHost);
        httpServer = new ServerSocket(httpPort, 512, bindAddr);
        System.out.printf("[Edge] Public HTTP   listening on %s:%d%n", bindHost, httpServer.getLocalPort());

        if (httpsPort >= 0) {
            httpsServer = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket(httpsPort, 512, bindAddr);
            httpsServer.setEnabledProtocols(new String[]{"TLSv1.3"});
            System.out.printf("[Edge] Public HTTPS  listening on %s:%d (TLS 1.3)%n", bindHost, httpsServer.getLocalPort());
            executor.submit(() -> acceptLoop(httpsServer, true));
        }

        controlServer = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket(controlPort, 256, bindAddr);
        controlServer.setEnabledProtocols(new String[]{"TLSv1.3"});
        System.out.printf("[Edge] Control Plane listening on %s:%d (TLS 1.3)%n", bindHost, controlServer.getLocalPort());
        System.out.printf("[Edge] Routing domain: *.%s%s%n", baseDomain,
                defaultSubdomain != null ? " (default=" + defaultSubdomain + ")" : "");

        executor.submit(() -> acceptLoop(httpServer, false));
        executor.submit(this::acceptControlLoop);
    }

    public int httpPort() { return httpServer != null ? httpServer.getLocalPort() : httpPort; }
    public int httpsPort() { return httpsServer != null ? httpsServer.getLocalPort() : httpsPort; }
    public int controlPort() { return controlServer != null ? controlServer.getLocalPort() : controlPort; }
    public TunnelRegistry registry() { return registry; }

    private void acceptControlLoop() {
        while (running) {
            try {
                Socket client = controlServer.accept();
                executor.submit(() -> handleControlConnection(client));
            } catch (IOException e) {
                if (running) System.err.println("[Edge] Control accept error: " + e.getMessage());
            }
        }
    }

    private void handleControlConnection(Socket socket) {
        String subdomain = null;
        MuxSession session = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            if (socket instanceof SSLSocket ssl) {
                ssl.startHandshake();
            }
            FrameCodec codec = new FrameCodec(socket.getInputStream(), socket.getOutputStream());
            Frame authFrame = codec.readFrame();
            if (authFrame == null || authFrame.type() != FrameType.AUTH) {
                codec.writeFrame(Frame.ofText(0, FrameType.AUTH_ERR, "Expected AUTH frame"));
                socket.close();
                return;
            }
            String[] parts = authFrame.payloadAsText().split("\n", 2);
            if (parts.length < 2) {
                codec.writeFrame(Frame.ofText(0, FrameType.AUTH_ERR, "Malformed AUTH payload"));
                socket.close();
                return;
            }
            String token = parts[0].trim();
            subdomain = parts[1].trim().toLowerCase();

            String subject = jwtAuth.authenticate(token);
            if (subject == null) {
                codec.writeFrame(Frame.ofText(0, FrameType.AUTH_ERR, "Invalid or expired token"));
                socket.close();
                return;
            }
            if (!subdomain.matches("[a-z0-9-]{2,48}")) {
                codec.writeFrame(Frame.ofText(0, FrameType.AUTH_ERR, "Invalid subdomain format"));
                socket.close();
                return;
            }

            session = new MuxSession(socket, false, null);
            if (!registry.register(subdomain, session)) {
                codec.writeFrame(Frame.ofText(0, FrameType.AUTH_ERR, "Subdomain already in use: " + subdomain));
                session.close();
                return;
            }
            final String regSub = subdomain;
            final MuxSession regSession = session;
            session.setOnClose(() -> {
                registry.unregister(regSub, regSession);
                System.out.printf("[Edge] Tunnel disconnected: %s.%s%n", regSub, baseDomain);
            });

            String publicUrl = "http://" + subdomain + "." + baseDomain + ":" + httpPort();
            codec.writeFrame(Frame.ofText(0, FrameType.AUTH_OK, publicUrl));
            session.start();
            System.out.printf("[Edge] Tunnel registered: %s.%s (subject=%s)%n", subdomain, baseDomain, subject);
        } catch (Exception e) {
            System.err.println("[Edge] Control handshake failed: " + e.getMessage());
            if (session != null) {
                registry.unregister(subdomain, session);
                session.close();
            } else {
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void acceptLoop(ServerSocket server, boolean isTls) {
        while (running) {
            try {
                Socket client = server.accept();
                executor.submit(() -> handlePublicConnection(client, isTls));
            } catch (IOException e) {
                if (running) System.err.println("[Edge] Public accept error: " + e.getMessage());
            }
        }
    }

    private void handlePublicConnection(Socket publicSocket, boolean isTls) {
        try (publicSocket) {
            publicSocket.setTcpNoDelay(true);
            String sniHost = null;
            if (isTls && publicSocket instanceof SSLSocket ssl) {
                ssl.startHandshake();
                if (ssl.getSession() instanceof ExtendedSSLSession ext) {
                    for (SNIServerName name : ext.getRequestedServerNames()) {
                        if (name instanceof SNIHostName hostName) {
                            sniHost = hostName.getAsciiName();
                            break;
                        }
                    }
                }
            }

            InputStream pubIn = publicSocket.getInputStream();
            OutputStream pubOut = publicSocket.getOutputStream();

            // Buffered read of initial HTTP request bytes (head + any trailing body bytes in first packet)
            InitialRead initial = readUntilHttpHead(pubIn);
            if (initial.raw.length == 0) {
                return;
            }
            String headText = new String(initial.raw, 0, initial.headLength, StandardCharsets.ISO_8859_1);
            String hostHeader = extractHeader(headText, "Host");
            String explicitSub = extractHeader(headText, "X-Tunnel-Subdomain");

            String subdomain = resolveSubdomain(explicitSub, sniHost, hostHeader);
            if (subdomain == null) {
                sendError(pubOut, 400, "Bad Request", "Missing tunnel subdomain in Host header or TLS SNI.");
                return;
            }

            String rateKey = subdomain + ":" + publicSocket.getInetAddress().getHostAddress();
            if (!rateLimiter.tryConsume(rateKey)) {
                sendError(pubOut, 429, "Too Many Requests", "Rate limit exceeded for tunnel '" + subdomain + "'.");
                return;
            }

            MuxSession session = registry.lookup(subdomain);
            if (session == null) {
                sendError(pubOut, 502, "Bad Gateway", "No active tunnel for subdomain '" + subdomain + "'.");
                return;
            }

            try (MuxSession.MuxStream stream = session.openStream()) {
                stream.write(initial.raw, 0, initial.raw.length);

                var upFuture = executor.submit(() -> {
                    byte[] buf = new byte[IO_CHUNK];
                    try {
                        int n;
                        while ((n = pubIn.read(buf)) != -1) {
                            stream.write(buf, 0, n);
                        }
                    } catch (IOException ignored) {
                    }
                });

                try {
                    byte[] chunk;
                    while ((chunk = stream.readChunk()) != null) {
                        pubOut.write(chunk);
                        pubOut.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    upFuture.cancel(true);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private String resolveSubdomain(String explicitSub, String sniHost, String hostHeader) {
        if (explicitSub != null && !explicitSub.isBlank()) {
            return explicitSub.trim().toLowerCase();
        }
        String candidate = (hostHeader != null && !hostHeader.isBlank()) ? hostHeader : sniHost;
        if (candidate != null && !candidate.isBlank()) {
            int colon = candidate.indexOf(':');
            String host = (colon >= 0 ? candidate.substring(0, colon) : candidate).trim().toLowerCase();
            String suffix = "." + baseDomain.toLowerCase();
            if (host.endsWith(suffix)) {
                return host.substring(0, host.length() - suffix.length());
            }
            if (host.endsWith(".localhost")) {
                return host.substring(0, host.length() - ".localhost".length());
            }
        }
        return defaultSubdomain;
    }

    private record InitialRead(byte[] raw, int headLength) {}

    private static InitialRead readUntilHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2048);
        byte[] buf = new byte[8192];
        while (out.size() < MAX_HTTP_HEAD) {
            int n = in.read(buf);
            if (n == -1) break;
            out.write(buf, 0, n);
            byte[] current = out.toByteArray();
            int headEnd = findHeaderEnd(current);
            if (headEnd > 0) {
                return new InitialRead(current, headEnd);
            }
        }
        byte[] all = out.toByteArray();
        return new InitialRead(all, all.length);
    }

    private static int findHeaderEnd(byte[] raw) {
        for (int i = 0; i <= raw.length - 4; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i + 4;
            }
        }
        for (int i = 0; i <= raw.length - 2; i++) {
            if (raw[i] == '\n' && raw[i + 1] == '\n') {
                return i + 2;
            }
        }
        return -1;
    }

    private static String extractHeader(String httpHead, String headerName) {
        String target = headerName.toLowerCase() + ":";
        for (String line : httpHead.split("\r?\n")) {
            if (line.toLowerCase().startsWith(target)) {
                return line.substring(target.length()).trim();
            }
        }
        return null;
    }

    private static void sendError(OutputStream out, int code, String status, String message) throws IOException {
        String body = "{\"error\":\"" + status + "\",\"message\":\"" + message + "\"}\n";
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String resp = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + (code == 429 ? "Retry-After: 1\r\n" : "")
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    @Override
    public void close() {
        running = false;
        try { if (httpServer != null) httpServer.close(); } catch (IOException ignored) {}
        try { if (httpsServer != null) httpsServer.close(); } catch (IOException ignored) {}
        try { if (controlServer != null) controlServer.close(); } catch (IOException ignored) {}
        registry.snapshot().values().forEach(MuxSession::close);
        executor.shutdownNow();
    }

    public static void main(String[] args) throws Exception {
        String bindHost = strArg(args, "--bind", envStr("EDGE_BIND", "0.0.0.0"));
        int httpPort = intArg(args, "--http-port", envInt("EDGE_HTTP_PORT", 8080));
        int httpsPort = intArg(args, "--https-port", envInt("EDGE_HTTPS_PORT", 8443));
        int controlPort = intArg(args, "--control-port", envInt("EDGE_CONTROL_PORT", 7000));
        String domain = strArg(args, "--domain", envStr("EDGE_DOMAIN", "yourdomain.dev"));
        String defaultSub = strArg(args, "--default-subdomain", envStr("EDGE_DEFAULT_SUBDOMAIN", null));
        String jwtSecret = strArg(args, "--jwt-secret", envStr("TUNNEL_JWT_SECRET", "dev-super-secret-change-in-prod"));
        String apiKey = strArg(args, "--api-key", envStr("TUNNEL_API_KEY", "dev-api-key-123"));
        double rateCapacity = Double.parseDouble(strArg(args, "--rate-burst", envStr("EDGE_RATE_BURST", "100")));
        double ratePerSec = Double.parseDouble(strArg(args, "--rate-rps", envStr("EDGE_RATE_RPS", "50")));
        Path keystore = Path.of(strArg(args, "--keystore", envStr("EDGE_KEYSTORE", "certs/edge-keystore.p12")));
        String keystorePwd = strArg(args, "--keystore-pass", envStr("EDGE_KEYSTORE_PASS", "tunnel-dev-keystore"));

        JwtAuth auth = new JwtAuth(jwtSecret, Set.of(apiKey));
        TokenBucketLimiter limiter = new TokenBucketLimiter(rateCapacity, ratePerSec);

        EdgeServer server = new EdgeServer(bindHost, httpPort, httpsPort, controlPort, domain, defaultSub, auth, limiter, keystore, keystorePwd);
        server.start();

        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static int envInt(String name, int fallback) {
        String v = System.getenv(name);
        return (v != null && !v.isBlank()) ? Integer.parseInt(v.trim()) : fallback;
    }

    private static String envStr(String name, String fallback) {
        String v = System.getenv(name);
        return (v != null && !v.isBlank()) ? v.trim() : fallback;
    }

    private static int intArg(String[] args, String flag, int fallback) {
        String v = strArg(args, flag, null);
        return v != null ? Integer.parseInt(v) : fallback;
    }

    private static String strArg(String[] args, String flag, String fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(flag)) return args[i + 1];
        }
        return fallback;
    }
}
