package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import java.sql.SQLException;
import java.util.*;

/** Quantized amplitude metadata keyed by decoded audio identity, not file tags. */
final class Waveforms {
    private static final int VERSION = 1;
    private static final int PEAKS = 96;
    private static final int LOUDNESS = 512;

    static Map<String, ?> get(Database db, String id) throws SQLException {
        return db.read(c -> {
            var row =
                    one(
                            c,
                            """
                            SELECT t.sampling_rate,t.bit_depth,w.samples FROM track t
                            LEFT JOIN track_waveform w ON w.audio_hash=t.audio_hash AND w.version=?
                            WHERE t.id=? AND t.available=1
                            """,
                            VERSION,
                            id);
            var result = new LinkedHashMap<String, Object>();
            byte[] samples =
                    row.get("samples") instanceof String encoded
                            ? Base64.getDecoder().decode(encoded)
                            : new byte[0];
            result.put("peak", levels(samples, 0, PEAKS));
            result.put("loudness", levels(samples, PEAKS, LOUDNESS));
            if (row.containsKey("sampling_rate"))
                result.put("samplingRate", row.get("sampling_rate"));
            if (row.containsKey("bit_depth")) result.put("bitDepth", row.get("bit_depth"));
            return Map.of("waveform", result);
        });
    }

    private static List<Double> levels(byte[] samples, int offset, int count) {
        if (samples.length != PEAKS + LOUDNESS) return List.of();
        var result = new ArrayList<Double>(count);
        for (int i = 0; i < count; i++) result.add((samples[offset + i] & 255) / 255d);
        return result;
    }

    static void backfill(Database db, String edition) throws SQLException {
        backfill(db, edition, path -> {}, (done, total) -> {}, (path, error) ->
                org.slf4j.LoggerFactory.getLogger(Waveforms.class)
                        .warn("Waveform analysis failed for {}", path, error));
    }

    static void backfill(Database db, String edition, java.util.function.Consumer<String> progress,
                         java.util.function.BiConsumer<Integer, Integer> counts,
                         java.util.function.BiConsumer<String, Exception> issue) throws SQLException {
        var tracks =
                db.read(c ->
                        rows(
                                c,
                                """
                                SELECT min(t.id) AS id,min(t.path) AS path,t.audio_hash FROM track t WHERE t.available=1 AND t.audio_hash IS NOT NULL
                                AND NOT EXISTS(SELECT 1 FROM track_waveform w WHERE w.audio_hash=t.audio_hash AND w.version=?)
                                AND (cast(? AS TEXT) IS NULL OR t.edition_id=?) GROUP BY t.audio_hash ORDER BY min(t.id)
                                """,
                                VERSION,
                                edition,
                                edition));
        int done = 0;
        counts.accept(done, tracks.size());
        for (var track : tracks) {
            if (Thread.currentThread().isInterrupted()) return;
            String path = (String) track.get("path");
            progress.accept(path);
            try {
                BackgroundWork.checkpoint();
                generate(db, (String) track.get("id"), (String) track.get("audio_hash"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                issue.accept(path, e);
            }
            counts.accept(++done, tracks.size());
        }
    }

    private static synchronized void generate(Database db, String id, String hash)
            throws Exception {
        if (db.read(
                c ->
                        !rows(
                                        c,
                                        "SELECT 1 FROM track_waveform WHERE audio_hash=? AND"
                                            + " version=?",
                                        hash,
                                        VERSION)
                                .isEmpty())) return;
        var data = (Map<?, ?>) LibraryExperience.analyzeWaveform(db, id).get("waveform");
        var peak = (List<?>) data.get("peak");
        var loudness = (List<?>) data.get("loudness");
        if (peak.size() != PEAKS || loudness.size() != LOUDNESS) return;
        byte[] samples = new byte[PEAKS + LOUDNESS];
        for (int i = 0; i < PEAKS; i++)
            samples[i] = (byte) Math.round(((Number) peak.get(i)).doubleValue() * 255);
        for (int i = 0; i < LOUDNESS; i++)
            samples[PEAKS + i] = (byte) Math.round(((Number) loudness.get(i)).doubleValue() * 255);
        BackgroundWork.checkpoint();
        db.write(c -> {
            // A concurrent scan may have replaced the file while analysis was running.
            if (!rows(
                            c,
                            "SELECT 1 FROM track WHERE id=? AND audio_hash=? AND available=1",
                            id,
                            hash)
                    .isEmpty())
                update(
                        c,
                        "INSERT INTO track_waveform VALUES(?,?,?) ON CONFLICT DO NOTHING",
                        hash,
                        VERSION,
                        Base64.getEncoder().encodeToString(samples));
            return null;
        });
    }
}
