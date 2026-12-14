package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

final class Playlists {
    static List<Map<String, Object>> summaries(Connection c, String user, String owner) throws SQLException {
        var lists = list(c, user, owner);
        for (var list : lists) {
            // Only fetch cover identifiers; loading every playlist's tracks and waveforms is expensive.
            var covers = rows(c, """
                    SELECT art.cover_id FROM (
                        SELECT track_id,position FROM playlist_entry WHERE playlist_id=?
                        UNION ALL
                        SELECT l.track_id,i.position FROM plex_entry i
                        JOIN plex_playlist p ON p.id=i.playlist_id JOIN plex_link l ON l.source=p.source AND l.guid=i.guid
                        WHERE i.playlist_id=? AND NOT EXISTS (SELECT 1 FROM playlist WHERE id=i.playlist_id)
                    ) entries JOIN track t ON t.id=entries.track_id
                    JOIN catalog_edition_art art ON art.edition_id=t.edition_id
                    WHERE t.available=1 AND art.cover_id IS NOT NULL
                    GROUP BY art.cover_id ORDER BY min(entries.position) LIMIT 4
                    """, list.get("id"), list.get("id"));
            list.put("sparrowCovers", covers.stream().map(row -> row.get("cover_id")).toList());
        }
        return lists;
    }

    static List<Map<String, Object>> list(Connection c, String user, String owner)
            throws SQLException {
        String viewer = user;
        if (owner != null) {
            Accounts.requireRole(c, user, "admin");
            Accounts.account(c, owner);
            viewer = owner;
        }
        var result = new ArrayList<Map<String, Object>>();
        for (var row :
                rows(
                        c,
                        """
                        SELECT p.id,p.name,p.listener AS owner,p.comment,p.shared,p.created,p.changed,
                        count(t.id) AS "songCount",coalesce(sum(t.seconds),0) AS duration FROM playlist p
                        LEFT JOIN playlist_entry i ON i.playlist_id=p.id LEFT JOIN track t ON t.id=i.track_id
                        WHERE p.deleted=0 AND (p.listener=? OR p.shared=1)
                        GROUP BY p.id,p.name,p.listener,p.comment,p.shared,p.created,p.changed ORDER BY p.name,p.id
                        """,
                        viewer)) {
            row.put("public", ((Number) row.remove("shared")).intValue() == 1);
            row.put("readonly", !user.equals(row.get("owner")));
            result.add(row);
        }
        for (var row : ListenerLibrary.playlists(c, viewer, null)) {
            if (rows(c, "SELECT id FROM playlist WHERE id=?", row.get("id")).isEmpty()) {
                row.put("readonly", !user.equals(viewer));
                row.put("public", false);
                result.add(row);
            }
        }
        result.sort(Comparator.comparing(m -> ((String) m.get("name")).toLowerCase(Locale.ROOT)));
        return result;
    }

    static Map<String, Object> get(Connection c, String user, String id) throws SQLException {
        var visible = list(c, user, null).stream().filter(m -> id.equals(m.get("id"))).findFirst();
        if (visible.isEmpty()
                && ((Number) Accounts.account(c, user).get("admin")).intValue() == 1) {
            var owner =
                    rows(
                            c,
                            "SELECT listener FROM playlist WHERE id=? AND deleted=0 UNION ALL"
                                + " SELECT listener FROM plex_playlist WHERE id=? AND NOT"
                                + " EXISTS(SELECT 1 FROM playlist WHERE id=?)",
                            id,
                            id,
                            id);
            if (!owner.isEmpty())
                visible =
                        list(c, user, (String) owner.getFirst().get("listener")).stream()
                                .filter(m -> id.equals(m.get("id")))
                                .findFirst();
        }
        var list = visible.orElseThrow(() -> new Missing("Playlist not found"));
        if (rows(c, "SELECT id FROM playlist WHERE id=?", id).isEmpty()) {
            var imported = ListenerLibrary.playlist(c, (String) list.get("owner"), id);
            imported.put("readonly", !user.equals(list.get("owner")));
            imported.put("public", false);
            return imported;
        }
        var tracks =
                Catalog.songs(
                        c,
                        "JOIN playlist_entry p ON p.track_id=t.id WHERE p.playlist_id=? ORDER BY"
                            + " p.position",
                        id);
        list.put("entry", tracks);
        return list;
    }

