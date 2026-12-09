package com.sidpatchy.sparrow.server;

import io.javalin.http.Context;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Administrator-controlled provider and sharing settings. Secrets are write-only over the API. */
final class ProviderSettings {
    private static final Map<String, String> ENVIRONMENT = Map.of(
            "musicBrainzUrl", "SPARROW_MUSICBRAINZ_URL",
            "acoustIdUrl", "SPARROW_ACOUSTID_URL",
            "userAgent", "SPARROW_USER_AGENT",
            "publicUrl", "SPARROW_PUBLIC_URL",
            "acoustIdKey", "SPARROW_ACOUSTID_KEY",
            "fanartKey", "SPARROW_FANART_KEY",
            "jukeboxEnabled", "SPARROW_JUKEBOX");
    private static final Map<String, String> DEFAULTS = Map.of(
            "musicBrainzUrl", "https://musicbrainz.org/ws/2",
            "acoustIdUrl", "https://api.acoustid.org/v2/lookup",
            "userAgent", "SparrowServer/0.2 (https://github.com/Sidpatchy/sparrow-server)",
            "jukeboxEnabled", "false");
    private static final Set<String> SECRETS = Set.of("acoustIdKey", "fanartKey");

    static String value(Connection c, String name) throws SQLException {
        var rows = Database.rows(c, "SELECT value FROM server_setting WHERE name=?", "provider." + name);
        return rows.isEmpty() ? System.getenv().getOrDefault(ENVIRONMENT.get(name), DEFAULTS.getOrDefault(name, ""))
                : (String) rows.getFirst().get("value");
    }

    static String value(Database db, String name) throws SQLException {
        return db.read(c -> value(c, name));
    }

    static String secret(Database db, String name) throws SQLException {
        String aad = "provider." + name;
        var stored = db.read(c -> Database.rows(c, "SELECT value FROM server_setting WHERE name=?", aad));
        if (stored.isEmpty()) return System.getenv().getOrDefault(ENVIRONMENT.get(name), "");
        String encoded = (String) stored.getFirst().get("value");
        if (encoded.isEmpty()) return "";
        return Accounts.decryptStored(db, aad, encoded);
    }

    static Map<String, ?> get(Database db) throws SQLException {
        return db.read(c -> {
            var result = new LinkedHashMap<String, Object>();
            for (String name : ENVIRONMENT.keySet()) {
                String value = value(c, name);
                if (SECRETS.contains(name)) result.put(name + "Configured", !value.isBlank());
                else if (name.equals("jukeboxEnabled")) result.put(name, Boolean.parseBoolean(value));
                else result.put(name, value);
            }
            return Map.of("providerSettings", result);
        });
    }

    static Map<String, ?> set(Database db, Accounts accounts, Context ctx) throws SQLException {
        MetadataEditor.requirePost(ctx);
        var changes = new LinkedHashMap<String, String>();
        for (String name : ENVIRONMENT.keySet()) {
            String value = Server.param(ctx, name);
            if (value == null) continue;
            value = value.strip();
            if (value.length() > 4096 || value.codePoints().anyMatch(Character::isISOControl))
                throw new Server.ApiError(10, "Invalid " + name);
            if (name.endsWith("Url")) {
                if (!(name.equals("publicUrl") && value.isEmpty())) {
                    try {
                        URI uri = URI.create(value);
                        if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                                || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null)
                            throw new IllegalArgumentException();
                    } catch (IllegalArgumentException e) {
                        throw new Server.ApiError(10, "Enter a complete HTTP(S) URL for " + name);
                    }
                }
                value = value.replaceAll("/+$", "");
            } else if (name.equals("userAgent") && value.isBlank())
                throw new Server.ApiError(10, "User agent cannot be empty");
            else if (name.equals("jukeboxEnabled") && !Set.of("true", "false").contains(value))
                throw new Server.ApiError(10, "Expected true or false for jukebox");
            if (SECRETS.contains(name) && !value.isEmpty()) value = accounts.encrypt("provider." + name, value);
            changes.put("provider." + name, value);
        }
        db.write(c -> {
            for (var entry : changes.entrySet())
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES(?,?)"
                        + " ON CONFLICT(name) DO UPDATE SET value=excluded.value", entry.getKey(), entry.getValue());
            return null;
        });
        return get(db);
    }
}
