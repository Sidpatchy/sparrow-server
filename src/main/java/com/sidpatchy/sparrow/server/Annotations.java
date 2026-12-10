package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

final class Annotations {
    // Old clients could star an item without setting a rating. Preserve those
    // favourites, but an explicit rating (including zero) always takes precedence.
    static final String LOCAL_RATING = "coalesce(rating, CASE WHEN starred IS NOT NULL THEN 5 END)";
    private static final String UNKNOWN_DATE = Instant.EPOCH.toString();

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
            writeRating(c, user, id, rating);
        } else {
            var ids = new LinkedHashSet<String>();
            for (String field : List.of("id", "albumId", "artistId"))
                ids.addAll(params(ctx, field));
            if (ids.isEmpty()) throw new ApiError(10, "Missing id, albumId or artistId");
            var state = listenerState(c, user);
            for (String requested : ids) {
                String id = canonicalItem(c, requested);
                item(c, id);
                boolean favourite = state.getOrDefault(id, Map.of()).containsKey("starred");
                if (method.equals("star") && !favourite) writeRating(c, user, id, 5);
                else if (method.equals("unstar") && favourite) writeRating(c, user, id, 0);
            }
        }
        return Map.of();
    }

    private static void writeRating(Connection c, String user, String id, int rating) throws SQLException {
        update(c, """
                INSERT INTO annotation(listener,item_id,rating,starred) VALUES(?,?,?,?)
                ON CONFLICT(listener,item_id) DO UPDATE SET rating=excluded.rating,
                    starred=CASE WHEN excluded.rating>=4 AND annotation.rating>=4
                        THEN coalesce(annotation.starred,excluded.starred) ELSE excluded.starred END
                """, user, id, rating, rating >= 4 ? Instant.now().toString() : null);
    }

    private static String canonicalItem(Connection c, String id) throws SQLException {
        var artists = rows(c, "SELECT primary_id FROM artist_identity WHERE id=?", id);
        return artists.isEmpty() ? id : (String) artists.getFirst().get("primary_id");
    }

    private static List<String> favouriteIds(Map<String, Map<String, Object>> state) {
        return state.entrySet().stream().filter(e -> e.getValue().containsKey("starred"))
                .map(Map.Entry::getKey).toList();
    }

    static int favouriteTrackCount(Connection c, String user) throws SQLException {
        var ids = favouriteIds(listenerState(c, user));
        int count = 0;
        for (int start = 0; start < ids.size(); start += 400) {
            var batch = ids.subList(start, Math.min(start + 400, ids.size()));
            var sql = "SELECT count(*) AS n FROM track WHERE available=1 AND id IN ("
                    + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
            count += ((Number) one(c, sql, batch.toArray()).get("n")).intValue();
        }
        return count;
    }

    static Map<String, ?> starred(Connection c, String user, boolean legacy) throws SQLException {
        var state = listenerState(c, user);
        var ids = favouriteIds(state);
        var artists = new ArrayList<Map<String, Object>>();
        var albums = new ArrayList<Map<String, Object>>();
        var songs = new ArrayList<Map<String, Object>>();
        for (int start = 0; start < ids.size(); start += 400) {
            var batch = ids.subList(start, Math.min(start + 400, ids.size()));
            String in = "(" + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
            Object[] args = batch.toArray();
            artists.addAll(Catalog.artistSummaries(c, in, args));
            albums.addAll(Catalog.editions(c, "WHERE \"songCount\">0 AND id IN " + in, args));
            songs.addAll(Catalog.songs(c, "WHERE t.available=1 AND t.id IN " + in, args));
        }
        artists.sort(Comparator.<Map<String, Object>, String>comparing(
                a -> (String) state.get(a.get("id")).get("starred")).reversed()
                .thenComparing(a -> (String) a.get("id")));
        albums.sort(Comparator.comparing((Map<String, Object> a) -> (String) a.get("name"))
                .thenComparing(a -> (String) a.get("id")));
        songs.sort(Comparator.comparing((Map<String, Object> s) -> (String) s.get("title"))
                .thenComparing(s -> (String) s.get("id")));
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
                        SELECT l.track_id AS item_id,s.rating,s.last_rated FROM plex_setting s JOIN plex_link l ON l.source=s.source AND l.guid=s.guid
                        WHERE s.listener=? AND s.rating IS NOT NULL ORDER BY s.source,s.source_id
                        """,
                        user)) {
            int rating = Math.clamp(Math.round(((Number) row.get("rating")).floatValue() / 2), 0, 5);
            row.put("rating", rating);
            if (rating >= 4)
                row.put("starred", row.get("last_rated") instanceof Number date
                        ? Instant.ofEpochMilli(date.longValue()).toString() : UNKNOWN_DATE);
            map.put((String) row.get("item_id"), row);
        }
        for (var row :
                rows(
                        c,
                        """
                        SELECT coalesce(i.primary_id,s.item_id) AS item_id,s.starred,%s AS rating
                        FROM annotation s LEFT JOIN artist_identity i ON i.id=s.item_id WHERE s.listener=?
                        ORDER BY CASE WHEN i.id=i.primary_id THEN 1 ELSE 0 END,s.item_id
                        """.formatted(LOCAL_RATING),
                        user)) {
            if (!(row.get("rating") instanceof Number rating)) continue;
            if (rating.intValue() >= 4) row.putIfAbsent("starred", UNKNOWN_DATE);
            else row.remove("starred");
            // The primary artist's explicit rating overrides merged aliases.
            map.put((String) row.get("item_id"), row);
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
                else result.remove("starred");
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
