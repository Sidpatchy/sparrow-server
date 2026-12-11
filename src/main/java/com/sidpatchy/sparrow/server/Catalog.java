package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

final class Catalog {
    // Resolve the same portrait as display_artist_art without sorting/materializing image blobs.
    private static final String ARTIST_COVER =
            """
            (SELECT 'artist:' || i.id || ':' || art.revision
             FROM artist_identity i JOIN catalog_artist_art art ON art.artist_id=i.id
             WHERE i.primary_id=a.id
             ORDER BY CASE WHEN i.id=i.primary_id THEN 0 ELSE 1 END,i.id LIMIT 1)
            """;
    private static final String EDITIONS =
            """
            SELECT albums.* FROM (SELECT e.id,g.title AS name,a.name AS artist,a.id AS "artistId",e.label AS version,e.created,
                   coalesce(g.display_year,g.original_year,e.edition_year) AS year,
                   g.original_year AS "originalReleaseDate",e.edition_year AS "releaseDate",e.release_mbid AS "musicBrainzId",
                    e.group_id,art.cover_id AS "coverArt",coalesce(t.n,0) AS "songCount",coalesce(t.duration,0) AS duration,
                   g.release_types,
                    %s AS "sparrowArtistCoverArt",
                   (SELECT min(genre) FROM catalog_track x WHERE x.edition_id=e.id AND x.available=1) AS genre
             FROM catalog_edition e JOIN catalog_group g ON g.id=e.group_id JOIN catalog_artist a ON a.id=g.artist_id
             LEFT JOIN catalog_edition_art art ON art.edition_id=e.id
            LEFT JOIN (SELECT edition_id,count(*) AS n,sum(seconds) AS duration FROM track WHERE available=1
                       GROUP BY edition_id) t ON t.edition_id=e.id) albums
            """.formatted(ARTIST_COVER);
    private static final String SONG_FIELDS =
            """
            SELECT t.id,t.title,t.artist,t.seconds AS duration,t.disc AS "discNumber",t.position AS track,
                   t.bytes AS size,t.suffix,t.genre,e.id AS "albumId",e.id AS parent,g.title AS album,art.cover_id AS "coverArt",
                    CASE WHEN EXISTS(
                        SELECT 1 FROM artist a JOIN catalog_artist credit ON credit.id=a.id
                        WHERE a.id=g.artist_id AND lower(t.artist) IN (lower(a.name),lower(credit.name))
                    ) OR EXISTS(
                        SELECT 1 FROM artist_merge m JOIN artist a ON a.id=m.artist_id
                        JOIN catalog_artist credit ON credit.id=a.id
                        WHERE m.primary_id=g.artist_id AND lower(t.artist) IN (lower(a.name),lower(credit.name))
                    ) THEN g.artist_id END AS "artistId",t.recording_mbid AS "musicBrainzId",
                    coalesce(g.display_year,g.original_year,e.edition_year) AS year,
                     t.sampling_rate AS "samplingRate",t.bit_depth AS "bitDepth",t.bit_rate AS "bitRate"
             """;
    private static final String SONG_FROM =
            """
             FROM catalog_track t JOIN catalog_edition e ON t.edition_id=e.id JOIN catalog_group g ON e.group_id=g.id
              LEFT JOIN catalog_edition_art art ON art.edition_id=e.id
             """;
    private static final String SONGS = SONG_FIELDS + ", w.samples AS \"sparrowWaveform\"\n" + SONG_FROM +
            """
              LEFT JOIN track raw_wave ON raw_wave.id=t.id
              LEFT JOIN track_waveform w ON w.audio_hash=raw_wave.audio_hash AND w.version=1
            """;

    static Map<String, Object> artists(Connection db) throws SQLException {
        var artists =
                rows(
                        db,
                        """
                        WITH summary AS (
                            SELECT g.artist_id,min(t.genre) AS genre,count(DISTINCT t.edition_id) AS album_count
                            FROM catalog_track t JOIN edition e ON t.edition_id=e.id
                            JOIN catalog_group g ON e.group_id=g.id
                            WHERE t.available=1 GROUP BY g.artist_id
                        )
                        SELECT a.id,a.name,
                           %s AS "coverArt",
                           summary.genre,summary.album_count AS "albumCount"
                          FROM summary JOIN catalog_artist a ON a.id=summary.artist_id
                        ORDER BY lower(a.name),a.id
                        """.formatted(ARTIST_COVER));
        var indexes = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (var artist : artists) {
            String name = (String) artist.get("name");
            String initial =
                    name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(Locale.ROOT);
            indexes.computeIfAbsent(initial, unused -> new ArrayList<>()).add(artist);
        }
        return Map.of(
                "ignoredArticles",
                "",
                "index",
                indexes.entrySet().stream()
                        .map(i -> Map.of("name", i.getKey(), "artist", i.getValue()))
                        .toList());
    }

