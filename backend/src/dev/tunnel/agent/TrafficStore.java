package dev.tunnel.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Bounded in-memory ring buffer of captured HTTP exchanges with live subscriber notifications.
 */
public final class TrafficStore {
    public record TrafficEntry(
            String id,
            int streamId,
            String timestamp,
            String method,
            String path,
            Map<String, String> requestHeaders,
            String requestBody,
            int statusCode,
            String statusText,
            Map<String, String> responseHeaders,
            String responseBody,
            double ttfbMs,
            double durationMs,
            int bytesIn,
            int bytesOut,
            boolean replayed
    ) {
        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append('{');
            sb.append("\"id\":\"").append(esc(id)).append("\",");
            sb.append("\"streamId\":").append(streamId).append(',');
            sb.append("\"timestamp\":\"").append(esc(timestamp)).append("\",");
            sb.append("\"method\":\"").append(esc(method)).append("\",");
            sb.append("\"path\":\"").append(esc(path)).append("\",");
            sb.append("\"requestHeaders\":").append(mapToJson(requestHeaders)).append(',');
            sb.append("\"requestBody\":\"").append(esc(requestBody)).append("\",");
            sb.append("\"statusCode\":").append(statusCode).append(',');
            sb.append("\"statusText\":\"").append(esc(statusText)).append("\",");
            sb.append("\"responseHeaders\":").append(mapToJson(responseHeaders)).append(',');
            sb.append("\"responseBody\":\"").append(esc(responseBody)).append("\",");
            sb.append("\"ttfbMs\":").append(ttfbMs).append(',');
            sb.append("\"durationMs\":").append(durationMs).append(',');
            sb.append("\"bytesIn\":").append(bytesIn).append(',');
            sb.append("\"bytesOut\":").append(bytesOut).append(',');
            sb.append("\"replayed\":").append(replayed);
            sb.append('}');
            return sb.toString();
        }
    }

    private final int maxEntries;
    private final Deque<TrafficEntry> entries = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Consumer<TrafficEntry>> listeners = new CopyOnWriteArrayList<>();

    public TrafficStore(int maxEntries) {
        this.maxEntries = maxEntries;
    }

    public void add(TrafficEntry entry) {
        synchronized (entries) {
            if (entries.size() >= maxEntries) {
                entries.removeFirst();
            }
            entries.addLast(entry);
        }
        for (Consumer<TrafficEntry> listener : listeners) {
            try {
                listener.accept(entry);
            } catch (Exception ignored) {}
        }
    }

    public List<TrafficEntry> listRecent() {
        synchronized (entries) {
            return new ArrayList<>(entries);
        }
    }

    public void clear() {
        synchronized (entries) {
            entries.clear();
        }
    }

    public void subscribe(Consumer<TrafficEntry> listener) {
        listeners.add(listener);
    }

    public void unsubscribe(Consumer<TrafficEntry> listener) {
        listeners.remove(listener);
    }

    public String toJsonArray() {
        List<TrafficEntry> snapshot = listRecent();
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < snapshot.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(snapshot.get(i).toJson());
        }
        sb.append(']');
        return sb.toString();
    }

    private static String mapToJson(Map<String, String> map) {
        if (map == null || map.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (var e : map.entrySet()) {
            if (i++ > 0) sb.append(',');
            sb.append('"').append(esc(e.getKey())).append("\":\"").append(esc(e.getValue())).append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
