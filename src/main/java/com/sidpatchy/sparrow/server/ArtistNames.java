package com.sidpatchy.sparrow.server;

import com.ibm.icu.text.Transliterator;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Alternate display names keep catalog identity and original credits intact. */
final class ArtistNames {
    private static final class Latin {
        static final Transliterator INSTANCE = Transliterator.getInstance("Any-Latin; Latin-ASCII");
        static final Map<String, String> CACHE = new LinkedHashMap<>(256, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, String> entry) {
                return size() > 4096;
            }
        };
    }

    static String romanize(String name) {
        if (latin(name)) return name;
        synchronized (Latin.CACHE) {
            return Latin.CACHE.computeIfAbsent(name, Latin.INSTANCE::transliterate);
        }
    }

    private static boolean latin(String name) {
        return name.codePoints().noneMatch(c -> Character.isLetter(c)
                && Character.UnicodeScript.of(c) != Character.UnicodeScript.LATIN);
    }

    record Names(Map<String, String> ids, Map<String, String> credits) {
        String alternate(String id, String name) {
            return ids.getOrDefault(id == null ? "" : id,
                    credits.getOrDefault(name, romanize(name)));
        }
    }

    static Names names(Connection c) throws SQLException {
        var ids = new HashMap<String, String>();
        var credits = new HashMap<String, String>();
        var known = new HashMap<String, String>();
        for (var row : Database.rows(c, "SELECT name,musicbrainz_id FROM artist WHERE musicbrainz_id IS NOT NULL ORDER BY id")) {
            String name = (String) row.get("name");
            if (latin(name)) known.putIfAbsent((String) row.get("musicbrainz_id"), name);
        }
        for (var row : Database.rows(c, """
                SELECT a.id,a.name,raw.musicbrainz_id,m.value AS romanized FROM catalog_artist a
                JOIN artist raw ON raw.id=a.id
                LEFT JOIN metadata_override m ON m.scope='artist' AND m.entity_id=a.id
                  AND m.field='romanizedName'
                """)) {
            String name = (String) row.get("name");
            String alternate = (String) row.get("romanized");
            if (alternate == null)
                alternate = latin(name) ? name : known.getOrDefault(row.get("musicbrainz_id"), romanize(name));
            ids.put((String) row.get("id"), alternate);
            credits.merge(name, alternate, (a, b) -> a.equals(b) ? a : romanize(name));
        }
        return new Names(ids, credits);
    }

    static Map<String, ?> decorate(Connection c, Map<String, ?> response) throws SQLException {
        return copy(response, names(c));
    }

    private static Map<String, Object> copy(Map<?, ?> source, Names names) {
        var result = new LinkedHashMap<String, Object>();
        for (var entry : source.entrySet())
            result.put(entry.getKey().toString(), value(entry.getValue(), names));
        if (source.get("id") instanceof String id && source.get("name") instanceof String name
                && names.ids().containsKey(id)) {
            result.put("sparrowRomanizedName", names.alternate(id, name));
        }
        if (source.get("artist") instanceof String artist) {
            String id = source.get("artistId") instanceof String v ? v : null;
            result.put("sparrowRomanizedArtist", names.alternate(id, artist));
        }
        return result;
    }

    private static Object value(Object value, Names names) {
        if (value instanceof Map<?, ?> m) return copy(m, names);
        if (value instanceof List<?> list) return list.stream().map(v -> value(v, names)).toList();
        return value;
    }
}