    static Map<String, Object> artist(Connection db, String id) throws SQLException {
        var artist = artistSummary(db, id);
        var albums =
                editions(
                        db,
                        "WHERE \"artistId\"=? AND \"songCount\">0 ORDER BY year,name,version,id",
                        artist.get("id"));
        artist.put("albumCount", albums.size());
        artist.put("album", albums);
        return artist;
    }

    static Map<String, Object> artistSummary(Connection db, String id) throws SQLException {
        return one(
                db,
                """
                SELECT a.id,a.name,%s AS "coverArt"
                FROM catalog_artist a WHERE a.id=(SELECT primary_id FROM artist_identity WHERE id=?)
                """.formatted(ARTIST_COVER),
                id);
    }

    static List<Map<String, Object>> artistSummaries(Connection db, String placeholders, Object[] ids)
            throws SQLException {
        return rows(db, """
                SELECT a.id,a.name,%s AS "coverArt"
                FROM catalog_artist a WHERE a.id IN
                """.formatted(ARTIST_COVER) + placeholders, ids);
    }

    static List<Map<String, Object>> editions(Connection db, String clause, Object... args)
            throws SQLException {
        var editions = rows(db, EDITIONS + clause, args);
        for (var edition : editions) {
            edition.put("sparrowAlbumGroupId", edition.remove("group_id"));
            Object types = edition.remove("release_types");
            if (types instanceof String value && !value.isBlank())
                edition.put("releaseTypes", List.of(value.split(";")));
            for (String date : List.of("releaseDate", "originalReleaseDate")) {
                var year = edition.get(date);
                edition.put(date, year == null ? Map.of() : Map.of("year", year));
            }
            edition.putIfAbsent("musicBrainzId", "");
        }
        return editions;
    }

    static Map<String, Object> album(Connection db, String id) throws SQLException {
        var edition =
                editions(db, "WHERE id=?", id).stream()
                        .findFirst()
                        .orElseThrow(() -> new Missing("Edition not found"));
        edition.put(
                "song",
                songs(db, "WHERE e.id=? AND t.available=1 ORDER BY t.disc,t.position,t.path", id));
        return edition;
    }

    static List<Map<String, Object>> songs(Connection db, String clause, Object... args)
            throws SQLException {
        return songs(db, true, clause, args);
    }

    static List<Map<String, Object>> songs(Connection db, boolean includeWaveforms, String clause, Object... args)
            throws SQLException {
        var tracks = rows(db, (includeWaveforms ? SONGS : SONG_FIELDS + SONG_FROM) + clause, args);
        for (var track : tracks) {
            track.put("isDir", false);
            track.put("type", "music");
            track.put("mediaType", "song");
            track.putIfAbsent("musicBrainzId", "");
            track.put("contentType", mime((String) track.get("suffix")));
        }
        return tracks;
    }

    static List<Map<String, Object>> songPage(Connection db, int count, int offset)
            throws SQLException {
        return songs(db, "WHERE t.available=1 ORDER BY t.id LIMIT ? OFFSET ?", count, offset);
    }

    static String mime(String suffix) {
        return switch (suffix) {
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "ogg", "opus" -> "audio/ogg";
            case "aif", "aiff" -> "audio/aiff";
            default -> "audio/" + suffix;
        };
    }

