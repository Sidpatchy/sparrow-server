package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.sonic.*;
import io.javalin.http.Context;
import kotlin.random.Random;
import kotlinx.serialization.json.Json;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

/** Listener-scoped radio station state, with retry-safe batch creation. */
final class SonicRadio {
    private record Observation(String id, double fraction) {}
    private record Request(String stationId, Long revision, String seed, int count, List<Observation> played) {}
    private record Tuning(String preset, String feedbackTrackId, int direction, List<String> referenceTrackIds) {
        static final Tuning DEFAULT = new Tuning("", "", 0, List.of());
    }
    private record Selection(List<String> ids, Map<String, String> reasons) {}
    private record Activity(int total, int recent, long lastPlay) {
        static final Activity UNPLAYED = new Activity(0, 0, 0);
    }
    private record Snapshot(RadioState state, List<AnalyzedTrack> catalog, List<TrackTaste> evidence,
                            Tuning tuning, Map<String, Activity> activity, Map<String, ?> previous) {}
    private static final long DAY = 86_400_000L;

    static Map<String, ?> handle(Database db, String user, Context ctx, boolean continuing) throws SQLException {
        MetadataEditor.requirePost(ctx);
        String requestId = required(ctx, "requestId");
        if (requestId.length() > 128 || requestId.codePoints().anyMatch(Character::isISOControl))
            throw new ApiError(10, "Invalid radio request ID");
        var request = new Request(continuing ? required(ctx, "stationId") : null,
                continuing ? position(ctx, "revision", null) : null,
                continuing ? null : param(ctx, "seedId"),
                integer(ctx, "count", 25, 1, 500), observations(param(ctx, "played")));
        String artistSeed = continuing ? null : param(ctx, "artistSeedId");
        int variety = integer(ctx, "variety", 1, 0, 2);
        int artistGap = integer(ctx, "artistGap", 0, 0, 8);
        if (artistSeed != null && request.seed() != null)
            throw new ApiError(10, "Choose a track or an artist seed");
        var tuning = continuing ? Tuning.DEFAULT : tuning(ctx);
        String requestJson = !tuning.equals(Tuning.DEFAULT)
                ? PlexImport.json(List.of(request, Objects.toString(artistSeed, ""), variety, artistGap, tuning))
                : artistSeed == null && variety == 1 && artistGap == 0
                ? PlexImport.json(request)
                : PlexImport.json(List.of(request, Objects.toString(artistSeed, ""), variety, artistGap));
        var snapshot = db.read(c -> {
            requireEnabled(c, user);
            var previous = previous(c, user, requestId, requestJson);
            if (previous != null) return new Snapshot(null, List.of(), List.of(), tuning, Map.of(), previous);
            RadioState state = continuing ? state(station(c, user, request)) : null;
            Tuning effective = continuing ? initialTuning(c, user, request.stationId()) : tuning;
            long now = System.currentTimeMillis();
            var activity = effective.preset().isEmpty() ? Map.<String, Activity>of() : activity(c, user, now);
            return new Snapshot(state, catalog(c, user), TasteProfile.evidence(c, user, now), effective, activity, null);
        });
        if (snapshot.previous() != null) return snapshot.previous();
        if (!continuing && request.seed() != null && snapshot.catalog().stream()
                .noneMatch(t -> t.getTrack().getId().equals(request.seed())))
            throw new Missing("Radio seed is not available");

        // Ranking is deliberately outside the SQL write transaction.
        var played = request.played().stream().map(p -> new PlayedTrack(p.id(), p.fraction())).toList();
        var engine = Recommendations.INSTANCE;
        String seed = request.seed();
        if (artistSeed != null) {
            var seeds = snapshot.catalog().stream()
                    .filter(t -> artistSeed.equals(t.getTrack().getArtistId()) && !Objects.equals(t.getTrack().getRating(), 1))
                    .toList();
            if (seeds.isEmpty()) throw new Missing("No available tracks for this artist seed");
            seed = seeds.get(Random.Default.nextInt(seeds.size())).getTrack().getId();
        }
        var taste = new HashMap<>(TasteLearning.INSTANCE.scores(snapshot.catalog(), snapshot.evidence()));
        var candidates = stationCandidates(snapshot, taste, seed);
        guideByCollection(snapshot, taste);
        steer(snapshot, taste);
        var batch = continuing
                ? engine.continuePersonalRadio(candidates, snapshot.state(), played, request.count(), taste, Random.Default)
                : engine.startPersonalRadio(candidates, seed, played, request.count(), variety, artistGap, taste, Random.Default);
        var ids = batch.getTracks().stream().map(t -> t.getTrack().getId()).toList();
        var selection = new Selection(ids, reasons(batch.getTracks(), snapshot));
        var anchor = batch.getState().getAnchor();
        String anchorId = anchor == null ? null : anchor.getTrack().getId();
        String serialized = Json.Default.encodeToString(RadioState.Companion.serializer(), batch.getState());
        return db.write(c -> {
            requireEnabled(c, user);
            var previous = previous(c, user, requestId, requestJson);
            if (previous != null) return previous;
            String id = request.stationId();
            long revision = 1;
            long now = System.currentTimeMillis();
            if (continuing) {
                station(c, user, request);
                revision = request.revision() + 1;
                update(c, """
                        UPDATE sonic_station SET revision=?,state=?,updated=?,anchor_id=? WHERE id=? AND listener=?
                        """, revision, serialized, now, anchorId, id, user);
            } else {
                id = UUID.randomUUID().toString();
                update(c, "INSERT INTO sonic_station(id,listener,revision,state,updated,anchor_id) VALUES(?,?,?,?,?,?)",
                        id, user, revision, serialized, now, anchorId);
            }
            update(c, """
                    INSERT INTO sonic_radio_batch(listener,request_id,station_id,revision,request,tracks)
                    VALUES(?,?,?,?,?,?)
                    """, user, requestId, id, revision, requestJson,
                    selection.reasons().isEmpty() ? PlexImport.json(ids) : PlexImport.json(selection));
            return response(c, id, revision, selection);
        });
    }

