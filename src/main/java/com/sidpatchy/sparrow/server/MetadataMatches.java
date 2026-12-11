package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Recognition.*;
import static com.sidpatchy.sparrow.server.Server.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import io.javalin.http.Context;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** User-confirmed provider links are catalog overlays, never new local catalog identities. */
final class MetadataMatches {
    private static final ObjectWriter PREVIEW_JSON = Responses.JSON.writer()
            .with(JsonNodeFeature.WRITE_PROPERTIES_SORTED);

    private record Target(String scope, String id, String group, int versions, List<LocalTrack> tracks) {}
    private record LocalTrack(String id, String title, String taggedTitle, int disc, int position, int duration,
                              String path, boolean pinned) {}
    private record RemoteTrack(String id, String recording, String title, String artist,
                               int disc, int position, int duration) {}
    private record Preview(Map<String, Object> candidate, List<RemoteTrack> tracks,
                           Map<LocalTrack, RemoteTrack> changes, int unmatched, int pinned, String token) {}

    private static String kind(String scope) {
        return switch (scope) {
            case "artist" -> "artist";
            case "edition" -> "release";
            case "track" -> "recording";
            default -> throw new ApiError(10, "Choose an album, artist, or track");
        };
    }

    static Map<String, Object> search(Database db, Context ctx) throws Exception {
        String scope = required(ctx, "scope");
        String id = required(ctx, "id");
        String kind = kind(scope);
        db.read(c -> target(c, scope, id));
        String title = required(ctx, "title").strip();
        String artist = Objects.toString(param(ctx, "artist"), "").strip();
        if (title.length() > 256 || artist.length() > 256) throw new ApiError(10, "Search text is too long");
        var provider = Recognition.configured(db);
        String exact = musicBrainzId(title, kind);
        if (exact != null) return Map.of("metadataMatches", List.of(describe(scope, detail(provider, scope, exact))));
        String query = kind + ":\"" + escaped(title) + "\"";
        if (!kind.equals("artist") && !artist.isBlank()) query += " AND artist:\"" + escaped(artist) + "\"";
        String group = kind.equals("release") && title.matches("^https?://(?:www\\.)?musicbrainz\\.org/release-group/.*")
                ? musicBrainzId(title, "release-group") : null;
        var found = request(provider, "/" + kind + "?fmt=json&limit=20&"
                + (group == null ? "query=" + enc(query) : "release-group=" + group));
        var results = new ArrayList<Map<String, Object>>();
        for (var item : found.path(kind.equals("release") ? "releases" : kind + "s"))
            if (uuid(item.path("id").asText()) != null && results.size() < 20) results.add(describe(scope, item));
        return Map.of("metadataMatches", results);
    }

    static Map<String, Object> preview(Database db, Context ctx) throws Exception {
        String scope = required(ctx, "scope");
        String id = required(ctx, "id");
        var target = db.read(c -> target(c, scope, id));
        String matchId = requiredMatch(ctx);
        var record = detail(Recognition.configured(db), scope, matchId);
        var preview = preview(target, record);
        var changes = preview.changes().entrySet().stream().map(entry -> Map.of(
                "id", entry.getKey().id(), "before", entry.getKey().title(),
                "after", entry.getValue().title(), "disc", entry.getValue().disc(),
                "position", entry.getValue().position())).toList();
        var tracks = preview.tracks().stream().map(track -> Map.of(
                "title", track.title(), "disc", track.disc(), "position", track.position(),
                "duration", track.duration())).toList();
        return Map.of("metadataMatchPreview", Map.of(
                "candidate", preview.candidate(), "tracks", tracks, "changes", changes,
                "unmatched", preview.unmatched(), "pinned", preview.pinned(),
                "versions", target.versions(), "token", preview.token()));
    }