    private static void materialize(Connection c, String user, String id) throws SQLException {
        var existing = rows(c, "SELECT listener,deleted FROM playlist WHERE id=?", id);
        if (!existing.isEmpty()) {
            var row = existing.getFirst();
            if (!user.equals(row.get("listener")) || ((Number) row.get("deleted")).intValue() != 0)
                throw new ApiError(50, "Playlist not owned by listener");
            return;
        }
        var original = ListenerLibrary.playlist(c, user, id);
        update(
                c,
                "INSERT INTO playlist VALUES(?,?,?,?,0,?,?,0)",
                id,
                user,
                original.get("name"),
                "",
                original.get("created"),
                original.get("changed"));
        var linked =
                rows(
                        c,
                        """
                        SELECT l.track_id FROM plex_entry i JOIN plex_playlist p ON p.id=i.playlist_id
                        JOIN plex_link l ON l.source=p.source AND l.guid=i.guid JOIN track t ON t.id=l.track_id
                        WHERE p.id=? AND t.available=1 ORDER BY i.position
                        """,
                        id);
        replace(c, id, linked.stream().map(r -> (String) r.get("track_id")).toList());
    }

    private static void replace(Connection c, String id, List<String> songs) throws SQLException {
        for (String song : songs) one(c, "SELECT id FROM track WHERE id=?", song);
        update(c, "DELETE FROM playlist_entry WHERE playlist_id=?", id);
        for (int i = 0; i < songs.size(); i++)
            update(c, "INSERT INTO playlist_entry VALUES(?,?,?)", id, i, songs.get(i));
        update(c, "UPDATE playlist SET changed=? WHERE id=?", Instant.now().toString(), id);
    }

    static Map<String, ?> change(Connection c, String method, String user, Context ctx)
            throws SQLException {
        if (method.equals("createPlaylist")) {
            String id = param(ctx, "playlistId");
            if (id == null) {
                id = UUID.randomUUID().toString();
                String now = Instant.now().toString();
                update(
                        c,
                        "INSERT INTO playlist VALUES(?,?,?,?,0,?,?,0)",
                        id,
                        user,
                        required(ctx, "name"),
                        "",
                        now,
                        now);
            } else {
                materialize(c, user, id);
                if (param(ctx, "name") != null)
                    update(c, "UPDATE playlist SET name=? WHERE id=?", required(ctx, "name"), id);
            }
            replace(c, id, params(ctx, "songId"));
            return Map.of("playlist", get(c, user, id));
        }
        String id = required(ctx, method.equals("deletePlaylist") ? "id" : "playlistId");
        materialize(c, user, id);
        if (method.equals("deletePlaylist")) {
            update(c, "UPDATE playlist SET deleted=1 WHERE id=?", id);
            return Map.of();
        }
        if (param(ctx, "name") != null)
            update(c, "UPDATE playlist SET name=? WHERE id=?", required(ctx, "name"), id);
        if (param(ctx, "comment") != null)
            update(c, "UPDATE playlist SET comment=? WHERE id=?", param(ctx, "comment"), id);
        if (param(ctx, "public") != null)
            update(
                    c,
                    "UPDATE playlist SET shared=? WHERE id=?",
                    flag(ctx, "public", false) ? 1 : 0,
                    id);
        var songs =
                new ArrayList<>(
                        rows(
                                        c,
                                        "SELECT track_id FROM playlist_entry WHERE playlist_id=?"
                                            + " ORDER BY position",
                                        id)
                                .stream()
                                .map(r -> (String) r.get("track_id"))
                                .toList());
        var removals = new TreeSet<Integer>(Comparator.reverseOrder());
        for (String value : params(ctx, "songIndexToRemove"))
            try {
                int index = Integer.parseInt(value);
                if (index < 0 || index >= songs.size()) throw new NumberFormatException();
                removals.add(index);
            } catch (NumberFormatException e) {
                throw new ApiError(10, "Invalid songIndexToRemove");
            }
        for (int index : removals) songs.remove(index);
        songs.addAll(params(ctx, "songIdToAdd"));
        replace(c, id, songs);
        return Map.of();
    }
}
