package com.sidpatchy.sparrow.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;

final class ListenerLibrary {
    static Map<String,?> lifetime(Connection db, String user) throws SQLException {
        var result = one(db,"""
                WITH counts AS (
                   SELECT source,coalesce(guid,'event:' || source_id) AS guid,count(*) AS n FROM plex_event WHERE listener=? GROUP BY source,coalesce(guid,'event:' || source_id)
                  UNION ALL
                   SELECT source,coalesce(guid,'setting:' || source_id) AS guid,max(play_count) AS n FROM plex_setting WHERE listener=? AND item_type=10 GROUP BY source,coalesce(guid,'setting:' || source_id)
                ), tracks AS (SELECT source,guid,max(n) AS n FROM counts GROUP BY source,guid)
                SELECT (SELECT count(*) FROM listen WHERE listener=?) AS "serverPlays",
                       coalesce((SELECT sum(n) FROM tracks),0) AS "plexPlays",
                       (SELECT count(*) FROM plex_event WHERE listener=? AND played_at IS NOT NULL) AS "datedPlexPlays"
                """,user,user,user,user);
        result.putAll(one(db,"""
                SELECT coalesce(sum(CASE WHEN item_type=10 THEN skips ELSE 0 END),0) AS "plexSkips",
                coalesce(sum(CASE WHEN rating IS NOT NULL THEN 1 ELSE 0 END),0) AS "plexRatedItems",
                coalesce(sum(CASE WHEN item_type=10 AND resume_offset>0 THEN 1 ELSE 0 END),0) AS "plexResumeItems"
                FROM (SELECT item_type,max(skip_count) AS skips,max(rating) AS rating,max(resume_offset) AS resume_offset
                    FROM plex_setting WHERE listener=? AND item_type IN(8,9,10)
                    GROUP BY source,coalesce(guid,'setting:' || source_id),item_type) settings
                """,user));
        return Map.of("listeningStats",result);
    }

    static Map<String,Object> song(Connection db, String user, String id) throws SQLException {
        var song = Catalog.songs(db,"WHERE t.id=?",id).stream().findFirst().orElseThrow(() -> new Missing("Track not found"));
        var state = one(db,"""
                WITH counts AS (
                   SELECT h.source,h.guid,count(*) AS n,max(h.played_at) AS last_played FROM plex_event h JOIN plex_link l
                   ON l.source=h.source AND l.guid=h.guid WHERE h.listener=? AND l.track_id=? GROUP BY h.source,h.guid
                   UNION ALL
                   SELECT s.source,s.guid,max(s.play_count),max(s.last_played) FROM plex_setting s JOIN plex_link l
                   ON l.source=s.source AND l.guid=s.guid WHERE s.listener=? AND l.track_id=? GROUP BY s.source,s.guid
                ), plays AS (SELECT max(n) AS n,max(last_played) AS last_played FROM counts GROUP BY source,guid
                   UNION ALL SELECT count(*),max(played_at) FROM listen WHERE listener=? AND track_id=?)
                SELECT coalesce(sum(n),0) AS "playCount",max(last_played) AS played FROM plays
                """,user,id,user,id,user,id);
        if (state.get("played") instanceof Number time) state.put("played",java.time.Instant.ofEpochMilli(time.longValue()).toString());
        song.putAll(state);
        var ratings = rows(db,"""
                SELECT rating FROM plex_setting s JOIN plex_link l ON l.source=s.source AND l.guid=s.guid
                WHERE listener=? AND track_id=? AND rating IS NOT NULL ORDER BY s.source,s.source_id DESC LIMIT 1
                """,user,id);
        if (!ratings.isEmpty()) song.put("userRating",Math.round(((Number) ratings.getFirst().get("rating")).floatValue()/2));
        var skips=one(db,"""
                SELECT sum(skips) AS "sparrowSkipCount" FROM (
                    SELECT max(s.skip_count) AS skips FROM plex_setting s JOIN plex_link l ON l.source=s.source AND l.guid=s.guid
                    WHERE s.listener=? AND l.track_id=? GROUP BY s.source,s.guid
                ) counts
                """,user,id);
        song.putAll(skips);
        var resume=rows(db,"""
                SELECT s.resume_offset AS "sparrowResumeOffset" FROM plex_setting s JOIN plex_link l ON l.source=s.source AND l.guid=s.guid
                WHERE s.listener=? AND l.track_id=? AND s.resume_offset IS NOT NULL ORDER BY s.last_played DESC,s.source_id DESC LIMIT 1
                """,user,id);
        if(!resume.isEmpty())song.putAll(resume.getFirst());
        return song;
    }
    static Map<String, ?> review(Connection db, String user, int year) throws SQLException {
        var start = Year.of(year).atDay(1).atStartOfDay(ZoneOffset.UTC);
        long from = start.toInstant().toEpochMilli(), to = start.plusYears(1).toInstant().toEpochMilli();
        String plays = """
                WITH plays AS (
                  SELECT group_id,track_id,album,artist,title FROM listen WHERE listener=? AND played_at>=? AND played_at<?
                  UNION ALL
                  SELECT e.group_id,t.id,h.album,h.artist,h.title FROM plex_event h
                  LEFT JOIN plex_link l ON l.source=h.source AND l.guid=h.guid LEFT JOIN track t ON t.id=l.track_id
                  LEFT JOIN edition e ON e.id=t.edition_id WHERE h.listener=? AND h.played_at>=? AND h.played_at<?)
                """;
        Object[] args = {user, from, to, user, from, to};
        var albums = rows(db, plays + """
                SELECT group_id AS "groupId",album,count(*) AS plays FROM plays
                GROUP BY group_id,album,CASE WHEN group_id IS NULL THEN artist END ORDER BY plays DESC,album
                """, args);
        var artists = rows(db, plays + "SELECT artist,count(*) AS plays FROM plays GROUP BY artist ORDER BY plays DESC,artist", args);
        var tracks = rows(db, plays + """
                SELECT track_id AS "trackId",title,artist,count(*) AS plays FROM plays
                GROUP BY track_id,title,artist ORDER BY plays DESC,title
                """, args);
        return Map.of("yearInReview", Map.of("year", year, "album", albums, "artist", artists, "track", tracks));
    }