    static Map<String, Object> set(Database db, Context ctx, LibraryScan scanner) throws Exception {
        MetadataEditor.requirePost(ctx);
        String scope = required(ctx, "scope");
        String id = required(ctx, "id");
        boolean remove = "true".equals(param(ctx, "remove"));
        var before = db.read(c -> target(c, scope, id));
        JsonNode record = remove ? null : detail(Recognition.configured(db), scope, requiredMatch(ctx));
        String token = remove ? null : required(ctx, "token");
        var local = new LinkedHashMap<String, EditionImporter.LocalTags>();
        if (remove) {
            for (var track : before.tracks()) {
                try {
                    local.put(track.id(), EditionImporter.localTags(Path.of(track.path())));
                } catch (Exception ignored) {
                    // Missing or unreadable media retains its indexed values.
                }
            }
        }
        synchronized (scanner) {
            if (Boolean.TRUE.equals(scanner.status().get("scanning")))
                throw new ApiError(10, "Wait for the current scan or metadata refresh to finish, then try again");
            return db.write(c -> {
                var target = target(c, scope, id);
                if (remove) {
                    if (!before.equals(target)) throw new ApiError(10, "The library changed. Try removing the match again.");
                    remove(c, target, local);
                } else {
                    var preview = preview(target, record);
                    if (!preview.token().equals(token))
                        throw new ApiError(10, "The match preview changed. Review it again before applying.");
                    apply(c, target, record, preview);
                }
                if (!scope.equals("track")) clearUnselectedArtwork(c, scope, id);
                MetadataEditor.changed(c);
                return MetadataEditor.get(c, scope, id);
            });
        }
    }

    private static Target target(Connection c, String scope, String id) throws SQLException {
        return switch (kind(scope)) {
            case "release" -> {
                String group = (String) one(c, "SELECT group_id FROM edition WHERE id=?", id).get("group_id");
                yield new Target(scope, id, group, MetadataEditor.versions(c, group), tracks(c, "t.edition_id=?", id));
            }
            case "recording" -> {
                var tracks = tracks(c, "t.id=?", id);
                if (tracks.isEmpty()) throw new Missing("Track not found");
                yield new Target(scope, id, null, 0, tracks);
            }
            default -> {
                one(c, "SELECT id FROM artist WHERE id=?", id);
                yield new Target(scope, id, null, 0, List.of());
            }
        };
    }

    private static List<LocalTrack> tracks(Connection c, String where, String id) throws SQLException {
        return rows(c, """
                SELECT t.id,t.title,raw.title AS tagged_title,t.disc,t.position,t.seconds,t.path,
                    CASE WHEN EXISTS(SELECT 1 FROM metadata_match m WHERE m.scope='track' AND
                        m.entity_id=t.id AND m.field='mbid' AND m.source='track') THEN 1 ELSE 0 END AS pinned
                FROM catalog_track t JOIN track raw ON raw.id=t.id WHERE t.available=1 AND
                """ + where + " ORDER BY t.disc,t.position,t.id", id).stream().map(t ->
                new LocalTrack((String) t.get("id"), (String) t.get("title"), (String) t.get("tagged_title"),
                        number(t, "disc"), number(t, "position"), number(t, "seconds"),
                        (String) t.get("path"), number(t, "pinned") != 0)).toList();
    }

