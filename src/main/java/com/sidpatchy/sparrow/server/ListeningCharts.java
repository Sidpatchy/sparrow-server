package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import java.sql.*;
import java.time.*;
import java.util.*;

/** Aggregate dated events and lifetime counters without assigning undated plays invented dates. */
final class ListeningCharts {
    private record Key(String source, String guid) {}

    private record Music(
            String trackId,
            String groupId,
            String artistId,
            String artist,
            String album,
            String title,
            Integer year,
            boolean available) {}

    private static final class Count {
        Music music;
        long plays;

        Count(Music music, long plays) {
            this.music = music;
            this.plays = plays;
        }
    }

    static Map<String, ?> chart(
            Connection c,
            String user,
            String kind,
            String period,
            Integer fromYear,
            Integer toYear,
            int limit)
            throws SQLException {
        if (!Set.of("artist", "album", "track").contains(kind))
            throw new Server.ApiError(10, "Unknown chart");
        if (fromYear != null && toYear != null && fromYear > toYear)
            throw new Server.ApiError(10, "Release year range is reversed");
        long from = 0;
        if (!period.equals("all")) {
            if (period.equals("year"))
                from =
                        Year.now(ZoneOffset.UTC)
                                .atDay(1)
                                .atStartOfDay(ZoneOffset.UTC)
                                .toInstant()
                                .toEpochMilli();
            else {
                int days;
                try {
                    days = Integer.parseInt(period);
                } catch (NumberFormatException e) {
                    throw new Server.ApiError(10, "Unknown period");
                }
                if (!Set.of(7, 30, 90, 365).contains(days))
                    throw new Server.ApiError(10, "Unknown period");
                from = Instant.now().minus(Duration.ofDays(days)).toEpochMilli();
            }
        }
        Map<String, Music> local = new HashMap<>();
        Map<String, String> names = new HashMap<>();
        Map<String, String> displayNames = new HashMap<>();
        for (var a :
                rows(
                        c,
                        "SELECT i.primary_id,a.name,ca.name AS display FROM artist_identity i JOIN"
                                + " artist a ON a.id=i.id JOIN catalog_artist ca ON"
                                + " ca.id=i.primary_id")) {
            String id = text(a, "primary_id"), name = text(a, "name"), display = text(a, "display");
            names.merge(normal(name), id, (x, y) -> x.equals(y) ? x : "");
            names.merge(normal(display), id, (x, y) -> x.equals(y) ? x : "");
            displayNames.put(id, display);
        }
        for (var t :
                rows(
                        c,
                        """
                        SELECT t.id,t.title,t.artist,g.artist_id,g.id AS group_id,g.title AS album,g.original_year,
                        a.name AS album_artist,t.available FROM catalog_track t JOIN edition e ON e.id=t.edition_id
                        JOIN catalog_group g ON g.id=e.group_id JOIN catalog_artist a ON a.id=g.artist_id
                        """)) {
            var music =
                    new Music(
                            text(t, "id"),
                            text(t, "group_id"),
                            text(t, "artist_id"),
                            text(t, "album_artist"),
                            text(t, "album"),
                            text(t, "title"),
                            year(t, "original_year"),
                            number(t, "available") == 1);
            local.put(music.trackId(), music);
        }
        Map<Key, Music> archive = new HashMap<>();
        for (var row :
                rows(
                        c,
                        "SELECT source,guid,artist,album,title,release_year FROM plex_music_item"
                                + " WHERE item_type=10 AND guid IS NOT NULL ORDER BY"
                                + " source,source_id")) {
            String artist = text(row, "artist");
            String id = names.getOrDefault(normal(artist), "");
            archive.putIfAbsent(
                    new Key(text(row, "source"), text(row, "guid")),
                    new Music(
                            null,
                            null,
                            id,
                            displayNames.getOrDefault(id, artist),
                            text(row, "album"),
                            text(row, "title"),
                            year(row, "release_year"),
                            false));
        }
        for (var row : rows(c, "SELECT source,guid,track_id FROM plex_link")) {
            var music = local.get(text(row, "track_id"));
            var key = new Key(text(row, "source"), text(row, "guid"));
            var old = archive.get(key);
            if (music != null) {
                if (music.year() == null && old != null && old.year() != null)
                    music =
                            new Music(
                                    music.trackId(),
                                    music.groupId(),
                                    music.artistId(),
                                    music.artist(),
                                    music.album(),
                                    music.title(),
                                    old.year(),
                                    music.available());
                archive.put(key, music);
            }
        }
        Map<Key, Count> plex = new LinkedHashMap<>();
        String dated = period.equals("all") ? "" : " AND played_at>=? AND played_at<=?";
        Object[] args =
                period.equals("all")
                        ? new Object[] {user}
                        : new Object[] {user, from, System.currentTimeMillis()};
        for (var row :
                rows(
                        c,
                        """
                        SELECT source,coalesce(guid,'event:' || source_id) AS identity,max(artist) AS artist,
                        max(album) AS album,max(title) AS title,max(release_year) AS release_year,count(*) AS plays
                        FROM plex_event WHERE listener=?
                        """
                                + dated
                                + " GROUP BY source,coalesce(guid,'event:' || source_id)",
                        args)) {
            var key = new Key(text(row, "source"), text(row, "identity"));
            var music = archive.get(key);
            var history = historical(row, names, displayNames);
            if (music == null) music = history;
            else
                music =
                        new Music(
                                music.trackId(),
                                music.groupId(),
                                music.artistId().isBlank() ? history.artistId() : music.artistId(),
                                fallback(music.artist(), history.artist()),
                                fallback(music.album(), history.album()),
                                fallback(music.title(), history.title()),
                                music.year() == null ? history.year() : music.year(),
                                music.available());
            plex.put(key, new Count(music, number(row, "plays")));
        }
        if (period.equals("all")) {
            for (var row :
                    rows(
                            c,
                            """
                            SELECT source,coalesce(guid,'setting:' || source_id) AS identity,max(play_count) AS plays
                            FROM plex_setting WHERE listener=? AND item_type=10 AND play_count>0
                            GROUP BY source,coalesce(guid,'setting:' || source_id)
                            """,
                            user)) {
                Key key = new Key(text(row, "source"), text(row, "identity"));
                Count prior = plex.get(key);
                if (prior != null) prior.plays = Math.max(prior.plays, number(row, "plays"));
                else
                    plex.put(
                            key,
                            new Count(
                                    archive.getOrDefault(
                                            key,
                                            new Music(
                                                    null,
                                                    null,
                                                    "",
                                                    "Unknown artist",
                                                    "Unknown release",
                                                    "Unknown track (" + key.guid() + ")",
                                                    null,
                                                    false)),
                                    number(row, "plays")));
            }
        }
        var totals = new HashMap<String, Count>();
        // Use unique exact artist/title matches for album rankings, without creating a media link.
        var groups = new HashMap<String, String>();
        for (var music : local.values())
            groups.merge(
                    normal(music.artist()) + "|" + normal(music.album()),
                    music.groupId(),
                    (a, b) -> a.equals(b) ? a : "");
        for (var row :
                rows(
                        c,
                        "SELECT track_id,max(artist) AS artist,max(album) AS album,max(title) AS"
                                + " title,count(*) AS plays FROM listen WHERE listener=?"
                                + dated
                                + " GROUP BY track_id",
                        args)) {
            Music music =
                    local.getOrDefault(text(row, "track_id"), historical(row, names, displayNames));
            add(
                    totals,
                    kind,
                    music,
                    number(row, "plays"),
                    fromYear,
                    toYear,
                    groups,
                    text(row, "track_id"));
        }
        for (var entry : plex.entrySet()) {
            var count = entry.getValue();
            add(
                    totals,
                    kind,
                    count.music,
                    count.plays,
                    fromYear,
                    toYear,
                    groups,
                    entry.getKey().source() + "|" + entry.getKey().guid());
        }
        var items = new ArrayList<Map<String, Object>>();
        for (var count :
                totals.values().stream()
                        .sorted(
                                Comparator.<Count>comparingLong(x -> x.plays)
                                        .reversed()
                                        .thenComparing(
                                                x -> x.music.title(),
                                                String.CASE_INSENSITIVE_ORDER))
                        .limit(limit)
                        .toList()) {
            var m = count.music;
            var result = new LinkedHashMap<String, Object>();
            result.put(
                    "name",
                    switch (kind) {
                        case "artist" -> m.artist();
                        case "album" -> m.album();
                        default -> m.title();
                    });
            result.put("artist", m.artist());
            result.put("plays", count.plays);
            if (m.year() != null) result.put("releaseYear", m.year());
            if (kind.equals("artist") && !m.artistId().isBlank()) {
                if (!rows(
                                c,
                                "SELECT 1 FROM catalog_group g JOIN edition e ON e.group_id=g.id"
                                    + " JOIN track t ON t.edition_id=e.id WHERE g.artist_id=? AND"
                                    + " t.available=1 LIMIT 1",
                                m.artistId())
                        .isEmpty())
                    result.put("artistItem", Catalog.artistSummary(c, m.artistId()));
            } else if (kind.equals("album") && m.groupId() != null && !m.groupId().isBlank()) {
                var edition =
                        rows(
                                c,
                                """
                                SELECT e.id FROM edition e LEFT JOIN preference p ON p.group_id=e.group_id AND p.listener=?
                                WHERE e.group_id=? AND EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1)
                                ORDER BY CASE WHEN p.edition_id=e.id THEN 0 ELSE 1 END,e.created,e.id LIMIT 1
                                """,
                                user,
                                m.groupId());
                if (!edition.isEmpty())
                    result.put(
                            "albumItem",
                            Catalog.editions(c, "WHERE id=?", edition.getFirst().get("id"))
                                    .getFirst());
            } else if (kind.equals("track") && m.available() && m.trackId() != null)
                result.put(
                        "trackItem",
                        Catalog.songs(c, "WHERE t.id=? AND t.available=1", m.trackId()).getFirst());
            items.add(result);
        }
        return Map.of("listeningChart", Map.of("items", items, "period", period, "kind", kind));
    }

