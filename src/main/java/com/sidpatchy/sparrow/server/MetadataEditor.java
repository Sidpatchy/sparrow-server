package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Keep detected metadata and manual corrections independent. */
final class MetadataEditor {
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
        var fields = new LinkedHashMap<String, Object>();
        for (var entry : definition.fields().entrySet()) {
            var value = detected.get(entry.getValue());
            if (entry.getKey().equals("romanizedName"))
                value = ArtistNames.romanize((String) detected.get("name"));
            var field = new LinkedHashMap<String, String>();
            if (value != null) field.put("detected", value.toString());
            var overrides =
                    rows(
                            c,
                            "SELECT value FROM metadata_override WHERE scope=? AND entity_id=? AND"
                                    + " field=?",
                            scope,
                            id,
                            entry.getKey());
            if (!overrides.isEmpty())
                field.put("override", (String) overrides.getFirst().get("value"));
            fields.put(entry.getKey(), field);
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("scope", scope);
        metadata.put("id", id);
        metadata.put("fields", fields);
        if (scope.equals("artist")) {
            metadata.put(
                    "detectedPortrait",
                    !rows(
                                    c,
                                    "SELECT artist_id FROM artist_art WHERE artist_id=? UNION ALL"
                                        + " SELECT entity_id FROM detected_online_art WHERE"
                                        + " scope='artist' AND entity_id=?",
                                    id,
                                    id)
                            .isEmpty());
            metadata.put(
                    "overridePortrait",
                    !rows(c, "SELECT artist_id FROM artist_art_override WHERE artist_id=?", id)
                            .isEmpty());
        }
        if (scope.equals("artist") || scope.equals("edition")) {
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
            String value = pair.substring(split + 1).strip();
            if (field.equals("releaseTypes"))
                value =
                        Arrays.stream(value.split(";"))
                                .map(String::strip)
                                .filter(type -> !type.isEmpty())
                                .distinct()
                                .collect(java.util.stream.Collectors.joining(";"));
            if (!definition.fields().containsKey(field))
                throw new ApiError(10, "Unsupported metadata field");
            validate(field, value);
            fields.put(field, value);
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
            get(c, scope, id);
            if (artworkOption != null
                    && rows(
                                    c,
                                    "SELECT id FROM artwork_option WHERE id=? AND scope=? AND"
                                        + " entity_id=?",
                                    artworkOption,
                                    scope,
                                    id)
                            .isEmpty()) throw new ApiError(10, "Unknown artwork option");
            for (String field : reverts)
                update(
                        c,
                        "DELETE FROM metadata_override WHERE scope=? AND entity_id=? AND field=?",
                        scope,
                        id,
                        field);
            for (var entry : fields.entrySet())
                update(
                        c,
                        """
                        INSERT INTO metadata_override(scope,entity_id,field,value) VALUES(?,?,?,?)
                        ON CONFLICT(scope,entity_id,field) DO UPDATE SET value=excluded.value
                        """,
                        scope,
                        id,
                        entry.getKey(),
                        entry.getValue());
            if (revertPortrait) update(c, "DELETE FROM artist_art_override WHERE artist_id=?", id);
            if (revertArtwork || revertPortrait || artwork != null)
                update(
                        c,
                        "DELETE FROM metadata_override WHERE scope=? AND entity_id=? AND"
                            + " field='artwork'",
                        scope,
                        id);
            if (artworkOption != null) {
                if (scope.equals("artist"))
                    update(c, "DELETE FROM artist_art_override WHERE artist_id=?", id);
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
            if (artwork != null)
                update(
                        c,
                        """
                        INSERT INTO artist_art_override(artist_id,mime,image,revision) VALUES(?,?,?,?)
                        ON CONFLICT(artist_id) DO UPDATE SET mime=excluded.mime,image=excluded.image,revision=excluded.revision
                        """,
                        id,
                        artwork.mime(),
                        artwork.bytes(),
                        artwork.revision());
            changed(c);
            return get(c, scope, id);
        });
    }

    private static CoverArt decodePortrait(String value) {
        try {
            if (value.length() > 8 * 1024 * 1024) throw new IllegalArgumentException();
            var art = CoverArt.identify(Base64.getDecoder().decode(value));
            if (art == null) throw new IllegalArgumentException();
            return art.thumbnail(1200);
        } catch (IllegalArgumentException | IOException e) {
            throw new ApiError(10, "Invalid or oversized artist image");
        }
    }

    private static void validate(String field, String value) {
        if (value.length() > 4096 || value.indexOf('\0') >= 0)
            throw new ApiError(10, "Invalid metadata value");
        if (Set.of("name", "title", "artist", "label", "romanizedName").contains(field) && value.isBlank())
            throw new ApiError(10, "This field cannot be blank");
        if (Set.of("year", "originalYear", "disc", "position").contains(field)) {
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
