package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.stream.Gatherers;

final class Playback {
    static List<Map<String, Object>> entries(Connection c, List<String> ids) throws SQLException {
        var result = new ArrayList<Map<String, Object>>();
        for (String id : ids)
            result.add(
                    Catalog.songs(c, "WHERE t.id=?", id).stream()
                            .findFirst()
                            .orElseThrow(() -> new Missing("Track not found")));
        return result;
    }

    private static List<Map<String, Object>> mediaEntries(Connection c, List<String> ids)
            throws SQLException {
        var entries = new HashMap<String, Map<String, Object>>();
        for (var batch : batches(ids)) {
            for (var song : Catalog.songs(c, "WHERE t.id IN " + placeholders(batch), batch.toArray()))
                entries.put((String) song.get("id"), song);
            var missing = batch.stream().filter(id -> !entries.containsKey(id)).toList();
            if (!missing.isEmpty()) {
                for (var episode : Podcasts.episodes(c, "WHERE p.id IN " + placeholders(missing), missing.toArray()))
                    entries.put((String) episode.get("id"), episode);
                if (!entries.keySet().containsAll(missing)) throw new Missing("Podcast episode not found");
            }
        }
        return ids.stream().map(entries::get).toList();
    }

    private static List<List<String>> batches(List<String> ids) {
        return ids.stream().distinct().gather(Gatherers.windowFixed(400)).toList();
    }

    private static String placeholders(List<String> ids) {
        return "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
    }

    private static void validateQueue(Connection c, List<String> ids) throws SQLException {
        // Saving a cursor needs existence checks, not track metadata, artwork or waveforms.
        for (var batch : batches(ids)) {
            String values = String.join(",", Collections.nCopies(batch.size(), "(?)"));
            var missing = rows(c, """
                    WITH wanted(id) AS (VALUES %s)
                    SELECT id FROM wanted
                    WHERE NOT EXISTS (SELECT 1 FROM track t WHERE t.id=wanted.id)
                      AND NOT EXISTS (SELECT 1 FROM podcast_episode p WHERE p.id=wanted.id)
                    LIMIT 1
                    """.formatted(values), batch.toArray());
            if (!missing.isEmpty()) throw new Missing("Queue entry not found");
        }
    }

