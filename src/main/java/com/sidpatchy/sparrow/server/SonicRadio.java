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
    private record Snapshot(RadioState state, List<AnalyzedTrack> catalog, List<TrackTaste> evidence,
                            Map<String, ?> previous) {}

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
        String requestJson = artistSeed == null && variety == 1 && artistGap == 0
                ? PlexImport.json(request)
                : PlexImport.json(List.of(request, Objects.toString(artistSeed, ""), variety, artistGap));
        var snapshot = db.read(c -> {
            requireEnabled(c, user);
            var previous = previous(c, user, requestId, requestJson);
            if (previous != null) return new Snapshot(null, List.of(), List.of(), previous);
            RadioState state = continuing ? state(station(c, user, request)) : null;
            return new Snapshot(state, catalog(c, user), TasteProfile.evidence(c, user, System.currentTimeMillis()), null);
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
        var taste = TasteLearning.INSTANCE.scores(snapshot.catalog(), snapshot.evidence());
        var batch = continuing
                ? engine.continuePersonalRadio(snapshot.catalog(), snapshot.state(), played, request.count(), taste, Random.Default)
                : engine.startPersonalRadio(snapshot.catalog(), seed, played, request.count(), variety, artistGap, taste, Random.Default);
        var ids = batch.getTracks().stream().map(t -> t.getTrack().getId()).toList();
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
                    """, user, requestId, id, revision, requestJson, PlexImport.json(ids));
            return response(c, id, revision, ids);
        });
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
            var ids = Responses.JSON.readValue((String) row.get("tracks"),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            return response(c, (String) row.get("station_id"), ((Number) row.get("revision")).longValue(), ids);
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved radio batch", e);
        }
    }

    private static Map<String, ?> response(Connection c, String id, long revision, List<String> ids)
            throws SQLException {
        var songs = EmbeddedSonic.hydrateIds(c, ids);
        return Map.of("sonicRadio", Map.of("stationId", id, "revision", revision,
                "entry", ids.stream().map(songs::get).filter(Objects::nonNull).toList()));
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
