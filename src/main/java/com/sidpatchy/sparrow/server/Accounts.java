package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;
import io.javalin.http.Cookie;
import io.javalin.http.SameSite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class Accounts {
    private final Database database;
    private final SecretKeySpec key;
    private volatile OidcService oidc;
    private final String setupCode;
    private final SecureRandom random = new SecureRandom();
    private static final Map<String, String> ROLES =
            Map.of(
                    "adminRole",
                    "admin",
                    "settingsRole",
                    "settings",
                    "streamRole",
                    "stream",
                    "downloadRole",
                    "download",
                    "commentRole",
                    "comment_role",
                    "shareRole",
                    "share_role",
                    "jukeboxRole",
                    "jukebox_role",
                    "podcastRole",
                    "podcast_role");
    private static final List<String> UNSUPPORTED =
            List.of("ldapAuthenticated", "uploadRole", "videoConversionRole");

    Accounts(Database database, Map<String, String> initial, OidcConfig config) throws Exception {
        this.database = database;
        String configured = System.getenv("SPARROW_AUTH_KEY");
        byte[] bytes;
        if (configured != null) bytes = Base64.getDecoder().decode(configured);
        else {
            Path file = database.keyPath();
            Files.createDirectories(file.getParent());
            if (!Files.exists(file)) {
                if (database.read(
                        c ->
                                !rows(
                                                c,
                                                """
                                                SELECT username FROM account WHERE secret<>''
                                                UNION ALL SELECT username FROM oidc_credential WHERE secret IS NOT NULL LIMIT 1
                                                """)
                                        .isEmpty())) {
                    throw new IllegalStateException("Missing account encryption key: " + file);
                }
                byte[] newKey = new byte[32];
                random.nextBytes(newKey);
                Path temporary =
                        Files.createTempFile(
                                file.getParent(),
                                ".sparrow-key-",
                                ".tmp",
                                PosixFilePermissions.asFileAttribute(
                                        PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.write(temporary, newKey);
                    Files.createLink(file, temporary);
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                    // Another invocation initialized the key.
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            bytes = Files.readAllBytes(file);
        }
        if (bytes.length != 32)
            throw new IllegalArgumentException(
                    "SPARROW_AUTH_KEY must be a base64-encoded 32-byte key");
        key = new SecretKeySpec(bytes, "AES");
        database.write(c -> {
            boolean fresh = rows(c, "SELECT username FROM account LIMIT 1").isEmpty();
            String admin = initial.keySet().stream().min(String::compareTo).orElse(null);
            if (fresh && admin == null && config != null && config.adminGroup().isBlank())
                throw new IllegalArgumentException(
                        "Configure SPARROW_OIDC_ADMIN_GROUP for OIDC-only bootstrap");
            for (var user : initial.entrySet()) {
                if (user.getKey().isBlank() || user.getValue().isBlank())
                    throw new IllegalArgumentException("Blank credentials");
                update(
                        c,
                        "INSERT INTO account VALUES(?,?,?,1,?,1,1,1,1,0,1,?,?) ON CONFLICT DO"
                                + " NOTHING",
                        user.getKey(),
                        encrypt(user.getKey(), user.getValue()),
                        "",
                        fresh && user.getKey().equals(admin) ? 1 : 0,
                        fresh && user.getKey().equals(admin) && Jukebox.enabled(c) ? 1 : 0,
                        fresh && user.getKey().equals(admin) ? 1 : 0);
            }
            return null;
        });
        // Fail at startup rather than silently accepting an unusable restoration.
        var example =
                database.read(c ->
                        rows(
                                c,
                                """
                                SELECT username,secret FROM account WHERE secret<>''
                                UNION ALL SELECT username,secret FROM oidc_credential WHERE secret IS NOT NULL LIMIT 1
                                """));
        if (!example.isEmpty())
            decrypt(
                    (String) example.getFirst().get("username"),
                    (String) example.getFirst().get("secret"));
        oidc = config == null ? null : new OidcService(database, this, config);
        if (oidc == null
                && database.read(c -> rows(c, "SELECT username FROM account LIMIT 1").isEmpty())) {
            byte[] code = new byte[24];
            random.nextBytes(code);
            setupCode = Base64.getUrlEncoder().withoutPadding().encodeToString(code);
            System.out.println("Sparrow first-time setup code: " + setupCode);
        } else setupCode = null;
    }

    boolean setupRequired() throws SQLException {
        return setupCode != null
                && database.read(c -> rows(c, "SELECT username FROM account LIMIT 1").isEmpty());
    }

    void setup(Context ctx) throws SQLException {
        MetadataEditor.requirePost(ctx);
        String code = required(ctx, "code");
        String user = required(ctx, "username").trim();
        String password = required(ctx, "password");
        if (setupCode == null
                || !MessageDigest.isEqual(
                        setupCode.getBytes(StandardCharsets.UTF_8),
                        code.getBytes(StandardCharsets.UTF_8)))
            throw new ApiError(40, "Invalid or unavailable setup code");
        if (user.isBlank()
                || user.length() > 128
                || password.length() < 8
                || password.length() > 1024)
            throw new ApiError(10, "Enter a username and a password of at least eight characters");
        database.write(c -> {
            if (!rows(c, "SELECT username FROM account LIMIT 1").isEmpty())
                throw new ApiError(50, "Server setup is already complete");
            update(
                    c,
                    "INSERT INTO account VALUES(?,?,?,1,1,1,1,1,1,0,1,?,1)",
                    user,
                    encrypt(user, password),
                    "",
                    Jukebox.enabled(c) ? 1 : 0);
            return null;
        });
    }

    OidcService oidc() {
        return oidc;
    }

    void replaceOidc(OidcConfig config) {
        oidc = config == null ? null : new OidcService(database, this, config);
    }

    String encrypt(String user, String password) {
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(user.getBytes(StandardCharsets.UTF_8));
            byte[] encoded = cipher.doFinal(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder()
                    .encodeToString(
                            java.nio.ByteBuffer.allocate(iv.length + encoded.length)
                                    .put(iv)
                                    .put(encoded)
                                    .array());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String decrypt(String user, String secret) {
        return decrypt(key, user, secret);
    }

    static String decrypt(SecretKeySpec key, String user, String secret) {
        try {
            var data = Base64.getDecoder().decode(secret);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
            cipher.updateAAD(user.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Invalid account encryption key", e);
        }
    }

    static String decryptStored(Database db, String name, String encoded) throws SQLException {
        try {
            String configured = System.getenv("SPARROW_AUTH_KEY");
            byte[] bytes = configured == null ? Files.readAllBytes(db.keyPath()) : Base64.getDecoder().decode(configured);
            return decrypt(new SecretKeySpec(bytes, "AES"), name, encoded);
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot read settings encryption key", e);
        }
    }

    private static final String SESSION_COOKIE = "sparrow_session";
    private static final int SESSION_SECONDS = 30 * 24 * 60 * 60;

    private record Verified(String username, String credential) {}

    String authenticate(Context ctx) throws Exception {
        if (OidcService.accessToken(ctx) == null
                && param(ctx, "apiKey") == null
                && param(ctx, "u") == null
                && ctx.cookie(SESSION_COOKIE) != null) {
            String user = browserUser(ctx);
            if (!user.equals(param(ctx, "sessionUser")))
                throw new ApiError(40, "Browser session changed; reload the player");
            return user;
        }
        return verify(ctx).username();
    }

    private Verified verify(Context ctx) throws Exception {
        OidcService oidc = this.oidc;
        String bearer = OidcService.accessToken(ctx);
        if (bearer != null) {
            if (oidc == null) throw new ApiError(40, "OIDC authentication is not configured");
            try {
                return new Verified(oidc.bearer(bearer), null);
            } catch (ApiError e) {
                throw e;
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new ApiError(40, "Authentik access token could not be verified");
            }
        }
        if (param(ctx, "apiKey") != null) {
            String hash = hash(param(ctx, "apiKey"));
            String user = database.read(c -> keyUser(c, hash));
            if (user == null) throw new ApiError(44, "Invalid API key");
            return new Verified(user, "key:" + hash);
        }
        String user = required(ctx, "u");
        var candidates = database.read(c -> passwordCandidates(c, user));
        for (var candidate : candidates) {
            String encrypted = (String) candidate.get("secret");
            String password = decrypt(user, encrypted);
            String salt = param(ctx, "s"), token = param(ctx, "t"), supplied = param(ctx, "p");
            if (salt != null
                    && !salt.isBlank()
                    && token != null
                    && token.matches("[0-9a-fA-F]{32}")) {
                byte[] expected =
                        MessageDigest.getInstance("MD5")
                                .digest((password + salt).getBytes(StandardCharsets.UTF_8));
                if (MessageDigest.isEqual(expected, HexFormat.of().parseHex(token)))
                    return new Verified(user, "password:" + hash(encrypted));
            } else if (supplied != null
                    && MessageDigest.isEqual(
                            password.getBytes(StandardCharsets.UTF_8),
                            decodePassword(supplied).getBytes(StandardCharsets.UTF_8)))
                return new Verified(user, "password:" + hash(encrypted));
        }
        throw new ApiError(40, "Invalid credentials");
    }

    private String keyUser(Connection c, String hash) throws SQLException {
        OidcService oidc = this.oidc;
        var result =
                rows(
                        c,
                        """
                        SELECT a.username FROM api_key k JOIN account a ON a.username=k.username
                        WHERE k.token_hash=? AND a.active=1
                        AND NOT EXISTS(SELECT 1 FROM oidc_identity i WHERE i.username=a.username)
                        """,
                        hash);
        if (result.isEmpty() && oidc != null)
            result =
                    rows(
                            c,
                            """
                            SELECT a.username FROM oidc_credential k JOIN account a ON a.username=k.username
                            JOIN oidc_identity i ON i.username=a.username WHERE k.token_hash=? AND k.kind='apiKey'
                            AND k.expires_at>? AND a.active=1 AND i.issuer=? AND i.authorized=1
                            """,
                            hash,
                            System.currentTimeMillis(),
                            oidc.issuer());
        return result.isEmpty() ? null : (String) result.getFirst().get("username");
    }

    private List<Map<String, Object>> passwordCandidates(Connection c, String user)
            throws SQLException {
        OidcService oidc = this.oidc;
        var candidates =
                rows(
                        c,
                        """
                        SELECT a.secret FROM account a WHERE a.username=? AND a.active=1 AND a.secret<>''
                        AND NOT EXISTS(SELECT 1 FROM oidc_identity i WHERE i.username=a.username)
                        """,
                        user);
        if (candidates.isEmpty() && oidc != null)
            candidates =
                    rows(
                            c,
                            """
                            SELECT k.secret FROM oidc_credential k JOIN account a ON a.username=k.username
                            JOIN oidc_identity i ON i.username=a.username WHERE a.username=? AND a.active=1
                            AND i.issuer=? AND i.authorized=1 AND k.kind='appPassword' AND k.expires_at>?
                            """,
                            user,
                            oidc.issuer(),
                            System.currentTimeMillis());
        return candidates;
    }

    private boolean credentialValid(Connection c, String user, String credential)
            throws SQLException {
        if (credential.startsWith("key:")) return user.equals(keyUser(c, credential.substring(4)));
        return passwordCandidates(c, user).stream()
                .anyMatch(row -> credential.equals("password:" + hash((String) row.get("secret"))));
    }

    private static void requireBrowser(Context ctx) {
        if (!"same-origin".equals(ctx.header("Sec-Fetch-Site")))
            throw new ApiError(50, "Browser sessions require same-origin requests");
        ctx.header("Cache-Control", "no-store");
    }

    private static void sessionCookie(Context ctx, String value, int age) {
        boolean secure =
                ctx.req().isSecure()
                        || !Set.of("localhost", "127.0.0.1", "::1", "[::1]")
                                .contains(ctx.req().getServerName());
        ctx.cookie(
                new Cookie(
                        SESSION_COOKIE, value, "/rest", age, secure, true, null, SameSite.STRICT));
    }

    String createBrowserSession(Context ctx) throws Exception {
        requireBrowser(ctx);
        if (!ctx.method().name().equals("POST")) throw new ApiError(10, "POST required");
        Verified verified = verify(ctx);
        if (verified.credential() == null)
            throw new ApiError(40, "Use a password or device credential");
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        database.write(c -> {
            if (!credentialValid(c, verified.username(), verified.credential()))
                throw new ApiError(40, "Credential is no longer valid");
            update(c, "DELETE FROM web_session WHERE expires_at<=?", System.currentTimeMillis());
            String previous = ctx.cookie(SESSION_COOKIE);
            if (previous != null)
                update(c, "DELETE FROM web_session WHERE token_hash=?", hash(previous));
            update(
                    c,
                    "INSERT INTO web_session VALUES(?,?,?,?)",
                    hash(token),
                    verified.username(),
                    verified.credential(),
                    System.currentTimeMillis() + SESSION_SECONDS * 1000L);
            return null;
        });
        sessionCookie(ctx, token, SESSION_SECONDS);
        return verified.username();
    }

    String browserUser(Context ctx) throws SQLException {
        requireBrowser(ctx);
        String token = ctx.cookie(SESSION_COOKIE);
        if (token == null) throw new ApiError(40, "No browser session");
        return database.read(c -> {
            var sessions =
                    rows(
                            c,
                            "SELECT username,credential FROM web_session WHERE token_hash=? AND"
                                    + " expires_at>?",
                            hash(token),
                            System.currentTimeMillis());
            if (!sessions.isEmpty()) {
                var session = sessions.getFirst();
                String user = (String) session.get("username");
                if (credentialValid(c, user, (String) session.get("credential"))) return user;
            }
            throw new ApiError(40, "Browser session expired");
        });
    }

    void endBrowserSession(Context ctx) throws SQLException {
        requireBrowser(ctx);
        if (!ctx.method().name().equals("POST")) throw new ApiError(10, "POST required");
        String token = ctx.cookie(SESSION_COOKIE);
        if (token != null)
            database.write(c -> {
                var session =
                        rows(c, "SELECT username FROM web_session WHERE token_hash=?", hash(token));
                if (!session.isEmpty()
                        && !session.getFirst().get("username").equals(param(ctx, "sessionUser")))
                    throw new ApiError(40, "Browser session changed; reload the player");
                update(c, "DELETE FROM web_session WHERE token_hash=?", hash(token));
                return null;
            });
        sessionCookie(ctx, "", 0);
    }

    static String hash(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String createKey(Database db, String user, String label) throws SQLException {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.write(c -> {
            account(c, user);
            if (!rows(c, "SELECT 1 FROM oidc_identity WHERE username=?", user).isEmpty())
                throw new IllegalArgumentException(
                        "OIDC-linked accounts must issue device credentials after SSO");
            update(c, "INSERT INTO api_key VALUES(?,?,?)", hash(token), user, label);
            return null;
        });
        return token;
    }

    static String decodePassword(String supplied) {
        if (!supplied.startsWith("enc:")) return supplied;
        try {
            return new String(
                    HexFormat.of().parseHex(supplied.substring(4)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw new ApiError(10, "Invalid encoded password");
        }
    }

    static Map<String, Object> account(Connection c, String user) throws SQLException {
        return one(c, "SELECT * FROM account WHERE username=? AND active=1", user);
    }

    static void requireRole(Connection c, String user, String role) throws SQLException {
        if (((Number) account(c, user).get(role)).intValue() != 1)
            throw new ApiError(50, "Permission denied");
    }

    void requireRole(String user, String role) throws SQLException {
        database.read(c -> {
            requireRole(c, user, role);
            return null;
        });
    }

    private static Map<String, Object> publicUser(Map<String, Object> row, boolean jukeboxEnabled) {
        var result = new LinkedHashMap<String, Object>();
        result.put("username", row.get("username"));
        result.put("email", row.get("email"));
        result.put("scrobblingEnabled", true);
        result.put("maxBitRate", row.get("max_bitrate"));
        ROLES.forEach(
                (name, column) -> result.put(name, ((Number) row.get(column)).intValue() == 1));
        if (!jukeboxEnabled) result.put("jukeboxRole", false);
        for (String role : UNSUPPORTED) result.put(role, false);
        result.put("playlistRole", true);
        result.put("coverArtRole", true);
        result.put("folder", List.of(1));
        return result;
    }

    Map<String, ?> handle(String method, String user, Context ctx) throws SQLException {
        OidcService oidc = this.oidc;
        if (method.equals("getUser"))
            return database.read(c -> {
                String target = required(ctx, "username");
                if (!target.equals(user)) requireRole(c, user, "admin");
                return Map.of("user", publicUser(account(c, target), Jukebox.enabled(c)));
            });
        if (method.equals("getUsers"))
            return database.read(c -> {
                requireRole(c, user, "admin");
                boolean jukeboxEnabled = Jukebox.enabled(c);
                return Map.of(
                        "users",
                        Map.of(
                                "user",
                                rows(c, "SELECT * FROM account WHERE active=1 ORDER BY username")
                                        .stream()
                                        .map(row -> publicUser(row, jukeboxEnabled))
                                        .toList()));
            });
        return database.write(c -> {
            String target = required(ctx, "username");
            if (!method.equals("changePassword") || !target.equals(user))
                requireRole(c, user, "admin");
            else requireRole(c, user, "settings");
            if (method.equals("deleteUser")) {
                if (target.equals(user))
                    throw new ApiError(50, "Cannot deactivate your own account");
                account(c, target);
                update(c, "UPDATE account SET active=0 WHERE username=?", target);
                if (rows(c, "SELECT 1 FROM account WHERE active=1 AND admin=1 LIMIT 1").isEmpty())
                    throw new ApiError(50, "At least one administrator is required");
                update(c, "DELETE FROM now_playing WHERE listener=?", target);
                return Map.of();
            }
            String supplied = param(ctx, "password");
            if ((supplied != null || method.equals("changePassword"))
                    && !rows(c, "SELECT 1 FROM oidc_identity WHERE username=?", target).isEmpty())
                throw new ApiError(
                        50, "Password managed by Authentik; issue an app password through SSO");
            if (method.equals("createUser")) {
                if (!rows(c, "SELECT 1 FROM account WHERE username=?", target).isEmpty())
                    throw new ApiError(
                            0, "Username already exists (including deactivated accounts)");
                update(
                        c,
                        "INSERT INTO account VALUES(?,?,?,1,0,1,1,0,0,0,0,0,0)",
                        target,
                        encrypt(target, decodePassword(required(ctx, "password"))),
                        required(ctx, "email"));
            } else account(c, target);
            if (supplied != null) {
                String password = decodePassword(supplied);
                if (password.isBlank()) throw new ApiError(10, "Empty password");
                update(
                        c,
                        "UPDATE account SET secret=? WHERE username=?",
                        encrypt(target, password),
                        target);
            } else if (method.equals("changePassword")) throw new ApiError(10, "Missing password");
            if (!method.equals("changePassword")) {
                if (oidc != null
                        && oidc.adminManaged()
                        && param(ctx, "adminRole") != null
                        && !rows(
                                        c,
                                        "SELECT 1 FROM oidc_identity WHERE username=? AND issuer=?",
                                        target,
                                        oidc.issuer())
                                .isEmpty())
                    throw new ApiError(50, "Administrator membership is managed by Authentik");
                for (String role : UNSUPPORTED)
                    if (flag(ctx, role, false)) throw new ApiError(0, "Unsupported role: " + role);
                for (String folder : params(ctx, "musicFolderId"))
                    if (!folder.equals("1")) throw new ApiError(70, "No such music folder");
                if (param(ctx, "email") != null)
                    update(
                            c,
                            "UPDATE account SET email=? WHERE username=?",
                            param(ctx, "email"),
                            target);
                for (var role : ROLES.entrySet())
                    if (param(ctx, role.getKey()) != null) {
                        update(
                                c,
                                "UPDATE account SET " + role.getValue() + "=? WHERE username=?",
                                flag(ctx, role.getKey(), false) ? 1 : 0,
                                target);
                    }
                if (param(ctx, "maxBitRate") != null) {
                    int bitrate = integer(ctx, "maxBitRate", 0, 0, 320);
                    if (!List.of(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
                            .contains(bitrate)) throw new ApiError(10, "Unsupported maxBitRate");
                    update(c, "UPDATE account SET max_bitrate=? WHERE username=?", bitrate, target);
                }
                if (rows(c, "SELECT 1 FROM account WHERE active=1 AND admin=1 LIMIT 1").isEmpty())
                    throw new ApiError(50, "At least one administrator is required");
            }
            return Map.of();
        });
    }
}
