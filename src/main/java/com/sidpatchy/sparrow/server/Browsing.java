package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

final class Browsing {
    static Map<String, Object> directory(Map<String, Object> album) {
        var item = new LinkedHashMap<>(album);
        item.put("title", item.remove("name"));
        item.put("parent", item.get("artistId"));
        item.put("isDir", true);
        item.put("mediaType", "album");
        return item;
    }

    static List<Map<String, Object>> directories(List<Map<String, Object>> albums) {
        return albums.stream().map(Browsing::directory).toList();
    }

    static Map<String, ?> indexes(Connection c, Context ctx) throws SQLException {
        long modified =
                ((Number) one(c, "SELECT modified FROM catalog_state").get("modified")).longValue();
        var result = new LinkedHashMap<String, Object>();
        result.put("lastModified", modified);
        result.put("ignoredArticles", "");
        if (position(ctx, "ifModifiedSince", 0L) < modified
                || param(ctx, "ifModifiedSince") == null)
            result.put("index", Catalog.artists(c).get("index"));
        return Map.of("indexes", result);
    }

    static Map<String, ?> musicDirectory(Connection c, String id) throws SQLException {
        var artist =
                rows(
                        c,
                        "SELECT id,name FROM catalog_artist WHERE id=(SELECT primary_id FROM"
                            + " artist_identity WHERE id=?)",
                        id);
        if (!artist.isEmpty()) {
            var result = artist.getFirst();
            result.put(
                    "child",
                    directories(
                            Catalog.editions(
                                    c,
                                    "WHERE \"artistId\"=? AND \"songCount\">0 ORDER BY"
                                            + " year,name,id",
                                    result.get("id"))));
            return Map.of("directory", result);
        }
        var album = Catalog.album(c, id);
        return Map.of(
                "directory",
                Map.of(
                        "id",
                        id,
                        "name",
                        album.get("name"),
                        "parent",
                        album.get("artistId"),
                        "child",
                        album.get("song")));
    }

    static Map<String, ?> genres(Connection c) throws SQLException {
        return Map.of(
                "genres",
                Map.of(
                        "genre",
                        rows(
                                c,
                                """
                                SELECT genre AS value,count(*) AS "songCount",count(DISTINCT edition_id) AS "albumCount"
                                 FROM catalog_track WHERE available=1 AND genre IS NOT NULL AND genre<>'' GROUP BY genre ORDER BY lower(genre),genre
                                """)));
    }

    static Map<String, ?> legacySearch(Connection c, Context ctx) throws SQLException {
        var where = new StringBuilder("WHERE t.available=1");
        var args = new ArrayList<Object>();
        for (String field : List.of("artist", "album", "title", "any"))
            if (param(ctx, field) != null) {
                String column =
                        switch (field) {
                            case "artist" ->
                                    "t.artist || ' ' || (SELECT artist FROM track WHERE id=t.id)";
                            case "album" -> "g.title";
                            case "title" -> "t.title";
                            default ->
                                    "t.artist || ' ' || (SELECT artist FROM track WHERE id=t.id) ||"
                                        + " ' ' || g.title || ' ' || t.title";
                        };
                where.append(" AND lower(").append(column).append(") LIKE lower(?) ESCAPE '!'");
                args.add(
                        "%"
                                + param(ctx, field)
                                        .replace("!", "!!")
                                        .replace("%", "!%")
                                        .replace("_", "!_")
                                + "%");
            }
        if (param(ctx, "newerThan") != null) {
            where.append(" AND e.created>=?");
            args.add(java.time.Instant.ofEpochMilli(position(ctx, "newerThan", null)).toString());
        }
        long total =
                ((Number)
                                one(
                                                c,
                                                "SELECT count(*) AS n FROM catalog_track t JOIN"
                                                        + " edition e ON e.id=t.edition_id JOIN"
                                                        + " catalog_group g ON g.id=e.group_id "
                                                        + where,
                                                args.toArray())
                                        .get("n"))
                        .longValue();
        int offset = integer(ctx, "offset", 0, 0, Integer.MAX_VALUE);
        args.add(integer(ctx, "count", 20, 0, 500));
        args.add(offset);
        return Map.of(
                "searchResult",
                Map.of(
                        "offset",
                        offset,
                        "totalHits",
                        total,
                        "match",
                        Catalog.songs(
                                c,
                                where + " ORDER BY t.title,t.id LIMIT ? OFFSET ?",
                                args.toArray())));
    }

