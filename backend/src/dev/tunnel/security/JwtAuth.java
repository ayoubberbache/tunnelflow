package dev.tunnel.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight HS256 JWT + static API-key authenticator for tunnel control connections.
 */
public final class JwtAuth {
    private static final String HEADER_JSON = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final Pattern SUB_PATTERN = Pattern.compile("\"sub\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern EXP_PATTERN = Pattern.compile("\"exp\"\\s*:\\s*(\\d+)");
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final byte[] secret;
    private final Set<String> apiKeys;

    public JwtAuth(String secret, Set<String> apiKeys) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.apiKeys = apiKeys == null ? Set.of() : Set.copyOf(apiKeys);
    }

    public String issueToken(String subject, long ttlSeconds) {
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        String header = B64_ENC.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8));
        String payloadJson = "{\"sub\":\"" + escapeJson(subject) + "\",\"exp\":" + exp + "}";
        String payload = B64_ENC.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        String sig = B64_ENC.encodeToString(hmacSha256(signingInput));
        return signingInput + "." + sig;
    }

    /**
     * Validates either a static API key or an HS256 JWT.
     * Returns the authenticated subject/identity, or null if invalid.
     */
    public String authenticate(String credential) {
        if (credential == null || credential.isBlank()) {
            return null;
        }
        String trimmed = credential.trim();
        if (apiKeys.contains(trimmed)) {
            return "apikey:" + trimmed.substring(0, Math.min(8, trimmed.length()));
        }
        String[] parts = trimmed.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(signingInput);
        byte[] actualSig;
        try {
            actualSig = B64_DEC.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            return null;
        }
        String payloadJson;
        try {
            payloadJson = new String(B64_DEC.decode(parts[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Matcher expMatcher = EXP_PATTERN.matcher(payloadJson);
        if (expMatcher.find()) {
            long exp = Long.parseLong(expMatcher.group(1));
            if (Instant.now().getEpochSecond() > exp) {
                return null;
            }
        }
        Matcher subMatcher = SUB_PATTERN.matcher(payloadJson);
        return subMatcher.find() ? subMatcher.group(1) : "jwt-client";
    }

    private byte[] hmacSha256(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
