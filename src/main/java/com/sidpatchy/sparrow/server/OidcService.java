package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;
import io.javalin.http.Cookie;
import io.javalin.http.SameSite;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

final class OidcService {
    private static final String BROWSER_COOKIE = "sparrow_oidc_login";
    private static final Duration LOGIN_LIFETIME = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Login(
            String nonce,
            String verifier,
            String cookie,
            String kind,
            String label,
            long expires) {}

    private static final class DeviceLogin {
        final String code, kind, label;
        final long expires;
        int interval;
        long nextPoll;

        DeviceLogin(OidcProvider.DeviceChallenge challenge, String kind, String label) {
            code = challenge.providerCode();
            this.kind = kind;
            this.label = label;
            long now = System.currentTimeMillis();
            expires = now + challenge.expiresIn() * 1000L;
            interval = challenge.interval();
            nextPoll = now + interval * 1000L;
        }
    }

    private final Database db;
    private final Accounts accounts;
    private final OidcConfig config;
    private final OidcProvider provider;
    private final Map<String, Login> pending = new ConcurrentHashMap<>();
    private final Map<String, DeviceLogin> devices = new ConcurrentHashMap<>();

    OidcService(Database db, Accounts accounts, OidcConfig config) {
        this.db = db;
        this.accounts = accounts;
        this.config = config;
        this.provider = new OidcProvider(config);
    }

    String issuer() {
        return config.issuer();
    }

    OidcConfig config() {
        return config;
    }

    boolean adminManaged() {
        return !config.adminGroup().isBlank();
    }

    Map<String, ?> status() {
        return Map.of(
                "enabled",
                true,
                "issuer",
                config.issuer(),
                "loginPath",
                "/auth/oidc/login",
                "credentialLifetimeDays",
                config.credentialLifetime().toDays());
    }

