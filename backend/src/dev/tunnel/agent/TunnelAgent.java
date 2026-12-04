package dev.tunnel.agent;

import dev.tunnel.edge.EdgeServer;
import dev.tunnel.protocol.Frame;
import dev.tunnel.protocol.FrameCodec;
import dev.tunnel.protocol.FrameType;
import dev.tunnel.protocol.MuxSession;
import dev.tunnel.security.JwtAuth;
import dev.tunnel.security.TlsContextFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * TunnelFlow Local CLI Agent (Pure Headless Service):
 *   tunnel start --port 3000 --subdomain api-demo [--edge-host ...] [--edge-port ...]
 *   tunnel edge  [--http-port 8080] [--https-port 8443] [--control-port 7000]
 *   tunnel token [--subject dev-laptop] [--ttl 86400]
 *
 * Maintains a single persistent TLS 1.3 multiplexed connection to the Edge Server,
 * automatically reconnects with exponential backoff, and demultiplexes concurrent
 * virtual streams to the local target service on Java 21 Virtual Threads.
 */
public final class TunnelAgent implements AutoCloseable {
    private static final int IO_CHUNK = 32 * 1024;

    private final String edgeHost;
    private final int edgePort;
    private final String localHost;
    private final int localPort;
    private final String subdomain;
    private final String token;
    private final boolean insecureTls;
    private final boolean verboseLog;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicLong handledStreams = new AtomicLong(0);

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
            boolean insecureTls
    ) {
        this(edgeHost, edgePort, "127.0.0.1", localPort, subdomain, token, insecureTls, false);
    }

    public TunnelAgent(
            String edgeHost,
            int edgePort,
            String localHost,
            int localPort,
            String subdomain,
            String token,
            boolean insecureTls,
            boolean verboseLog
    ) {
        this.edgeHost = edgeHost;
        this.edgePort = edgePort;
        this.localHost = localHost;
        this.localPort = localPort;
        this.subdomain = subdomain;
        this.token = token;
        this.insecureTls = insecureTls;
        this.verboseLog = verboseLog;
    }

    public void start() {
        executor.submit(this::connectionLoop);
    }

    public boolean isConnected() { return connected; }
    public String publicUrl() { return publicUrl; }
    public long handledStreams() { return handledStreams.get(); }
    public MuxSession activeSession() { return activeSession; }

    private void connectionLoop() {
        long backoffMs = 500;
        final long maxBackoffMs = 30_000;

        while (running) {
            try {
                connectOnce();
                backoffMs = 500;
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
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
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
        System.out.printf("[Agent] Tunnel online: %s -> %s:%d (TLS 1.3)%n", publicUrl, localHost, localPort);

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
        long startNs = System.nanoTime();
        long txBytes = 0;
        try (stream; Socket localSocket = new Socket(localHost, localPort)) {
            localSocket.setTcpNoDelay(true);
            InputStream localIn = localSocket.getInputStream();
            OutputStream localOut = localSocket.getOutputStream();

            var toLocal = executor.submit(() -> {
                try {
                    byte[] chunk;
                    while ((chunk = stream.readChunk()) != null) {
                        localOut.write(chunk);
                        localOut.flush();
                    }
                    localSocket.shutdownOutput();
                } catch (IOException ignored) {
                }
            });

            byte[] buf = new byte[IO_CHUNK];
            try {
                int n;
                while ((n = localIn.read(buf)) != -1) {
                    stream.write(buf, 0, n);
                    txBytes += n;
                }
            } catch (IOException ignored) {
            } finally {
                toLocal.cancel(true);
            }
            handledStreams.incrementAndGet();
            if (verboseLog) {
                double ms = (System.nanoTime() - startNs) / 1_000_000.0;
                System.out.printf("[Stream #%d] closed (%d bytes, %.2f ms)%n", stream.id(), txBytes, ms);
            }
        } catch (IOException e) {
            try {
                String errBody = "{\"error\":\"Local service unreachable on " + localHost + ":" + localPort + "\"}";
                String errResp = "HTTP/1.1 502 Bad Gateway\r\nContent-Type: application/json\r\nContent-Length: "
                        + errBody.length() + "\r\nConnection: close\r\n\r\n" + errBody;
                byte[] bytes = errResp.getBytes(StandardCharsets.UTF_8);
                stream.write(bytes, 0, bytes.length);
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() {
        running = false;
        connected = false;
        if (activeSession != null) activeSession.close();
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
        if ("edge".equals(cmd)) {
            String[] edgeArgs = new String[args.length - 1];
            System.arraycopy(args, 1, edgeArgs, 0, edgeArgs.length);
            EdgeServer.main(edgeArgs);
            return;
        }
        if (!"start".equals(cmd)) {
            printUsage();
            return;
        }

        String localHost = strArg(args, "--local-host", "127.0.0.1");
        int localPort = intArg(args, "--port", 3000);
        String subdomain = strArg(args, "--subdomain", "app");
        String edgeHost = strArg(args, "--edge-host", "127.0.0.1");
        int edgePort = intArg(args, "--edge-port", 7000);
        String token = strArg(args, "--token", "dev-api-key-123");
        boolean verboseLog = hasFlag(args, "--log");
        boolean insecureTls = hasFlag(args, "--insecure-tls")
                || "127.0.0.1".equals(edgeHost)
                || "localhost".equals(edgeHost);

        TunnelAgent agent = new TunnelAgent(edgeHost, edgePort, localHost, localPort, subdomain, token, insecureTls, verboseLog);
        agent.start();

        Runtime.getRuntime().addShutdownHook(new Thread(agent::close));
        Thread.currentThread().join();
    }

    private static void printUsage() {
        System.out.println("TunnelFlow CLI Service");
        System.out.println("Usage:");
        System.out.println("  tunnel start --port <localPort> --subdomain <name> [options]");
        System.out.println("  tunnel edge  [--http-port 8080] [--https-port 8443] [--control-port 7000] [options]");
        System.out.println("  tunnel token [--subject dev-laptop] [--ttl 86400] [--secret <secret>]");
        System.out.println("Agent Options:");
        System.out.println("  --local-host <host>   Local target host (default: 127.0.0.1)");
        System.out.println("  --edge-host <host>    Edge relay host (default: 127.0.0.1)");
        System.out.println("  --edge-port <port>    Edge control port (default: 7000)");
        System.out.println("  --token <jwt|api-key> Auth token (default: dev-api-key-123)");
        System.out.println("  --log                 Log closed stream metrics to stdout");
        System.out.println("  --insecure-tls        Trust self-signed Edge TLS certs");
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
