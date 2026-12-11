package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Keep detected metadata and manual corrections independent. */
final class MetadataEditor {
    private static final int IMAGE_LIMIT = 12 * 1024 * 1024;
    private record Scope(String table, Map<String, String> fields) {}

    private static final Map<String, Scope> SCOPES =
            Map.of(
                    "artist", new Scope("artist", Map.of("name", "name", "romanizedName", "romanizedName")),
                    "release",
                            new Scope(
                                    "album_group",
                                    Map.of(
                                            "title",
                                            "title",
                                            "originalYear",
                                            "original_year",
                                            "albumArtist",
                                            "artist_id",
                                            "releaseTypes",
                                            "release_types")),
                    "edition",
                            new Scope("edition", Map.of("label", "label", "year", "edition_year")),
                    "track",
                            new Scope(
                                    "track",
                                    Map.of(
                                            "title",
                                            "title",
                                            "artist",
                                            "artist",
                                            "genre",
                                            "genre",
                                            "disc",
                                            "disc",
                                            "position",
                                            "position")));

    static Scope scope(String name) {
        var scope = SCOPES.get(name);
        if (scope == null) throw new ApiError(10, "Unknown metadata scope");
        return scope;
    }

    static Map<String, Object> get(Connection c, String scope, String id) throws SQLException {
        var definition = scope(scope);
        var detected = one(c, "SELECT * FROM " + definition.table() + " WHERE id=?", id);
        var matched = values(c, "metadata_match", scope, id);
        var overrides = values(c, "metadata_override", scope, id);
        var fields = new LinkedHashMap<String, Object>();
        for (var entry : definition.fields().entrySet()) {
            String key = entry.getKey();
            String stored = storedField(key);
            Object value = matched.containsKey(stored) ? matched.get(stored) : detected.get(entry.getValue());
            String override = overrides.get(stored);
            if (key.equals("romanizedName"))
                value = ArtistNames.romanize(matched.getOrDefault("name", (String) detected.get("name")));
            if (key.equals("albumArtist")) {
                value = artistName(c, (String) value);
                if (override != null) override = artistName(c, override);
            }
            var field = new LinkedHashMap<String, String>();
            if (value != null) field.put("detected", value.toString());
            if (override != null) field.put("override", override);
            fields.put(key, field);
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("scope", scope);
        metadata.put("id", id);
        metadata.put("fields", fields);
        if (scope.equals("track")) metadata.put("albumId", detected.get("edition_id"));
        String match = matched.getOrDefault("mbid", (String) detected.get(switch (scope) {
            case "artist" -> "musicbrainz_id";
            case "release" -> "release_group_mbid";
            case "edition" -> "release_mbid";
            default -> "recording_mbid";
        }));
        if (match != null && !match.isBlank()) metadata.put("matchId", match);
        metadata.put("matchStatus", matched.containsKey("mbid")
                ? (match.isBlank() ? "unmatched" : "manual")
                : (match == null || match.isBlank() ? "unknown" : "detected"));
        if (scope.equals("artist")) {
            metadata.put(
                    "detectedPortrait",
                    !rows(
                                    c,
                                    "SELECT artist_id FROM artist_art WHERE artist_id=? UNION ALL"
                                        + " SELECT entity_id FROM detected_online_art WHERE"
                                        + " scope='artist' AND entity_id=? AND priority<10000",
                                    id,
                                    id)
                            .isEmpty());
            metadata.put(
                    "overridePortrait",
                    !rows(c, "SELECT artist_id FROM artist_art_override WHERE artist_id=?", id)
                            .isEmpty());
        }
        if (scope.equals("artist") || scope.equals("edition")) {
            if (scope.equals("artist")) {
                var artist = Catalog.artistSummary(c, id);
                if (artist.containsKey("coverArt")) metadata.put("coverArt", artist.get("coverArt"));
                metadata.put("uploadedArtwork", metadata.get("overridePortrait"));
            } else {
                var covers = rows(c, "SELECT cover_id FROM catalog_edition_art WHERE edition_id=?", id);
                if (!covers.isEmpty()) metadata.put("coverArt", covers.getFirst().get("cover_id"));
                metadata.put("uploadedArtwork", !rows(c, "SELECT 1 FROM edition_art_override WHERE edition_id=?", id).isEmpty());
                metadata.put("groupId", detected.get("group_id"));
                metadata.put("versions", versions(c, (String) detected.get("group_id")));
            }
            var options =
                    rows(
                            c,
                            """
                            SELECT id,label,source,'option:' || id AS "coverArt"
                            FROM artwork_option WHERE scope=? AND entity_id=? ORDER BY priority,id
                            """,
                            scope,
                            id);
            metadata.put("artworkOptions", options);
            var selected =
                    rows(
                            c,
                            "SELECT id FROM selected_online_art WHERE scope=? AND entity_id=?",
                            scope,
                            id);
            if (!selected.isEmpty()) metadata.put("selectedArtwork", selected.getFirst().get("id"));
        }
        return Map.of("metadata", metadata);
    }

    static int versions(Connection c, String group) throws SQLException {
        return ((Number) one(c, "SELECT count(*) AS n FROM edition e WHERE group_id=? AND"
                + " EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1)", group).get("n")).intValue();
    }

    static Map<String, String> values(Connection c, String table, String scope, String id) throws SQLException {
        var values = new LinkedHashMap<String, String>();
        for (var row : rows(c, "SELECT field,value FROM " + table + " WHERE scope=? AND entity_id=?", scope, id))
            values.put((String) row.get("field"), (String) row.get("value"));
        return values;
    }

    private static String storedField(String field) {
        return field.equals("albumArtist") ? "albumArtistId" : field;
    }

    private static String artistName(Connection c, String id) throws SQLException {
        return (String) one(c, "SELECT a.name FROM artist_identity i JOIN catalog_artist a ON a.id=i.primary_id WHERE i.id=?", id).get("name");
    }

    static String artistId(Connection c, String name, String mbid) throws SQLException {
        var found = mbid == null ? List.<Map<String, Object>>of()
                : rows(c, "SELECT id FROM catalog_artist WHERE musicbrainz_id=? ORDER BY id LIMIT 1", mbid);
        if (found.isEmpty())
            found = rows(c, "SELECT id FROM catalog_artist WHERE lower(name)=lower(?)"
                    + " AND (cast(? AS TEXT) IS NULL OR musicbrainz_id IS NULL OR musicbrainz_id=?)"
                    + " ORDER BY id LIMIT 1", name, mbid, mbid);
        if (!found.isEmpty()) return (String) found.getFirst().get("id");
        String id = UUID.randomUUID().toString();
        update(c, "INSERT INTO artist(id,name,musicbrainz_id) VALUES(?,?,?)", id, name, mbid);
        return id;
    }

    static Map<String, Object> handle(Database db, Context ctx, boolean write) throws SQLException {
        String scope = required(ctx, "scope");
        String id = required(ctx, "id");
        if (!write) return db.read(c -> get(c, scope, id));
        requirePost(ctx);
        var definition = scope(scope);
        var fields = new LinkedHashMap<String, String>();
        for (String pair : params(ctx, "field")) {
            int split = pair.indexOf('=');
            if (split <= 0) throw new ApiError(10, "Expected field=value");
            String field = pair.substring(0, split);
            fields.put(field, checkedValue(definition, field, pair.substring(split + 1)));
        }
        var reverts = params(ctx, "revert");
        if (!definition.fields().keySet().containsAll(reverts))
            throw new ApiError(10, "Unsupported metadata field");
        String portrait = param(ctx, "portrait");
        boolean revertPortrait = "true".equals(param(ctx, "revertPortrait"));
        String artworkOption = param(ctx, "artworkOption");
        boolean revertArtwork = "true".equals(param(ctx, "revertArtwork"));
        if ((artworkOption != null || revertArtwork)
                && !Set.of("artist", "edition").contains(scope))
            throw new ApiError(10, "Artwork belongs to artists and editions");
        if ((portrait != null || revertPortrait) && !scope.equals("artist"))
            throw new ApiError(10, "Portraits belong to artists");
        CoverArt artwork = portrait == null ? null : decodePortrait(portrait);
        return db.write(c -> {
            one(c, "SELECT id FROM " + definition.table() + " WHERE id=?", id);
            if (artworkOption != null
                    && rows(
                                    c,
                                    "SELECT id FROM artwork_option WHERE id=? AND scope=? AND"
                                        + " entity_id=?",
                                    artworkOption,
                                    scope,
                                    id)
                            .isEmpty()) throw new ApiError(10, "Unknown artwork option");
            patch(c, scope, id, fields, reverts);
            if (revertPortrait) update(c, "DELETE FROM artist_art_override WHERE artist_id=?", id);
            if (revertArtwork || revertPortrait || artwork != null)
                update(
                        c,
                        "DELETE FROM metadata_override WHERE scope=? AND entity_id=? AND"
                            + " field='artwork'",
                        scope,
                        id);
            if (artworkOption != null || revertArtwork) clearUpload(c, scope, id);
            if (artworkOption != null) {
                update(
                        c,
                        """
                        INSERT INTO metadata_override(scope,entity_id,field,value) VALUES(?,?,'artwork',?)
                        ON CONFLICT(scope,entity_id,field) DO UPDATE SET value=excluded.value
                        """,
                        scope,
                        id,
                        artworkOption);
            }
            if (artwork != null) saveImage(c, scope, id, artwork);
            changed(c);
            return get(c, scope, id);
        });
    }

    private record Edit(String scope, String id, Map<String, String> fields, List<String> reverts) {}

    static Map<String, Object> batch(Database db, Context ctx) throws SQLException {
        requirePost(ctx);
        String json = required(ctx, "edits");
        if (json.length() > 256_000) throw new ApiError(10, "Too many metadata changes in one save");
        var edits = new ArrayList<Edit>();
        try {
            JsonNode input = Responses.JSON.readTree(json);
            if (!input.isArray() || input.isEmpty() || input.size() > 200)
                throw new ApiError(10, "Expected 1 to 200 edited items");
            var ids = new HashSet<List<String>>();
            for (var item : input) {
                String scope = item.path("scope").asText();
                String id = item.path("id").asText();
                var definition = scope(scope);
                if (id.isBlank() || !ids.add(List.of(scope, id)))
                    throw new ApiError(10, "Missing or duplicate item ID");
                var fields = new LinkedHashMap<String, String>();
                var values = item.path("fields");
                if (!values.isMissingNode() && !values.isObject()) throw new ApiError(10, "Expected metadata fields");
                for (var field : values.properties()) {
                    if (!field.getValue().isTextual()) throw new ApiError(10, "Expected text for " + field.getKey());
                    fields.put(field.getKey(), checkedValue(definition, field.getKey(), field.getValue().asText()));
                }
                var reverts = new ArrayList<String>();
                var revert = item.path("revert");
                if (!revert.isMissingNode() && !revert.isArray()) throw new ApiError(10, "Expected revert list");
                for (var field : revert) reverts.add(field.asText());
                if (!definition.fields().keySet().containsAll(reverts)) throw new ApiError(10, "Unsupported metadata field");
                edits.add(new Edit(scope, id, fields, reverts));
            }
        } catch (IOException e) {
            throw new ApiError(10, "Invalid metadata edits");
        }
        return db.write(c -> {
            var result = new ArrayList<>();
            for (var edit : edits) {
                one(c, "SELECT id FROM " + scope(edit.scope()).table() + " WHERE id=?", edit.id());
                patch(c, edit.scope(), edit.id(), edit.fields(), edit.reverts());
            }
            changed(c);
            for (var edit : edits) result.add(get(c, edit.scope(), edit.id()).get("metadata"));
            return Map.of("metadataBatch", result);
        });
    }

    private static String checkedValue(Scope definition, String field, String input) {
        if (!definition.fields().containsKey(field)) throw new ApiError(10, "Unsupported metadata field");
        String value = input.strip();
        if (field.equals("releaseTypes"))
            value = Arrays.stream(value.split(";")).map(String::strip).filter(type -> !type.isEmpty())
                    .distinct().collect(java.util.stream.Collectors.joining(";"));
        validate(field, value);
        return value;
    }

    private static void patch(Connection c, String scope, String id, Map<String, String> fields,
                              List<String> reverts) throws SQLException {
        for (String field : reverts)
            update(c, "DELETE FROM metadata_override WHERE scope=? AND entity_id=? AND field=?",
                    scope, id, storedField(field));
        for (var entry : fields.entrySet()) {
            String field = entry.getKey();
            String value = field.equals("albumArtist") ? artistId(c, entry.getValue(), null) : entry.getValue();
            update(c, """
                    INSERT INTO metadata_override(scope,entity_id,field,value) VALUES(?,?,?,?)
                    ON CONFLICT(scope,entity_id,field) DO UPDATE SET value=excluded.value
                    """, scope, id, storedField(field), value);
        }
    }

    static Map<String, Object> upload(Database db, Context ctx) throws SQLException {
        requirePost(ctx);
        String scope = required(ctx, "scope");
        String id = required(ctx, "id");
        if (!Set.of("artist", "edition").contains(scope)) throw new ApiError(10, "Choose an album or artist image");
        if (!"application/octet-stream".equals(ctx.contentType())) throw new ApiError(10, "Expected image bytes");
        CoverArt image;
        try {
            if (ctx.req().getContentLengthLong() > IMAGE_LIMIT) throw new ApiError(10, "Image must be 12 MB or smaller");
            byte[] bytes = ctx.req().getInputStream().readNBytes(IMAGE_LIMIT + 1);
            if (bytes.length > IMAGE_LIMIT) throw new ApiError(10, "Image must be 12 MB or smaller");
            image = checkedImage(bytes);
        } catch (IOException e) {
            throw new ApiError(10, "Could not read image. Choose a JPEG, PNG, or GIF.");
        }
        return db.write(c -> {
            one(c, "SELECT id FROM " + scope(scope).table() + " WHERE id=?", id);
            update(c, "DELETE FROM metadata_override WHERE scope=? AND entity_id=? AND field='artwork'", scope, id);
            saveImage(c, scope, id, image);
            changed(c);
            return get(c, scope, id);
        });
    }

    private static void clearUpload(Connection c, String scope, String id) throws SQLException {
        if (scope.equals("artist")) update(c, "DELETE FROM artist_art_override WHERE artist_id=?", id);
        else update(c, "DELETE FROM edition_art_override WHERE edition_id=?", id);
    }

    private static void saveImage(Connection c, String scope, String id, CoverArt image) throws SQLException {
        String table = scope.equals("artist") ? "artist_art_override" : "edition_art_override";
        String key = scope.equals("artist") ? "artist_id" : "edition_id";
        update(c, "INSERT INTO " + table + "(" + key + ",mime,image,revision) VALUES(?,?,?,?)"
                + " ON CONFLICT(" + key + ") DO UPDATE SET mime=excluded.mime,image=excluded.image,revision=excluded.revision",
                id, image.mime(), image.bytes(), image.revision());
    }

    private static CoverArt checkedImage(byte[] bytes) throws IOException {
        var art = CoverArt.identify(bytes);
        if (art == null) throw new IOException("Unsupported image");
        try (var input = javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
            var reader = javax.imageio.ImageIO.getImageReaders(input).next();
            try {
                reader.setInput(input);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width > 16_000 || height > 16_000 || (long) width * height > 100_000_000)
                    throw new IOException("Image dimensions are too large");
                if (Math.max(width, height) <= 1200) reader.read(0);
            } finally {
                reader.dispose();
            }
        }
        return art.thumbnail(1200, true);
    }

