package dev.tunnel.agent;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Non-blocking HTTP/1.x parser that captures request & response bytes
 * teed from a live tunnel stream without ever stalling the data plane.
 * Emits completed exchanges immediately (even on HTTP/1.1 keep-alive streams).
 */
public final class HttpTrafficTap {
    private static final int MAX_CAPTURE_BYTES = 256 * 1024;

    private final int streamId;
    private final boolean replayed;
    private long startNanos;
    private volatile long firstRespNanos = 0;
    private String startedAt;
    private final ByteArrayOutputStream reqBuf = new ByteArrayOutputStream(1024);
    private final ByteArrayOutputStream respBuf = new ByteArrayOutputStream(2048);

    public HttpTrafficTap(int streamId, boolean replayed) {
        this.streamId = streamId;
        this.replayed = replayed;
        reset();
    }

    private synchronized void reset() {
        this.startNanos = System.nanoTime();
        this.firstRespNanos = 0;
        this.startedAt = Instant.now().toString();
        this.reqBuf.reset();
        this.respBuf.reset();
    }

    public synchronized void recordRequestBytes(byte[] data, int off, int len) {
        if (len <= 0 || reqBuf.size() >= MAX_CAPTURE_BYTES) return;
        int allowed = Math.min(len, MAX_CAPTURE_BYTES - reqBuf.size());
        reqBuf.write(data, off, allowed);
    }

    public synchronized void recordResponseBytes(byte[] data, int off, int len) {
        if (len <= 0) return;
        if (firstRespNanos == 0) {
            firstRespNanos = System.nanoTime();
        }
        if (respBuf.size() >= MAX_CAPTURE_BYTES) return;
        int allowed = Math.min(len, MAX_CAPTURE_BYTES - respBuf.size());
        respBuf.write(data, off, allowed);
    }

    /**
     * Checks whether a complete HTTP/1.x response (headers + Content-Length or chunked terminator)
     * has been captured; if so, finalizes and returns the entry and resets for keep-alive reuse.
     */
    public synchronized TrafficStore.TrafficEntry tryEmitCompleted() {
        if (respBuf.size() == 0) return null;
        byte[] respBytes = respBuf.toByteArray();
        int headerEnd = findHeaderEnd(respBytes);
        if (headerEnd < 0) return null;

        String headStr = new String(respBytes, 0, headerEnd, StandardCharsets.ISO_8859_1);
        int contentLength = parseContentLength(headStr);
        if (contentLength >= 0) {
            if (respBytes.length - headerEnd >= contentLength) {
                return emitAndReset();
            }
            return null;
        }
        if (headStr.toLowerCase().contains("transfer-encoding: chunked")) {
            String bodyPart = new String(respBytes, headerEnd, respBytes.length - headerEnd, StandardCharsets.ISO_8859_1);
            if (bodyPart.contains("0\r\n\r\n")) {
                return emitAndReset();
            }
        }
        return null;
    }

    public synchronized TrafficStore.TrafficEntry finalizeIfPending() {
        if (reqBuf.size() == 0 && respBuf.size() == 0) {
            return null;
        }
        return emitAndReset();
    }

    private TrafficStore.TrafficEntry emitAndReset() {
        long endNanos = System.nanoTime();
        double totalMs = (endNanos - startNanos) / 1_000_000.0;
        double ttfbMs = firstRespNanos > 0 ? (firstRespNanos - startNanos) / 1_000_000.0 : totalMs;

        byte[] reqBytes = reqBuf.toByteArray();
        byte[] respBytes = respBuf.toByteArray();

        ParsedHttp req = parseHttpMessage(reqBytes, true);
        ParsedHttp resp = parseHttpMessage(respBytes, false);

        TrafficStore.TrafficEntry entry = new TrafficStore.TrafficEntry(
                UUID.randomUUID().toString(),
                streamId,
                startedAt,
                req.method != null ? req.method : "TCP",
                req.path != null ? req.path : "/",
                req.headers,
                req.body,
                resp.statusCode,
                resp.statusText != null ? resp.statusText : "",
                resp.headers,
                resp.body,
                Math.round(ttfbMs * 100.0) / 100.0,
                Math.round(totalMs * 100.0) / 100.0,
                reqBytes.length,
                respBytes.length,
                replayed
        );
        reset();
        return entry;
    }

    private static int parseContentLength(String headStr) {
        for (String line : headStr.split("\r?\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                try {
                    return Integer.parseInt(line.substring("content-length:".length()).trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private record ParsedHttp(
            String method,
            String path,
            int statusCode,
            String statusText,
            Map<String, String> headers,
            String body
    ) {}

    private static ParsedHttp parseHttpMessage(byte[] raw, boolean isRequest) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (raw.length == 0) {
            return new ParsedHttp(null, null, 0, null, headers, "");
        }
        int headerEnd = findHeaderEnd(raw);
        int headLen = headerEnd >= 0 ? headerEnd : raw.length;
        String headStr = new String(raw, 0, headLen, StandardCharsets.ISO_8859_1);
        String[] lines = headStr.split("\r?\n");

        String method = null, path = null, statusText = null;
        int statusCode = 0;

        if (lines.length > 0) {
            String[] startParts = lines[0].split(" ", 3);
            if (isRequest && startParts.length >= 2) {
                method = startParts[0];
                path = startParts[1];
            } else if (!isRequest && startParts.length >= 2) {
                try {
                    statusCode = Integer.parseInt(startParts[1]);
                } catch (NumberFormatException ignored) {}
                statusText = startParts.length >= 3 ? startParts[2] : "";
            }
        }

        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String k = lines[i].substring(0, colon).trim();
                String v = lines[i].substring(colon + 1).trim();
                headers.put(k, v);
            }
        }

        String body = "";
        if (headerEnd >= 0 && headerEnd < raw.length) {
            body = new String(raw, headerEnd, raw.length - headerEnd, StandardCharsets.UTF_8);
        }
        return new ParsedHttp(method, path, statusCode, statusText, headers, body);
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
}