    static Map<String, ?> songs(Connection c, Context ctx, boolean random) throws SQLException {
        var sql = new StringBuilder("WHERE t.available=1");
        var args = new ArrayList<Object>();
        String genre = random ? param(ctx, "genre") : required(ctx, "genre");
        if (genre != null) {
            sql.append(" AND lower(t.genre)=lower(?)");
            args.add(genre);
        }
        if (random) {
            for (String name : List.of("fromYear", "toYear"))
                if (param(ctx, name) != null) {
                    sql.append(
                            name.equals("fromYear")
                                    ? " AND coalesce(g.display_year,g.original_year,e.edition_year)>=?"
                                    : " AND coalesce(g.display_year,g.original_year,e.edition_year)<=?");
                    args.add(integer(ctx, name, null, 0, 9999));
                }
            sql.append(" ORDER BY random() LIMIT ?");
            args.add(integer(ctx, "size", 10, 0, 500));
        } else {
            sql.append(" ORDER BY t.title,t.id LIMIT ? OFFSET ?");
            args.add(integer(ctx, "count", 10, 0, 500));
            args.add(integer(ctx, "offset", 0, 0, Integer.MAX_VALUE));
        }
        return Map.of(
                random ? "randomSongs" : "songsByGenre",
                Map.of("song", Catalog.songs(c, sql.toString(), args.toArray())));
    }

    static String artistId(Connection c, String id) throws SQLException {
        return (String)
                one(
                                c,
                                """
                                 SELECT primary_id AS id FROM artist_identity WHERE id=? UNION ALL
                                 SELECT g.artist_id FROM edition e JOIN catalog_group g ON g.id=e.group_id WHERE e.id=? UNION ALL
                                 SELECT g.artist_id FROM track t JOIN edition e ON e.id=t.edition_id JOIN catalog_group g ON g.id=e.group_id WHERE t.id=?
                                """,
                                id,
                                id,
                                id)
                        .get("id");
    }

    static Map<String, ?> info(Connection c, String method, Context ctx) throws SQLException {
        String id = required(ctx, "id");
        if (method.startsWith("getAlbum")) {
            var album =
                    one(
                            c,
                            "SELECT release_mbid FROM catalog_edition WHERE id=? OR id=(SELECT edition_id"
                                    + " FROM track WHERE id=?)",
                            id,
                            id);
            var result = new LinkedHashMap<String, Object>();
            if (album.containsKey("release_mbid"))
                result.put("musicBrainzId", album.get("release_mbid"));
            return Map.of("albumInfo", result);
        }
        String artistId = artistId(c, id);
        var artist = one(c, "SELECT musicbrainz_id FROM artist WHERE id=?", artistId);
        var result = new LinkedHashMap<String, Object>();
        if (artist.containsKey("musicbrainz_id"))
            result.put("musicBrainzId", artist.get("musicbrainz_id"));
        result.put(
                "similarArtist",
                Sonic.similarArtists(c, artistId, integer(ctx, "count", 20, 0, 500)));
        return Map.of(method.endsWith("2") ? "artistInfo2" : "artistInfo", result);
    }

    static Map<String, ?> related(Connection c, String method, Context ctx) throws SQLException {
        int count = integer(ctx, "count", 50, 0, 500);
        String id = param(ctx, "id");
        if (method.equals("getTopSongs")) {
            String artist =
                    id == null
                            ? (String)
                                    one(
                                                    c,
                                                    "SELECT i.primary_id AS id FROM catalog_artist"
                                                        + " a JOIN artist_identity i ON i.id=a.id"
                                                        + " WHERE lower(a.name)=lower(?) ORDER BY"
                                                        + " i.primary_id LIMIT 1",
                                                    required(ctx, "artist"))
                                            .get("id")
                            : artistId(c, id);
            var songs =
                    Catalog.songs(
                            c,
                            """
                            WHERE t.available=1 AND g.artist_id=? ORDER BY
                            (SELECT count(*) FROM edition_play l WHERE l.track_id=t.id) DESC,t.id LIMIT ?
                            """,
                            artist,
                            count);
            return Map.of("topSongs", Map.of("song", songs));
        }
        String artist = artistId(c, required(ctx, "id"));
        var seed =
                rows(
                        c,
                        """
                         SELECT t.id FROM track t JOIN edition e ON e.id=t.edition_id JOIN catalog_group g ON g.id=e.group_id
                        WHERE t.available=1 AND t.sonic_features IS NOT NULL AND g.artist_id=? ORDER BY CASE WHEN t.id=? THEN 0 ELSE 1 END,t.id LIMIT 1
                        """,
                        artist,
                        id);
        List<?> songs = List.of();
        if (!seed.isEmpty()) {
            var matches =
                    (List<?>)
                            Sonic.tracks(c, (String) seed.getFirst().get("id"), null, count)
                                    .get("sonicMatch");
            songs = matches.stream().map(m -> ((Map<?, ?>) m).get("entry")).toList();
        }
        return Map.of(
                method.endsWith("2") ? "similarSongs2" : "similarSongs", Map.of("song", songs));
    }
}
