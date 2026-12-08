package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/** Explicit, reversible display grouping; the importer continues to use original identities. */
final class ArtistMerge {
    static String primary(Connection c, String id) throws SQLException {
        return (String)
                one(c, "SELECT primary_id FROM artist_identity WHERE id=?", id).get("primary_id");
    }

    static Map<String, ?> get(Connection c, String id) throws SQLException {
        String primary = primary(c, id);
        return Map.of(
                "artistMerge",
                Map.of(
                        "artist", Catalog.artistSummary(c, primary),
                        "mergedArtists",
                                rows(
                                        c,
                                        """
                                        SELECT a.id,a.name FROM catalog_artist a JOIN artist_merge m ON m.artist_id=a.id
                                        WHERE m.primary_id=? ORDER BY lower(a.name),a.id
                                        """,
                                        primary)));
    }

    static Map<String, ?> handle(Database db, Context ctx, boolean write) throws SQLException {
        String id = required(ctx, "id");
        if (!write) return db.read(c -> get(c, id));
        MetadataEditor.requirePost(ctx);
        String merge = param(ctx, "mergeId");
        String separate = param(ctx, "separateId");
        if ((merge == null) == (separate == null))
            throw new ApiError(10, "Choose one artist to merge or separate");
        return db.write(c -> {
            if (!id.equals(primary(c, id)))
                throw new ApiError(10, "Reopen the primary artist before editing its merge");
            if (merge != null) {
                if (id.equals(merge)) throw new ApiError(10, "Cannot merge an artist with itself");
                String source = primary(c, merge);
                if (source.equals(id)) return get(c, id);
                if (!source.equals(merge))
                    throw new ApiError(10, "Choose a primary artist to merge");
                // Reparent the entire source group, keeping the mapping flat.
                update(c, "UPDATE artist_merge SET primary_id=? WHERE primary_id=?", id, source);
                update(c, "INSERT INTO artist_merge(artist_id,primary_id) VALUES(?,?)", source, id);
            } else {
                if (update(
                                c,
                                "DELETE FROM artist_merge WHERE artist_id=? AND primary_id=?",
                                separate,
                                id)
                        == 0)
                    throw new ApiError(10, "This artist is not merged into the primary artist");
            }
            MetadataEditor.changed(c);
            return get(c, id);
        });
    }
}
