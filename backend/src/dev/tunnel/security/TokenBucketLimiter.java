package dev.tunnel.security;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe Token-Bucket rate limiter keyed by tunnel subdomain or client IP.
 * Automatically evicts idle buckets when the table grows large.
 */
public final class TokenBucketLimiter {
    private static final int EVICT_THRESHOLD = 10_000;
    private static final long STALE_NANOS = TimeUnit.MINUTES.toNanos(10);

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;

        Bucket(double capacity) {
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }
    }

    private final double capacity;
    private final double refillPerSecond;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketLimiter(double capacity, double refillPerSecond) {
        if (capacity <= 0 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("Capacity and refill rate must be positive");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
    }

    public boolean tryConsume(String key) {
        if (buckets.size() > EVICT_THRESHOLD) {
            long cutoff = System.nanoTime() - STALE_NANOS;
            buckets.entrySet().removeIf(e -> e.getValue().lastRefillNanos < cutoff);
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(capacity));
        synchronized (bucket) {
            long now = System.nanoTime();
            double elapsedSeconds = (now - bucket.lastRefillNanos) / 1_000_000_000.0;
            if (elapsedSeconds > 0) {
                bucket.tokens = Math.min(capacity, bucket.tokens + elapsedSeconds * refillPerSecond);
                bucket.lastRefillNanos = now;
            }
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