    private static CoverArt decodePortrait(String value) {
        try {
            if (value.length() > 8 * 1024 * 1024) throw new IllegalArgumentException();
            return checkedImage(Base64.getDecoder().decode(value));
        } catch (IllegalArgumentException | IOException e) {
            throw new ApiError(10, "Invalid or oversized artist image");
        }
    }

    private static void validate(String field, String value) {
        if (value.length() > 4096 || value.indexOf('\0') >= 0)
            throw new ApiError(10, "Invalid metadata value");
        if (Set.of("name", "title", "artist", "albumArtist", "label", "romanizedName").contains(field) && value.isBlank())
            throw new ApiError(10, "This field cannot be blank");
        if (Set.of("year", "originalYear", "disc", "position").contains(field)) {
            if (value.isEmpty() && Set.of("year", "originalYear").contains(field)) return;
            try {
                int number = Integer.parseInt(value);
                if (number < 1 || number > 9999) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new ApiError(10, "Expected a positive number for " + field);
            }
        }
    }

    static void changed(Connection c) throws SQLException {
        update(
                c,
                "UPDATE catalog_state SET revision=revision+1,modified=?",
                System.currentTimeMillis());
    }

    static void requirePost(Context ctx) {
        if (!ctx.method().name().equals("POST"))
            throw new ApiError(10, "Use POST to edit metadata");
    }
}
