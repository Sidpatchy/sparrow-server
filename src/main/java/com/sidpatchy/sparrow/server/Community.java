package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

final class Community {
    static Map<String, ?> radio(Connection c, String method, String user, Context ctx)
            throws SQLException {
        if (method.equals("getInternetRadioStations"))
            return Map.of(
                    "internetRadioStations",
                    Map.of(
                            "internetRadioStation",
                            rows(
                                    c,
                                    "SELECT id,name,stream_url AS \"streamUrl\",homepage_url AS"
                                        + " \"homePageUrl\" FROM station ORDER BY name,id")));
        Accounts.requireRole(c, user, "admin");
        if (method.equals("deleteInternetRadioStation")) {
            if (update(c, "DELETE FROM station WHERE id=?", required(ctx, "id")) == 0)
                throw new Missing("Station not found");
        } else {
            String stream = url(required(ctx, "streamUrl")), homepage = param(ctx, "homepageUrl");
            if (homepage != null && !homepage.isBlank()) homepage = url(homepage);
            if (method.equals("createInternetRadioStation"))
                update(
                        c,
                        "INSERT INTO station VALUES(?,?,?,?)",
                        UUID.randomUUID().toString(),
                        required(ctx, "name"),
                        stream,
                        homepage);
            else if (update(
                            c,
                            "UPDATE station SET name=?,stream_url=?,homepage_url=? WHERE id=?",
                            required(ctx, "name"),
                            stream,
                            homepage,
                            required(ctx, "id"))
                    == 0) throw new Missing("Station not found");
        }
        return Map.of();
    }

    private static String url(String raw) {
        try {
            URI uri = URI.create(raw);
            if (List.of("http", "https").contains(uri.getScheme()) && uri.getHost() != null)
                return raw;
        } catch (IllegalArgumentException ignored) {
        }
        throw new ApiError(10, "Expected an HTTP(S) URL");
    }

    static Map<String, ?> chat(Connection c, String method, String user, Context ctx)
            throws SQLException {
        long now = System.currentTimeMillis();
        if (method.equals("addChatMessage")) {
            String message = required(ctx, "message");
            if (message.length() > 4000) throw new ApiError(10, "Message exceeds 4000 characters");
            update(
                    c,
                    "INSERT INTO chat_message VALUES(?,?,?,?)",
                    UUID.randomUUID().toString(),
                    user,
                    now,
                    message);
            return Map.of();
        }
        return Map.of(
                "chatMessages",
                Map.of(
                        "chatMessage",
                        rows(
                                c,
                                "SELECT username,time,message FROM chat_message WHERE time>? ORDER"
                                    + " BY time DESC,id",
                                Math.max(now - 86_400_000L, position(ctx, "since", 0L)))));
    }