    private static Tuning tuning(Context ctx) {
        String preset = Objects.toString(param(ctx, "preset"), "");
        if (!Set.of("", "repeat", "rediscover", "deepCuts").contains(preset))
            throw new ApiError(10, "Unknown radio preset");
        String feedbackId = Objects.toString(param(ctx, "feedbackTrackId"), "");
        int direction = integer(ctx, "feedbackDirection", 0, -1, 1);
        if (feedbackId.isEmpty() != (direction == 0) || feedbackId.length() > 128)
            throw new ApiError(10, "Invalid radio feedback");
        String references = param(ctx, "referenceTrackIds");
        try {
            var ids = references == null ? List.<String>of() : Responses.JSON.readValue(references,
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            if (ids == null || ids.size() > 12 || ids.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 128))
                throw new ApiError(10, "Invalid station tracks");
            return new Tuning(preset, feedbackId, direction, ids.stream().distinct().toList());
        } catch (java.io.IOException e) {
            throw new ApiError(10, "Invalid station tracks");
        }
    }

    private static Tuning initialTuning(Connection c, String user, String stationId) throws SQLException {
        var original = rows(c, """
                SELECT request FROM sonic_radio_batch
                WHERE listener=? AND station_id=? AND revision=1
                """, user, stationId);
        if (original.isEmpty()) return Tuning.DEFAULT;
        try {
            var encoded = Responses.JSON.readTree((String) original.getFirst().get("request"));
            return encoded.isArray() && encoded.size() == 5
                    ? Responses.JSON.treeToValue(encoded.get(4), Tuning.class) : Tuning.DEFAULT;
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved radio tuning", e);
        }
    }

    private static Map<String, Activity> activity(Connection c, String user, long now) throws SQLException {
        var activity = new HashMap<String, Activity>();
        for (var row : rows(c, """
                SELECT id, count(*) AS total, sum(at >= ?) AS recent, max(at) AS latest FROM (
                    SELECT track_id AS id, played_at AS at FROM listen WHERE listener=?
                    UNION ALL
                    SELECT l.track_id AS id, h.played_at AS at FROM plex_event h
                    JOIN plex_link l ON l.source=h.source AND l.guid=h.guid
                    WHERE h.listener=? AND h.played_at IS NOT NULL
                ) play WHERE id IS NOT NULL GROUP BY id
                """, now - 45 * DAY, user, user)) {
            activity.put((String) row.get("id"), new Activity(((Number) row.get("total")).intValue(),
                    ((Number) row.get("recent")).intValue(), ((Number) row.get("latest")).longValue()));
        }
        return activity;
    }

