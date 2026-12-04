package dev.tunnel.edge;

import dev.tunnel.protocol.MuxSession;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry mapping public tunnel subdomains (e.g. "api-demo")
 * to their active multiplexed {@link MuxSession}.
 */
public final class TunnelRegistry {
    private final ConcurrentHashMap<String, MuxSession> activeTunnels = new ConcurrentHashMap<>();

    public boolean register(String subdomain, MuxSession session) {
        String key = normalize(subdomain);
        MuxSession existing = activeTunnels.get(key);
        if (existing != null && !existing.isClosed()) {
            return false;
        }
        activeTunnels.put(key, session);
        return true;
    }

    public MuxSession lookup(String subdomain) {
        if (subdomain == null || subdomain.isBlank()) {
            return null;
        }
        MuxSession session = activeTunnels.get(normalize(subdomain));
        if (session != null && session.isClosed()) {
            activeTunnels.remove(normalize(subdomain), session);
            return null;
        }
        return session;
    }

    public void unregister(String subdomain, MuxSession session) {
        if (subdomain != null) {
            activeTunnels.remove(normalize(subdomain), session);
        }
    }

    public int count() {
        return activeTunnels.size();
    }

    public Map<String, MuxSession> snapshot() {
        return Map.copyOf(activeTunnels);
    }

    private static String normalize(String subdomain) {
        return subdomain.trim().toLowerCase();
    }
}
