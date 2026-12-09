package com.sidpatchy.sparrow.server;

import io.javalin.http.Context;
import java.sql.SQLException;
import java.util.*;

/** Provider changes are validated and retain a local administrator recovery path. */
final class OidcSettings {
    private static final String KEY = "oidc.settings";

    static OidcConfig configured(Database db) throws SQLException {
        var rows = db.read(c -> Database.rows(c, "SELECT value FROM server_setting WHERE name=?", KEY));
        if (rows.isEmpty()) return OidcConfig.configured(System.getenv());
        String value = (String) rows.getFirst().get("value");
        if (value.isEmpty()) return null;
        try {
            Map<String, String> settings = Responses.JSON.readValue(
                    Accounts.decryptStored(db, KEY, value), new com.fasterxml.jackson.core.type.TypeReference<>() {});
            return OidcConfig.configured(settings);
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid persisted OIDC settings", e);
        }
    }

    static Map<String, ?> get(Accounts accounts) {
        OidcService service = accounts.oidc();
        OidcConfig config = service == null ? null : service.config();
        return Map.of("oidcSettings", Map.of(
                "enabled", config != null,
                "issuer", config == null ? "" : config.issuer(),
                "clientId", config == null ? "" : config.clientId(),
                "clientSecretConfigured", config != null,
                "redirectUri", config == null ? "" : config.redirectUri().toString(),
                "allowedGroup", config == null ? "" : config.allowedGroup(),
                "adminGroup", config == null ? "" : config.adminGroup(),
                "credentialLifetimeDays", config == null ? 30 : config.credentialLifetime().toDays()));
    }

    static Map<String, ?> set(Database db, Accounts accounts, String user, Context ctx) throws Exception {
        MetadataEditor.requirePost(ctx);
        synchronized (accounts) {
            requireLocalAdmin(db, user);
            boolean enabled = Server.flag(ctx, "enabled", true);
            OidcConfig next = null;
            String stored = "";
            if (enabled) {
                var values = new LinkedHashMap<String, String>();
                for (var field : Map.of("issuer", "SPARROW_OIDC_ISSUER",
                        "clientId", "SPARROW_OIDC_CLIENT_ID", "redirectUri", "SPARROW_OIDC_REDIRECT_URI").entrySet())
                    values.put(field.getValue(), Server.required(ctx, field.getKey()).strip());
                values.put("SPARROW_OIDC_ALLOWED_GROUP", Objects.requireNonNullElse(Server.param(ctx, "allowedGroup"), ""));
                values.put("SPARROW_OIDC_ADMIN_GROUP", Objects.requireNonNullElse(Server.param(ctx, "adminGroup"), ""));
                values.put("SPARROW_OIDC_CREDENTIAL_TTL_DAYS", Integer.toString(Server.integer(ctx, "credentialLifetimeDays", 30, 1, 365)));
                String secret = Server.param(ctx, "clientSecret");
                OidcService previous = accounts.oidc();
                if (secret == null || secret.isBlank()) {
                    if (previous == null || !previous.issuer().equals(values.get("SPARROW_OIDC_ISSUER"))
                            || !previous.config().clientId().equals(values.get("SPARROW_OIDC_CLIENT_ID")))
                        throw new Server.ApiError(10, "Enter a client secret for the new OIDC provider");
                    secret = previous.config().clientSecret();
                }
                values.put("SPARROW_OIDC_CLIENT_SECRET", secret);
                try {
                    next = OidcConfig.configured(values);
                } catch (IllegalArgumentException e) {
                    throw new Server.ApiError(10, e.getMessage());
                }
                try {
                    new OidcProvider(next).validate();
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    throw new Server.ApiError(10, "Could not validate the OIDC provider's discovery document");
                }
                stored = accounts.encrypt(KEY, PlexImport.json(values));
            }
            String encrypted = stored;
            db.write(c -> {
                requireLocalAdmin(c, user);
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES(?,?)"
                        + " ON CONFLICT(name) DO UPDATE SET value=excluded.value", KEY, encrypted);
                return null;
            });
            accounts.replaceOidc(next);
            return get(accounts);
        }
    }

    private static void requireLocalAdmin(Database db, String user) throws SQLException {
        db.read(c -> {
            requireLocalAdmin(c, user);
            return null;
        });
    }

    private static void requireLocalAdmin(java.sql.Connection c, String user) throws SQLException {
        if (Database.rows(c, """
                SELECT 1 FROM account a WHERE a.username=? AND a.active=1 AND a.admin=1 AND a.secret<>''
                AND NOT EXISTS(SELECT 1 FROM oidc_identity i WHERE i.username=a.username)
                """, user).isEmpty())
            throw new Server.ApiError(50, "Sign in with a local administrator to change authentication settings");
    }
}