    private static List<AnalyzedTrack> stationCandidates(Snapshot snapshot, Map<String, Double> taste, String seed) {
        String preset = snapshot.tuning().preset();
        if (preset.isEmpty()) return snapshot.catalog();
        long dormant = System.currentTimeMillis() - 180 * DAY;
        var familiarArtists = new HashSet<String>();
        for (var entry : snapshot.catalog()) {
            var track = entry.getTrack();
            if (snapshot.activity().getOrDefault(track.getId(), Activity.UNPLAYED).total() >= 3
                    || Objects.equals(track.getRating(), 5)) familiarArtists.add(track.getArtist());
        }
        var preferred = new ArrayList<AnalyzedTrack>();
        for (var entry : snapshot.catalog()) {
            var track = entry.getTrack();
            if (Objects.equals(track.getRating(), 1)) continue;
            var history = snapshot.activity().getOrDefault(track.getId(), Activity.UNPLAYED);
            double boost = switch (preset) {
                case "repeat" -> history.recent() > 0 ? 0.4 + Math.min(0.6, history.recent() * 0.15) : 0;
                case "rediscover" -> history.total() > 0 && history.lastPlay() < dormant
                        ? 0.4 + Math.min(0.6, history.total() * 0.1) : 0;
                case "deepCuts" -> history.total() <= 1
                        ? (familiarArtists.contains(track.getArtist()) ? 0.9 : 0.45) : 0;
                default -> 0;
            };
            if (boost > 0) {
                preferred.add(entry);
                taste.merge(track.getId(), boost, (old, added) -> Math.clamp(old * 0.45 + added, -1.0, 1.0));
            }
        }
        // Avoid turning a new listener's station into a loop through a handful of tracks.
        if (preferred.size() < 12) return snapshot.catalog();
        for (var entry : snapshot.catalog()) {
            if (Objects.equals(entry.getTrack().getId(), seed) && !preferred.contains(entry)) preferred.add(entry);
        }
        return preferred;
    }

    private static void steer(Snapshot snapshot, Map<String, Double> taste) {
        var tuning = snapshot.tuning();
        if (tuning.direction() == 0) return;
        var source = snapshot.catalog().stream()
                .filter(t -> t.getTrack().getId().equals(tuning.feedbackTrackId())).findFirst().orElse(null);
        if (source == null) return;
        for (var candidate : snapshot.catalog()) {
            Double similarity = source.getAnalysis() != null && candidate.getAnalysis() != null
                    ? Recommendations.INSTANCE.similarity(source.getAnalysis().getFeatures(), candidate.getAnalysis().getFeatures())
                    : null;
            double affinity = similarity != null ? Math.max(0, similarity)
                    : (source.getTrack().getArtist().equalsIgnoreCase(candidate.getTrack().getArtist()) ? 0.65 : 0);
            double bias = tuning.direction() * affinity * affinity;
            if (bias != 0) taste.merge(candidate.getTrack().getId(), bias, (old, added) -> Math.clamp(old + added, -1.0, 1.0));
        }
    }

    private static void guideByCollection(Snapshot snapshot, Map<String, Double> taste) {
        var ids = Set.copyOf(snapshot.tuning().referenceTrackIds());
        if (ids.size() < 2) return;
        var reference = snapshot.catalog().stream()
                .filter(t -> ids.contains(t.getTrack().getId()) && t.getAnalysis() != null).toList();
        if (reference.isEmpty()) return;
        for (var candidate : snapshot.catalog()) {
            if (candidate.getAnalysis() == null) continue;
            double affinity = reference.stream()
                    .map(t -> Recommendations.INSTANCE.similarity(t.getAnalysis().getFeatures(),
                            candidate.getAnalysis().getFeatures()))
                    .filter(Objects::nonNull).mapToDouble(value -> Math.max(0.0, value)).average().orElse(0);
            taste.merge(candidate.getTrack().getId(), affinity * 0.65,
                    (old, added) -> Math.clamp(old * 0.45 + added, -1.0, 1.0));
        }
    }

    private static Map<String, String> reasons(List<AnalyzedTrack> entries, Snapshot snapshot) {
        var reasons = new HashMap<String, String>();
        String preset = snapshot.tuning().preset();
        for (var entry : entries) {
            String id = entry.getTrack().getId();
            var activity = snapshot.activity().getOrDefault(id, Activity.UNPLAYED);
            String reason = switch (preset) {
                case "repeat" -> activity.recent() > 0 ? "recentRotation" : null;
                case "rediscover" -> activity.total() > 0 &&
                        activity.lastPlay() < System.currentTimeMillis() - 180 * DAY ? "longUnheard" : null;
                case "deepCuts" -> activity.total() <= 1 ? "rarelyPlayed" : null;
                default -> null;
            };
            if (reason != null) reasons.put(id, reason);
        }
        return reasons;
    }

    private static void requireEnabled(Connection c, String user) throws SQLException {
        Accounts.requireRole(c, user, "stream");
        if (!EmbeddedSonic.enabled(c)) throw new ApiError(0, "Sparrow Sonic is disabled");
    }

