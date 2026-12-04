package dev.tunnel.agent;

import com.sun.net.httpserver.HttpServer;
import dev.tunnel.edge.EdgeServer;
import dev.tunnel.protocol.Frame;
import dev.tunnel.protocol.FrameCodec;
import dev.tunnel.protocol.FrameType;
import dev.tunnel.protocol.MuxSession;
import dev.tunnel.security.JwtAuth;
import dev.tunnel.security.TlsContextFactory;
import dev.tunnel.security.TokenBucketLimiter;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local CLI Agent:
 *   tunnel start --port 3000 --subdomain api-demo [--edge-host localhost] [--edge-port 7000]
 *
 * Maintains a single persistent TLS 1.3 multiplexed connection to the Edge Server,
 * automatically reconnects with exponential backoff, demultiplexes virtual streams to localhost:<port>,
 * and feeds a non-blocking HTTP Traffic Tap to the local WebSocket Inspector (:4040).
 */
public final class TunnelAgent implements AutoCloseable {
    private final String edgeHost;
    private final int edgePort;
    private final int localPort;
    private final String subdomain;
    private final String token;
    private final boolean insecureTls;
    private final TrafficStore trafficStore = new TrafficStore(500);
    private final InspectorServer inspectorServer;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private volatile boolean running = true;
    private volatile boolean connected = false;
    private volatile String publicUrl = "";
    private volatile MuxSession activeSession;

    public TunnelAgent(
            String edgeHost,
            int edgePort,
            int localPort,
            String subdomain,
            String token,
            int inspectorPort,
            Path webRoot,
            boolean insecureTls
    ) {
        this.edgeHost = edgeHost;
        this.edgePort = edgePort;
        this.localPort = localPort;
        this.subdomain = subdomain;
        this.token = token;
        this.insecureTls = insecureTls;
        this.inspectorServer = new InspectorServer(
                inspectorPort,
                localPort,
                trafficStore,
                webRoot,
                this::buildStatusJson
        );
    }

    public void start() throws IOException {
        inspectorServer.start();
        executor.submit(this::connectionLoop);
    }

    public int inspectorPort() { return inspectorServer.port(); }
    public boolean isConnected() { return connected; }
    public String publicUrl() { return publicUrl; }
    public TrafficStore trafficStore() { return trafficStore; }

    private void connectionLoop() {
        long backoffMs = 500;
        final long maxBackoffMs = 30_000;

        while (running) {
            try {
                connectOnce();
                backoffMs = 500; // reset on clean disconnect after active session
            } catch (Exception e) {
                connected = false;
                if (!running) break;
                System.err.printf("[Agent] Connection lost (%s). Reconnecting in %d ms...%n", e.getMessage(), backoffMs);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                backoffMs = Math.min(maxBackoffMs, backoffMs * 2);
            }
        }
    }

    private void connectOnce() throws Exception {
        SSLContext sslCtx = TlsContextFactory.createClientContext(insecureTls);
        SSLSocket socket = (SSLSocket) sslCtx.getSocketFactory().createSocket(edgeHost, edgePort);
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        socket.startHandshake();

        FrameCodec codec = new FrameCodec(socket.getInputStream(), socket.getOutputStream());
        codec.writeFrame(Frame.ofText(0, FrameType.AUTH, token + "\n" + subdomain));

        Frame resp = codec.readFrame();
        if (resp == null || resp.type() != FrameType.AUTH_OK) {
            String err = resp != null ? resp.payloadAsText() : "EOF during AUTH";
            socket.close();
            throw new IOException("Auth failed: " + err);
        }

        publicUrl = resp.payloadAsText();
        connected = true;
        System.out.printf("[Agent] Tunnel online! %s -> http://127.0.0.1:%d%n", publicUrl, localPort);

        CountDownLatch closedLatch = new CountDownLatch(1);
        MuxSession session = new MuxSession(socket, true, this::handleStream);
        session.setOnClose(() -> {
            connected = false;
            closedLatch.countDown();
        });
        this.activeSession = session;
        session.start();
        closedLatch.await();
    }

    private void handleStream(MuxSession.MuxStream stream) {
        HttpTrafficTap tap = new HttpTrafficTap(stream.id(), false);
        try (stream; Socket localSocket = new Socket("127.0.0.1", localPort)) {
            InputStream localIn = localSocket.getInputStream();
            OutputStream localOut = localSocket.getOutputStream();

            var toLocal = executor.submit(() -> {
                try {
                    byte[] chunk;
                    while ((chunk = stream.readChunk()) != null) {
                        tap.recordRequestBytes(chunk, 0, chunk.length);
                        localOut.write(chunk);
                        localOut.flush();
                    }
                    localSocket.shutdownOutput();
                } catch (IOException ignored) {}
            });

            byte[] buf = new byte[16 * 1024];
            try {
                int n;
                while ((n = localIn.read(buf)) != -1) {
                    tap.recordResponseBytes(buf, 0, n);
                    stream.write(buf, 0, n);
                    TrafficStore.TrafficEntry completed = tap.tryEmitCompleted();
                    if (completed != null) {
                        trafficStore.add(completed);
                    }
                }
            } catch (IOException ignored) {
            } finally {
                toLocal.cancel(true);
            }
        } catch (IOException e) {
            // Local service unreachable
            try {
                String errBody = "{\"error\":\"Local service unreachable on 127.0.0.1:" + localPort + "\"}";
                String errResp = "HTTP/1.1 502 Bad Gateway\r\nContent-Type: application/json\r\nContent-Length: "
                        + errBody.length() + "\r\nConnection: close\r\n\r\n" + errBody;
                byte[] bytes = errResp.getBytes();
                tap.recordResponseBytes(bytes, 0, bytes.length);
                stream.write(bytes, 0, bytes.length);
            } catch (IOException ignored) {}
        } finally {
            TrafficStore.TrafficEntry pending = tap.finalizeIfPending();
            if (pending != null) {
                trafficStore.add(pending);
            }
        }
    }

