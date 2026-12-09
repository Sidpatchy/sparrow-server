package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

final class Sonic {
    private record Point(String id, double[] features) {}

    private static double[] vector(Object json) throws SQLException {
        try {
            return Responses.JSON.readValue((String) json, double[].class);
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid stored analysis", e);
        }
    }

    private static double distance(double[] a, double[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) sum += (a[i] - b[i]) * (a[i] - b[i]);
        return Math.sqrt(sum);
    }

    private static Map<String, ?> match(Connection c, Point point, double[] reference)
            throws SQLException {
        return Map.of(
                "entry",
                Catalog.songs(c, "WHERE t.id=?", point.id()).getFirst(),
                "similarity",
                Math.max(0, 1 - distance(point.features(), reference) / 2));
    }

    static Map<String, ?> tracks(Connection c, String start, String end, int count)
            throws SQLException {
        if (EmbeddedSonic.enabled(c)) return EmbeddedSonic.tracks(c, start, end, count);
        var points = new LinkedHashMap<String, Point>();
        for (var row :
                rows(
                        c,
                        "SELECT id,sonic_features FROM track WHERE available=1 AND sonic_features"
                                + " IS NOT NULL ORDER BY id")) {
            String id = (String) row.get("id");
            points.put(id, new Point(id, vector(row.get("sonic_features"))));
        }
        var first = points.remove(start);
        if (first == null) throw new Missing("No analysis for start track");
        var result = new ArrayList<Map<String, ?>>();
        if (end == null) {
            var sorted =
                    points.values().stream()
                            .sorted(
                                    Comparator.comparingDouble(
                                            p -> distance(p.features(), first.features())))
                            .limit(count)
                            .toList();
            for (var p : sorted) result.add(match(c, p, first.features()));
        } else {
            result.add(match(c, first, first.features()));
            if (start.equals(end)) return Map.of("sonicMatch", result);
            var last = points.remove(end);
            if (last == null) throw new Missing("No analysis for end track");
            int steps = Math.min(count - 2, points.size());
            Point previous = first;
            for (int i = 1; i <= steps; i++) {
                double fraction = (double) i / (steps + 1);
                double[] target = first.features().clone();
                for (int j = 0; j < target.length; j++)
                    target[j] += fraction * (last.features()[j] - target[j]);
                var next =
                        points.values().stream()
                                .min(
                                        Comparator.comparingDouble(
                                                p -> distance(p.features(), target)))
                                .orElseThrow();
                result.add(match(c, next, previous.features()));
                points.remove(next.id());
                previous = next;
            }
            result.add(match(c, last, previous.features()));
        }
        return Map.of("sonicMatch", result);
    }

    static Map<String, ?> nextAlbum(Connection c, String seed, String user) throws SQLException {
        if (EmbeddedSonic.enabled(c)) return EmbeddedSonic.nextAlbum(c, seed, user);
        var seedRow =
                one(
                        c,
                        """
                        SELECT t.sonic_features,e.group_id FROM track t JOIN edition e ON e.id=t.edition_id
                        WHERE t.id=? AND t.sonic_features IS NOT NULL
                        """,
                        seed);
        var features = vector(seedRow.get("sonic_features"));
        // Each other album contributes the opener of the listener's resolved edition.
        var openers =
                rows(
                        c,
                        """
                        SELECT id,sonic_features FROM (
                          SELECT e.id,t.sonic_features,row_number() OVER(PARTITION BY e.group_id ORDER BY
                            CASE WHEN p.edition_id=e.id THEN 0 ELSE 1 END,e.created,e.id,t.disc,t.position,t.path) AS priority
                          FROM edition e JOIN track t ON t.edition_id=e.id AND t.available=1
                          LEFT JOIN preference p ON p.group_id=e.group_id AND p.listener=? WHERE e.group_id<>?
                        ) ranked WHERE priority=1 AND sonic_features IS NOT NULL ORDER BY id
                        """,
                        user,
                        seedRow.get("group_id"));
        String best = null;
        double closest = Double.POSITIVE_INFINITY;
        for (var row : openers) {
            double score = distance(features, vector(row.get("sonic_features")));
            if (score < closest) {
                best = (String) row.get("id");
                closest = score;
            }
        }
        if (best == null) throw new Missing("No other analyzed album available");
        return Map.of("guestDJ", Map.of("album", Catalog.album(c, best), "seedId", seed));
    }

    static List<Map<String, Object>> similarArtists(Connection c, String id, int limit)
            throws SQLException {
        if (EmbeddedSonic.enabled(c)) return EmbeddedSonic.similarArtists(c, id, limit);
        var totals = new LinkedHashMap<String, double[]>();
        var counts = new HashMap<String, Integer>();
        for (var row :
                rows(
                        c,
                        """
                        SELECT DISTINCT g.artist_id,t.audio_hash,t.sonic_features FROM track t JOIN edition e ON e.id=t.edition_id
                         JOIN catalog_group g ON g.id=e.group_id WHERE t.available=1 AND t.sonic_features IS NOT NULL
                        """)) {
            String artist = (String) row.get("artist_id");
            double[] features = vector(row.get("sonic_features")),
                    sum = totals.computeIfAbsent(artist, unused -> new double[features.length]);
            for (int i = 0; i < sum.length; i++) sum[i] += features[i];
            counts.merge(artist, 1, Integer::sum);
        }
        totals.forEach((artist, sum) -> {
            for (int i = 0; i < sum.length; i++) sum[i] /= counts.get(artist);
        });
        double[] reference = totals.remove(id);
        if (reference == null) return List.of();
        var closest =
                totals.entrySet().stream()
                        .sorted(
                                Comparator.<Map.Entry<String, double[]>>comparingDouble(
                                                e -> distance(reference, e.getValue()))
                                        .thenComparing(Map.Entry::getKey))
                        .limit(limit)
                        .toList();
        var result = new ArrayList<Map<String, Object>>();
        for (var artist : closest) result.add(Catalog.artistSummary(c, artist.getKey()));
        return result;
    }
}