    private static Map<String, Object> station(Connection c, String user, Request request) throws SQLException {
        var rows = rows(c, "SELECT revision,state FROM sonic_station WHERE id=? AND listener=?",
                request.stationId(), user);
        if (rows.isEmpty()) throw new Missing("Radio station not found");
        var row = rows.getFirst();
        if (((Number) row.get("revision")).longValue() != request.revision())
            throw new ApiError(10, "Radio station has advanced; retry with the original request ID or current revision");
        return row;
    }

    private static RadioState state(Map<String, Object> row) throws SQLException {
        try {
            return Json.Default.decodeFromString(RadioState.Companion.serializer(), (String) row.get("state"));
        } catch (RuntimeException e) {
            throw new SQLException("Invalid saved radio state", e);
        }
    }

    private static Map<String, ?> previous(Connection c, String user, String requestId, String request)
            throws SQLException {
        var previous = rows(c, """
                SELECT station_id,revision,request,tracks FROM sonic_radio_batch
                WHERE listener=? AND request_id=?
                """, user, requestId);
        if (previous.isEmpty()) return null;
        var row = previous.getFirst();
        if (!request.equals(row.get("request"))) throw new ApiError(10, "Radio request ID was already used");
        try {
            var json = Responses.JSON.readTree((String) row.get("tracks"));
            var selection = json.isArray()
                    ? new Selection(Responses.JSON.convertValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                        Map.of())
                    : Responses.JSON.treeToValue(json, Selection.class);
            return response(c, (String) row.get("station_id"), ((Number) row.get("revision")).longValue(), selection);
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved radio batch", e);
        }
    }

    private static Map<String, ?> response(Connection c, String id, long revision, Selection selection)
            throws SQLException {
        var songs = EmbeddedSonic.hydrateIds(c, selection.ids());
        var response = new LinkedHashMap<String, Object>();
        response.put("stationId", id);
        response.put("revision", revision);
        response.put("entry", selection.ids().stream().map(songs::get).filter(Objects::nonNull).toList());
        if (!selection.reasons().isEmpty()) response.put("reason", selection.reasons().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(reason -> Map.of("trackId", reason.getKey(), "kind", reason.getValue())).toList());
        return Map.of("sonicRadio", response);
    }

    private static List<Observation> observations(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var items = Responses.JSON.readTree(json);
            if (!items.isArray() || items.size() > 128) throw new IllegalArgumentException();
            var result = new ArrayList<Observation>();
            for (var item : items) {
                String id = item.path("id").asText();
                var fraction = item.path("fraction");
                double heard = fraction.isMissingNode() ? 1.0 : fraction.asDouble(Double.NaN);
                if (id.isBlank() || id.length() > 128 || !Double.isFinite(heard) || heard < 0 || heard > 1)
                    throw new IllegalArgumentException();
                result.add(new Observation(id, heard));
            }
            return result;
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new ApiError(10, "Expected up to 128 ordered played-track observations with fractions from 0 to 1");
        }
    }

    private static List<AnalyzedTrack> catalog(Connection c, String user) throws SQLException {
        var annotations = Annotations.listenerState(c, user);
        var result = new ArrayList<AnalyzedTrack>();
        for (var row : rows(c, """
                SELECT t.id,t.title,t.artist,t.genre,g.title AS album,e.id AS album_id,
                    CASE WHEN lower(t.artist)=lower(a.name) THEN a.id END AS artist_id,
                    t.seconds,t.disc,t.position,t.bytes,t.sha256,t.audio_hash,t.sonic_features,
                    s.version,s.features,s.opening,s.closing,s.duration_seconds
                FROM catalog_track t JOIN edition e ON e.id=t.edition_id
                JOIN catalog_group g ON g.id=e.group_id
                JOIN catalog_artist a ON a.id=g.artist_id
                LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=?
                WHERE t.available=1 ORDER BY t.id
                """, SonicAnalysisStore.ANALYSIS_VERSION)) {
            String id = (String) row.get("id");
            var state = annotations.getOrDefault(id, Map.of());
            Integer rating = state.get("rating") instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
            var track = new CatalogTrack(id, (String) row.get("title"), (String) row.get("artist"),
                    (String) row.get("album"), (String) row.get("album_id"), (String) row.get("artist_id"),
                    ((Number) row.get("seconds")).intValue(), ((Number) row.get("disc")).intValue(),
                    ((Number) row.get("position")).intValue(), ((Number) row.get("bytes")).longValue(),
                    (String) row.get("sha256"), state.containsKey("starred"), rating);
            result.add(new AnalyzedTrack(track, SonicAnalysisStore.read(row),
                    row.containsKey("audio_hash") ? AudioKind.ORIGINAL : null, (String) row.get("genre")));
        }
        return result;
    }
}
