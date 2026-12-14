package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.sidpatchy.sparrow.sonic.AudioAnalyzer;
import com.sidpatchy.sparrow.sonic.TrackTaste;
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
import java.sql.Connection;
import java.sql.SQLException;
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
            for (String table : List.of("taste_event", "taste_reset_retry", "taste_reset", "sonic_radio_batch", "sonic_station", "sonic_job", "sonic_analysis"))
                update(c, "DROP TABLE " + table);
            update(c, "DROP INDEX sonic_track_available_hash");
            removeLaterTables(c);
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
            var before = db.read(c -> rows(c, "SELECT * FROM sonic_station"));
            var comfort = ok(server, "startSparrowRadio", true, Map.of("requestId", "prepare", "prepare", "true",
                    "preset", "comfort", "referenceTrackIds", PlexImport.json(List.of(seed, end)),
                    "excludedTrackIds", PlexImport.json(List.of(end)))).path("sonicRadio");
            assertEquals(seed, comfort.at("/entry/0/id").asText());
            comfort.path("entry").forEach(track -> assertNotEquals(end, track.path("id").asText()));
            assertEquals("", comfort.path("stationId").asText());
            assertEquals(before, db.read(c -> rows(c, "SELECT * FROM sonic_station")));
            assertTrue(db.read(c -> rows(c, "SELECT * FROM sonic_radio_batch WHERE request_id='prepare'")).isEmpty());
            assertTrue(ok(server, "getSparrowHomeAlbums", false, Map.of()).at("/homeAlbums/shelves/unexplored").isArray());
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
            var tuned = Map.of("requestId", "deep-cuts", "preset", "deepCuts", "feedbackTrackId", seed,
                    "feedbackDirection", "-1", "count", "2");
            var deepCuts = ok(server, "startSparrowRadio", true, tuned).path("sonicRadio");
            assertEquals(2, deepCuts.path("entry").size());
            assertEquals("rarelyPlayed", deepCuts.at("/reason/0/kind").asText());
            assertEquals(deepCuts, ok(server, "startSparrowRadio", true, tuned).path("sonicRadio"));
            var deepCutsNext = Map.of("requestId", "deep-cuts-next", "stationId", deepCuts.path("stationId").asText(),
                    "revision", "1", "count", "2");
            assertEquals(70, api(server, "bob", "continueSparrowRadio", true, deepCutsNext).at("/error/code").asInt());
            assertEquals(10, api(server, "alice", "startSparrowRadio", true,
                    Map.of("requestId", "bad-feedback", "preset", "deepCuts", "feedbackDirection", "1"))
                    .at("/error/code").asInt());
            server.stop();
            server = server(db);
            assertEquals(second, ok(server, "continueSparrowRadio", true, continuation).path("sonicRadio"));
            assertEquals(2, ok(server, "continueSparrowRadio", true, deepCutsNext).at("/sonicRadio/revision").asInt());
            var release = ok(server, "startSparrowRadio", true, Map.of("requestId", "intense", "preset", "release",
                    "referenceTrackIds", PlexImport.json(List.of(seed)), "excludedTrackIds", PlexImport.json(List.of(end))));
            assertTrue(release.at("/sonicRadio/entry").size() > 0);
            release.at("/sonicRadio/entry").forEach(track -> assertNotEquals(end, track.path("id").asText()));
            long now = System.currentTimeMillis();
            for (int n = 1; n <= 4; n++)
                ok(server, "scrobble", true, Map.of("id", seed, "time", Long.toString(now - n * 600_000L)));
            var home = ok(server, "getSparrowHomeAlbums", false, Map.of()).path("homeAlbums");
            assertTrue(home.has("anchor"));
            assertEquals(home, ok(server, "getSparrowHomeAlbums", false, Map.of()).path("homeAlbums"));
            assertEquals(seed, ok(server, "startSparrowRadio", true, Map.of("requestId", "known", "preset", "comfort"))
                    .at("/sonicRadio/entry/0/id").asText());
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
    void tasteEventsAreAtomicPrivateRetrySafeAndDoNotChangeHistoryOrRevisions() throws Exception {
        Path file = root.resolve("taste.sqlite");
        var db = new Database(file);
        String track = (String) imported(db, audio("Played", 220)).get("id");
        String other = (String) imported(db, audio("Historical", 330)).get("id");
        String report = "reportSparrowListeningEvents", get = "getSparrowTasteProfile";
        long now = System.currentTimeMillis();
        var played = event("stable", track, "manual", "complete", "evening", null, now, 180000);
        var single = Map.of("events", PlexImport.json(List.of(played)));
        var start = Map.of("requestId", "batch", "seedId", track, "count", "1");
        var server = server(db);
        try {
            assertTrue(ok(server, "getOpenSubsonicExtensions", false, Map.of()).toString().contains("sparrowTasteProfile"));
            assertEquals(40, api(server, "alice", report, true, Map.of("events", "[]", "p", "wrong")).at("/error/code").asInt());
            var invalid = new HashMap<>(played);
            invalid.put("listenedMs", -1L);
            for (var json : List.of("[]", "{}", "[1]", "[] trailing",
                    PlexImport.json(Collections.nCopies(129, played)), PlexImport.json(List.of(played, invalid)))) {
                assertEquals(10, api(server, "alice", report, true, Map.of("events", json)).at("/error/code").asInt());
            }
            assertEquals(0, ok(server, get, false, Map.of()).at("/tasteProfile/events").asLong());
            ok(server, report, true, single); // also warm ApiContract before parallel use
            var radio = event("radio", track, "radio", "stop", "return", null, now, 100_000_000);
            radio.put("durationMs", 100_000_000);
            var batch = Map.of("events", PlexImport.json(List.of(played, radio,
                    event("buffering", track, "queue", "skip", "skipped", null, now, 0),
                    event("missing", "not-a-track", "manual", "stop", "evening", null, now, 5000))));
            try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var concurrent = callers.submit(() -> ok(server, report, true, batch));
                assertEquals(ok(server, report, true, batch), concurrent.get());
            }
            var totals = ok(server, get, false, Map.of()).path("tasteProfile");
            assertEquals(2, totals.path("events").asLong());
            assertEquals(1, totals.path("tracks").asLong());
            assertEquals(2, totals.path("sessions").asLong());
            assertEquals(86_400_000, totals.path("radioMs").asLong());
            assertEquals(86_580_000, totals.path("listenedMs").asLong());
            assertEquals(0, api(server, "bob", get, false, Map.of("username", "alice")).at("/tasteProfile/events").asInt());

            ok(server, "setSparrowSonicAnalysisPaused", true, Map.of("paused", "true"));
            ok(server, "setSparrowSonicEnabled", true, Map.of("enabled", "true"));
            var original = ok(server, "startSparrowRadio", true, start).path("sonicRadio");
            String station = original.path("stationId").asText();
            // Near-future client timestamps use receipt time. An outlier in the same
            // offline queue must not cause either event to be retried indefinitely.
            var fast = event("back-to", track, "replay", "complete", "evening", station,
                    System.currentTimeMillis() + 240_000, 90_000);
            var badClock = new HashMap<>(fast);
            badClock.put("eventId", "future");
            badClock.put("occurredAt", Long.MAX_VALUE);
            var skewed = Map.of("events", PlexImport.json(List.of(fast, badClock)));
            ok(server, report, true, skewed);
            assertEquals(86_490_000, ok(server, get, false, Map.of()).at("/tasteProfile/radioMs").asLong());
            var foreign = event("foreign", track, "radio", "complete", "return", station, now, 180000);
            assertEquals("ok", api(server, "bob", report, true,
                    Map.of("events", PlexImport.json(List.of(played, foreign)))).path("status").asText());
            assertEquals(1, api(server, "bob", get, false, Map.of()).at("/tasteProfile/events").asInt());

            var before = db.read(c -> TasteProfile.evidence(c, "alice", now));
            ok(server, "scrobble", true, Map.of("id", track, "time", Long.toString(now)));
            assertEquals(before, db.read(c -> TasteProfile.evidence(c, "alice", now)));
            ok(server, "scrobble", true, Map.of("id", other, "time", Long.toString(now)));
            ok(server, "setRating", true, Map.of("id", other, "rating", "5"));
            assertEquals(2, db.read(c -> TasteProfile.evidence(c, "alice", now)).size());
            var revision = db.read(c -> one(c, "SELECT revision FROM catalog_state"));
            var empty = ok(server, "resetSparrowTasteProfile", true, Map.of("username", "bob")).path("tasteProfile");
            empty.forEach(n -> assertEquals(0, n.asLong()));
            ok(server, report, true, single);
            ok(server, report, true, skewed);
            // Even a previously unseen offline event from before reset stays forgotten.
            ok(server, report, true, Map.of("events", PlexImport.json(List.of(foreign))));
            assertEquals(empty, ok(server, get, false, Map.of()).path("tasteProfile"));
            assertEquals(1, api(server, "bob", get, false, Map.of()).at("/tasteProfile/events").asInt());
            assertTrue(db.read(c -> TasteProfile.evidence(c, "alice", System.currentTimeMillis())).isEmpty());
            assertEquals(2, db.read(c -> rows(c, "SELECT id FROM listen WHERE listener='alice'")).size());
            assertEquals(5, ok(server, "getSong", false, Map.of("id", other)).at("/song/userRating").asInt());
            var retried = ok(server, "startSparrowRadio", true, start).path("sonicRadio");
            assertEquals(original.path("stationId"), retried.path("stationId"));
            assertEquals(original.path("revision"), retried.path("revision"));
            assertEquals(original.at("/entry/0/id"), retried.at("/entry/0/id"));
            assertEquals(5, retried.at("/entry/0/userRating").asInt());
            assertEquals(revision, db.read(c -> one(c, "SELECT revision FROM catalog_state")));

            Path snapshot = root.resolve("snapshot.sqlite");
            db.exportSnapshot(snapshot);
            var restored = new Database(root.resolve("restored.sqlite"));
            restored.importSnapshot(snapshot);
            for (String user : List.of("alice", "bob"))
                assertEquals((Object) db.read(c -> TasteProfile.summary(c, user)), restored.read(c -> TasteProfile.summary(c, user)));
            assertEquals("back-to", restored.read(c -> one(c, "SELECT event_id FROM taste_reset_retry WHERE listener='alice'").get("event_id")));
            assertTrue(restored.read(c -> TasteProfile.evidence(c, "alice", System.currentTimeMillis())).isEmpty());
            var fresh = event("after", other, "replay", "complete", "tomorrow", null, System.currentTimeMillis(), 180000);
            ok(server, report, true, Map.of("events", PlexImport.json(List.of(fresh))));
            assertEquals(1, ok(server, get, false, Map.of()).at("/tasteProfile/events").asInt());
        } finally {
            server.stop();
        }
    }

    @Test
    void profileChartsUseOnlyTheListenersPositiveEvidence() throws Exception {
        var db = new Database(root.resolve("charts.sqlite"));
        String replay = (String) imported(db, audio("Repeated", 220)).get("id");
        String passive = (String) imported(db, audio("Background", 330)).get("id");
        String skip = (String) imported(db, audio("Skipped", 440)).get("id");
        db.write(c -> {
            update(c, "UPDATE track SET genre='Ambient' WHERE id=?", replay);
            update(c, "UPDATE track SET genre='Soul' WHERE id=?", passive);
            return null;
        });
        var server = server(db);
        try {
            long now = System.currentTimeMillis();
            var plays = List.of(event("1", replay, "replay", "complete", "s", null, now, 180000),
                    event("2", passive, "radio", "complete", "s", null, now, 180000),
                    event("3", skip, "queue", "skip", "s", null, now, 3000));
            ok(server, "reportSparrowListeningEvents", true, Map.of("events", PlexImport.json(plays)));
            String get = "getSparrowTasteProfile";
            var args = Map.of("includeVisualization", "true");
            assertFalse(ok(server, get, false, Map.of()).path("tasteProfile").has("visualization"));
            var view = ok(server, get, false, args).at("/tasteProfile/visualization");
            assertEquals(2, view.path("tracks").size());
            assertEquals(replay, view.at("/tracks/0/id").asText());
            assertEquals(passive, view.at("/tracks/1/id").asText());
            assertEquals("Ambient", view.at("/genres/0/name").asText());
            double strongest = view.at("/tracks/0/strength").asDouble();
            double other = view.at("/tracks/1/strength").asDouble();
            assertEquals(strongest / (strongest + other), view.at("/genres/0/share").asDouble(), 0.000001);
            var empty = api(server, "bob", get, false, args).at("/tasteProfile/visualization");
            assertTrue(empty.path("tracks").isArray() && empty.path("tracks").isEmpty());
            assertTrue(empty.path("genres").isArray() && empty.path("genres").isEmpty());
            ok(server, "resetSparrowTasteProfile", true, Map.of());
            assertEquals(empty, ok(server, get, false, args).at("/tasteProfile/visualization"));
        } finally {
            server.stop();
        }
    }

    private static Map<String, Object> event(String id, String track, String source, String action, String session,
                                             String station, long at, long heard) {
        var event = new HashMap<String, Object>(Map.of("eventId", id, "trackId", track, "source", source,
                "action", action, "sessionId", session, "occurredAt", at, "listenedMs", heard, "durationMs", 180000));
        if (station != null) event.put("stationId", station);
        return event;
    }

    @Test
    void fourHoursOnAStationEarnBoundedAnchorCreditAndIndependentReturnsEarnMore() throws Exception {
        Path file = root.resolve("returns.sqlite");
        var db = new Database(file);
        String anchor = (String) imported(db, audio("Anchor", 220)).get("id");
        String heard = (String) imported(db, audio("Heard", 330)).get("id");
        String skipped = (String) imported(db, audio("Skipped", 440)).get("id");
        var server = server(db);
        try {
            ok(server, "setSparrowSonicAnalysisPaused", true, Map.of("paused", "true"));
            ok(server, "setSparrowSonicEnabled", true, Map.of("enabled", "true"));
            long now = System.currentTimeMillis();
            var confidence = new ArrayList<Double>();
            for (String user : List.of("alice", "bob")) {
                var batch = api(server, user, "startSparrowRadio", true,
                        Map.of("requestId", "station", "seedId", anchor, "count", "2")).path("sonicRadio");
                assertEquals(2, batch.path("entry").size());
                assertTrue(db.read(c -> TasteProfile.evidence(c, user, now)).isEmpty());
                String station = batch.path("stationId").asText();
                var events = new ArrayList<Map<String, Object>>();
                // Same 80 three-minute tracks. Bob returns for an hour on four separate days.
                for (int i = 0; i < 80; i++) {
                    int visit = user.equals("bob") ? i / 20 : 0;
                    long gap = user.equals("bob") ? (3 - visit) * 86_400_000L : 0;
                    // Restarting station generation gives a fresh UUID even for the
                    // same seed. Only a distinct playback session is a return.
                    if (i % 20 == 0 && i != 0)
                        station = api(server, user, "startSparrowRadio", true,
                                Map.of("requestId", "restart-" + i, "seedId", anchor, "count", "2"))
                                .at("/sonicRadio/stationId").asText();
                    events.add(event("play-" + i, heard, "radio", "complete", "visit-" + visit,
                            station, now - (80 - i) * 180_000L - gap, 180000));
                }
                assertEquals("ok", api(server, user, "reportSparrowListeningEvents", true,
                        Map.of("events", PlexImport.json(events.subList(0, 1)))).path("status").asText());
                var brief = db.read(c -> TasteProfile.evidence(c, user, now)).stream()
                        .filter(t -> anchor.equals(t.getTrackId())).findFirst().orElseThrow();
                assertEquals("ok", api(server, user, "reportSparrowListeningEvents", true,
                        Map.of("events", PlexImport.json(events))).path("status").asText());
                var sustained = db.read(c -> TasteProfile.evidence(c, user, now));
                assertEquals(2, sustained.size(), "the unplayed recommendation earns no credit");
                var anchorTaste = sustained.stream().filter(t -> anchor.equals(t.getTrackId())).findFirst().orElseThrow();
                assertTrue(anchorTaste.getEvidence() > 0);
                assertTrue(anchorTaste.getConfidence() > brief.getConfidence());
                confidence.add(anchorTaste.getConfidence());
                var skip = event("skip", skipped, "shuffle", "skip", "visit-end", null, now, 3000);
                assertEquals("ok", api(server, user, "reportSparrowListeningEvents", true,
                        Map.of("events", PlexImport.json(List.of(skip)))).path("status").asText());
                var skippedTaste = trackTaste(db, user, skipped, now);
                assertTrue(skippedTaste.getEvidence() < 0 && skippedTaste.getConfidence() < 0.1);
                var manual = event("choice", skipped, "manual", "complete", "choice", null, now, 180_000);
                var replay = event("choice", skipped, "replay", "complete", "choice", null, now, 180_000);
                api(server, user, "reportSparrowListeningEvents", true,
                        Map.of("events", PlexImport.json(List.of(user.equals("alice") ? manual : replay))));
            }
            assertTrue(confidence.get(1) > confidence.get(0) + 0.2, confidence.toString());
            var manual = trackTaste(db, "alice", skipped, now);
            var replay = trackTaste(db, "bob", skipped, now);
            assertTrue(manual.getEvidence() > 0 && replay.getConfidence() > manual.getConfidence());
        } finally {
            server.stop();
        }
        // A v13 station already stores its anchor in state; recover it without creating a new revision.
        db.write(c -> {
            update(c, "DROP TABLE taste_event");
            update(c, "DROP TABLE taste_reset_retry");
            update(c, "DROP TABLE taste_reset");
            update(c, "ALTER TABLE sonic_station DROP COLUMN anchor_id");
            removeLaterTables(c);
            update(c, "PRAGMA user_version=13");
            return null;
        });
        new Database(file).read(c -> {
            for (var station : rows(c, "SELECT anchor_id,revision FROM sonic_station")) {
                assertEquals(anchor, station.get("anchor_id"));
                assertEquals(1, ((Number) station.get("revision")).intValue());
            }
            return null;
        });
    }

    private static void removeLaterTables(Connection c) throws SQLException {
        update(c, "DROP TABLE track_lyrics_cache");
        update(c, "DROP VIEW catalog_metadata_value");
        update(c, "DROP TABLE metadata_match");
        update(c, "DROP TABLE edition_art_override");
    }

    private static TrackTaste trackTaste(Database db, String user, String track, long now) throws Exception {
        return db.read(c -> TasteProfile.evidence(c, user, now)).stream()
                .filter(t -> track.equals(t.getTrackId())).findFirst().orElseThrow();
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
