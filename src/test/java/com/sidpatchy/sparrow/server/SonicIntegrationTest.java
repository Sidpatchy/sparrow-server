package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.sidpatchy.sparrow.sonic.AudioAnalyzer;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static org.junit.jupiter.api.Assertions.*;

class SonicIntegrationTest {
    @TempDir Path root;
    private final HttpClient http = HttpClient.newHttpClient();

    private Path audio(String album, int frequency) throws Exception {
        Path folder = Files.createDirectory(root.resolve(album));
        Path file = folder.resolve("01.flac");
        var ffmpeg = new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                "sine=frequency=" + frequency + ":duration=2", "-metadata", "title=" + album,
                "-metadata", "artist=Artist " + frequency, "-metadata", "album_artist=Artist " + frequency,
                "-metadata", "album=" + album, "-metadata", "track=1", file.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        assertEquals(0, ffmpeg.waitFor());
        return file;
    }

    private static Map<String, Object> imported(Database db, Path file) throws Exception {
        String edition = EditionImporter.scan(db, file.getParent(), null);
        return db.read(c -> one(c, "SELECT id,audio_hash,sonic_features FROM track WHERE edition_id=? AND available=1", edition));
    }

    private JsonNode api(Javalin server, String user, String method, boolean post, Map<String, String> args)
            throws Exception {
        var values = new LinkedHashMap<String, String>();
        values.put("u", user);
        values.put("p", user + "-password");
        values.put("f", "json");
        values.putAll(args);
        String query = values.entrySet().stream().map(e -> e.getKey() + "="
                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining("&"));
        String base = "http://127.0.0.1:" + server.port() + "/rest/" + method + ".view";
        var request = post ? HttpRequest.newBuilder(URI.create(base))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(query)).build()
                : HttpRequest.newBuilder(URI.create(base + "?" + query)).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        var body = Responses.JSON.readTree(response.body());
        ApiContract.validate(method, post ? "post" : "get", body);
        return body.get("subsonic-response");
    }

    private JsonNode ok(Javalin server, String method, boolean post, Map<String, String> args)
            throws Exception {
        var result = api(server, "alice", method, post, args);
        assertEquals("ok", result.path("status").asText(), result.toString());
        return result;
    }

    private Javalin server(Database db) throws Exception {
        return new Server(db, Map.of("alice", "alice-password", "bob", "bob-password"), null)
                .start("127.0.0.1", 0);
    }

    @Test
    void migratesVersionTwelveWithoutChangingTrackOrWaveform() throws Exception {
        Path file = root.resolve("migration.sqlite");
        var db = new Database(file);
        var imported = imported(db, audio("Existing", 440));
        var tracks = db.read(c -> rows(c, "SELECT * FROM track"));
        var waveforms = db.read(c -> rows(c, "SELECT * FROM track_waveform"));
        db.write(c -> {
            // Recreate the exact pre-Sonic schema in this disposable fixture.
            for (String table : List.of("sonic_radio_batch", "sonic_station", "sonic_job", "sonic_analysis"))
                update(c, "DROP TABLE " + table);
            update(c, "DROP INDEX sonic_track_available_hash");
            update(c, "PRAGMA user_version=12");
            return null;
        });
        var migrated = new Database(file);
        assertEquals(tracks, migrated.read(c -> rows(c, "SELECT * FROM track")));
        assertEquals(waveforms, migrated.read(c -> rows(c, "SELECT * FROM track_waveform")));
        var baseline = migrated.read(c -> one(c, "SELECT * FROM sonic_analysis"));
        assertEquals(imported.get("audio_hash"), baseline.get("audio_hash"));
        assertEquals(imported.get("sonic_features"), baseline.get("features"));
        assertFalse(baseline.containsKey("opening"));
        assertFalse(migrated.read(EmbeddedSonic::enabled));
    }

    @Test
    void disabledByDefaultLegacyRankingAndRadioRetriesSurviveRestart() throws Exception {
        Database db = new Database(root.resolve("radio.sqlite"));
        var ids = new ArrayList<String>();
        for (int i = 0; i < 6; i++)
            ids.add((String) imported(db, audio("Album " + i, 220 + i * 110)).get("id"));
        Javalin server = server(db);
        try {
            var status = ok(server, "getSparrowSonicAnalysisStatus", false, Map.of()).path("sonicAnalysisStatus");
            assertFalse(status.path("enabled").asBoolean());
            assertFalse(status.path("active").asBoolean());
            assertEquals(6, status.path("baseline").asInt());
            assertEquals(0, status.path("completed").asInt());
            assertFalse(ok(server, "getOpenSubsonicExtensions", false, Map.of()).toString().contains("sparrowSonicDiscovery"));
            assertEquals("failed", api(server, "alice", "startSparrowRadio", true,
                    Map.of("requestId", "disabled")).path("status").asText());
            assertEquals(50, api(server, "bob", "setSparrowSonicEnabled", true,
                    Map.of("enabled", "true")).at("/error/code").asInt());

            String seed = ids.getFirst(), end = ids.getLast();
            var similar = ok(server, "getSonicSimilarTracks", false, Map.of("id", seed, "count", "5")).path("sonicMatch");
            var path = ok(server, "findSonicPath", false, Map.of("startSongId", seed, "endSongId", end, "count", "4")).path("sonicMatch");
            var guest = ok(server, "getSparrowGuestDJ", false, Map.of("id", seed)).path("guestDJ");
            String artist = db.read(c -> (String) one(c, """
                    SELECT g.artist_id FROM track t JOIN edition e ON e.id=t.edition_id
                    JOIN album_group g ON g.id=e.group_id WHERE t.id=?
                    """, seed).get("artist_id"));
            var artists = ok(server, "getArtistInfo2", false, Map.of("id", artist)).path("artistInfo2").path("similarArtist");
            ok(server, "setSparrowSonicAnalysisPaused", true, Map.of("paused", "true"));
            status = ok(server, "setSparrowSonicEnabled", true, Map.of("enabled", "true")).path("sonicAnalysisStatus");
            assertTrue(status.path("enabled").asBoolean());
            assertFalse(status.path("active").asBoolean());
            assertTrue(ok(server, "getOpenSubsonicExtensions", false, Map.of()).toString().contains("sparrowSonicDiscovery"));
            assertEquals(similar, ok(server, "getSonicSimilarTracks", false, Map.of("id", seed, "count", "5")).path("sonicMatch"));
            assertEquals(path, ok(server, "findSonicPath", false, Map.of("startSongId", seed, "endSongId", end, "count", "4")).path("sonicMatch"));
            assertEquals(guest, ok(server, "getSparrowGuestDJ", false, Map.of("id", seed)).path("guestDJ"));
            assertEquals(artists, ok(server, "getArtistInfo2", false, Map.of("id", artist)).path("artistInfo2").path("similarArtist"));
            assertFalse(ok(server, "getSparrowSonicAnalysis", false, Map.of("id", seed)).at("/sonicAnalysis/complete").asBoolean());

            var start = Map.of("requestId", "seedless", "count", "2");
            Javalin running = server;
            try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var concurrent = callers.submit(() -> ok(running, "startSparrowRadio", true, start).path("sonicRadio"));
                var first = ok(server, "startSparrowRadio", true, start).path("sonicRadio");
                assertEquals(first, concurrent.get());
            }
            var first = ok(server, "startSparrowRadio", true, start).path("sonicRadio");
            assertEquals(2, first.path("entry").size());
            assertEquals(first, ok(server, "startSparrowRadio", true, start).path("sonicRadio"));
            assertEquals(10, api(server, "alice", "startSparrowRadio", true,
                    Map.of("requestId", "seedless", "count", "3")).at("/error/code").asInt());
            String station = first.path("stationId").asText();
            var continuation = Map.of("requestId", "next", "stationId", station, "revision", "1", "count", "2",
                    "played", PlexImport.json(List.of(Map.of("id", first.at("/entry/0/id").asText(), "fraction", 1))));
            assertEquals(70, api(server, "bob", "continueSparrowRadio", true, continuation).at("/error/code").asInt());
            var second = ok(server, "continueSparrowRadio", true, continuation).path("sonicRadio");
            assertEquals(2, second.path("revision").asInt());
            var heard = new HashSet<String>();
            first.path("entry").forEach(t -> heard.add(t.path("id").asText()));
            second.path("entry").forEach(t -> assertFalse(heard.contains(t.path("id").asText())));
            assertEquals(10, api(server, "alice", "continueSparrowRadio", true,
                    Map.of("requestId", "stale", "stationId", station, "revision", "1")).at("/error/code").asInt());
            var seeded = ok(server, "startSparrowRadio", true,
                    Map.of("requestId", "seeded", "seedId", seed, "count", "2")).path("sonicRadio");
            seeded.path("entry").forEach(t -> assertNotEquals(seed, t.path("id").asText()));
            var custom = Map.of("requestId", "artist-radio", "artistSeedId", artist,
                    "variety", "0", "artistGap", "4", "count", "2");
            var preview = ok(server, "startSparrowRadio", true, custom).path("sonicRadio");
            assertEquals(2, preview.path("entry").size());
            assertEquals(preview, ok(server, "startSparrowRadio", true, custom).path("sonicRadio"));
            var changed = new HashMap<>(custom);
            changed.put("artistGap", "2");
            assertEquals(10, api(server, "alice", "startSparrowRadio", true, changed).at("/error/code").asInt());
            server.stop();
            server = server(db);
            assertEquals(second, ok(server, "continueSparrowRadio", true, continuation).path("sonicRadio"));
            assertFalse(ok(server, "getSparrowSonicAnalysisStatus", false, Map.of()).at("/sonicAnalysisStatus/active").asBoolean());
            Path backup = root.resolve("radio-backup.sqlite");
            db.exportSnapshot(backup);
            var restored = new Database(backup);
            for (String table : List.of("sonic_analysis", "sonic_station", "sonic_radio_batch"))
                assertEquals((Object) db.read(c -> rows(c, "SELECT * FROM " + table + " ORDER BY 1,2")),
                        restored.read(c -> rows(c, "SELECT * FROM " + table + " ORDER BY 1,2")));
        } finally {
            server.stop();
        }
    }

    @Test
    void backfillSharesDecodedIdentityPreservesWaveformAndRetriesFailedFile() throws Exception {
        Database db = new Database(root.resolve("analysis.sqlite"));
        Path first = audio("First", 440);
        var legacy = Audio.analyze(first);
        var core = new AudioAnalyzer().analyze(first);
        assertEquals(legacy.hash(), core.getAudioHash());
        assertEquals(SonicAnalysisStore.vector(legacy.features()), core.getFeatures());
        var a = imported(db, first);
        var duplicate = imported(db, audio("Duplicate", 440));
        assertNotEquals(a.get("id"), duplicate.get("id"));
        assertEquals(a.get("audio_hash"), duplicate.get("audio_hash"));
        Path badFile = audio("Broken", 880);
        var bad = imported(db, badFile);
        byte[] original = Files.readAllBytes(badFile);
        Files.writeString(badFile, "not audio");
        String legacyWaveform = db.read(c -> (String) one(c, """
                SELECT samples FROM track_waveform WHERE audio_hash=? AND version=1
                """, a.get("audio_hash")).get("samples"));
        var server = server(db);
        try {
            var status = ok(server, "getSparrowSonicAnalysisStatus", false, Map.of()).path("sonicAnalysisStatus");
            assertEquals(2, status.path("total").asInt());
            assertEquals(2, status.path("baseline").asInt());
            ok(server, "setSparrowSonicEnabled", true, Map.of("enabled", "true"));
            await(server, 1, 1);
            var failure = ok(server, "getSparrowSonicAnalysisFailures", false, Map.of()).at("/sonicAnalysisFailures/failure/0");
            assertEquals(bad.get("audio_hash"), failure.path("audioHash").asText());
            assertTrue(failure.path("error").asText().contains("rescan"));
            assertEquals(50, api(server, "bob", "getSparrowSonicAnalysisFailures", false, Map.of()).at("/error/code").asInt());
            Files.write(badFile, original);
            ok(server, "retrySparrowSonicAnalysis", true, Map.of());
            await(server, 2, 0);
            var result = ok(server, "getSparrowSonicAnalysis", false, Map.of("id", a.get("id").toString())).path("sonicAnalysis");
            assertTrue(result.path("complete").asBoolean());
            assertEquals(6, result.path("opening").size());
            assertEquals(6, result.path("closing").size());
            assertEquals(608, Base64.getDecoder().decode(result.path("waveform").asText()).length);
            assertEquals(result, ok(server, "getSparrowSonicAnalysis", false, Map.of("id", duplicate.get("id").toString())).path("sonicAnalysis"));
            assertEquals(legacyWaveform, db.read(c -> one(c,
                    "SELECT samples FROM track_waveform WHERE audio_hash=? AND version=1", a.get("audio_hash")).get("samples")));
            assertFalse(ok(server, "setSparrowSonicAnalysisPaused", true, Map.of("paused", "true")).at("/sonicAnalysisStatus/active").asBoolean());
            assertEquals(2, db.read(c -> rows(c, "SELECT * FROM sonic_analysis")).size());
        } finally {
            server.stop();
        }
    }

    private void await(Javalin server, int completed, int failed) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(45).toNanos();
        while (true) {
            var status = ok(server, "getSparrowSonicAnalysisStatus", false, Map.of()).path("sonicAnalysisStatus");
            if (status.path("completed").asInt() == completed && status.path("failed").asInt() == failed) return;
            assertTrue(System.nanoTime() < deadline, status.toString());
            Thread.sleep(100);
        }
    }
}