    static List<Map<String, Object>> albumGroups(
            Connection db, String artistId, String user, boolean includeAlbums, boolean includeTracks,
            boolean includeWaveforms) throws SQLException {
        var groups = rows(db, """
                SELECT id,title AS name FROM catalog_group WHERE
                artist_id=(SELECT primary_id FROM artist_identity WHERE id=?) ORDER BY title,id
                """, artistId);
        if ((!includeAlbums && !includeTracks) || groups.isEmpty()) return groups;
        var options = new HashMap<Object, List<Map<String, Object>>>();
        for (var edition : editions(db, """
                WHERE "artistId"=(SELECT primary_id FROM artist_identity WHERE id=?)
                AND "songCount">0 ORDER BY created,id
                """, artistId)) {
            options.computeIfAbsent(edition.get("sparrowAlbumGroupId"), unused -> new ArrayList<>())
                    .add(edition);
        }
        var preferences = new HashMap<Object, Object>();
        for (var row : rows(db, """
                SELECT p.group_id,p.edition_id FROM preference p JOIN catalog_group g ON g.id=p.group_id
                WHERE p.listener=? AND g.artist_id=(SELECT primary_id FROM artist_identity WHERE id=?)
                """, user, artistId)) {
            preferences.put(row.get("group_id"), row.get("edition_id"));
        }
        var albums = new HashMap<String, Map<String, Object>>();
        for (var group : groups) {
            Object id = group.get("id");
            resolvedEdition(options.getOrDefault(id, List.of()), preferences.get(id))
                    .ifPresent(edition -> {
                        group.put("album", edition);
                        if (includeTracks) albums.put((String) edition.get("id"), edition);
                    });
        }
        if (includeTracks) {
            var ids = new ArrayList<>(albums.keySet());
            for (int start = 0; start < ids.size(); start += 400) {
                var batch = ids.subList(start, Math.min(start + 400, ids.size()));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                var byEdition = new HashMap<Object, List<Map<String, Object>>>();
                for (var track : songs(db, includeWaveforms, "WHERE e.id IN (" + placeholders + ") AND t.available=1"
                        + " ORDER BY e.id,t.disc,t.position,t.path", batch.toArray()))
                    byEdition.computeIfAbsent(track.get("albumId"), ignored -> new ArrayList<>()).add(track);
                for (String id : batch) albums.get(id).put("song", byEdition.getOrDefault(id, List.of()));
            }
        }
        return groups;
    }

    private static Optional<Map<String, Object>> resolvedEdition(
            List<Map<String, Object>> options, Object preferred) {
        var available =
                options.stream().filter(e -> ((Number) e.get("songCount")).intValue() > 0).toList();
        return available.stream()
                .filter(e -> e.get("id").equals(preferred))
                .findFirst()
                .or(() -> available.stream().findFirst());
    }

    static Map<String, Object> albumGroup(Connection db, String groupId, String user)
            throws SQLException {
        var group =
                one(
                        db,
                        "SELECT id,title AS name,artist_id AS \"artistId\" FROM catalog_group WHERE"
                                + " id=?",
                        groupId);
        var options = editions(db, "WHERE group_id=? ORDER BY created,id", groupId);
        group.put("edition", options);
        var preferences =
                rows(
                        db,
                        "SELECT edition_id FROM preference WHERE listener=? AND group_id=?",
                        user,
                        groupId);
        Object preferred = preferences.isEmpty() ? null : preferences.getFirst().get("edition_id");
        if (preferred != null) group.put("preferredEditionId", preferred);
        var selected = resolvedEdition(options, preferred);
        if (selected.isPresent()) {
            String id = (String) selected.get().get("id");
            group.put("resolvedEditionId", id);
            group.put("album", album(db, id));
        }
        return group;
    }

    static void prefer(Connection db, String user, String groupId, String editionId)
            throws SQLException {
        one(db, "SELECT id FROM edition WHERE group_id=? AND id=?", groupId, editionId);
        update(
                db,
                """
                INSERT INTO preference VALUES(?,?,?) ON CONFLICT(listener,group_id)
                DO UPDATE SET edition_id=excluded.edition_id
                """,
                user,
                groupId,
                editionId);
    }

    static void scrobble(Connection db, String user, String trackId, long time)
            throws SQLException {
        // Even a late/offline scrobble refers to the original (possibly retired) track.
        one(db, "SELECT id FROM track WHERE id=?", trackId);
        update(
                db,
                """
                INSERT INTO listen(id,listener,played_at,group_id,edition_id,track_id,sha256,album,version,artist,title)
                SELECT ?,?,?,g.id,e.id,t.id,t.sha256,g.title,e.label,t.artist,t.title
                 FROM catalog_track t JOIN catalog_edition e ON e.id=t.edition_id JOIN catalog_group g ON g.id=e.group_id
                WHERE t.id=? ON CONFLICT(listener,track_id,played_at) DO NOTHING
                """,
                UUID.randomUUID().toString(),
                user,
                time,
                trackId);
    }
}
