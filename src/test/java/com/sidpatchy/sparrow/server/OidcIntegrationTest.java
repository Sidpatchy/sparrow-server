package com.sidpatchy.sparrow.server;

import static org.junit.jupiter.api.Assertions.*;
import static com.sidpatchy.sparrow.server.Database.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.javalin.Javalin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

class OidcIntegrationTest {
    @TempDir Path root;
    private final HttpClient client =
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @Test
    void localAdministratorCanConfigureAndDisableProviderWithoutExposingSecret() throws Exception {
        Database db = new Database(root.resolve("oidc-settings.sqlite"));
        try (var provider = new Fixture()) {
            var config = provider.config();
            var server = new Server(db, Map.of("alice", "local-password", "bob", "other-password"), null)
                    .start("127.0.0.1", 0);
            String base = "http://127.0.0.1:" + server.port();
            try {
                var values = new LinkedHashMap<String, String>();
                values.put("u", "alice");
                values.put("p", "local-password");
                values.put("f", "json");
                values.put("enabled", "true");
                values.put("issuer", config.issuer());
                values.put("clientId", config.clientId());
                values.put("clientSecret", config.clientSecret());
                values.put("redirectUri", config.redirectUri().toString());
                values.put("credentialLifetimeDays", "60");
                String body = values.entrySet().stream().map(e -> e.getKey() + "="
                        + java.net.URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
                var response = client.send(HttpRequest.newBuilder(URI.create(base + "/rest/setSparrowOidcSettings.view"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                var result = Responses.JSON.readTree(response.body()).get("subsonic-response");
                assertEquals("ok", result.get("status").asText(), response.body());
                assertTrue(result.at("/oidcSettings/enabled").asBoolean());
                assertFalse(result.at("/oidcSettings").has("clientSecret"));
                assertEquals(config.issuer(), OidcSettings.configured(db).issuer());
                assertEquals(60, OidcSettings.configured(db).credentialLifetime().toDays());
                assertTrue(Responses.JSON.readTree(request(base + "/auth/oidc/status", null, null).body()).get("enabled").asBoolean());
                var disabled = client.send(HttpRequest.newBuilder(URI.create(base + "/rest/setSparrowOidcSettings.view"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("u=alice&p=local-password&f=json&enabled=false"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals("ok", Responses.JSON.readTree(disabled.body()).at("/subsonic-response/status").asText());
                assertNull(OidcSettings.configured(db));
                assertEquals("ok", rest(base, "ping", "u=alice&p=local-password", null).get("status").asText());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void ssoLinksHistoryIssuesLegacyCredentialsAndSynchronizesRoles() throws Exception {
        String pg = System.getenv("SPARROW_TEST_POSTGRES_URL");
        String schema = "oidc_test_" + UUID.randomUUID().toString().replace("-", "");
        Database db;
        if (pg == null) db = new Database(root.resolve("sparrow.sqlite"));
        else {
            try (var connection = DriverManager.getConnection(pg);
                    var statement = connection.createStatement()) {
                statement.executeUpdate("CREATE SCHEMA " + schema);
            }
            db = new Database(pg + (pg.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        }
        try (var provider = new Fixture()) {
            var config = provider.config();
            Javalin server =
                    new Server(
                                    db,
                                    Map.of("alice", "local-password", "bob", "other-password"),
                                    config)
                            .start("127.0.0.1", 0);
            String base = "http://127.0.0.1:" + server.port();
            try {
                var status =
                        Responses.JSON.readTree(
                                request(base + "/auth/oidc/status", null, null).body());
                ApiContract.validatePath("/auth/oidc/status", "get", 200, status);
                assertTrue(status.get("enabled").asBoolean());
                assertTrue(
                        rest(base, "getOpenSubsonicExtensions", "", null)
                                .get("openSubsonicExtensions")
                                .toString()
                                .contains("sparrowOidc"));
                String oldKey = Accounts.createKey(db, "alice", "previous-client");
                db.write(c -> {
                    update(c, "INSERT INTO plex_account VALUES('old-plex','1','alice')");
                    update(
                            c,
                            """
                            INSERT INTO plex_event(source,source_id,listener,guid,played_at,artist,album,title,raw_data)
                            VALUES('old-plex',1,'alice','track',1704067200000,'Artist','Album','Song','{}')
                            """);
                    return null;
                });
                OidcService.link(db, config.issuer(), provider.subject, "alice");
                assertEquals(
                        40,
                        rest(base, "ping", "u=alice&p=local-password", null)
                                .at("/error/code")
                                .asInt());
                assertEquals(
                        44, rest(base, "ping", "apiKey=" + oldKey, null).at("/error/code").asInt());

                var login = start(base, provider, "appPassword");
                assertEquals(
                        401,
                        request(login.callback(), null, null).statusCode(),
                        "Callback requires originating browser cookie");
                var response = request(login.callback(), login.cookie(), null);
                assertEquals(200, response.statusCode(), response.body());
                JsonNode device = Responses.JSON.readTree(response.body());
                ApiContract.validatePath("/auth/oidc/callback", "get", 200, device);
                assertEquals("alice", device.get("username").asText());
                assertEquals(
                        "no-store", response.headers().firstValue("Cache-Control").orElseThrow());
                String password = device.get("password").asText();
                assertEquals(
                        401,
                        request(login.callback(), login.cookie(), null).statusCode(),
                        "Code state is single-use");
                assertEquals(
                        "ok",
                        rest(base, "ping", "u=alice&p=" + password, null).get("status").asText());
                String salted =
                        HexFormat.of()
                                .formatHex(
                                        MessageDigest.getInstance("MD5")
                                                .digest(
                                                        (password + "testing")
                                                                .getBytes(StandardCharsets.UTF_8)));
                assertEquals(
                        "ok",
                        rest(base, "ping", "u=alice&s=testing&t=" + salted, null)
                                .get("status")
                                .asText());
                assertEquals(
                        1,
                        rest(base, "getSparrowListeningStats", "u=alice&p=" + password, null)
                                .at("/listeningStats/plexPlays")
                                .asInt());
                assertTrue(
                        rest(base, "getUser", "username=alice&u=alice&p=" + password, null)
                                .at("/user/adminRole")
                                .asBoolean());

                provider.username = "renamed-in-authentik";
                provider.groups = List.of("music");
                assertFalse(
                        rest(base, "getUser", "username=alice", provider.access)
                                .at("/user/adminRole")
                                .asBoolean());
                assertEquals(
                        50,
                        rest(base, "getUsers", "u=alice&p=" + password, null)
                                .at("/error/code")
                                .asInt());
                var mint =
                        client.send(
                                HttpRequest.newBuilder(URI.create(base + "/auth/credentials"))
                                        .header("Authorization", "Bearer " + provider.access)
                                        .header("Content-Type", "application/json")
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        "{\"label\":\"phone\",\"kind\":\"apiKey\"}"))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                assertEquals(200, mint.statusCode(), mint.body());
                var apiKey = Responses.JSON.readTree(mint.body());
                ApiContract.validatePath("/auth/credentials", "post", 200, apiKey);
                assertEquals(
                        "alice",
                        rest(base, "tokenInfo", "apiKey=" + apiKey.get("apiKey").asText(), null)
                                .at("/tokenInfo/username")
                                .asText());
                Path snapshot = root.resolve("backup.sqlite");
                db.exportSnapshot(snapshot);
                Database restored = new Database(snapshot);
                assertEquals(
                        "alice",
                        restored.read(c ->
                                        one(
                                                c,
                                                "SELECT username FROM oidc_identity WHERE"
                                                    + " subject=?",
                                                provider.subject))
                                .get("username"));
                assertEquals(
                        2, restored.read(c -> rows(c, "SELECT id FROM oidc_credential")).size());
                assertEquals(
                        1, restored.read(c -> rows(c, "SELECT source_id FROM plex_event")).size());
                if (System.getenv("SPARROW_AUTH_KEY") == null)
                    java.nio.file.Files.copy(db.keyPath(), restored.keyPath());
                var restoredServer = new Server(restored, Map.of(), config).start("127.0.0.1", 0);
                try {
                    String restoredBase = "http://127.0.0.1:" + restoredServer.port();
                    assertEquals(
                            "ok",
                            rest(restoredBase, "ping", "u=alice&p=" + password, null)
                                    .get("status")
                                    .asText());
                    assertEquals(
                            "alice",
                            rest(
                                            restoredBase,
                                            "tokenInfo",
                                            "apiKey=" + apiKey.get("apiKey").asText(),
                                            null)
                                    .at("/tokenInfo/username")
                                    .asText());
                } finally {
                    restoredServer.stop();
                }
                var list =
                        Responses.JSON.readTree(
                                request(
                                                base
                                                        + "/auth/credentials?apiKey="
                                                        + apiKey.get("apiKey").asText(),
                                                null,
                                                null)
                                        .body());
                ApiContract.validatePath("/auth/credentials", "get", 200, list);
                assertEquals(2, list.get("credentials").size());
                assertFalse(list.toString().contains(password));
                var revoke =
                        client.send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        base
                                                                + "/auth/credentials/"
                                                                + apiKey.get("id").asText()))
                                        .header("Authorization", "Bearer " + provider.access)
                                        .DELETE()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                assertEquals(204, revoke.statusCode());
                assertEquals(
                        44,
                        rest(base, "ping", "apiKey=" + apiKey.get("apiKey").asText(), null)
                                .at("/error/code")
                                .asInt());

                provider.groups = List.of();
                assertEquals(50, rest(base, "ping", "", provider.access).at("/error/code").asInt());
                assertEquals(
                        40,
                        rest(base, "ping", "u=alice&p=" + password, null)
                                .at("/error/code")
                                .asInt());
                assertEquals(1, db.read(c -> rows(c, "SELECT source_id FROM plex_event")).size());
                // A different provider subject with the same display name cannot acquire Alice's
                // history.
                provider.subject = "different-subject";
                provider.username = "alice";
                provider.groups = List.of("music");
                var second = start(base, provider, "apiKey");
                var another =
                        Responses.JSON.readTree(
                                request(second.callback(), second.cookie(), null).body());
                assertNotEquals("alice", another.get("username").asText());
                assertEquals(
                        0,
                        rest(
                                        base,
                                        "getSparrowListeningStats",
                                        "apiKey=" + another.get("apiKey").asText(),
                                        null)
                                .at("/listeningStats/plexPlays")
                                .asInt());
            } finally {
                server.stop();
            }
        } finally {
            if (pg != null)
                try (var connection = DriverManager.getConnection(pg);
                        var statement = connection.createStatement()) {
                    statement.executeUpdate("DROP SCHEMA " + schema + " CASCADE");
                }
        }
    }

    @Test
    void oidcOnlyBootstrapRejectsIncorrectNonceAndIssuesExpiringCredentials() throws Exception {
        try (var provider = new Fixture()) {
            var db = new Database(root.resolve("sso.sqlite"));
            var server = new Server(db, Map.of(), provider.config()).start("127.0.0.1", 0);
            String base = "http://127.0.0.1:" + server.port();
            try {
                var inspection = start(base, provider, "inspect");
                var identity =
                        Responses.JSON.readTree(
                                request(inspection.callback(), inspection.cookie(), null).body());
                ApiContract.validatePath("/auth/oidc/callback", "get", 200, identity);
                assertEquals(provider.subject, identity.get("subject").asText());
                assertTrue(db.read(c -> rows(c, "SELECT username FROM account")).isEmpty());
                var bad = start(base, provider, "apiKey");
                provider.nonce = "wrong-nonce";
                assertEquals(401, request(bad.callback(), bad.cookie(), null).statusCode());
                assertTrue(db.read(c -> rows(c, "SELECT username FROM account")).isEmpty());
                var audience = start(base, provider, "apiKey");
                provider.audience = "different-client";
                assertEquals(
                        401, request(audience.callback(), audience.cookie(), null).statusCode());
                provider.audience = "sparrow-client";
                var good = start(base, provider, "apiKey");
                JsonNode credential =
                        Responses.JSON.readTree(
                                request(good.callback(), good.cookie(), null).body());
                String key = credential.get("apiKey").asText();
                assertTrue(
                        rest(
                                        base,
                                        "getUser",
                                        "username="
                                                + credential.get("username").asText()
                                                + "&apiKey="
                                                + key,
                                        null)
                                .at("/user/adminRole")
                                .asBoolean());
                db.write(c -> {
                    update(c, "UPDATE oidc_credential SET expires_at=0");
                    return null;
                });
                assertEquals(
                        44, rest(base, "ping", "apiKey=" + key, null).at("/error/code").asInt());
                provider.active = false;
                assertEquals(40, rest(base, "ping", "", provider.access).at("/error/code").asInt());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void nativeDeviceFlowHonorsPollingAndIssuesOneCredential() throws Exception {
        try (var provider = new Fixture()) {
            var db = new Database(root.resolve("device.sqlite"));
            var server = new Server(db, Map.of(), provider.config()).start("127.0.0.1", 0);
            String base = "http://127.0.0.1:" + server.port();
            try {
                var start =
                        post(
                                base + "/auth/oidc/device",
                                "{\"kind\":\"apiKey\",\"label\":\"native client\"}");
                assertEquals(200, start.statusCode(), start.body());
                var challenge = Responses.JSON.readTree(start.body());
                ApiContract.validatePath("/auth/oidc/device", "post", 200, challenge);
                String poll = "{\"deviceId\":\"" + challenge.get("deviceId").asText() + "\"}";
                assertEquals(429, post(base + "/auth/oidc/device/token", poll).statusCode());
                Thread.sleep(1100);
                var pending = post(base + "/auth/oidc/device/token", poll);
                assertEquals(202, pending.statusCode(), pending.body());
                assertEquals(
                        "authorization_pending",
                        Responses.JSON.readTree(pending.body()).get("status").asText());
                provider.deviceApproved = true;
                Thread.sleep(1100);
                var issued = post(base + "/auth/oidc/device/token", poll);
                assertEquals(200, issued.statusCode(), issued.body());
                var credentials = Responses.JSON.readTree(issued.body());
                ApiContract.validatePath("/auth/oidc/device/token", "post", 200, credentials);
                assertEquals(
                        "ok",
                        rest(base, "ping", "apiKey=" + credentials.get("apiKey").asText(), null)
                                .get("status")
                                .asText());
                assertEquals(401, post(base + "/auth/oidc/device/token", poll).statusCode());
            } finally {
                server.stop();
            }
        }
    }

    private HttpResponse<String> post(String uri, String body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(uri))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private record Login(String callback, String cookie) {}

    private Login start(String base, Fixture fixture, String kind) throws Exception {
        var redirect =
                request(base + "/auth/oidc/login?kind=" + kind + "&label=test-device", null, null);
        assertEquals(302, redirect.statusCode(), redirect.body());
        var args =
                form(
                        URI.create(redirect.headers().firstValue("Location").orElseThrow())
                                .getRawQuery());
        assertEquals("S256", args.get("code_challenge_method"));
        fixture.nonce = args.get("nonce");
        fixture.challenge = args.get("code_challenge");
        String cookie = redirect.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.toLowerCase(Locale.ROOT).contains("httponly"));
        return new Login(
                base + "/auth/oidc/callback?state=" + args.get("state") + "&code=fixture-code",
                cookie.split(";", 2)[0]);
    }

    private HttpResponse<String> request(String uri, String cookie, String bearer)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(uri));
        if (cookie != null) builder.header("Cookie", cookie);
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode rest(String base, String method, String query, String bearer)
            throws Exception {
        return Responses.JSON
                .readTree(
                        request(
                                        base
                                                + "/rest/"
                                                + method
                                                + "?f=json&v=1.16.1&c=fixture&"
                                                + query,
                                        null,
                                        bearer)
                                .body())
                .get("subsonic-response");
    }

    private static Map<String, String> form(String query) {
        var result = new HashMap<String, String>();
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            result.put(
                    URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final RSAKey key;
        final String issuer;
        final String access = "fixture-access-token";
        volatile String subject = "stable-subject",
                username = "alice",
                audience = "sparrow-client",
                nonce,
                challenge;
        volatile List<String> groups = List.of("music", "admins");
        volatile boolean active = true, deviceApproved = false;

        Fixture() throws Exception {
            key = new RSAKeyGenerator(2048).keyID("fixture-key").generate();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            issuer = origin + "/application/o/sparrow/";
            server.createContext(
                    "/application/o/sparrow/.well-known/openid-configuration",
                    e ->
                            reply(
                                    e,
                                    200,
                                    Map.of(
                                            "issuer",
                                            issuer,
                                            "authorization_endpoint",
                                            origin + "/authorize",
                                            "token_endpoint",
                                            origin + "/token",
                                            "userinfo_endpoint",
                                            origin + "/userinfo",
                                            "introspection_endpoint",
                                            origin + "/introspect",
                                            "jwks_uri",
                                            origin + "/jwks",
                                            "device_authorization_endpoint",
                                            origin + "/device")));
            server.createContext(
                    "/device",
                    e -> {
                        if (!basic(e)) {
                            reply(e, 401, Map.of("error", "invalid_client"));
                            return;
                        }
                        reply(
                                e,
                                200,
                                Map.of(
                                        "device_code",
                                        "provider-device-code",
                                        "user_code",
                                        "FIXTURE",
                                        "verification_uri",
                                        origin + "/verify",
                                        "verification_uri_complete",
                                        origin + "/verify?code=FIXTURE",
                                        "expires_in",
                                        600,
                                        "interval",
                                        1));
                    });
            server.createContext(
                    "/jwks",
                    e -> reply(e, 200, Map.of("keys", List.of(key.toPublicJWK().toJSONObject()))));
            server.createContext(
                    "/token",
                    e -> {
                        try {
                            var values =
                                    form(
                                            new String(
                                                    e.getRequestBody().readAllBytes(),
                                                    StandardCharsets.UTF_8));
                            boolean device =
                                    values.get("grant_type")
                                            .equals("urn:ietf:params:oauth:grant-type:device_code");
                            if (device) {
                                if (!basic(e)
                                        || !"provider-device-code"
                                                .equals(values.get("device_code"))) {
                                    reply(e, 400, Map.of("error", "invalid_grant"));
                                    return;
                                }
                                if (!deviceApproved) {
                                    reply(e, 400, Map.of("error", "authorization_pending"));
                                    return;
                                }
                            } else {
                                String calculated =
                                        Base64.getUrlEncoder()
                                                .withoutPadding()
                                                .encodeToString(
                                                        MessageDigest.getInstance("SHA-256")
                                                                .digest(
                                                                        values.get("code_verifier")
                                                                                .getBytes(
                                                                                        StandardCharsets
                                                                                                .US_ASCII)));
                                if (!challenge.equals(calculated)
                                        || !basic(e)
                                        || !"fixture-code".equals(values.get("code"))) {
                                    reply(e, 400, Map.of("error", "invalid_grant"));
                                    return;
                                }
                            }
                            var claimsBuilder =
                                    new JWTClaimsSet.Builder()
                                            .issuer(issuer)
                                            .subject(subject)
                                            .audience(audience)
                                            .issueTime(Date.from(Instant.now()))
                                            .expirationTime(
                                                    Date.from(Instant.now().plusSeconds(600)));
                            if (!device) claimsBuilder.claim("nonce", nonce);
                            var claims = claimsBuilder.build();
                            var jwt =
                                    new SignedJWT(
                                            new JWSHeader.Builder(JWSAlgorithm.RS256)
                                                    .keyID(key.getKeyID())
                                                    .build(),
                                            claims);
                            jwt.sign(new RSASSASigner(key));
                            reply(
                                    e,
                                    200,
                                    Map.of(
                                            "id_token",
                                            jwt.serialize(),
                                            "access_token",
                                            access,
                                            "token_type",
                                            "Bearer"));
                        } catch (Exception failure) {
                            reply(e, 500, Map.of("error", "fixture failure"));
                        }
                    });
            server.createContext(
                    "/userinfo",
                    e -> {
                        if (!("Bearer " + access)
                                        .equals(e.getRequestHeaders().getFirst("Authorization"))
                                || !active) {
                            reply(e, 401, Map.of("error", "invalid_token"));
                            return;
                        }
                        reply(
                                e,
                                200,
                                Map.of(
                                        "sub",
                                        subject,
                                        "preferred_username",
                                        username,
                                        "email",
                                        "listener@example.test",
                                        "groups",
                                        groups));
                    });
            server.createContext(
                    "/introspect",
                    e -> {
                        var fields =
                                form(
                                        new String(
                                                e.getRequestBody().readAllBytes(),
                                                StandardCharsets.UTF_8));
                        if (!basic(e) || !active || !access.equals(fields.get("token"))) {
                            reply(e, 200, Map.of("active", false));
                            return;
                        }
                        reply(
                                e,
                                200,
                                Map.of(
                                        "active",
                                        true,
                                        "sub",
                                        subject,
                                        "iss",
                                        issuer,
                                        "client_id",
                                        "sparrow-client",
                                        "scope",
                                        "openid profile email"));
                    });
            server.start();
        }

        OidcConfig config() {
            return new OidcConfig(
                    issuer,
                    "sparrow-client",
                    "fixture-secret",
                    URI.create("http://127.0.0.1:4040/auth/oidc/callback"),
                    "music",
                    "admins",
                    Duration.ofDays(30));
        }

        static boolean basic(HttpExchange e) {
            return ("Basic "
                            + Base64.getEncoder()
                                    .encodeToString(
                                            "sparrow-client:fixture-secret"
                                                    .getBytes(StandardCharsets.UTF_8)))
                    .equals(e.getRequestHeaders().getFirst("Authorization"));
        }

        static void reply(HttpExchange e, int status, Object payload) throws java.io.IOException {
            byte[] body = Responses.JSON.writeValueAsBytes(payload);
            e.getResponseHeaders().set("Content-Type", "application/json");
            e.sendResponseHeaders(status, body.length);
            try (var output = e.getResponseBody()) {
                output.write(body);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