    static Map<String, ?> queue(Connection c, String method, String user, Context ctx)
            throws SQLException {
        boolean indexed = method.endsWith("ByIndex");
        if (method.startsWith("save")) {
            var ids = params(ctx, "id");
            Integer index = null;
            if (!ids.isEmpty()) {
                validateQueue(c, ids);
                if (indexed) index = integer(ctx, "currentIndex", null, 0, ids.size() - 1);
                else {
                    String current = param(ctx, "current");
                    index = current == null ? 0 : ids.indexOf(current);
                    if (index < 0) throw new ApiError(10, "Current track must be in the queue");
                }
            }
            update(
                    c,
                    """
                    INSERT INTO play_queue VALUES(?,?,?,?,?,?) ON CONFLICT(listener) DO UPDATE SET
                    tracks=excluded.tracks,current_index=excluded.current_index,position=excluded.position,
                    changed=excluded.changed,client=excluded.client
                    """,
                    user,
                    PlexImport.json(ids),
                    index,
                    ids.isEmpty() ? 0L : position(ctx, "position", 0L),
                    Instant.now().toString(),
                    client(ctx));
            return Map.of();
        }
        var queues = rows(c, "SELECT * FROM play_queue WHERE listener=?", user);
        String key = indexed ? "playQueueByIndex" : "playQueue";
        if (queues.isEmpty())
            return Map.of(
                    key,
                    Map.of(
                            "username",
                            user,
                            "changed",
                            Instant.EPOCH.toString(),
                            "changedBy",
                            "",
                            "position",
                            0,
                            "entry",
                            List.of()));
        var q = queues.getFirst();
        List<String> ids;
        try {
            ids =
                    Responses.JSON.readValue(
                            (String) q.get("tracks"),
                            new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved queue", e);
        }
        var queue =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "username",
                                user,
                                "changed",
                                q.get("changed"),
                                "changedBy",
                                q.get("client"),
                                "position",
                                q.get("position"),
                                "entry",
                                mediaEntries(c, ids)));
        if (!ids.isEmpty()) {
            int index = ((Number) q.get("current_index")).intValue();
            queue.put(indexed ? "currentIndex" : "current", indexed ? index : ids.get(index));
        }
        return Map.of(key, queue);
    }

    static Map<String, ?> bookmarks(Connection c, String method, String user, Context ctx)
            throws SQLException {
        if (method.equals("getBookmarks")) {
            var result = new ArrayList<Map<String, Object>>();
            for (var row :
                    rows(
                            c,
                            "SELECT * FROM bookmark WHERE listener=? ORDER BY changed"
                                + " DESC,track_id",
                            user)) {
                row.put("username", row.remove("listener"));
                row.put(
                        "entry",
                        mediaEntries(c, List.of((String) row.remove("track_id"))).getFirst());
                result.add(row);
            }
            return Map.of("bookmarks", Map.of("bookmark", result));
        }
        String id = required(ctx, "id");
        if (method.equals("deleteBookmark"))
            update(c, "DELETE FROM bookmark WHERE listener=? AND track_id=?", user, id);
        else {
            type(c, id);
            String now = Instant.now().toString();
            update(
                    c,
                    """
                    INSERT INTO bookmark VALUES(?,?,?,?,?,?) ON CONFLICT(listener,track_id) DO UPDATE SET
                    position=excluded.position,comment=excluded.comment,changed=excluded.changed
                    """,
                    user,
                    id,
                    position(ctx, "position", null),
                    Objects.toString(param(ctx, "comment"), ""),
                    now,
                    now);
        }
        return Map.of();
    }

    static String client(Context ctx) {
        return Objects.toString(param(ctx, "c"), "unknown");
    }

    static Map<String, ?> report(Connection c, String user, Context ctx) throws SQLException {
        String type = required(ctx, "mediaType");
        if (!List.of("song", "podcast").contains(type)) throw new ApiError(10, "Invalid mediaType");
        String id = required(ctx, "mediaId"), state = required(ctx, "state");
        if (!List.of("starting", "playing", "paused", "stopped").contains(state))
            throw new ApiError(10, "Invalid playback state");
        double rate = 1;
        try {
            if (param(ctx, "playbackRate") != null)
                rate = Double.parseDouble(param(ctx, "playbackRate"));
        } catch (NumberFormatException e) {
            throw new ApiError(10, "Invalid playbackRate");
        }
        if (!Double.isFinite(rate) || rate < 0 || rate > 16)
            throw new ApiError(10, "Invalid playbackRate");
        return timeline(
                c,
                user,
                client(ctx),
                id,
                type,
                state,
                position(ctx, "positionMs", null),
                rate,
                flag(ctx, "ignoreScrobble", false));
    }

    static Map<String, ?> timeline(
            Connection c,
            String user,
            String client,
            String id,
            String state,
            long position,
            double rate,
            boolean ignore)
            throws SQLException {
        return timeline(c, user, client, id, type(c, id), state, position, rate, ignore);
    }

    private static String type(Connection c, String id) throws SQLException {
        if (!rows(c, "SELECT id FROM track WHERE id=?", id).isEmpty()) return "song";
        one(c, "SELECT id FROM podcast_episode WHERE id=?", id);
        return "podcast";
    }

    private static Map<String, ?> timeline(
            Connection c,
            String user,
            String client,
            String id,
            String type,
            String state,
            long position,
            double rate,
            boolean ignore)
            throws SQLException {
        var media =
                type.equals("podcast")
                        ? one(c, "SELECT seconds FROM podcast_episode WHERE id=?", id)
                        : one(c, "SELECT seconds FROM track WHERE id=?", id);
        long duration =
                media.get("seconds") instanceof Number seconds ? seconds.longValue() * 1000 : 0;
        long now = System.currentTimeMillis(), start = now, listened = 0;
        int counted = 0;
        var previous =
                rows(c, "SELECT * FROM now_playing WHERE listener=? AND client=?", user, client);
        if (!previous.isEmpty()) {
            var row = previous.getFirst();
            long elapsed = Math.max(0, now - number(row, "updated"));
            if (row.get("track_id").equals(id)
                    && row.get("media_type").equals(type)
                    && !state.equals("starting")
                    && elapsed <= duration + 1_800_000L
                    && !row.get("state").equals("stopped")) {
                start = number(row, "session_start");
                listened = number(row, "listened");
                counted = (int) number(row, "counted");
                if (row.get("state").equals("playing"))
                    listened +=
                            Math.min(
                                    elapsed,
                                    (long)
                                            (Math.max(
                                                            0,
                                                            Math.min(duration, position)
                                                                    - number(row, "position"))
                                                    / Math.max(
                                                            .001,
                                                            ((Number) row.get("rate"))
                                                                    .doubleValue())));
            } else if (state.equals("stopped")) {
                // A repeated or stale stop must not create another play.
                return Map.of();
            }
        }
        if (state.equals("stopped")
                && !ignore
                && counted == 0
                && duration > 0
                && listened >= Math.min(duration / 2, 240_000)) {
            scrobble(c, user, id, type, start);
            counted = 1;
        }
        update(
                c,
                """
                INSERT INTO now_playing VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(listener,client) DO UPDATE SET
                track_id=excluded.track_id,media_type=excluded.media_type,state=excluded.state,position=excluded.position,rate=excluded.rate,updated=excluded.updated,
                session_start=excluded.session_start,listened=excluded.listened,counted=excluded.counted
                """,
                user,
                client,
                id,
                type,
                state,
                position,
                rate,
                now,
                start,
                listened,
                counted);
        return Map.of();
    }

    // A legacy submission for a matching active session is the completed play for that session.
    static void legacyPlay(Connection c, String user, String client, String id, long timestamp)
            throws SQLException {
        String type = type(c, id);
        var active =
                rows(
                        c,
                        "SELECT * FROM now_playing WHERE listener=? AND client=? AND track_id=?",
                        user,
                        client,
                        id);
        if (!active.isEmpty()) {
            var row = active.getFirst();
            long start = number(row, "session_start"), updated = number(row, "updated");
            if (timestamp >= start - 5000
                    && timestamp <= updated + 300_000L
                    && (!row.get("state").equals("stopped") || timestamp == start)) {
                // Idempotence is based on an actual timestamp, not a window which could erase a
                // second listen.
                scrobble(c, user, id, type, timestamp);
                update(
                        c,
                        "UPDATE now_playing SET counted=1 WHERE listener=? AND client=?",
                        user,
                        client);
                return;
            }
        }
        scrobble(c, user, id, type, timestamp);
    }

    private static void scrobble(Connection c, String user, String id, String type, long timestamp)
            throws SQLException {
        if (type.equals("podcast")) Podcasts.scrobble(c, user, id, timestamp);
        else Catalog.scrobble(c, user, id, timestamp);
    }

    static Map<String, ?> nowPlaying(Connection c) throws SQLException {
        long now = System.currentTimeMillis();
        var result = new ArrayList<Map<String, Object>>();
        for (var row :
                rows(c, "SELECT * FROM now_playing WHERE state<>'stopped' ORDER BY updated DESC")) {
            var song =
                    row.get("media_type").equals("podcast")
                            ? Podcasts.episode(c, (String) row.get("track_id"))
                            : entries(c, List.of((String) row.get("track_id"))).getFirst();
            long elapsed = Math.max(0, now - number(row, "updated")),
                    duration =
                            song.get("duration") instanceof Number seconds
                                    ? seconds.longValue() * 1000
                                    : 0;
            double rate = ((Number) row.get("rate")).doubleValue();
            long position = number(row, "position");
            if (elapsed > Math.max(0, duration - position) + 1_800_000L) continue;
            if (row.get("state").equals("playing")) position += Math.round(elapsed * rate);
            song.putAll(
                    Map.of(
                            "username",
                            row.get("listener"),
                            "minutesAgo",
                            elapsed / 60000,
                            "playerId",
                            Math.floorMod(row.get("client").hashCode(), Integer.MAX_VALUE),
                            "playerName",
                            row.get("client"),
                            "state",
                            row.get("state"),
                            "positionMs",
                            Math.min(position, duration),
                            "playbackRate",
                            rate));
            result.add(song);
        }
        return Map.of("nowPlaying", Map.of("entry", result));
    }

    private static long number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }
}
