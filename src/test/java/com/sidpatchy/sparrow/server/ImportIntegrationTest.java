package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ImportIntegrationTest {
    @TempDir Path root;

    @Test
    void snapshotUploadStreamsPastTheFormBodyLimit() throws Exception {
        Path source = root.resolve("upload.sqlite");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + source);
                var s = c.createStatement()) {
            s.executeUpdate(
                    """
                    CREATE TABLE library_sections(id INTEGER, name TEXT, section_type INTEGER);
                    INSERT INTO library_sections VALUES(3,'Music',8);
                    CREATE TABLE metadata_items(id INTEGER,library_section_id INTEGER,metadata_type INTEGER);
                    CREATE TABLE metadata_item_views(account_id INTEGER,library_section_id INTEGER,metadata_type INTEGER);
                    CREATE TABLE unmodeled_data(value BLOB);
                    INSERT INTO unmodeled_data VALUES(zeroblob(2000000));
                    """);
        }
        var db = new Database(root.resolve("target.sqlite"));
        var server =
                new Server(db, Map.of("alice", "secret", "bob", "secret"), null)
                        .start("127.0.0.1", 0);
        try (var http = HttpClient.newHttpClient()) {
            String base =
                    "http://127.0.0.1:"
                            + server.port()
                            + "/rest/uploadSparrowPlexImport.view?f=json&source=plex&filename=upload.sqlite&p=secret&u=";
            for (String user : List.of("bob", "alice")) {
                var response =
                        http.send(
                                HttpRequest.newBuilder(URI.create(base + user))
                                        .header("Content-Type", "application/octet-stream")
                                        .expectContinue(true)
                                        .POST(HttpRequest.BodyPublishers.ofFile(source))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                var result = Responses.JSON.readTree(response.body()).get("subsonic-response");
                if (user.equals("bob")) {
                    assertEquals("failed", result.get("status").asText());
                    assertEquals(50, result.get("error").get("code").asInt());
                } else {
                    assertEquals("ok", result.get("status").asText(), response.body());
                    var staged = result.get("plexImport");
                    assertEquals(Files.size(source), staged.get("bytes").asLong());
                    assertEquals(
                            HexFormat.of()
                                    .formatHex(
                                            java.security.MessageDigest.getInstance("SHA-256")
                                                    .digest(Files.readAllBytes(source))),
                            staged.get("checksum").asText());
                    assertEquals("inspected", staged.get("state").asText());
                    assertTrue(db.read(c -> rows(c, "SELECT * FROM plex_snapshot")).isEmpty());
                }
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void selectedPlexSnapshotRetainsUninterpretedDataAndLinksTranscodedEditions() throws Exception {
        Path source = root.resolve("selected.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + source);
                var s = c.createStatement()) {
            s.executeUpdate(
                    """
                    CREATE TABLE accounts(id INTEGER PRIMARY KEY,name TEXT);
                    INSERT INTO accounts VALUES(1,'Owner');
                    CREATE TABLE metadata_items(id INTEGER PRIMARY KEY,guid TEXT,metadata_type INTEGER,title TEXT,parent_id INTEGER,
                        library_section_id INTEGER,duration INTEGER,"index" INTEGER,year INTEGER);
                    INSERT INTO metadata_items VALUES(1,'artist',8,'Artist',NULL,3,NULL,NULL,NULL),
                        (2,'album',9,'Album',1,3,NULL,NULL,1995),(3,'plex://track/a',10,'Song',2,3,NULL,1,1995),
                        (4,'plex://track/book',10,'Book',NULL,4,10000,1,NULL);
                    CREATE TABLE media_items(id INTEGER,metadata_item_id INTEGER,duration INTEGER);
                    INSERT INTO media_items VALUES(1,3,1000);
                    CREATE TABLE metadata_item_views(id INTEGER PRIMARY KEY,guid TEXT,metadata_type INTEGER,account_id INTEGER,
                        viewed_at INTEGER,grandparent_title TEXT,parent_title TEXT,title TEXT,library_section_id INTEGER);
                    INSERT INTO metadata_item_views VALUES(1,'plex://track/a',10,1,1704067200,'Artist','Album','Song',3),
                        (2,'plex://track/book',10,1,1704067200,'Author','Book','Book',4);
                    CREATE TABLE metadata_item_settings(id INTEGER PRIMARY KEY,guid TEXT,account_id INTEGER,view_count INTEGER,rating REAL,
                        skip_count INTEGER,view_offset INTEGER);
                    INSERT INTO metadata_item_settings VALUES(1,'plex://track/a',1,9,8,3,250),(2,'plex://track/book',1,6,8,2,200);
                    CREATE TABLE statistics_media(id INTEGER PRIMARY KEY,account_id INTEGER,metadata_type INTEGER,device_id INTEGER,timespan INTEGER,at INTEGER,count INTEGER,duration INTEGER);
                    INSERT INTO statistics_media VALUES(1,1,10,12,3,1704067200,2,5);
                    CREATE TABLE unmodeled_data(value TEXT);
                    INSERT INTO unmodeled_data VALUES('keep this exactly');
                    """);
        }
        Path folder = Files.createDirectory(root.resolve("local-album"));
        assertEquals(
                0,
                new ProcessBuilder(
                                "ffmpeg",
                                "-v",
                                "error",
                                "-f",
                                "lavfi",
                                "-i",
                                "sine=duration=1",
                                "-metadata",
                                "title=Song",
                                "-metadata",
                                "artist=Artist",
                                "-metadata",
                                "album=Album",
                                "-metadata",
                                "track=1",
                                folder.resolve("Song.flac").toString())
                        .start()
                        .waitFor());
        var db = new Database(root.resolve("selected-target.sqlite"));
        new Accounts(db, Map.of("alice", "secret"), null);
        String edition = EditionImporter.scan(db, folder, null);
        var mapping =
                new PlexImport.Mapping(
                        "selected", Map.of("1", "alice"), Map.of(), Set.of(3L), false);
        byte[] original = Files.readAllBytes(source);
        String checksum =
                HexFormat.of()
                        .formatHex(
                                java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(original));
        var archive =
                new PlexAdmin.Archive(
                        source, checksum, source.getFileName().toString(), original.length);
        var preview = new PlexImport(mapping).run(db, source, true, false, archive);
        assertEquals(1, preview.get("links").get("metadataMatches"));
        assertTrue(db.read(c -> rows(c, "SELECT * FROM plex_snapshot")).isEmpty());
        new PlexImport(mapping).run(db, source, false, false, archive);
        assertEquals(1, db.read(c -> rows(c, "SELECT id FROM track")).size());
        assertEquals(1, db.read(c -> rows(c, "SELECT * FROM plex_event")).size());
        assertEquals(1, db.read(c -> rows(c, "SELECT * FROM plex_activity")).size());
        String track =
                (String)
                        db.read(c -> one(c, "SELECT id FROM track WHERE edition_id=?", edition))
                                .get("id");
        var song = db.read(c -> ListenerLibrary.song(c, "alice", track));
        assertEquals(3, ((Number) song.get("sparrowSkipCount")).intValue());
        assertEquals(250, ((Number) song.get("sparrowResumeOffset")).intValue());
        assertNotNull(song.get("sparrowWaveform"));
        var chart =
                Responses.JSON.valueToTree(
                        db.read(c ->
                                ListeningCharts.chart(c, "alice", "track", "all", null, null, 10)));
        assertEquals(9, chart.at("/listeningChart/items/0/plays").asInt());
        assertEquals(track, chart.at("/listeningChart/items/0/trackItem/id").asText());
        Path recovered = root.resolve("recovered.db");
        PlexAdmin.exportArchive(db, checksum, recovered);
        assertArrayEquals(original, Files.readAllBytes(recovered));
        new PlexImport(mapping).run(db, source, false, false, archive);
        assertEquals(1, db.read(c -> rows(c, "SELECT * FROM plex_event")).size());
        assertEquals(1, db.read(c -> rows(c, "SELECT * FROM plex_snapshot")).size());
    }

    @Test
    void metadataRefreshReportsCheckedItemsAndPersistsFailures() throws Exception {
        var db = new Database(root.resolve("metadata.sqlite"));
        var folder = Files.createDirectory(root.resolve("album"));
        assertEquals(0, new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                "sine=duration=1", "-metadata", "title=Song", "-metadata", "artist=Artist",
                "-metadata", "album=Album", folder.resolve("01.flac").toString()).start().waitFor());
        String edition = EditionImporter.scan(db, folder, null);
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        provider.createContext("/", request -> {
            try (request) {
                if (request.getRequestURI().getPath().equals("/release-group")) {
                    entered.countDown();
                    try {
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    request.sendResponseHeaders(400, -1);
                } else {
                    byte[] json = "{}".getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, json.length);
                    request.getResponseBody().write(json);
                }
            }
        });
        provider.start();
        db.write(c -> {
            update(c, "INSERT INTO server_setting(name,value) VALUES('provider.musicBrainzUrl',?)",
                    "http://127.0.0.1:" + provider.getAddress().getPort());
            // Keep this progress/persistence test offline after the release lookup failure.
            update(c, "INSERT INTO metadata_match(scope,entity_id,field,value,source)"
                    + " VALUES('edition',?,'mbid','','test')", edition);
            update(c, "INSERT INTO metadata_match(scope,entity_id,field,value,source)"
                    + " SELECT 'artist',g.artist_id,'mbid','','test' FROM album_group g"
                    + " JOIN edition e ON e.group_id=g.id WHERE e.id=?", edition);
            return null;
        });
        var scan = new LibraryScan(db);
        try {
            var started = Responses.JSON.valueToTree(scan.enrich(null, null, false, null)).path("scanStatus");
            assertTrue(started.path("scanning").asBoolean());
            assertEquals("metadata", started.path("operation").asText());
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
            var running = Responses.JSON.valueToTree(scan.report()).path("scanStatus");
            assertEquals("Checking release metadata", running.path("phase").asText());
            assertEquals(0, running.path("phaseCompleted").asInt());
            assertEquals(1, running.path("phaseTotal").asInt());
            assertTrue(running.path("currentPath").asText().contains("Album"));
            release.countDown();
            var deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
            var finished = running;
            while (finished.path("scanning").asBoolean()) {
                assertTrue(System.nanoTime() < deadline, finished.toString());
                Thread.sleep(100);
                finished = Responses.JSON.valueToTree(scan.report()).path("scanStatus");
            }
            assertEquals("Completed with issues", finished.path("phase").asText());
            assertEquals(1, finished.path("metadataChecked").asInt());
            assertEquals(1, finished.path("issueCount").asInt());
            assertTrue(finished.at("/issues/0/reason").asText().contains("HTTP 400"));
            var restored = Responses.JSON.valueToTree(new LibraryScan(db).report()).path("scanStatus");
            assertEquals(finished, restored);
        } finally {
            release.countDown();
            scan.stop();
            provider.stop(0);
        }
    }

    @Test
    void recognitionUsesFingerprintThenCachesTheEntireRelease() throws Exception {
        Path folder = Files.createDirectory(root.resolve("untagged"));
        assertEquals(
                0,
                new ProcessBuilder(
                                "ffmpeg",
                                "-v",
                                "error",
                                "-f",
                                "lavfi",
                                "-i",
                                "sine=duration=15",
                                folder.resolve("unknown.flac").toString())
                        .inheritIO()
                        .start()
                        .waitFor());
        var db = new Database(root.resolve("db"));
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        String release = UUID.randomUUID().toString(),
                group = UUID.randomUUID().toString(),
                recording = UUID.randomUUID().toString();
        provider.createContext(
                "/",
                request -> {
                    calls.incrementAndGet();
                    String path = request.getRequestURI().getPath();
                    String json;
                    if (path.equals("/acoustid")) {
                        String body =
                                new String(
                                        request.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8);
                        json =
                                body.contains("duration=15") && body.matches(".*fingerprint=.{8,}")
                                        ? "{\"status\":\"ok\",\"results\":[{\"score\":1,\"recordings\":[{\"id\":\""
                                                + recording
                                                + "\"}]}]}"
                                        : "{}";
                    } else if (path.equals("/release")) {
                        json = "{\"release-count\":1,\"releases\":[{\"id\":\"" + release + "\"}]}";
                    } else {
                        json =
                                """
                                {"id":"%s","title":"666","date":"2024","artist-credit":[{"name":"Aphrodite's Child"}],
                                 "release-group":{"id":"%s","title":"666","first-release-date":"1972"},
                                 "media":[{"position":1,"tracks":[{"id":"slot","position":1,"title":"Opening","length":15000,
                                 "recording":{"id":"%s"}}]}]}
                                """
                                        .formatted(release, group, recording);
                    }
                    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, bytes.length);
                    try (var out = request.getResponseBody()) {
                        out.write(bytes);
                    }
                });
        provider.start();
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        String id;
        try {
            id =
                    EditionImporter.scan(
                            db,
                            folder,
                            null,
                            null,
                            true,
                            new Recognition(base, base + "/acoustid", "fixture"));
            assertEquals(3, calls.get());
        } finally {
            provider.stop(0);
        }
        assertEquals(id, EditionImporter.scan(db, folder, null));
        var album = db.read(c -> Catalog.album(c, id));
        assertEquals("666", album.get("name"));
        assertEquals(1972, album.get("year"));
        assertEquals(Map.of("year", 2024), album.get("releaseDate"));
        assertEquals(release, album.get("musicBrainzId"));
    }

    @Test
    void plexPreviewRetryAndUnmatchedData() throws Exception {
        var source = root.resolve("plex.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + source);
                var s = c.createStatement()) {
            s.executeUpdate(
                    """
                    CREATE TABLE accounts(id INTEGER PRIMARY KEY,name TEXT);
                    CREATE TABLE metadata_items(id INTEGER PRIMARY KEY,guid TEXT,metadata_type INTEGER,title TEXT,parent_id INTEGER);
                    CREATE TABLE media_items(id INTEGER,metadata_item_id INTEGER);
                    CREATE TABLE media_parts(media_item_id INTEGER,file TEXT);
                    CREATE TABLE metadata_item_views(id INTEGER PRIMARY KEY,guid TEXT,metadata_type INTEGER,account_id INTEGER,
                        viewed_at INTEGER,grandparent_title TEXT,parent_title TEXT,title TEXT);
                    CREATE TABLE metadata_item_settings(id INTEGER PRIMARY KEY,guid TEXT,account_id INTEGER,view_count INTEGER,rating REAL);
                    CREATE TABLE metadata_item_accounts(metadata_item_id INTEGER,account_id INTEGER);
                    CREATE TABLE play_queue_generators(id INTEGER,playlist_id INTEGER,metadata_item_id INTEGER,"order" REAL);
                    INSERT INTO accounts VALUES(1,'Plex Owner'),(2,'Plex Guest');
                    INSERT INTO metadata_items VALUES(1,'plex://track/a',10,'A',4),(2,'plex://track/b',10,'B',4),
                        (3,'list',15,'Favourites',NULL),(4,'plex://album/album',9,'Album',NULL);
                    INSERT INTO media_items VALUES(1,1),(2,2);
                    INSERT INTO media_parts VALUES(1,'/plex/Album/A.flac'),(2,'/plex/Album/B.flac');
                    INSERT INTO metadata_item_accounts VALUES(3,1);
                    INSERT INTO play_queue_generators VALUES(1,3,2,2),(2,3,1,1);
                    INSERT INTO metadata_item_views VALUES(1,'plex://track/a',10,1,1704067200,'Artist','Album','A'),
                        (2,'deleted',10,1,1704067200,'Artist','Lost album','Lost song'),
                        (3,'plex://track/a',10,2,1704067200,'Artist','Album','A');
                    INSERT INTO metadata_item_settings VALUES(1,'plex://track/a',1,9,8),(2,'unknown',1,70,4);
                    """);
        }
        var db = new Database(root.resolve("target"));
        new Accounts(db, Map.of("alice", "test-alice", "bob", "test-bob"), null);
        OidcService.link(
                db, "https://auth.example.com/application/o/sparrow/", "guest-subject", "bob");
        var inventory = Responses.JSON.valueToTree(PlexImport.inventory(db, source, "plex"));
        assertEquals("Plex Owner", inventory.at("/plexAccounts/0/name").asText());
        assertEquals(2, inventory.at("/plexAccounts/0/musicPlays").asInt());
        assertEquals("alice", inventory.at("/sparrowProfiles/0/username").asText());
        assertEquals("oidc", inventory.at("/sparrowProfiles/1/authProvider").asText());
        var typo = new PlexImport(new PlexImport.Mapping("plex", Map.of("1", "alcie"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> typo.run(db, source, false));
        var unknown =
                new PlexImport(new PlexImport.Mapping("plex", Map.of("99", "alice"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> unknown.run(db, source, false, true));
        assertTrue(db.read(c -> rows(c, "SELECT * FROM plex_account")).isEmpty());
        var mapping =
                new PlexImport.Mapping(
                        "plex", Map.of("1", "alice", "2", "bob"), Map.of("/plex", root.toString()));
        var preview = new PlexImport(mapping).run(db, source, true);
        assertEquals(2, preview.get("alice").get("newViews"));
        assertTrue(db.read(c -> rows(c, "SELECT * FROM plex_event")).isEmpty());
        assertTrue(db.read(c -> rows(c, "SELECT * FROM plex_account")).isEmpty());
        var selected =
                new PlexImport(
                        new PlexImport.Mapping("plex", Map.of("1", "alice"), mapping.paths()));
        var partial = selected.run(db, source, false);
        assertEquals(2, partial.get("alice").get("newViews"));
        assertEquals(1, partial.get("unmapped Plex account 2").get("views"));
        assertTrue(
                db.read(c -> rows(c, "SELECT * FROM plex_event WHERE listener='bob'")).isEmpty());
        new PlexImport(mapping).run(db, source, false);
        var retry = new PlexImport(mapping).run(db, source, false);
        assertEquals(2, retry.get("alice").get("previousViews"));
        assertEquals(1, retry.get("bob").get("previousViews"));
        assertEquals(1, retry.get("alice").get("unclassifiedSettings"));
        var saved = Responses.JSON.valueToTree(PlexImport.inventory(db, source, "plex"));
        assertEquals("alice", saved.at("/savedMappings/1").asText());
        assertEquals("bob", saved.at("/savedMappings/2").asText());
        var remap = new PlexImport(new PlexImport.Mapping("plex", Map.of("1", "bob"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> remap.run(db, source, false));
        assertEquals(
                2,
                db.read(c -> rows(c, "SELECT source_id FROM plex_event WHERE listener='alice'"))
                        .size());
        var entries = db.read(c -> rows(c, "SELECT title FROM plex_entry ORDER BY position"));
        assertEquals(List.of(Map.of("title", "A"), Map.of("title", "B")), entries);
        var stats = Responses.JSON.valueToTree(db.read(c -> ListenerLibrary.lifetime(c, "alice")));
        assertEquals(
                10,
                stats.at("/listeningStats/plexPlays").asInt()); // 9 reported + one unmatched play
        var review =
                Responses.JSON.valueToTree(db.read(c -> ListenerLibrary.review(c, "alice", 2024)));
        assertEquals(2, review.at("/yearInReview/artist/0/plays").asInt());
        var chart =
                Responses.JSON.valueToTree(
                        db.read(c ->
                                ListeningCharts.chart(
                                        c, "alice", "artist", "all", null, null, 10)));
        assertEquals("Artist", chart.at("/listeningChart/items/0/name").asText());
        assertEquals(10, chart.at("/listeningChart/items/0/plays").asInt());
        var music = Files.createDirectory(root.resolve("Album"));
        for (String name : List.of("A", "B")) {
            assertEquals(
                    0,
                    new ProcessBuilder(
                                    "ffmpeg",
                                    "-v",
                                    "error",
                                    "-f",
                                    "lavfi",
                                    "-i",
                                    "sine=duration=0.2",
                                    "-metadata",
                                    "title=" + name,
                                    "-metadata",
                                    "artist=Artist",
                                    "-metadata",
                                    "album=Album",
                                    music.resolve(name + ".flac").toString())
                            .inheritIO()
                            .start()
                            .waitFor());
        }
        assertEquals(Map.of("readyAlbums", 1), new PlexImport(mapping).media(db, source, true));
        assertEquals(Map.of("importedAlbums", 1), new PlexImport(mapping).media(db, source, false));
        var linked = new PlexImport(mapping).run(db, source, false);
        assertEquals(1, linked.get("alice").get("unlinkedViews"));
        String playlist =
                (String)
                        db.read(c -> ListenerLibrary.playlists(c, "alice", null))
                                .getFirst()
                                .get("id");
        var tracks =
                Responses.JSON
                        .valueToTree(db.read(c -> ListenerLibrary.playlist(c, "alice", playlist)))
                        .get("entry");
        assertEquals("A", tracks.get(0).get("title").asText());
        assertEquals("B", tracks.get(1).get("title").asText());
        var song = db.read(c -> ListenerLibrary.song(c, "alice", tracks.get(0).get("id").asText()));
        assertEquals(4, song.get("userRating"));
        assertEquals(9, ((Number) song.get("playCount")).intValue());
        assertThrows(
                Database.Missing.class,
                () -> db.read(c -> ListenerLibrary.playlist(c, "bob", playlist)));

        var reservedDb = new Database(root.resolve("reserved"));
        var reserved =
                new PlexImport(
                        new PlexImport.Mapping("plex", Map.of("2", "future-listener"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> reserved.run(reservedDb, source, false));
        assertEquals(
                1,
                reserved.run(reservedDb, source, false, true)
                        .get("future-listener")
                        .get("newViews"));
        assertEquals(
                1,
                reserved.run(reservedDb, source, false)
                        .get("future-listener")
                        .get("previousViews"));
        var reservedInventory =
                Responses.JSON.valueToTree(PlexImport.inventory(reservedDb, source, "plex"));
        assertEquals("reserved", reservedInventory.at("/sparrowProfiles/0/status").asText());
        OidcService.link(
                reservedDb,
                "https://auth.example.com/application/o/sparrow/",
                "future-subject",
                "future-listener");
        assertEquals(
                1,
                reservedDb
                        .read(c ->
                                rows(
                                        c,
                                        "SELECT source_id FROM plex_event WHERE"
                                                + " listener='future-listener'"))
                        .size());
    }
}
