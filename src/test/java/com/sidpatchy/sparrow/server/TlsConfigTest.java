package com.sidpatchy.sparrow.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TlsConfigTest {
    @TempDir Path root;

    @Test
    void httpsUsesTheConfiguredCertificateAndOptionallySharesTheHttpPort() throws Exception {
        Path store = root.resolve("server.p12");
        Path passwordFile = root.resolve("password");
        String password = "test-only-password";
        Files.writeString(passwordFile, password + "\n");
        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "sparrow", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", password, "-keypass", password, "-noprompt")
                .redirectErrorStream(true)
                .start();
        String output = new String(keytool.getInputStream().readAllBytes());
        assertEquals(0, keytool.waitFor(), output);

        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, password.toCharArray());
        }
        var trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("sparrow", keys.getCertificate("sparrow"));
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trusted);
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, managers.getTrustManagers(), null);

        for (boolean allowHttp : new boolean[] {true, false}) {
            var tls = TlsConfig.configured(Map.of(
                    "SPARROW_TLS_KEYSTORE", store.toString(),
                    "SPARROW_TLS_KEYSTORE_PASSWORD_FILE", passwordFile.toString(),
                    "SPARROW_TLS_ALLOW_HTTP", Boolean.toString(allowHttp)));
            var db = new Database(root.resolve("sparrow-" + allowHttp + ".sqlite"));
            var app = new Server(db, Map.of("admin", "test-only")).start("127.0.0.1", 0, tls);
            try (var client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .sslContext(ssl)
                    .build()) {
                var https = ping(client, "https", app.port());
                assertEquals(200, https.statusCode());
                assertEquals("ok", Responses.JSON.readTree(https.body()).at("/subsonic-response/status").asText());
                assertTrue(https.sslSession().isPresent());
                if (allowHttp) {
                    var http = ping(client, "http", app.port());
                    assertEquals(200, http.statusCode());
                    assertEquals(https.body(), http.body());
                    assertTrue(http.sslSession().isEmpty());
                } else {
                    try {
                        assertNotEquals(200, ping(client, "http", app.port()).statusCode());
                    } catch (IOException expected) {
                        // A TLS-only connector may close a plaintext connection.
                    }
                }
            } finally {
                app.stop();
            }
        }
    }

    @Test
    void incompleteTlsConfigurationIsRejected() {
        assertNull(TlsConfig.configured(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.configured(
                Map.of("SPARROW_TLS_KEYSTORE", root.resolve("server.p12").toString())));
    }

    private static HttpResponse<String> ping(HttpClient client, String scheme, int port) throws Exception {
        var request = HttpRequest.newBuilder(
                        URI.create(scheme + "://127.0.0.1:" + port + "/rest/ping.view"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("u=admin&p=test-only&c=test&v=1.16.1&f=json"))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