    private static String base(Connection c, Context ctx) throws SQLException {
        String configured = ProviderSettings.value(c, "publicUrl");
        if (!configured.isBlank()) return url(configured).replaceAll("/+$", "");
        URI uri = URI.create(ctx.url());
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static List<String> ids(Map<String, Object> share) throws SQLException {
        try {
            return Responses.JSON.readValue(
                    (String) share.get("tracks"),
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot read share entries", e);
        }
    }

    private static Map<String, Object> describe(Connection c, Map<String, Object> row, Context ctx)
            throws SQLException {
        var result = new LinkedHashMap<String, Object>();
        result.put("id", row.get("id"));
        result.put("url", base(c, ctx) + "/share/" + row.get("id"));
        result.put("description", row.get("description"));
        result.put("username", row.get("listener"));
        result.put("created", row.get("created"));
        result.put("visitCount", row.get("visits"));
        if (((Number) row.get("expires")).longValue() > 0)
            result.put(
                    "expires",
                    Instant.ofEpochMilli(((Number) row.get("expires")).longValue()).toString());
        if (row.get("visited") instanceof Number n)
            result.put("lastVisited", Instant.ofEpochMilli(n.longValue()).toString());
        result.put("entry", Playback.entries(c, ids(row)));
        return result;
    }

    static Map<String, ?> share(Connection c, String method, String user, Context ctx)
            throws SQLException {
        if (method.equals("getShares")) {
            var shares = new ArrayList<Map<String, Object>>();
            for (var row :
                    rows(c, "SELECT * FROM media_share WHERE listener=? ORDER BY created,id", user))
                shares.add(describe(c, row, ctx));
            return Map.of("shares", Map.of("share", shares));
        }
        if (method.equals("createShare")) {
            Accounts.requireRole(c, user, "share_role");
            Accounts.requireRole(c, user, "stream");
            var tracks = new ArrayList<String>();
            for (String id : params(ctx, "id")) {
                var match = rows(c, "SELECT id FROM track WHERE id=? AND available=1", id);
                if (!match.isEmpty()) tracks.add(id);
                else {
                    var album =
                            Catalog.songs(
                                    c,
                                    "WHERE t.edition_id=? AND t.available=1 ORDER BY"
                                        + " t.disc,t.position,t.path",
                                    id);
                    if (album.isEmpty()) throw new Missing("Share entry not found");
                    for (var song : album) tracks.add((String) song.get("id"));
                }
            }
            if (tracks.isEmpty()) throw new ApiError(10, "Missing share entries");
            String id = UUID.randomUUID().toString();
            update(
                    c,
                    "INSERT INTO media_share VALUES(?,?,?,?,?,?,NULL,0)",
                    id,
                    user,
                    Objects.toString(param(ctx, "description"), ""),
                    PlexImport.json(tracks),
                    Instant.now().toString(),
                    position(ctx, "expires", 0L));
            return Map.of(
                    "shares",
                    Map.of(
                            "share",
                            List.of(
                                    describe(
                                            c,
                                            one(c, "SELECT * FROM media_share WHERE id=?", id),
                                            ctx))));
        }
        String id = required(ctx, "id");
        one(c, "SELECT id FROM media_share WHERE listener=? AND id=?", user, id);
        if (method.equals("deleteShare")) update(c, "DELETE FROM media_share WHERE id=?", id);
        else {
            if (param(ctx, "expires") != null)
                update(
                        c,
                        "UPDATE media_share SET expires=? WHERE id=?",
                        position(ctx, "expires", null),
                        id);
            if (param(ctx, "description") != null)
                update(
                        c,
                        "UPDATE media_share SET description=? WHERE id=?",
                        param(ctx, "description"),
                        id);
        }
        return Map.of();
    }

    static void publicShare(Database db, Context ctx, boolean track, TransferGovernor transfers) throws Exception {
        try {
            String id = ctx.pathParam("share");
            var share =
                    db.read(c ->
                            one(
                                    c,
                                    """
                                    SELECT s.* FROM media_share s JOIN account a ON a.username=s.listener WHERE s.id=?
                                      AND a.active=1 AND a.share_role=1 AND a.stream=1 AND (s.expires=0 OR s.expires>?)
                                    """,
                                    id,
                                    System.currentTimeMillis()));
            var ids = ids(share);
            ctx.header("Cache-Control", "private, no-store");
            if (!track) {
                var text = new StringBuilder("#EXTM3U\n");
                String base = db.read(c -> base(c, ctx));
                for (String item : ids)
                    text.append(base)
                            .append("/share/")
                            .append(id)
                            .append("/")
                            .append(item)
                            .append('\n');
                db.write(c -> {
                    update(
                            c,
                            "UPDATE media_share SET visits=visits+1,visited=? WHERE id=?",
                            System.currentTimeMillis(),
                            id);
                    return null;
                });
                ctx.contentType("audio/x-mpegurl").result(text.toString());
            } else {
                String requested = ctx.pathParam("track");
                if (!ids.contains(requested)) throw new Missing("Track not shared");
                var song =
                        db.read(c ->
                                one(
                                        c,
                                        "SELECT path,suffix,bytes FROM track WHERE id=? AND"
                                            + " available=1",
                                        requested));
                Path path = Path.of((String) song.get("path"));
                if (!Files.isRegularFile(path)
                        || !path.equals(path.toRealPath())
                        || Files.size(path) != ((Number) song.get("bytes")).longValue())
                    throw new Missing("Track unavailable");
                RawStream.send(ctx, path, Catalog.mime((String) song.get("suffix")),
                        input -> transfers.playback(db.background.prioritize(input)));
            }
        } catch (Missing e) {
            ctx.status(404).result("Share or media unavailable");
        }
    }

    static void avatar(Database db, Context ctx) throws Exception {
        db.read(c -> Accounts.account(c, required(ctx, "username")));
        var image =
                new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(new java.awt.Color(0x29384a));
            graphics.fillRect(0, 0, 64, 64);
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillOval(24, 10, 16, 16);
            graphics.fillRoundRect(14, 30, 36, 28, 16, 16);
        } finally {
            graphics.dispose();
        }
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", bytes);
        ctx.contentType("image/png").result(bytes.toByteArray());
    }
}
