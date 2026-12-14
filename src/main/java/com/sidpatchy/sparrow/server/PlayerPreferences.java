package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class PlayerPreferences {
    private PlayerPreferences() {}

    static String identity(Database db) throws SQLException {
        String existing = db.read(c -> setting(c, "player.instance"));
        if (!existing.isBlank()) return existing;
        return db.write(c -> {
            update(
                    c,
                    "INSERT INTO server_setting(name,value) VALUES('player.instance',?) ON"
                            + " CONFLICT(name) DO NOTHING",
                    UUID.randomUUID().toString());
            return (String)
                    one(c, "SELECT value FROM server_setting WHERE name='player.instance'")
                            .get("value");
        });
    }

    static Map<String, Object> source(Database db) throws SQLException {
        var id = identity(db);
        return db.read(c ->
                Map.of(
                        "source",
                        Map.of(
                                "id", id,
                                "local", setting(c, "player.local"),
                                "remote", setting(c, "player.remote"))));
    }

    private static String setting(Connection c, String name) throws SQLException {
        var rows = rows(c, "SELECT value FROM server_setting WHERE name=?", name);
        return rows.isEmpty() ? "" : (String) rows.getFirst().get("value");
    }

    static Map<String, Object> setSource(Database db, Context ctx) throws SQLException {
        requirePost(ctx);
        String local = endpoint(param(ctx, "local"));
        String remote = endpoint(param(ctx, "remote"));
        db.write(c -> {
            for (var entry : Map.of("player.local", local, "player.remote", remote).entrySet())
                update(
                        c,
                        "INSERT INTO server_setting(name,value) VALUES(?,?) ON CONFLICT(name) DO"
                                + " UPDATE SET value=excluded.value",
                        entry.getKey(),
                        entry.getValue());
            return null;
        });
        return source(db);
    }

    private static String endpoint(String value) {
        if (value == null || value.isBlank()) return "";
        try {
            var uri = URI.create(value.trim());
            if (!Set.of("http", "https").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) throw new IllegalArgumentException();
            return uri.toString().replaceAll("/+$", "");
        } catch (IllegalArgumentException e) {
            throw new ApiError(10, "Endpoint must be an HTTP or HTTPS server URL");
        }
    }

    static Map<String, Object> preferences(Database db, String username, boolean defaults, boolean self)
            throws SQLException {
        return db.read(c -> Map.of("preferences", effective(c, username, defaults, self)));
    }

    private static Map<String, String> effective(Connection c, String username, boolean defaults, boolean self)
            throws SQLException {
        var result = new LinkedHashMap<String, String>();
        for (var row :
                rows(c, "SELECT name,value FROM server_setting WHERE name LIKE 'player.pref.%'"))
            result.put(
                    ((String) row.get("name")).substring("player.pref.".length()),
                    (String) row.get("value"));
        if (!defaults) {
            Accounts.account(c, username);
            for (var row :
                    rows(c, "SELECT name,value FROM player_preference WHERE username=?", username))
                result.put((String) row.get("name"), (String) row.get("value"));
        }
        if (!self) result.remove("personalMixes");
        return result;
    }

    static Map<String, Object> setPreferences(
            Database db, Context ctx, String username, boolean defaults, boolean self) throws SQLException {
        requirePost(ctx);
        var values = new LinkedHashMap<String, String>();
        for (String entry : params(ctx, "preference")) {
            int split = entry.indexOf('=');
            if (split <= 0) throw new ApiError(10, "Invalid player preference");
            String name = entry.substring(0, split);
            String value = entry.substring(split + 1);
            if ("personalMixes".equals(name) && (defaults || !self)) throw new ApiError(10, "Mixes belong to a listener");
            validate(name, value);
            values.put(name, value);
        }
        return db.write(c -> {
            if (!defaults) Accounts.account(c, username);
            for (var entry : values.entrySet()) {
                if (defaults)
                    update(
                            c,
                            "INSERT INTO server_setting(name,value) VALUES(?,?) ON CONFLICT(name)"
                                    + " DO UPDATE SET value=excluded.value",
                            "player.pref." + entry.getKey(),
                            entry.getValue());
                else
                    update(
                            c,
                            "INSERT INTO player_preference(username,name,value) VALUES(?,?,?) ON"
                                    + " CONFLICT(username,name) DO UPDATE SET value=excluded.value",
                            username,
                            entry.getKey(),
                            entry.getValue());
            }
            return Map.of("preferences", effective(c, username, defaults, self));
        });
    }

    private static void validate(String name, String value) {
        boolean valid =
                switch (name) {
                    case "personalMixes" -> validMixes(value);
                    case "tabLabels", "coverMotion", "largeArtistCovers", "groupArtistReleases", "romanizedArtists" ->
                            Set.of("true", "false").contains(value);
                    case "backgroundSaturation" ->
                            value.matches("[0-9]{1,3}") && Integer.parseInt(value) <= 100;
                    case "localPlaybackQuality", "remotePlaybackQuality" ->
                            value.equals("original")
                                    || value.matches("(opus|mp3):(64|96|128|160|192|256|320)");
                    default -> false;
                };
        if (!valid) throw new ApiError(10, "Unsupported player preference: " + name);
    }

    private static boolean validMixes(String value) {
        if (value.length() > 64_000) return false;
        try {
            var root = Responses.JSON.readTree(value);
            if (root == null || !root.isObject()) return false;
            for (var field : Map.of("saved", 24, "pinned", 6, "playlists", 24).entrySet()) {
                var list = root.get(field.getKey());
                if (list != null && (!list.isArray() || list.size() > field.getValue())) return false;
            }
            for (var mix : root.path("saved")) {
                if (!mix.isObject() || mix.path("referenceTrackIds").size() > 12 ||
                        mix.path("excludedTrackIds").size() > 128) return false;
            }
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static void requirePost(Context ctx) {
        if (!ctx.method().name().equals("POST"))
            throw new ApiError(10, "Use POST to update player settings");
    }
}