    void login(Context ctx) throws Exception {
        String requested = param(ctx, "kind");
        String kind = "inspect".equals(requested) ? "inspect" : kind(requested);
        String label = label(param(ctx, "label"));
        String state = token(), nonce = token(), verifier = token(), browser = token();
        byte[] sha =
                MessageDigest.getInstance("SHA-256")
                        .digest(verifier.getBytes(StandardCharsets.US_ASCII));
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha);
        String url = provider.authorizationUrl(state, nonce, challenge);
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(entry -> entry.getValue().expires() < now);
        if (pending.size() >= 1000) throw new ApiError(0, "Too many pending logins; retry shortly");
        pending.put(
                state,
                new Login(nonce, verifier, browser, kind, label, now + LOGIN_LIFETIME.toMillis()));
        ctx.cookie(
                new Cookie(
                        BROWSER_COOKIE,
                        browser,
                        cookiePath(),
                        (int) LOGIN_LIFETIME.toSeconds(),
                        config.redirectUri().getScheme().equals("https"),
                        true,
                        null,
                        SameSite.LAX));
        ctx.redirect(url);
    }

    Map<String, ?> callback(Context ctx) throws Exception {
        String state = required(ctx, "state");
        Login login = pending.get(state);
        if (login == null
                || login.expires() < System.currentTimeMillis()
                || !login.cookie().equals(ctx.cookie(BROWSER_COOKIE))
                || !pending.remove(state, login))
            throw new ApiError(40, "Invalid or expired OIDC login");
        ctx.cookie(
                new Cookie(
                        BROWSER_COOKIE,
                        "",
                        cookiePath(),
                        0,
                        config.redirectUri().getScheme().equals("https"),
                        true,
                        null,
                        SameSite.LAX));
        if (param(ctx, "error") != null)
            throw new ApiError(40, "Authentik did not authorize this login");
        OidcProvider.Identity identity =
                provider.exchange(required(ctx, "code"), login.verifier(), login.nonce());
        if (login.kind().equals("inspect")) {
            // Lets a migration operator learn the exact provider subject before linking an existing
            // listener.
            if (!config.allowedGroup().isBlank()
                    && !identity.groups().contains(config.allowedGroup()))
                throw new ApiError(50, "Authentik group does not permit Sparrow access");
            return Map.of(
                    "issuer",
                    config.issuer(),
                    "subject",
                    identity.subject(),
                    "preferredUsername",
                    identity.preferredUsername());
        }
        String user = authorize(identity);
        return issue(user, login.kind(), login.label());
    }

    private String cookiePath() {
        String path = config.redirectUri().getPath();
        return path.substring(0, path.lastIndexOf('/'));
    }

    String bearer(String access) throws Exception {
        return authorize(provider.bearer(access));
    }

    private String authorize(OidcProvider.Identity identity) throws SQLException {
        if (!config.allowedGroup().isBlank()
                && !identity.groups().contains(config.allowedGroup())) {
            // A subsequent successful identity verification can invalidate previous device
            // credentials
            // when Authentik no longer allows the account to access Sparrow.
            db.write(c -> {
                update(
                        c,
                        "DELETE FROM oidc_credential WHERE username IN(SELECT username FROM"
                            + " oidc_identity WHERE issuer=? AND subject=?)",
                        config.issuer(),
                        identity.subject());
                update(
                        c,
                        "UPDATE oidc_identity SET authorized=0 WHERE issuer=? AND subject=?",
                        config.issuer(),
                        identity.subject());
                return null;
            });
            throw new ApiError(50, "Authentik group does not permit Sparrow access");
        }
        return db.write(c -> {
            var linked =
                    rows(
                            c,
                            "SELECT username FROM oidc_identity WHERE issuer=? AND subject=?",
                            config.issuer(),
                            identity.subject());
            String user;
            boolean admin =
                    !config.adminGroup().isBlank()
                            && identity.groups().contains(config.adminGroup());
            if (linked.isEmpty()) {
                user = newUsername(c, identity);
                newFederatedAccount(c, user, identity.email(), admin);
                update(
                        c,
                        "INSERT INTO oidc_identity(issuer,subject,username) VALUES(?,?,?)",
                        config.issuer(),
                        identity.subject(),
                        user);
            } else {
                user = (String) linked.getFirst().get("username");
                if (rows(c, "SELECT 1 FROM account WHERE username=? AND active=1", user).isEmpty())
                    throw new ApiError(50, "Sparrow account is disabled");
            }
            if (!config.adminGroup().isBlank())
                update(c, "UPDATE account SET admin=? WHERE username=?", admin ? 1 : 0, user);
            update(c, "UPDATE account SET email=? WHERE username=?", identity.email(), user);
            update(
                    c,
                    "UPDATE oidc_identity SET provider_username=?,last_login=?,authorized=1 WHERE"
                        + " issuer=? AND subject=?",
                    identity.preferredUsername(),
                    System.currentTimeMillis(),
                    config.issuer(),
                    identity.subject());
            return user;
        });
    }

    private String newUsername(Connection c, OidcProvider.Identity identity) throws SQLException {
        String suggested = identity.preferredUsername().replaceAll("[^A-Za-z0-9._-]", "-");
        if (suggested.length() > 48) suggested = suggested.substring(0, 48);
        if (!suggested.isBlank() && !reserved(c, suggested)) return suggested;
        String candidate =
                "oidc-"
                        + Accounts.hash(config.issuer() + "\n" + identity.subject())
                                .substring(0, 24);
        if (reserved(c, candidate)) throw new ApiError(50, "Explicit account linking required");
        return candidate;
    }

    private static boolean reserved(Connection c, String username) throws SQLException {
        // Some Plex listeners and pre-account-era data may not yet have an account row.
        return !rows(
                        c,
                        """
                        SELECT username AS listener FROM account WHERE username=?
                        UNION ALL SELECT listener FROM plex_account WHERE listener=?
                        UNION ALL SELECT listener FROM listen WHERE listener=?
                        UNION ALL SELECT listener FROM plex_event WHERE listener=?
                        UNION ALL SELECT listener FROM podcast_listen WHERE listener=?
                        UNION ALL SELECT listener FROM preference WHERE listener=?
                        UNION ALL SELECT listener FROM playlist WHERE listener=?
                        UNION ALL SELECT listener FROM plex_playlist WHERE listener=?
                        UNION ALL SELECT listener FROM annotation WHERE listener=?
                        UNION ALL SELECT listener FROM bookmark WHERE listener=?
                        UNION ALL SELECT listener FROM play_queue WHERE listener=?
                        LIMIT 1
                        """,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username,
                        username)
                .isEmpty();
    }

    private static void newFederatedAccount(
            Connection c, String username, String email, boolean admin) throws SQLException {
        update(
                c,
                """
                INSERT INTO account(username,secret,email,active,admin,settings,stream,download,comment_role,max_bitrate,share_role,jukebox_role,podcast_role)
                VALUES(?,'',?,1,?,1,1,1,1,0,0,0,?)
                """,
                username,
                email,
                admin ? 1 : 0,
                admin ? 1 : 0);
    }

    /** Operator-approved binding; never maps a new subject by matching display names or email. */
    static void link(Database db, String issuer, String subject, String username)
            throws SQLException {
        OidcConfig.endpoint(issuer);
        if (subject.isBlank() || username.isBlank() || username.length() > 255)
            throw new IllegalArgumentException("Invalid account link");
        db.write(c -> {
            var previous =
                    rows(
                            c,
                            "SELECT username FROM oidc_identity WHERE issuer=? AND subject=?",
                            issuer,
                            subject);
            if (!previous.isEmpty()) {
                if (username.equals(previous.getFirst().get("username"))) return null;
                throw new IllegalArgumentException(
                        "OIDC subject is already linked to a different listener");
            }
            if (!rows(c, "SELECT 1 FROM oidc_identity WHERE username=?", username).isEmpty())
                throw new IllegalArgumentException(
                        "Listener is already linked to an OIDC identity");
            if (rows(c, "SELECT 1 FROM account WHERE username=?", username).isEmpty())
                newFederatedAccount(c, username, "", false);
            else if (rows(c, "SELECT 1 FROM account WHERE username=? AND active=1", username)
                    .isEmpty())
                throw new IllegalArgumentException("Cannot link a disabled listener");
            update(
                    c,
                    "INSERT INTO oidc_identity(issuer,subject,username) VALUES(?,?,?)",
                    issuer,
                    subject,
                    username);
            return null;
        });
    }

    Map<String, ?> createFromBearer(Context ctx) throws Exception {
        String access = accessToken(ctx);
        if (access == null)
            throw new ApiError(40, "Authentik bearer access token required to issue credentials");
        String user = bearer(access);
        var body = jsonBody(ctx);
        return issue(
                user, kind(body.path("kind").asText(null)), label(body.path("label").asText(null)));
    }

    Map<String, ?> startDevice(Context ctx) throws Exception {
        var body = jsonBody(ctx);
        String kind = kind(body.path("kind").asText(null)),
                label = label(body.path("label").asText(null));
        long now = System.currentTimeMillis();
        devices.entrySet().removeIf(e -> e.getValue().expires < now);
        if (devices.size() >= 1000) throw new ApiError(0, "Too many pending device logins");
        var challenge = provider.deviceStart();
        String handle = token();
        devices.put(handle, new DeviceLogin(challenge, kind, label));
        return Map.of(
                "deviceId",
                handle,
                "userCode",
                challenge.userCode(),
                "verificationUri",
                challenge.verificationUri(),
                "verificationUriComplete",
                challenge.verificationUriComplete(),
                "expiresIn",
                challenge.expiresIn(),
                "interval",
                challenge.interval());
    }

    Map<String, ?> pollDevice(Context ctx) throws Exception {
        String handle = jsonBody(ctx).path("deviceId").asText("");
        DeviceLogin login = devices.get(handle);
        if (login == null) throw new ApiError(40, "Unknown or expired device login");
        synchronized (login) {
            if (devices.get(handle) != login || login.expires < System.currentTimeMillis()) {
                devices.remove(handle, login);
                throw new ApiError(40, "Unknown or expired device login");
            }
            if (login.nextPoll > System.currentTimeMillis()) {
                ctx.status(429).header("Retry-After", Integer.toString(login.interval));
                return Map.of("status", "slow_down", "interval", login.interval);
            }
            login.nextPoll = System.currentTimeMillis() + login.interval * 1000L;
            OidcProvider.Identity identity;
            try {
                identity = provider.devicePoll(login.code);
            } catch (OidcProvider.OAuthError error) {
                if (Set.of("authorization_pending", "slow_down").contains(error.code)) {
                    if (error.code.equals("slow_down")) login.interval += 5;
                    login.nextPoll = System.currentTimeMillis() + login.interval * 1000L;
                    ctx.status(202).header("Retry-After", Integer.toString(login.interval));
                    return Map.of("status", error.code, "interval", login.interval);
                }
                devices.remove(handle, login);
                throw new ApiError(40, "Authentik device authorization failed or expired");
            }
            devices.remove(handle, login);
            return issue(authorize(identity), login.kind, login.label);
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode jsonBody(Context ctx) {
        try {
            var body = Responses.JSON.readTree(ctx.body());
            if (body == null || !body.isObject())
                throw new ApiError(10, "Expected credential JSON");
            return body;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ApiError(10, "Invalid credential JSON");
        }
    }

    private Map<String, ?> issue(String user, String kind, String label) throws SQLException {
        String value = token(), id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis(),
                expires = now + config.credentialLifetime().toMillis();
        db.write(c -> {
            Accounts.account(c, user);
            if (rows(
                            c,
                            "SELECT username FROM oidc_identity WHERE username=? AND issuer=? AND"
                                + " authorized=1",
                            user,
                            config.issuer())
                    .isEmpty()) throw new ApiError(50, "Authentik login is no longer authorized");
            var count =
                    one(
                            c,
                            "SELECT count(*) AS n FROM oidc_credential WHERE username=? AND"
                                + " expires_at>?",
                            user,
                            now);
            if (((Number) count.get("n")).longValue() >= 25)
                throw new ApiError(50, "Revoke an existing device credential first");
            update(
                    c,
                    "INSERT INTO oidc_credential VALUES(?,?,?,?,?,?,?,?)",
                    id,
                    user,
                    label,
                    kind,
                    Accounts.hash(value),
                    kind.equals("appPassword") ? accounts.encrypt(user, value) : null,
                    now,
                    expires);
            return null;
        });
        return Map.of(
                "id",
                id,
                "username",
                user,
                "kind",
                kind,
                "label",
                label,
                kind.equals("apiKey") ? "apiKey" : "password",
                value,
                "expiresAt",
                Instant.ofEpochMilli(expires).toString());
    }

    Map<String, ?> credentials(String user) throws SQLException {
        return db.read(c -> {
            var credentials =
                    rows(
                            c,
                            "SELECT id,label,kind,created_at,expires_at FROM oidc_credential WHERE"
                                + " username=? ORDER BY created_at,id",
                            user);
            for (var entry : credentials) {
                entry.put(
                        "createdAt",
                        Instant.ofEpochMilli(((Number) entry.remove("created_at")).longValue())
                                .toString());
                entry.put(
                        "expiresAt",
                        Instant.ofEpochMilli(((Number) entry.remove("expires_at")).longValue())
                                .toString());
            }
            return Map.of("credentials", credentials);
        });
    }

    void revoke(String user, String id) throws SQLException {
        db.write(c -> {
            if (update(c, "DELETE FROM oidc_credential WHERE username=? AND id=?", user, id) == 0)
                throw new Missing("Device credential not found");
            return null;
        });
    }

    static String accessToken(Context ctx) {
        String header = ctx.header("Authorization");
        return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
                ? header.substring(7).strip()
                : null;
    }

    private static String kind(String value) {
        String kind = Objects.requireNonNullElse(value, "apiKey");
        if (!Set.of("apiKey", "appPassword").contains(kind))
            throw new ApiError(10, "Unknown credential kind");
        return kind;
    }

    private static String label(String value) {
        String label = Objects.requireNonNullElse(value, "Subsonic client").strip();
        if (label.isBlank() || label.length() > 100)
            throw new ApiError(10, "Credential label must be 1–100 characters");
        return label;
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