    static List<Map<String,Object>> playlists(Connection db, String user, String id) throws SQLException {
        return rows(db, """
                SELECT p.id,p.title AS name,p.listener AS owner,p.created,p.changed,
                    count(t.id) AS "songCount",coalesce(sum(t.seconds),0) AS duration FROM plex_playlist p
                LEFT JOIN plex_entry i ON i.playlist_id=p.id LEFT JOIN plex_link l ON l.source=p.source AND l.guid=i.guid
                LEFT JOIN track t ON t.id=l.track_id AND t.available=1
                WHERE p.listener=? AND (cast(? AS TEXT) IS NULL OR p.id=?)
                GROUP BY p.id,p.title,p.listener,p.created,p.changed ORDER BY p.title,p.id
                """, user,id,id);
    }

    static Map<String,Object> playlist(Connection db, String user, String id) throws SQLException {
        var playlist = playlists(db,user,id).stream().findFirst().orElseThrow(() -> new Missing("Playlist not found"));
        var entries = Catalog.songs(db, """
                JOIN plex_link l ON l.track_id=t.id JOIN plex_entry i ON i.guid=l.guid
                JOIN plex_playlist p ON p.id=i.playlist_id AND p.source=l.source
                WHERE p.listener=? AND p.id=? AND t.available=1 ORDER BY i.position
                """, user,id);
        playlist.put("readonly",true);
        playlist.put("entry",entries);
        return playlist;
    }

    static Map<String,?> archive(Connection db, String user, String type, int offset, int limit) throws SQLException {
        String sql = switch (type) {
            case "history" -> "SELECT source,source_id,raw_data FROM plex_event WHERE listener=? ORDER BY source,source_id";
            case "settings" -> "SELECT * FROM plex_setting WHERE listener=? ORDER BY source,source_id";
            case "playlists" -> "SELECT * FROM plex_playlist WHERE listener=? ORDER BY source,source_id";
            case "entries" -> """
                    SELECT e.* FROM plex_entry e JOIN plex_playlist p ON e.playlist_id=p.id
                    WHERE p.listener=? ORDER BY p.id,e.position
                    """;
            default -> throw new Missing("Unknown Plex archive type");
        };
        return Map.of("plexArchive",Map.of("record",rows(db,sql + " LIMIT ? OFFSET ?",user,limit,offset)));
    }
}