    private static int number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).intValue();
    }

    private static String uuid(String value) {
        try {
            String id = UUID.fromString(value).toString();
            return id.equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String musicBrainzId(String text, String kind) {
        return uuid(text.replaceFirst("^https?://(?:www\\.)?musicbrainz\\.org/" + kind + "/", "")
                .replaceFirst("/$", ""));
    }

    private static String requiredMatch(Context ctx) {
        String match = uuid(required(ctx, "matchId"));
        if (match == null) throw new ApiError(10, "Invalid MusicBrainz ID");
        return match;
    }

    private static JsonNode request(Recognition provider, String route) throws InterruptedException {
        try {
            return provider.musicbrainz(route);
        } catch (IOException e) {
            throw new ApiError(0, "MusicBrainz is unavailable. Try again in a moment.");
        }
    }

    private static JsonNode detail(Recognition provider, String scope, String matchId) throws InterruptedException {
        String kind = kind(scope);
        String includes = switch (kind) {
            case "release" -> "&inc=recordings+artist-credits+release-groups+labels";
            case "recording" -> "&inc=artist-credits";
            default -> "";
        };
        var record = request(provider, "/" + kind + "/" + matchId + "?fmt=json" + includes);
        if (!matchId.equals(uuid(record.path("id").asText())))
            throw new ApiError(70, "MusicBrainz record not found");
        return record;
    }

    private static Map<String, Object> describe(String scope, JsonNode item) {
        var result = new LinkedHashMap<String, Object>();
        result.put("id", uuid(item.path("id").asText()));
        result.put("title", item.path(scope.equals("artist") ? "name" : "title").asText("Unknown"));
        result.put("artist", credit(item, ""));
        result.put("date", item.path("date").asText(item.path("first-release-date").asText("")));
        result.put("country", item.path("country").asText(item.path("area").path("name").asText("")));
        result.put("disambiguation", item.path("disambiguation").asText(""));
        result.put("label", item.path("label-info").path(0).path("label").path("name").asText(""));
        result.put("format", item.path("media").path(0).path("format").asText(""));
        result.put("discs", item.path("media").size());
        int count = item.path("track-count").asInt();
        if (count == 0) for (var disc : item.path("media"))
            count += disc.path("track-count").asInt(disc.path("tracks").size());
        result.put("trackCount", count);
        result.put("duration", item.path("length").asInt() / 1000);
        return result;
    }

    private static Preview preview(Target target, JsonNode record) throws SQLException {
        var candidate = describe(target.scope(), record);
        var tracks = new ArrayList<RemoteTrack>();
        if (target.scope().equals("edition"))
            for (var medium : record.path("media")) {
                int disc = medium.path("position").asInt();
                for (var track : medium.path("tracks")) {
                    String id = uuid(track.path("id").asText());
                    String recording = uuid(track.path("recording").path("id").asText());
                    int position = track.path("position").asInt();
                    if (id != null && recording != null && disc > 0 && position > 0 && tracks.size() < 1000)
                        tracks.add(new RemoteTrack(id, recording, track.path("title").asText(""),
                                credit(track, credit(track.path("recording"), credit(record, ""))),
                                disc, position, track.path("length").asInt(track.path("recording").path("length").asInt()) / 1000));
                }
            }
        var matches = new LinkedHashMap<LocalTrack, RemoteTrack>();
        int pinned = 0;
        if (target.scope().equals("edition"))
            for (var local : target.tracks()) {
                if (local.pinned()) {
                    pinned++;
                    continue;
                }
                var slots = tracks.stream().filter(t -> t.disc() == local.disc()
                        && t.position() == local.position() && compatible(local, t)).toList();
                if (slots.size() != 1)
                    slots = tracks.stream().filter(t -> sameTitle(local, t) && compatible(local, t)).toList();
                if (slots.size() == 1) matches.put(local, slots.getFirst());
            }
        var used = new HashMap<String, Integer>();
        for (var track : matches.values()) used.merge(track.id(), 1, Integer::sum);
        matches.values().removeIf(track -> used.get(track.id()) > 1);
        int unmatched = target.scope().equals("edition") ? target.tracks().size() - pinned - matches.size() : 0;
        // MusicBrainz can return the same object with its fields in a different order.
        try {
            String token = Accounts.hash(PREVIEW_JSON.writeValueAsString(List.of(target, record)));
            return new Preview(candidate, tracks, matches, unmatched, pinned, token);
        } catch (JsonProcessingException e) {
            throw new SQLException("Could not encode the match preview", e);
        }
    }

    private static boolean sameTitle(LocalTrack local, RemoteTrack track) {
        String online = normalized(track.title());
        return normalized(local.title()).equals(online) || normalized(local.taggedTitle()).equals(online);
    }

    private static boolean compatible(LocalTrack local, RemoteTrack track) {
        return local.duration() > 0 && track.duration() > 0
                ? Math.abs(local.duration() - track.duration()) <= 6 : sameTitle(local, track);
    }

    private static void apply(Connection c, Target target, JsonNode record, Preview preview) throws SQLException {
        var values = new LinkedHashMap<String, String>();
        values.put("mbid", record.path("id").asText());
        String source = target.scope();
        switch (target.scope()) {
            case "artist" -> put(values, "name", record.path("name").asText());
            case "track" -> {
                put(values, "title", record.path("title").asText());
                put(values, "artist", credit(record, ""));
                values.put("releaseTrackId", "");
            }
            default -> {
                source = "edition:" + target.id();
                put(values, "year", year(record.path("date").asText()));
                var group = record.path("release-group");
                String groupId = uuid(group.path("id").asText());
                if (groupId == null) throw new ApiError(10, "MusicBrainz release is missing its album group");
                var shared = new LinkedHashMap<String, String>();
                shared.put("mbid", groupId);
                put(shared, "title", group.path("title").asText(record.path("title").asText()));
                put(shared, "originalYear", year(group.path("first-release-date").asText()));
                var types = new LinkedHashSet<String>();
                if (group.path("primary-type").isTextual()) types.add(group.path("primary-type").asText());
                for (var type : group.path("secondary-types")) if (type.isTextual()) types.add(type.asText());
                put(shared, "releaseTypes", String.join(";", types));
                String artist = credit(record, "");
                var credits = record.path("artist-credit");
                if (!artist.isBlank()) shared.put("albumArtistId", MetadataEditor.artistId(c, artist,
                        credits.size() == 1 ? uuid(credits.get(0).path("artist").path("id").asText()) : null));
                replace(c, "release", target.group(), source, shared);
                update(c, "DELETE FROM metadata_match WHERE scope='track' AND source=?", source);
                for (var item : preview.changes().entrySet()) {
                    var track = item.getValue();
                    var fields = new LinkedHashMap<String, String>();
                    fields.put("mbid", track.recording());
                    fields.put("releaseTrackId", track.id());
                    fields.put("disc", Integer.toString(track.disc()));
                    fields.put("position", Integer.toString(track.position()));
                    put(fields, "title", track.title());
                    put(fields, "artist", track.artist());
                    replace(c, "track", item.getKey().id(), source, fields);
                }
            }
        }
        replace(c, target.scope(), target.id(), source, values);
    }

    private static void remove(Connection c, Target target, Map<String, EditionImporter.LocalTags> local) throws SQLException {
        var fields = new LinkedHashMap<String, String>();
        fields.put("mbid", "");
        String source = target.scope();
        if (source.equals("track")) fields.putAll(localTrack(local.get(target.id())));
        if (source.equals("edition")) {
            source = "edition:" + target.id();
            var shared = new LinkedHashMap<String, String>();
            shared.put("mbid", "");
            shared.put("releaseTypes", "");
            var first = local.values().stream().findFirst().orElse(null);
            if (first != null) {
                put(shared, "title", first.album());
                var artists = local.values().stream().map(EditionImporter.LocalTags::albumArtist)
                        .filter(Objects::nonNull).distinct().toList();
                if (artists.isEmpty()) artists = local.values().stream().map(EditionImporter.LocalTags::artist)
                        .filter(Objects::nonNull).distinct().toList();
                if (artists.size() == 1 && !artists.getFirst().isBlank())
                    shared.put("albumArtistId", MetadataEditor.artistId(c, artists.getFirst(), null));
                shared.put("originalYear", Objects.toString(first.originalYear(), ""));
                fields.put("year", Objects.toString(first.year(), ""));
            }
            replace(c, "release", target.group(), source, shared);
            update(c, "DELETE FROM metadata_match WHERE scope='track' AND source=?", source);
            for (var track : target.tracks()) if (!track.pinned())
                replace(c, "track", track.id(), source, localTrack(local.get(track.id())));
        }
        replace(c, target.scope(), target.id(), source, fields);
    }

    private static Map<String, String> localTrack(EditionImporter.LocalTags tags) {
        var values = new LinkedHashMap<String, String>();
        values.put("mbid", "");
        values.put("releaseTrackId", "");
        if (tags != null) {
            put(values, "title", tags.title());
            put(values, "artist", tags.artist());
            put(values, "disc", Objects.toString(tags.disc(), ""));
            put(values, "position", Objects.toString(tags.position(), ""));
        }
        return values;
    }

    private static String year(String date) {
        return date.matches("[0-9]{4}.*") ? date.substring(0, 4) : null;
    }

    private static void put(Map<String, String> values, String field, String value) {
        if (value == null || value.isBlank()) return;
        String clean = value.strip();
        values.put(field, clean.substring(0, Math.min(4096, clean.length())));
    }

    private static void replace(Connection c, String scope, String id, String source,
                                Map<String, String> values) throws SQLException {
        update(c, "DELETE FROM metadata_match WHERE scope=? AND entity_id=?", scope, id);
        for (var field : values.entrySet())
            update(c, "INSERT INTO metadata_match(scope,entity_id,field,value,source) VALUES(?,?,?,?,?)",
                    scope, id, field.getKey(), field.getValue(), source);
    }

    private static void clearUnselectedArtwork(Connection c, String scope, String id) throws SQLException {
        update(c, """
                DELETE FROM artwork_option WHERE scope=? AND entity_id=? AND NOT EXISTS(
                    SELECT 1 FROM metadata_override m WHERE m.scope=artwork_option.scope
                    AND m.entity_id=artwork_option.entity_id AND m.field='artwork' AND m.value=artwork_option.id)
                """, scope, id);
    }
}
