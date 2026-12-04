package dev.tunnel.security;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * Builds TLS 1.3 SSLContexts for both the Edge Server and CLI Agent.
 * Auto-generates a self-signed PKCS12 keystore via JDK keytool when none exists.
 */
public final class TlsContextFactory {
    private static final String DEFAULT_PASSWORD = "tunnel-dev-keystore";

    private TlsContextFactory() {}

    public static SSLContext createServerContext(Path keystorePath, String password) throws Exception {
        String pwd = (password == null || password.isEmpty()) ? DEFAULT_PASSWORD : password;
        if (!Files.exists(keystorePath)) {
            generateSelfSignedKeystore(keystorePath, pwd);
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystorePath)) {
            ks.load(in, pwd.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pwd.toCharArray());

        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
        return ctx;
    }

    public static SSLContext createClientContext(boolean insecureTrustAll) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        if (insecureTrustAll) {
            TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    @Override public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    @Override public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
            };
            ctx.init(null, trustAll, new SecureRandom());
        } else {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            ctx.init(null, tmf.getTrustManagers(), new SecureRandom());
        }
        return ctx;
    }

    private static void generateSelfSignedKeystore(Path keystorePath, String password) throws Exception {
        Path parent = keystorePath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> cmd = List.of(
            keytool,
            "-genkeypair",
            "-alias", "tunnel-edge",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-sigalg", "SHA256withRSA",
            "-validity", "365",
            "-storetype", "PKCS12",
            "-keystore", keystorePath.toAbsolutePath().toString(),
            "-storepass", password,
            "-keypass", password,
            "-dname", "CN=*.yourdomain.dev, O=TunnelEngine, L=Local, C=US",
            "-ext", "SAN=dns:localhost,dns:*.yourdomain.dev,dns:*.tunnel.local,ip:127.0.0.1"
        );
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("keytool failed (exit " + exit + "): " + output);
        }
    }
}
