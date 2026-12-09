package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.sonic.AudioAnalysis;
import com.sidpatchy.sparrow.sonic.ModelsKt;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;

/** Durable acoustic analysis belongs to the server's catalog database. */
final class SonicAnalysisStore {
    static final int BASELINE_VERSION = 1;
    static final int ANALYSIS_VERSION = ModelsKt.ANALYSIS_VERSION;

    static void recordBaseline(Connection c, Audio audio) throws SQLException {
        if (audio.hash() == null || audio.features() == null) return;
        update(c, """
                INSERT INTO sonic_analysis(audio_hash,version,features) VALUES(?,?,?)
                ON CONFLICT(audio_hash,version) DO NOTHING
                """, audio.hash(), BASELINE_VERSION, audio.features());
    }

    static List<Double> vector(Object value) throws SQLException {
        if (!(value instanceof String json)) return List.of();
        try {
            var values = Responses.JSON.readValue(json, double[].class);
            return Arrays.stream(values).boxed().toList();
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid stored acoustic features", e);
        }
    }

    static AudioAnalysis baseline(String hash, Object features) throws SQLException {
        var values = vector(features);
        if (values.size() != 6 || values.stream().anyMatch(v -> !Double.isFinite(v))) return null;
        return new AudioAnalysis(Objects.requireNonNullElse(hash, ""), BASELINE_VERSION,
                values, List.of(), List.of(), 0.0, List.of(), List.of());
    }

    static AudioAnalysis read(Map<String, Object> row) throws SQLException {
        String hash = (String) row.get("audio_hash");
        if (row.get("features") == null) return baseline(hash, row.get("sonic_features"));
        var features = vector(row.get("features"));
        if (features.isEmpty() || features.stream().anyMatch(v -> !Double.isFinite(v))) return null;
        return new AudioAnalysis(Objects.requireNonNullElse(hash, ""),
                ((Number) row.get("version")).intValue(), features,
                vector(row.get("opening")), vector(row.get("closing")),
                row.get("duration_seconds") instanceof Number n ? n.doubleValue() : 0.0,
                List.of(), List.of());
    }

    static void save(Connection c, AudioAnalysis analysis) throws SQLException {
        var peak = analysis.getWaveformPeak();
        var loudness = analysis.getWaveformLoudness();
        if (peak.size() != 96 || loudness.size() != 512)
            throw new SQLException("Unexpected Sonic waveform dimensions");
        byte[] samples = new byte[peak.size() + loudness.size()];
        for (int i = 0; i < samples.length; i++) {
            double value = i < peak.size() ? peak.get(i) : loudness.get(i - peak.size());
            if (!Double.isFinite(value) || value < 0 || value > 1)
                throw new SQLException("Invalid Sonic waveform value");
            samples[i] = (byte) Math.round(value * 255);
        }
        update(c, """
                INSERT INTO sonic_analysis(audio_hash,version,features,opening,closing,duration_seconds,waveform)
                VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(audio_hash,version) DO UPDATE SET
                  features=excluded.features,opening=excluded.opening,closing=excluded.closing,
                  duration_seconds=excluded.duration_seconds,waveform=excluded.waveform
                """, analysis.getAudioHash(), analysis.getVersion(), PlexImport.json(analysis.getFeatures()),
                PlexImport.json(analysis.getOpening()), PlexImport.json(analysis.getClosing()),
                analysis.getDurationSeconds(), Base64.getEncoder().encodeToString(samples));
    }

    static Map<String, ?> describe(Connection c, String id) throws SQLException {
        if (!EmbeddedSonic.enabled(c)) throw new Server.ApiError(0, "Sparrow Sonic is disabled");
        var row = one(c, """
                SELECT t.audio_hash,t.sonic_features,s.version,s.features,s.opening,s.closing,
                       s.duration_seconds,s.waveform
                FROM track t LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=?
                WHERE t.id=? AND t.available=1
                """, ANALYSIS_VERSION, id);
        var analysis = read(row);
        if (analysis == null) throw new Missing("No analysis for track");
        var data = new LinkedHashMap<String, Object>();
        data.put("audioHash", analysis.getAudioHash());
        data.put("version", analysis.getVersion());
        data.put("complete", row.containsKey("opening") && row.containsKey("closing"));
        data.put("features", analysis.getFeatures());
        data.put("opening", analysis.getOpening());
        data.put("closing", analysis.getClosing());
        data.put("durationSeconds", analysis.getDurationSeconds());
        if (row.get("waveform") instanceof String encoded) data.put("waveform", encoded);
        return Map.of("sonicAnalysis", data);
    }
}
