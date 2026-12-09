package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.sonic.AnalyzedTrack;
import com.sidpatchy.sparrow.sonic.AudioKind;
import com.sidpatchy.sparrow.sonic.CatalogTrack;
import com.sidpatchy.sparrow.sonic.Recommendations;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;

/** SQL/catalog adapter for the embedded engine. No recommendation logic lives here. */
final class EmbeddedSonic {
    private static final Recommendations ENGINE = Recommendations.INSTANCE;

    static boolean enabled(Connection c) throws SQLException {
        return setting(c, "sonic.enabled");
    }

    static boolean setting(Connection c, String name) throws SQLException {
        var values = rows(c, "SELECT value FROM server_setting WHERE name=?", name);
        return !values.isEmpty() && "true".equals(values.getFirst().get("value"));
    }

    static void set(Connection c, String name, boolean value) throws SQLException {
        update(c, """
                INSERT INTO server_setting(name,value) VALUES(?,?)
                ON CONFLICT(name) DO UPDATE SET value=excluded.value
                """, name, Boolean.toString(value));
    }

    private static CatalogTrack identity(String id, String albumId, String artistId) {
        return new CatalogTrack(id, id, "", "", albumId, artistId,
                0, 0, 0, null, null, false, null);
    }

    private static AnalyzedTrack legacy(Map<String, Object> row, String id, String albumId,
                                        String artistId) throws SQLException {
        return new AnalyzedTrack(identity(id, albumId, artistId),
                SonicAnalysisStore.baseline((String) row.get("audio_hash"), row.get("sonic_features")),
                AudioKind.ORIGINAL);
    }

    static Map<String, ?> tracks(Connection c, String start, String end, int count) throws SQLException {
        var candidates = new ArrayList<AnalyzedTrack>();
        for (var row : rows(c, """
                SELECT id,audio_hash,sonic_features FROM track
                WHERE available=1 AND sonic_features IS NOT NULL ORDER BY id
                """)) {
            var item = legacy(row, (String) row.get("id"), null, null);
            if (item.getAnalysis() != null) candidates.add(item);
        }
        var first = candidates.stream().filter(t -> t.getTrack().getId().equals(start)).findFirst()
                .orElseThrow(() -> new Missing("No analysis for start track"));
        if (end != null && candidates.stream().noneMatch(t -> t.getTrack().getId().equals(end)))
            throw new Missing("No analysis for end track");
        var ordered = end == null ? ENGINE.similar(candidates, start, count)
                : ENGINE.path(candidates, start, end, count);
        var songs = hydrate(c, ordered);
        var result = new ArrayList<Map<String, ?>>();
        var reference = first;
        for (var item : ordered) {
            var song = songs.get(item.getTrack().getId());
            if (song == null) continue;
            double similarity = Objects.requireNonNullElse(ENGINE.similarity(
                    reference.getAnalysis().getFeatures(), item.getAnalysis().getFeatures()), 0.0);
            result.add(Map.of("entry", song, "similarity", similarity));
            if (end != null) reference = item;
        }
        return Map.of("sonicMatch", result);
    }

    /** Ordered selection is hydrated in one query; the engine never decides catalog availability. */
    static Map<String, Map<String, Object>> hydrate(Connection c, List<AnalyzedTrack> tracks)
            throws SQLException {
        return hydrateIds(c, tracks.stream().map(t -> t.getTrack().getId()).toList());
    }

    static Map<String, Map<String, Object>> hydrateIds(Connection c, List<String> trackIds)
            throws SQLException {
        var result = new HashMap<String, Map<String, Object>>();
        var ids = trackIds.stream().distinct().toList();
        if (ids.isEmpty()) return result;
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        for (var row : Catalog.songs(c, "WHERE t.available=1 AND t.id IN (" + placeholders + ")", ids.toArray()))
            result.put((String) row.get("id"), row);
        return result;
    }

    static Map<String, ?> nextAlbum(Connection c, String seed, String user) throws SQLException {
        var source = one(c, """
                SELECT t.id,t.audio_hash,t.sonic_features,e.id AS edition_id,e.group_id,
                       s.version,s.features,s.opening,s.closing,s.duration_seconds
                FROM track t JOIN edition e ON e.id=t.edition_id
                LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=?
                WHERE t.id=? AND t.sonic_features IS NOT NULL
                """, SonicAnalysisStore.ANALYSIS_VERSION, seed);
        var candidates = new ArrayList<AnalyzedTrack>();
        candidates.add(new AnalyzedTrack(identity(seed, (String) source.get("edition_id"), null),
                SonicAnalysisStore.read(source), AudioKind.ORIGINAL));
        // Exactly one actual opener per resolved release group. A preferred edition
        // wins when available, even if its opener is not yet analyzed.
        for (var row : rows(c, """
                SELECT track_id,edition_id,audio_hash,sonic_features,version,features,opening,closing,duration_seconds FROM (
                  SELECT t.id AS track_id,e.id AS edition_id,t.audio_hash,t.sonic_features,
                    s.version,s.features,s.opening,s.closing,s.duration_seconds,
                    row_number() OVER(PARTITION BY e.group_id ORDER BY
                    CASE WHEN p.edition_id=e.id THEN 0 ELSE 1 END,e.created,e.id,t.disc,t.position,t.path) AS priority
                  FROM edition e JOIN track t ON t.edition_id=e.id AND t.available=1
                  LEFT JOIN preference p ON p.group_id=e.group_id AND p.listener=?
                  LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=?
                  WHERE e.group_id<>?
                ) ranked WHERE priority=1 AND sonic_features IS NOT NULL ORDER BY edition_id
                """, user, SonicAnalysisStore.ANALYSIS_VERSION, source.get("group_id"))) {
            candidates.add(new AnalyzedTrack(identity((String) row.get("track_id"), (String) row.get("edition_id"), null),
                    SonicAnalysisStore.read(row), AudioKind.ORIGINAL));
        }
        var selected = ENGINE.guestDj(candidates, seed);
        if (selected.isEmpty()) throw new Missing("No other analyzed album available");
        String edition = selected.getFirst().getTrack().getAlbumId();
        return Map.of("guestDJ", Map.of("album", Catalog.album(c, edition), "seedId", seed));
    }

    static List<Map<String, Object>> similarArtists(Connection c, String artist, int limit) throws SQLException {
        var candidates = new ArrayList<AnalyzedTrack>();
        for (var row : rows(c, """
                SELECT DISTINCT g.artist_id,t.audio_hash,t.sonic_features
                FROM track t JOIN edition e ON e.id=t.edition_id
                JOIN catalog_group g ON g.id=e.group_id
                WHERE t.available=1 AND t.sonic_features IS NOT NULL
                ORDER BY g.artist_id,t.audio_hash,t.sonic_features
                """)) {
            candidates.add(legacy(row, Integer.toString(candidates.size()), null, (String) row.get("artist_id")));
        }
        var artists = ENGINE.similarArtists(candidates, artist, limit);
        if (artists.isEmpty()) return List.of();
        var byId = new HashMap<String, Map<String, Object>>();
        for (var row : Catalog.artistSummaries(c,
                "(" + String.join(",", Collections.nCopies(artists.size(), "?")) + ")", artists.toArray()))
            byId.put((String) row.get("id"), row);
        return artists.stream().map(byId::get).filter(Objects::nonNull).toList();
    }
}
