package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.sidpatchy.sparrow.sonic.TrackTaste;
import io.javalin.http.Context;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.ApiError;

final class TasteProfile {
    private static final long DAY = 86_400_000L;
    private static final Set<String> ACTIONS = Set.of("complete", "skip", "stop");
    private static final Set<String> SOURCES = Set.of("manual", "queue", "radio", "shuffle", "replay");

    private record Event(String id, String track, long heard, long duration, long at, String action,
                         String source, String session, String station) {}

    private static String text(JsonNode item, String key) {
        String value = item.path(key).textValue();
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > 128
                || value.codePoints().anyMatch(Character::isISOControl))
            throw new ApiError(10, "Invalid listening event field: " + key);
        return value;
    }

    private static long number(JsonNode item, String key) {
        var value = item.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
            throw new ApiError(10, "Expected a nonnegative integer for " + key);
        return value.longValue();
    }

    private static List<Event> parse(String json) {
        if (json == null) throw new ApiError(10, "Missing events form parameter");
        JsonNode array;
        try {
            array = Responses.JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
        } catch (IOException e) {
            throw new ApiError(10, "Invalid events JSON");
        }
        if (array == null || !array.isArray() || array.isEmpty() || array.size() > 128)
            throw new ApiError(10, "Expected an array of 1 to 128 listening events");
        var result = new ArrayList<Event>(array.size());
        for (var item : array) {
            String action = text(item, "action"), source = text(item, "source");
            long at = number(item, "occurredAt");
            if (!ACTIONS.contains(action) || !SOURCES.contains(source))
                throw new ApiError(10, "Invalid listening action or source");
            result.add(new Event(text(item, "eventId"), text(item, "trackId"),
                    Math.min(DAY, number(item, "listenedMs")), Math.min(DAY, number(item, "durationMs")),
                    at, action, source, text(item, "sessionId"),
                    item.hasNonNull("stationId") ? text(item, "stationId") : null));
        }
        return result;
    }

    static Map<String, ?> report(Database db, String user, Context ctx) throws SQLException {
        MetadataEditor.requirePost(ctx);
        var events = parse(ctx.formParam("events"));
        return db.write(c -> {
            Accounts.requireRole(c, user, "stream");
            long cutoff = cutoff(c, user);
            long now = System.currentTimeMillis();
            // A missing track or foreign/missing station contributes no row. The response
            // never distinguishes a station belonging to someone else from an unknown ID.
            try (var insert = c.prepareStatement("""
                    INSERT INTO taste_event(listener,event_id,track_id,listened_ms,duration_ms,occurred_at,
                        action,source,session_id,station_id,client_at)
                    SELECT ?,?,id,?,?,?,?,?,?,?,? FROM track WHERE id=? AND
                        (?=1 OR EXISTS (SELECT 1 FROM sonic_station WHERE id=? AND listener=?))
                        AND NOT EXISTS (SELECT 1 FROM taste_reset_retry WHERE listener=? AND event_id=?)
                    ON CONFLICT(listener,event_id) DO NOTHING
                    """)) {
                for (var e : events) {
                    long occurred = Math.min(e.at(), now);
                    if (e.heard() == 0 || occurred <= cutoff || e.at() > now + 300_000) continue;
                    insert.setString(1, user);
                    insert.setString(2, e.id());
                    insert.setLong(3, e.heard());
                    insert.setLong(4, e.duration());
                    insert.setLong(5, occurred);
                    insert.setString(6, e.action());
                    insert.setString(7, e.source());
                    insert.setString(8, e.session());
                    insert.setString(9, e.station());
                    insert.setObject(10, e.at() > now ? e.at() : null);
                    insert.setString(11, e.track());
                    insert.setInt(12, e.station() == null ? 1 : 0);
                    insert.setString(13, e.station());
                    insert.setString(14, user);
                    insert.setString(15, user);
                    insert.setString(16, e.id());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            return Map.of();
        });
    }

    private static long cutoff(Connection c, String user) throws SQLException {
        return ((Number) one(c, "SELECT coalesce(max(reset_at),-1) AS cutoff FROM taste_reset WHERE listener=?",
                user).get("cutoff")).longValue();
    }

    static Map<String, ?> reset(Connection c, String user) throws SQLException {
        // Include the latest accepted timestamp in case the host clock moved back.
        long latest = ((Number) one(c, "SELECT coalesce(max(occurred_at),0) AS at FROM taste_event WHERE listener=?",
                user).get("at")).longValue();
        long resetAt = Math.max(latest, Math.max(cutoff(c, user), System.currentTimeMillis()));
        update(c, """
                INSERT INTO taste_reset(listener,reset_at) VALUES(?,?) ON CONFLICT(listener) DO UPDATE
                SET reset_at=excluded.reset_at
                """, user, resetAt);
        update(c, "DELETE FROM taste_reset_retry WHERE listener=? AND client_at<=?", user, resetAt);
        update(c, """
                INSERT INTO taste_reset_retry(listener,event_id,client_at)
                SELECT listener,event_id,client_at FROM taste_event WHERE listener=? AND client_at>?
                """, user, resetAt);
        update(c, "DELETE FROM taste_event WHERE listener=?", user);
        return summary(c, user);
    }

    static Map<String, ?> summary(Connection c, String user) throws SQLException {
        return summary(c, user, false);
    }

    static Map<String, ?> summary(Connection c, String user, boolean includeVisualization) throws SQLException {
        var profile = one(c, """
                SELECT count(*) AS events,count(DISTINCT track_id) AS tracks,count(DISTINCT session_id) AS sessions,
                    coalesce(sum(listened_ms),0) AS "listenedMs",
                    coalesce(sum(CASE WHEN source='radio' OR station_id IS NOT NULL THEN listened_ms ELSE 0 END),0) AS "radioMs"
                FROM taste_event WHERE listener=?
                """, user);
        if (includeVisualization)
            profile.put("visualization", visualization(c, evidence(c, user, System.currentTimeMillis())));
        return Map.of("tasteProfile", profile);
    }

    private static double strength(TrackTaste track) {
        return track.getEvidence() * track.getConfidence();
    }

    private static Map<String, ?> visualization(Connection c, List<TrackTaste> evidence) throws SQLException {
        var ranked = evidence.stream().filter(t -> strength(t) > 0)
                .sorted(Comparator.comparingDouble(TasteProfile::strength).reversed().thenComparing(TrackTaste::getTrackId))
                .toList();
        var tracks = new ArrayList<Map<String, Object>>();
        var genres = new TreeMap<String, Double>(String.CASE_INSENSITIVE_ORDER);
        // Fetch display metadata only for recordings with evidence. No audio or ranking pass needed.
        for (int i = 0; i < ranked.size(); i += 256) {
            var batch = ranked.subList(i, Math.min(i + 256, ranked.size()));
            var ids = batch.stream().map(TrackTaste::getTrackId).toArray();
            String marks = String.join(",", Collections.nCopies(ids.length, "?"));
            var metadata = new HashMap<String, Map<String, Object>>();
            for (var row : rows(c, "SELECT id,title,artist,genre FROM catalog_track WHERE available=1 AND id IN (" + marks + ")", ids))
                metadata.put((String) row.get("id"), row);
            for (var taste : batch) {
                var row = metadata.get(taste.getTrackId());
                if (row == null) continue;
                double score = strength(taste);
                if (tracks.size() < 6)
                    tracks.add(Map.of("id", taste.getTrackId(), "title", row.get("title"), "artist", row.get("artist"), "strength", score));
                String genre = Objects.toString(row.get("genre"), "").strip();
                if (!genre.isEmpty()) genres.merge(genre, score, Double::sum);
            }
        }
        double taggedTotal = genres.values().stream().mapToDouble(Double::doubleValue).sum();
        var topGenres = genres.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER)))
                .limit(6).map(e -> Map.of("name", e.getKey(), "share", Math.min(1, e.getValue() / taggedTotal))).toList();
        return Map.of("tracks", tracks, "genres", topGenres);
    }

    private static final class Votes {
        double signed, weight;

        void add(double vote) {
            signed += vote;
            weight += Math.abs(vote);
        }

        TrackTaste taste(String id) {
            return new TrackTaste(id, signed / weight, -Math.expm1(-weight / 3));
        }
    }

    private record Session(String anchor, String session) {}

    private static final class RadioListening {
        final Map<String, Double> byTrack = new HashMap<>();
        double total, run, longestRun;
        long lastEnd;

        void observe(String track, String action, long end, double heard, double fraction, double recent) {
            if (end - heard > lastEnd + 300_000) run = 0;
            lastEnd = end;
            if (heard >= 30_000 && (fraction >= 0.5 || !action.equals("skip"))) {
                double ms = heard * recent;
                byTrack.merge(track, ms, Double::sum);
                total += ms;
                run += ms;
                longestRun = Math.max(longestRun, run);
            }
            if (!action.equals("complete")) run = 0;
        }
    }

    private static double recency(long now, long at) {
        return Math.pow(0.5, (now - at) / (45.0 * DAY));
    }

    // The explicit action alone isn't evidence: e.g. completing after a seek or stopping
    // during buffering should not teach a preference. Intentional selections count more.
    private static double vote(String action, String source, double heard, double fraction) {
        if (action.equals("skip") && fraction < 0.4)
            return -0.25 * (1 - fraction / 0.4) * Math.min(1, heard / 2_000);
        double choice = switch (source) {
            case "replay" -> 2.0;
            case "manual" -> 1.5;
            case "queue" -> 1.0;
            default -> 0.55;
        };
        return Math.max(0, (fraction - 0.4) / 0.6) * Math.min(1, heard / 15_000) * choice;
    }

    static List<TrackTaste> evidence(Connection c, String user, long now) throws SQLException {
        long since = Math.max(cutoff(c, user) + 1, now - 180 * DAY);
        var tracks = new HashMap<String, Votes>();
        var radio = new HashMap<Session, RadioListening>();
        for (var row : rows(c, """
                SELECT e.track_id,e.action,e.source,e.session_id,e.station_id,e.occurred_at,e.listened_ms,
                    e.duration_ms,t.seconds,s.anchor_id FROM taste_event e JOIN track t ON t.id=e.track_id
                LEFT JOIN sonic_station s ON s.id=e.station_id AND s.listener=e.listener
                WHERE e.listener=? AND e.occurred_at BETWEEN ? AND ?
                ORDER BY e.occurred_at DESC,e.event_id LIMIT 16384
                """, user, since, now).reversed()) {
            String track = (String) row.get("track_id");
            String source = (String) row.get("source");
            double heard = ((Number) row.get("listened_ms")).doubleValue();
            double duration = ((Number) row.get("duration_ms")).doubleValue();
            if (duration == 0) duration = ((Number) row.get("seconds")).doubleValue() * 1000;
            double fraction = Math.min(1, heard / (duration > 0 ? duration : 180_000));
            long at = ((Number) row.get("occurred_at")).longValue();
            double recent = recency(now, at);
            String action = (String) row.get("action");
            double vote = vote(action, source, heard, fraction);
            tracks.computeIfAbsent(track, k -> new Votes()).add(vote * recent);
            if (source.equals("radio") || row.containsKey("station_id")) {
                var key = new Session((String) row.get("anchor_id"), (String) row.get("session_id"));
                double time = Math.min(heard, duration > 0 ? duration : heard);
                radio.computeIfAbsent(key, k -> new RadioListening())
                        .observe(track, action, at, time, fraction, recent);
            }
        }
        addRadioListening(tracks, radio);

        // Older clients only scrobble. Use dated, mapped plays, not Plex lifetime
        // counters. Exclude scrobbles near telemetry for the same listener and track
        // (clients may scrobble at start, partway through, or at completion).
        for (var row : rows(c, """
                WITH plays AS (
                    SELECT track_id,played_at FROM listen WHERE listener=? AND played_at BETWEEN ? AND ?
                    UNION
                    SELECT l.track_id,p.played_at FROM plex_event p JOIN plex_link l
                      ON l.source=p.source AND l.guid=p.guid WHERE p.listener=? AND p.played_at BETWEEN ? AND ?
                )
                SELECT track_id,played_at/86400000 AS day,max(played_at) AS last_play FROM plays p
                WHERE NOT EXISTS (SELECT 1 FROM taste_event e WHERE e.listener=? AND e.track_id=p.track_id
                    AND e.occurred_at BETWEEN p.played_at-86400000 AND p.played_at+86400000)
                GROUP BY track_id,played_at/86400000
                """, user, since, now, user, since, now, user)) {
            String track = (String) row.get("track_id");
            double recent = recency(now, ((Number) row.get("last_play")).longValue());
            tracks.computeIfAbsent(track, k -> new Votes()).add(0.45 * recent);
        }
        return tracks.entrySet().stream().filter(e -> e.getValue().weight > 0)
                .map(e -> e.getValue().taste(e.getKey())).toList();
    }

    private static void addRadioListening(Map<String, Votes> tracks, Map<Session, RadioListening> sessions) {
        var visits = new HashMap<String, Integer>();
        sessions.forEach((key, listening) -> {
            if (key.anchor() != null && listening.total >= 60_000)
                visits.merge(key.anchor(), 1, Integer::sum);
        });
        sessions.forEach((key, listening) -> {
            if (listening.total == 0) return;
            double returns = Math.min(3, Math.max(0, visits.getOrDefault(key.anchor(), 1) - 1));
            // Split one bounded budget between the sound the listener stayed with
            // and the music actually heard. A four-hour session can earn at most
            // three votes before the independent-return bonus.
            double sustained = listening.longestRun / (listening.longestRun + 3_600_000);
            double time = listening.total / (listening.total + 600_000);
            double budget = (time + 2 * sustained) * (1 + 0.2 * returns);
            double anchorShare = key.anchor() == null ? 0 : budget * 0.6;
            if (anchorShare > 0)
                tracks.computeIfAbsent(key.anchor(), k -> new Votes()).add(anchorShare);
            listening.byTrack.forEach((track, ms) ->
                    tracks.get(track).add((budget - anchorShare) * ms / listening.total));
        });
    }
}
