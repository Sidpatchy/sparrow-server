package com.sidpatchy.sparrow.server;

import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;

import static com.sidpatchy.sparrow.server.Database.*;

/** Disposable compressed thumbnails, scoped to a single server catalog. */
final class ArtworkVariants {
    private static final long BUDGET = 64L * 1024 * 1024;
    private record Key(String id, int size, long revision) {}
    record Variant(CoverArt art, String etag) {}
    private record Source(Key key, Variant cached, CoverArt original) {}
    private final LinkedHashMap<Key, Variant> cache = new LinkedHashMap<>(128, .75f, true);
    private final Object[] locks = new Object[32];
    private long bytes;

    ArtworkVariants() {
        java.util.Arrays.setAll(locks, ignored -> new Object());
    }

    Variant get(Database db, String id, int size) throws SQLException, IOException {
        String entity = id.contains(":") ? id.split(":", 3)[1] : id;
        String kind = id.startsWith("artist:") ? "artist" :
                id.startsWith("option:") ? "option" : "edition";
        String canonical = kind + ":" + entity;
        synchronized (locks[Math.floorMod(canonical.hashCode(), locks.length)]) {
            Source source = db.read(c -> {
                long revision = ((Number) one(c, "SELECT revision FROM catalog_state").get("revision")).longValue();
                Key key = new Key(canonical, size, revision);
                Variant cached = size == 0 ? null : cached(key);
                if (cached != null) return new Source(key, cached, null);
                var row = one(c, switch (kind) {
                    case "artist" -> "SELECT mime,image FROM catalog_artist_art WHERE artist_id=?";
                    case "option" -> "SELECT mime,image FROM artwork_option WHERE id=?";
                    default -> "SELECT mime,image FROM catalog_edition_art WHERE edition_id=?";
                }, entity);
                return new Source(key, null,
                        new CoverArt((String) row.get("mime"), (byte[]) row.get("image")));
            });
            if (source.cached != null) return source.cached;
            var art = source.original.thumbnail(size, true);
            var result = new Variant(art, "\"" + art.revision() + "\"");
            if (size != 0) remember(source.key, result);
            return result;
        }
    }

    private synchronized Variant cached(Key key) {
        return cache.get(key);
    }

    private synchronized void remember(Key key, Variant variant) {
        int length = variant.art.bytes().length;
        if (length > BUDGET) return;
        var old = cache.put(key, variant);
        if (old != null) bytes -= old.art.bytes().length;
        bytes += length;
        var iterator = cache.values().iterator();
        while (bytes > BUDGET || cache.size() > 4096) {
            bytes -= iterator.next().art.bytes().length;
            iterator.remove();
        }
    }
}
