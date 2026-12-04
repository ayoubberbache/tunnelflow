package dev.tunnel.test;

import com.sun.net.httpserver.HttpServer;
import dev.tunnel.agent.TrafficStore;
import dev.tunnel.agent.TunnelAgent;
import dev.tunnel.edge.EdgeServer;
import dev.tunnel.protocol.Frame;
import dev.tunnel.protocol.FrameCodec;
import dev.tunnel.protocol.FrameType;
import dev.tunnel.security.JwtAuth;
import dev.tunnel.security.TokenBucketLimiter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Self-contained unit + full end-to-end integration test suite.
 */
public final class ProtocolAndE2ETest {
    public static void main(String[] args) throws Exception {
        testFrameCodec();
        testJwtAuth();
        testTokenBucket();
        testEndToEndTunnelAndReplay();
        System.out.println("ALL TESTS PASSED!");
    }

    private static void testFrameCodec() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        FrameCodec writer = new FrameCodec(new ByteArrayInputStream(new byte[0]), baos);
        writer.writeFrame(new Frame(42, FrameType.OPEN, Frame.EMPTY_PAYLOAD));
        writer.writeFrame(Frame.ofText(42, FrameType.DATA, "hello-mux"));
        writer.writeFrame(Frame.windowUpdate(42, 16384));
        writer.writeFrame(Frame.ping(123456789L));

        FrameCodec reader = new FrameCodec(new ByteArrayInputStream(baos.toByteArray()), new ByteArrayOutputStream());
        Frame f1 = reader.readFrame();
        assertTrue(f1 != null && f1.streamId() == 42 && f1.type() == FrameType.OPEN, "OPEN frame");
        Frame f2 = reader.readFrame();
        assertTrue(f2 != null && "hello-mux".equals(f2.payloadAsText()), "DATA frame");
        Frame f3 = reader.readFrame();
        assertTrue(f3 != null && f3.type() == FrameType.WINDOW_UPDATE && f3.payloadAsInt() == 16384, "WINDOW_UPDATE frame");
        Frame f4 = reader.readFrame();
        assertTrue(f4 != null && f4.type() == FrameType.PING && f4.payloadAsLong() == 123456789L, "PING frame");
        assertTrue(reader.readFrame() == null, "EOF returns null");
        System.out.println("[PASS] FrameCodec binary framing");
    }

    private static void testJwtAuth() {
        JwtAuth auth = new JwtAuth("unit-test-secret", Set.of("api-key-xyz"));
        String jwt = auth.issueToken("laptop-1", 60);
        assertTrue("laptop-1".equals(auth.authenticate(jwt)), "Valid JWT");
        assertTrue(auth.authenticate(jwt + "tamper") == null, "Tampered JWT rejected");
        String expired = auth.issueToken("laptop-1", -10);
        assertTrue(auth.authenticate(expired) == null, "Expired JWT rejected");
        assertTrue(auth.authenticate("api-key-xyz") != null, "Static API key accepted");
        System.out.println("[PASS] JwtAuth HS256 & API key");
    }

    private static void testTokenBucket() {
        TokenBucketLimiter limiter = new TokenBucketLimiter(3, 1);
        assertTrue(limiter.tryConsume("t1"), "Token 1");
        assertTrue(limiter.tryConsume("t1"), "Token 2");
        assertTrue(limiter.tryConsume("t1"), "Token 3");
        assertTrue(!limiter.tryConsume("t1"), "Token 4 rate limited");
        assertTrue(limiter.tryConsume("t2"), "Separate key unaffected");
        System.out.println("[PASS] TokenBucketLimiter");
    }

    private static void testEndToEndTunnelAndReplay() throws Exception {
        // 1. Start local demo HTTP service
        HttpServer localApp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        localApp.createContext("/", exchange -> {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            String resp = "{\"ok\":true,\"method\":\"" + exchange.getRequestMethod()
                    + "\",\"path\":\"" + exchange.getRequestURI().getPath()
                    + "\",\"echo\":\"" + new String(reqBody, StandardCharsets.UTF_8) + "\"}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        localApp.start();
        int localPort = localApp.getAddress().getPort();

        int httpPort = freePort();
        int httpsPort = freePort();
        int controlPort = freePort();
        int inspectorPort = freePort();

        Path tempKeystore = Files.createTempFile("edge-test-", ".p12");
        Files.deleteIfExists(tempKeystore);

        JwtAuth auth = new JwtAuth("e2e-secret", Set.of());
        String jwt = auth.issueToken("e2e-agent", 300);

        try (EdgeServer edge = new EdgeServer(
                httpPort, httpsPort, controlPort, "yourdomain.dev",
                auth, new TokenBucketLimiter(200, 100), tempKeystore, "testpass");
             TunnelAgent agent = new TunnelAgent(
                     "127.0.0.1", controlPort, localPort, "api-demo",
                     jwt, inspectorPort, Path.of("frontend/dist"), true)) {

            edge.start();
            agent.start();

            // Wait for TLS 1.3 handshake + AUTH_OK
            long deadline = System.currentTimeMillis() + 10_000;
            while (!agent.isConnected() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(agent.isConnected(), "Agent connected to EdgeServer over TLS 1.3");

            // 2. Fire 20 concurrent requests through the single multiplexed tunnel
            HttpClient client = HttpClient.newHttpClient();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<Integer>> tasks = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    final int idx = i;
                    tasks.add(() -> {
                        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpPort + "/items/" + idx))
                                .header("X-Tunnel-Subdomain", "api-demo")
                                .GET()
                                .build();
                        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
                        assertTrue(res.statusCode() == 200, "Expected 200, got " + res.statusCode());
                        assertTrue(res.body().contains("/items/" + idx), "Body mismatch: " + res.body());
                        return res.statusCode();
                    });
                }
                List<Future<Integer>> futures = pool.invokeAll(tasks);
                for (Future<Integer> f : futures) {
                    assertTrue(f.get() == 200, "Concurrent tunneled request succeeded");
                }
            }

            // Wait briefly for TrafficTap to finalize all 20 entries
            Thread.sleep(200);
            List<TrafficStore.TrafficEntry> captured = agent.trafficStore().listRecent();
            assertTrue(captured.size() == 20, "Expected 20 captured entries, got " + captured.size());

            // 3. Test Modify & Replay via InspectorServer POST /api/replay
            String replayPayload = "{\"method\":\"POST\",\"path\":\"/replay-test\","
                    + "\"headers\":{\"Content-Type\":\"application/json\"},"
                    + "\"body\":\"hello-replay\"}";
            HttpRequest replayReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inspectorPort + "/api/replay"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(replayPayload))
                    .build();
            HttpResponse<String> replayRes = client.send(replayReq, HttpResponse.BodyHandlers.ofString());
            assertTrue(replayRes.statusCode() == 200, "Replay HTTP 200");
            assertTrue(replayRes.body().contains("\"replayed\":true"), "Replay tagged replayed=true");
            assertTrue(replayRes.body().contains("hello-replay"), "Replay echoed body");

            System.out.println("[PASS] End-to-End TLS 1.3 Multiplexed Tunnel + 20 Concurrent Streams + Replay");
        } finally {
            localApp.stop(0);
            Files.deleteIfExists(tempKeystore);
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }
}
