package com.example.busbooking.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * A throwaway self-signed PKCS12 keystore made at runtime with the {@code keytool} of the running JDK
 * (CN=localhost, SAN {@code dns:localhost,ip:127.0.0.1}) and a random password. Nothing is committed.
 * {@link #sslContext()} trusts only this keystore's certificate and is meant for one test class's own
 * clients; it never replaces a JVM-wide default.
 */
public record TestKeystore(Path path, String password) {

    public static TestKeystore create(Path directory) throws IOException, InterruptedException {
        Path keystore = directory.resolve("gateway-test.p12");
        String password = UUID.randomUUID().toString().replace("-", "");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        ProcessBuilder builder = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "gateway",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "1", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass:env", "TEST_KEYSTORE_PASSWORD")
                .redirectErrorStream(true);
        builder.environment().put("TEST_KEYSTORE_PASSWORD", password);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("keytool finished").isTrue();
        assertThat(process.exitValue()).as("keytool output: %s", output).isZero();
        return new TestKeystore(keystore, password);
    }

    public SSLContext sslContext() throws IOException, GeneralSecurityException {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(path)) {
            trusted.load(in, password.toCharArray());
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), new SecureRandom());
        return context;
    }
}
