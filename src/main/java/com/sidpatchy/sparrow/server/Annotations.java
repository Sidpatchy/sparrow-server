package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

final class Annotations {
    static void item(Connection c, String id) throws SQLException {
        if (rows(
                        c,
                        "SELECT id FROM track WHERE id=? UNION ALL SELECT id FROM edition WHERE"
                                + " id=? UNION ALL SELECT id FROM artist WHERE id=?",
                        id,
                        id,
                        id)
                .isEmpty()) throw new Missing("Media item not found");
    }

    static Map<String, ?> change(Connection c, String method, String user, Context ctx)
            throws SQLException {
        if (method.equals("setRating")) {
            String id = canonicalItem(c, required(ctx, "id"));
            item(c, id);
            int rating = integer(ctx, "rating", null, 0, 5);
            update(
                    c,
                    "INSERT INTO annotation(listener,item_id,rating) VALUES(?,?,?) ON"
                            + " CONFLICT(listener,item_id) DO UPDATE SET rating=excluded.rating",
                    user,
                    id,
                    rating);
        } else {
            var ids = new LinkedHashSet<String>();
            for (String field : List.of("id", "albumId", "artistId"))
                ids.addAll(params(ctx, field));
            if (ids.isEmpty()) throw new ApiError(10, "Missing id, albumId or artistId");
            for (String requested : ids) {
                String id = canonicalItem(c, requested);
                item(c, id);
                if (method.equals("star"))
                    update(
                            c,
                            """
                            INSERT INTO annotation(listener,item_id,starred) VALUES(?,?,?)
                            ON CONFLICT(listener,item_id) DO UPDATE SET starred=coalesce(annotation.starred,excluded.starred)
                            """,
                            user,
                            id,
                            Instant.now().toString());
                else
                    update(
                            c,
                            "UPDATE annotation SET starred=NULL WHERE listener=? AND (item_id=? OR"
                                + " item_id IN(SELECT id FROM artist_identity WHERE primary_id=?))",
                            user,
                            id,
                            id);
            }
        }
        return Map.of();
    }

    private static String canonicalItem(Connection c, String id) throws SQLException {
        var artists = rows(c, "SELECT primary_id FROM artist_identity WHERE id=?", id);
        return artists.isEmpty() ? id : (String) artists.getFirst().get("primary_id");
    }

    static Map<String, ?> starred(Connection c, String user, boolean legacy) throws SQLException {
        var artists =
                rows(
                        c,
                        """
                        SELECT a.id,a.name,max(s.starred) AS starred FROM catalog_artist a
                        JOIN artist_identity i ON i.primary_id=a.id JOIN annotation s ON s.item_id=i.id
                        WHERE s.listener=? AND s.starred IS NOT NULL GROUP BY a.id,a.name ORDER BY starred DESC
                        """,
                        user);
        var albums =
                Catalog.editions(
                        c,
                        "WHERE id IN(SELECT item_id FROM annotation WHERE listener=? AND starred IS"
                                + " NOT NULL) AND \"songCount\">0 ORDER BY name,id",
                        user);
        var songs =
                Catalog.songs(
                        c,
                        "WHERE t.available=1 AND t.id IN(SELECT item_id FROM annotation WHERE"
                                + " listener=? AND starred IS NOT NULL) ORDER BY t.title,t.id",
                        user);
        return Map.of(
                legacy ? "starred" : "starred2",
                Map.of(
                        "artist",
                        artists,
                        "album",
                        legacy ? Browsing.directories(albums) : albums,
                        "song",
                        songs));
    }

    static Map<String, ?> decorate(Connection c, String user, Map<String, ?> response)
            throws SQLException {
        return copy(response, listenerState(c, user));
    }

    static Map<String, Map<String, Object>> listenerState(Connection c, String user)
            throws SQLException {
        var map = new HashMap<String, Map<String, Object>>();
        for (var row :
                rows(
                        c,
                        """
                        SELECT l.track_id AS item_id,s.rating FROM plex_setting s JOIN plex_link l ON l.source=s.source AND l.guid=s.guid
                        WHERE s.listener=? AND s.rating IS NOT NULL ORDER BY s.source,s.source_id
                        """,
                        user)) {
            row.put("rating", Math.round(((Number) row.get("rating")).floatValue() / 2));
            map.put((String) row.get("item_id"), row);
        }
        for (var row :
                rows(
                        c,
                        """
                        SELECT coalesce(i.primary_id,s.item_id) AS item_id,s.starred,s.rating
                        FROM annotation s LEFT JOIN artist_identity i ON i.id=s.item_id WHERE s.listener=?
                        ORDER BY CASE WHEN i.id=i.primary_id THEN 1 ELSE 0 END,s.item_id
                        """,
                        user)) {
            var state = map.computeIfAbsent((String) row.get("item_id"), unused -> new HashMap<>());
            // Prefer the primary artist's rating; a star on any merged member remains visible.
            if (row.get("starred") instanceof String starred
                    && (!(state.get("starred") instanceof String previous)
                            || starred.compareTo(previous) > 0)) state.put("starred", starred);
            if (row.containsKey("rating")) state.put("rating", row.get("rating"));
        }
        return map;
    }

    private static Map<String, Object> copy(
            Map<?, ?> source, Map<String, Map<String, Object>> annotations) {
        var result = new LinkedHashMap<String, Object>();
        for (var entry : source.entrySet())
            result.put(entry.getKey().toString(), value(entry.getValue(), annotations));
        if (source.containsKey("name") || source.containsKey("title")) {
            var state = annotations.get(source.get("id"));
            if (state != null) {
                if (state.containsKey("starred")) result.put("starred", state.get("starred"));
                if (state.get("rating") instanceof Number rating) {
                    if (rating.intValue() > 0) result.put("userRating", rating.intValue());
                    else result.remove("userRating");
                }
            }
        }
        return result;
    }

    private static Object value(Object value, Map<String, Map<String, Object>> annotations) {
        if (value instanceof Map<?, ?> m) return copy(m, annotations);
        if (value instanceof List<?> list)
            return list.stream().map(v -> value(v, annotations)).toList();
        return value;
    }
}
