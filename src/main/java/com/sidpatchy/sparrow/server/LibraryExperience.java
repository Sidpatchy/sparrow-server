package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Semaphore;

final class LibraryExperience {
    private static final int BINS = 96;
    private static final int LOUDNESS_BINS = 512;
    private static final int WAVEFORM_SAMPLE_RATE = 8000;
    private static final Semaphore DECODERS = new Semaphore(2);
    private static final Map<String, Map<String, Object>> WAVEFORMS =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(128, .75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, Map<String, Object>> eldest) {
                            return size() > 128;
                        }
                    });

    static Map<String, ?> overview(Connection c, String user) throws SQLException {
        var counts =
                one(
                        c,
                        """
                        SELECT count(*) AS tracks, count(DISTINCT e.group_id) AS albums,
                          count(DISTINCT g.artist_id) AS artists, count(DISTINCT nullif(t.genre,'')) AS genres
                        FROM track t JOIN edition e ON e.id=t.edition_id
                         JOIN catalog_group g ON g.id=e.group_id WHERE t.available=1
                        """);
        counts.put("playlists", one(c, """
                SELECT (SELECT count(*) FROM playlist WHERE deleted=0 AND (listener=? OR shared=1))
                     + (SELECT count(*) FROM plex_playlist p WHERE listener=?
                        AND NOT EXISTS(SELECT 1 FROM playlist local WHERE local.id=p.id)) AS n
                """, user, user).get("n"));
        counts.put("favourites", Annotations.favouriteTrackCount(c, user));
        return Map.of("libraryOverview", counts);
    }

    static Map<String, ?> recent(Connection c, String user, int limit) throws SQLException {
        var events =
                rows(
                        c,
                        """
                        SELECT * FROM (
                          SELECT played_at AS "playedAt",title,artist,album,track_id AS "trackId"
                          FROM listen WHERE listener=?
                          UNION ALL
                          SELECT h.played_at AS "playedAt",h.title,h.artist,h.album,l.track_id AS "trackId"
                          FROM plex_event h LEFT JOIN plex_link l ON l.source=h.source AND l.guid=h.guid
                          WHERE h.listener=? AND h.played_at IS NOT NULL
                        ) events ORDER BY "playedAt" DESC LIMIT ?
                        """,
                        user,
                        user,
                        limit);
        var ids = events.stream().map(event -> event.get("trackId"))
                .filter(String.class::isInstance).distinct().toList();
        if (!ids.isEmpty()) {
            var tracks = new HashMap<Object, Map<String, Object>>();
            String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
            for (var track : Catalog.songs(c,
                    "WHERE t.available=1 AND t.id IN (" + placeholders + ")", ids.toArray()))
                tracks.put(track.get("id"), track);
            for (var event : events) {
                var track = tracks.get(event.get("trackId"));
                if (track != null) event.put("track", track);
            }
        }
        return Map.of("recentPlays", Map.of("play", events));
    }

    static Map<String, ?> waveform(Database db, String id) throws Exception {
        return Waveforms.get(db, id);
    }

    static Map<String, ?> analyzeWaveform(Database db, String id) throws Exception {
        var row =
                db.read(c ->
                        one(
                                c,
                                "SELECT path,sha256,seconds,bytes FROM track WHERE id=? AND"
                                        + " available=1",
                                id));
        String hash = (String) row.get("sha256");
        Map<String, Object> result = WAVEFORMS.get(hash);
        if (result == null) {
            if (!DECODERS.tryAcquire()) throw new Server.ApiError(0, "Waveform generation is busy");
            try {
                Path file = Path.of((String) row.get("path"));
                var modified = java.nio.file.Files.getLastModifiedTime(file);
                if (!file.equals(file.toRealPath())
                        || java.nio.file.Files.size(file)
                                != ((Number) row.get("bytes")).longValue())
                    throw new Missing("Track changed; rescan the edition");
                var digest = java.security.MessageDigest.getInstance("SHA-256");
                try (var in =
                        new java.security.DigestInputStream(
                                java.nio.file.Files.newInputStream(file), digest)) {
                    byte[] buffer = new byte[256 * 1024];
                    while (in.read(buffer) != -1) BackgroundWork.checkpoint();
                }
                if (!hash.equals(java.util.HexFormat.of().formatHex(digest.digest())))
                    throw new Missing("Track changed; rescan the edition");
                double[] peaks = new double[BINS];
                double[] energy = new double[LOUDNESS_BINS];
                long[] counts = new long[LOUDNESS_BINS];
                long samples =
                        Math.max(1, ((Number) row.get("seconds")).longValue())
                                * WAVEFORM_SAMPLE_RATE;
                long index = 0;
                BackgroundWork.checkpoint();
                Process process =
                        Audio.ffmpeg(
                                file,
                                "-ac",
                                "1",
                                "-ar",
                                Integer.toString(WAVEFORM_SAMPLE_RATE),
                                "-c:a",
                                "pcm_s16le",
                                "-f",
                                "s16le",
                                "pipe:1");
                try (var input = process.getInputStream()) {
                    byte[] buffer = new byte[8192];
                    int size;
                    while ((size = input.readNBytes(buffer, 0, buffer.length)) > 0) {
                        BackgroundWork.checkpoint();
                        var bytes = ByteBuffer.wrap(buffer, 0, size).order(ByteOrder.LITTLE_ENDIAN);
                        while (bytes.remaining() >= 2) {
                            int bin = (int) Math.min(BINS - 1, index * BINS / samples);
                            int detail =
                                    (int)
                                            Math.min(
                                                    LOUDNESS_BINS - 1,
                                                    index * LOUDNESS_BINS / samples);
                            double sample = bytes.getShort() / 32768d;
                            peaks[bin] = Math.max(peaks[bin], Math.abs(sample));
                            energy[detail] += sample * sample;
                            counts[detail]++;
                            index++;
                        }
                    }
                    if (process.waitFor() != 0 || index == 0)
                        throw new Missing("Waveform unavailable");
                } finally {
                    process.destroyForcibly();
                }
                double max = Math.max(1e-6, Arrays.stream(peaks).max().orElse(1));
                result = new LinkedHashMap<>();
                result.put("peak", Arrays.stream(peaks).map(peak -> peak / max).boxed().toList());
                // RMS in dB retains quieter passages instead of letting a single transient
                // define the envelope. Express levels relative to the loudest interval.
                double loudest = 0;
                for (int i = 0; i < LOUDNESS_BINS; i++) {
                    energy[i] = counts[i] == 0 ? 0 : energy[i] / counts[i];
                    loudest = Math.max(loudest, energy[i]);
                }
                double reference = Math.max(1e-12, loudest);
                result.put(
                        "loudness",
                        Arrays.stream(energy)
                                .map(value -> Math.max(-35, 10 * Math.log10(value / reference)))
                                .map(level -> Math.pow((level + 35) / 35, 2.4))
                                .boxed()
                                .toList());
                BackgroundWork.checkpoint();
                var probe =
                        BackgroundWork.audioTool(List.of(
                                        "ffprobe",
                                        "-v",
                                        "error",
                                        "-protocol_whitelist",
                                        "file,pipe",
                                        "-select_streams",
                                        "a:0",
                                        "-show_entries",
                                        "stream=sample_rate,bits_per_raw_sample,bits_per_sample",
                                        "-of",
                                        "json",
                                        file.toString()))
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start();
                var stream = Responses.JSON.readTree(Audio.output(probe)).path("streams").path(0);
                int rate = stream.path("sample_rate").asInt();
                int bits =
                        Math.max(
                                stream.path("bits_per_raw_sample").asInt(),
                                stream.path("bits_per_sample").asInt());
                if (rate > 0) result.put("samplingRate", rate);
                if (bits > 0) result.put("bitDepth", bits);
                if (!modified.equals(java.nio.file.Files.getLastModifiedTime(file))
                        || java.nio.file.Files.size(file)
                                != ((Number) row.get("bytes")).longValue())
                    throw new Missing("Track changed during waveform analysis");
                WAVEFORMS.put(hash, result);
            } finally {
                DECODERS.release();
            }
        }
        return Map.of("waveform", result);
    }
}