    private static Music historical(
            Map<String, Object> row, Map<String, String> names, Map<String, String> display) {
        String artist = text(row, "artist");
        String id = names.getOrDefault(normal(artist), "");
        return new Music(
                null,
                null,
                id,
                display.getOrDefault(id, artist.isBlank() ? "Unknown artist" : artist),
                fallback(text(row, "album"), "Unknown release"),
                fallback(text(row, "title"), "Unknown track"),
                year(row, "release_year"),
                false);
    }

    private static void add(
            Map<String, Count> totals,
            String kind,
            Music m,
            long plays,
            Integer from,
            Integer to,
            Map<String, String> groups,
            String historicalId) {
        if ((from != null && (m.year() == null || m.year() < from))
                || (to != null && (m.year() == null || m.year() > to))) return;
        String albumKey = normal(m.artist()) + "|" + normal(m.album());
        String group = m.groupId() == null ? groups.get(albumKey) : m.groupId();
        if (group != null && !group.isBlank() && m.groupId() == null)
            m =
                    new Music(
                            m.trackId(),
                            group,
                            m.artistId(),
                            m.artist(),
                            m.album(),
                            m.title(),
                            m.year(),
                            m.available());
        String key =
                switch (kind) {
                    case "artist" -> m.artistId().isBlank() ? normal(m.artist()) : m.artistId();
                    case "album" -> group == null || group.isBlank() ? albumKey : group;
                    default -> m.trackId() == null ? "history:" + historicalId : m.trackId();
                };
        Music music = m;
        totals.compute(
                key,
                (k, prior) -> {
                    if (prior == null) return new Count(music, plays);
                    prior.plays += plays;
                    if (!prior.music.available() && music.available()) prior.music = music;
                    return prior;
                });
    }

    private static String text(Map<String, Object> row, String field) {
        return Objects.toString(row.get(field), "");
    }

    private static String normal(String text) {
        return text.strip().toLowerCase(Locale.ROOT);
    }

    private static String fallback(String value, String fallback) {
        return value.isBlank() ? fallback : value;
    }

    private static long number(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number n ? n.longValue() : 0;
    }

    private static Integer year(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
    }
}