    private String buildStatusJson() {
        MuxSession s = activeSession;
        double rtt = s != null ? Math.round(s.rttMillis() * 100.0) / 100.0 : 0.0;
        int streams = s != null ? s.activeStreamCount() : 0;
        long bytesIn = s != null ? s.bytesIn() : 0;
        long bytesOut = s != null ? s.bytesOut() : 0;
        return "{"
                + "\"connected\":" + connected + ","
                + "\"subdomain\":\"" + TrafficStore.esc(subdomain) + "\","
                + "\"publicUrl\":\"" + TrafficStore.esc(publicUrl) + "\","
                + "\"localTarget\":\"http://127.0.0.1:" + localPort + "\","
                + "\"edgeServer\":\"" + TrafficStore.esc(edgeHost + ":" + edgePort) + "\","
                + "\"rttMs\":" + rtt + ","
                + "\"activeStreams\":" + streams + ","
                + "\"bytesIn\":" + bytesIn + ","
                + "\"bytesOut\":" + bytesOut
                + "}";
    }

    @Override
    public void close() {
        running = false;
        connected = false;
        if (activeSession != null) activeSession.close();
        inspectorServer.close();
        executor.shutdownNow();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return;
        }
        String cmd = args[0];
        if ("token".equals(cmd)) {
            String subject = strArg(args, "--subject", "dev-laptop");
            long ttl = Long.parseLong(strArg(args, "--ttl", "86400"));
            String secret = strArg(args, "--secret", "dev-super-secret-change-in-prod");
            System.out.println(new JwtAuth(secret, Set.of()).issueToken(subject, ttl));
            return;
        }
        if ("demo".equals(cmd)) {
            runDemo(args);
            return;
        }
        if (!"start".equals(cmd)) {
            printUsage();
            return;
        }
        int localPort = intArg(args, "--port", 3000);
        String subdomain = strArg(args, "--subdomain", "api-demo");
        String edgeHost = strArg(args, "--edge-host", "127.0.0.1");
        int edgePort = intArg(args, "--edge-port", 7000);
        String token = strArg(args, "--token", "dev-api-key-123");
        int inspectorPort = intArg(args, "--inspector-port", 4040);
        Path webRoot = Path.of(strArg(args, "--web-root", "frontend/dist"));
        boolean insecureTls = hasFlag(args, "--insecure-tls") || "127.0.0.1".equals(edgeHost) || "localhost".equals(edgeHost);

        TunnelAgent agent = new TunnelAgent(edgeHost, edgePort, localPort, subdomain, token, inspectorPort, webRoot, insecureTls);
        agent.start();

        Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
        Thread.currentThread().join();
    }

    private static void runDemo(String[] args) throws Exception {
        int localPort = intArg(args, "--port", 3000);
        int httpPort = intArg(args, "--http-port", 8080);
        int httpsPort = intArg(args, "--https-port", 8443);
        int controlPort = intArg(args, "--control-port", 7000);
        int inspectorPort = intArg(args, "--inspector-port", 4040);
        String subdomain = strArg(args, "--subdomain", "api-demo");

        HttpServer demoApp = HttpServer.create(new InetSocketAddress("127.0.0.1", localPort), 0);
        demoApp.createContext("/", exchange -> {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            String json = "{"
                    + "\"service\":\"TunnelFlow Demo API\","
                    + "\"method\":\"" + TrafficStore.esc(exchange.getRequestMethod()) + "\","
                    + "\"path\":\"" + TrafficStore.esc(exchange.getRequestURI().toString()) + "\","
                    + "\"body\":\"" + TrafficStore.esc(new String(reqBody, StandardCharsets.UTF_8)) + "\","
                    + "\"timestamp\":\"" + java.time.Instant.now() + "\""
                    + "}\n";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        demoApp.start();
        System.out.printf("[DemoApp] Sample JSON API listening on http://127.0.0.1:%d%n", localPort);

        JwtAuth auth = new JwtAuth("dev-super-secret-change-in-prod", Set.of("dev-api-key-123"));
        String jwt = auth.issueToken("demo-laptop", 86400);
        EdgeServer edge = new EdgeServer(
                httpPort, httpsPort, controlPort, "yourdomain.dev",
                auth, new TokenBucketLimiter(100, 50),
                Path.of("certs/edge-keystore.p12"), "tunnel-dev-keystore"
        );
        edge.start();

        TunnelAgent agent = new TunnelAgent(
                "127.0.0.1", controlPort, localPort, subdomain,
                jwt, inspectorPort, Path.of("frontend/dist"), true
        );
        agent.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            agent.close();
            edge.close();
            demoApp.stop(0);
        }));
        Thread.currentThread().join();
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  tunnel start --port <localPort> --subdomain <name> [options]");
        System.out.println("  tunnel demo  [--port 3000] [--inspector-port 4040]");
        System.out.println("  tunnel token [--subject dev-laptop] [--ttl 86400]");
        System.out.println("Options:");
        System.out.println("  --edge-host <host>       Edge relay host (default: 127.0.0.1)");
        System.out.println("  --edge-port <port>       Edge control port (default: 7000)");
        System.out.println("  --token <jwt|api-key>    Auth token (default: dev-api-key-123)");
        System.out.println("  --inspector-port <port>  Local inspector UI port (default: 4040)");
        System.out.println("  --web-root <dir>         Built React UI directory (default: frontend/dist)");
        System.out.println("  --insecure-tls           Trust self-signed Edge TLS certs (dev mode)");
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String a : args) if (a.equals(flag)) return true;
        return false;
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
