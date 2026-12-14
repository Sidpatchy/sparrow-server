package com.sidpatchy.sparrow.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.javalin.Javalin;

import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.flac.FlacTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

class EditionPlaybackTest {
    // One FLAC frame of mono silence. Tests write real Vorbis comments before importing.
    private static final String FLAC =
            "ZkxhQwAAACIBkAGQAAANAAANAfQA8AAAAZBrQxvy2nyTErPlwh5n9lkbhAAALAwAAABMYXZmNjMuMS4xMDIBAAAAFAAAAGVuY29kZXI9TGF2ZjYzLjEuMTAy//h0CAABjyQAAAB9Xw==";
    @TempDir Path root;
    private Database db;
    private Javalin server;
    private TransferGovernor transfers;
    private String pgUrl, pgSchema;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        pgUrl = System.getenv("SPARROW_TEST_POSTGRES_URL");
        if (pgUrl == null) db = new Database(root.resolve("sparrow.db"));
        else {
            pgSchema = "sparrow_test_" + java.util.UUID.randomUUID().toString().replace("-", "");
            try (var c = java.sql.DriverManager.getConnection(pgUrl);
                    var s = c.createStatement()) {
                s.executeUpdate("CREATE SCHEMA " + pgSchema);
            }
            db =
                    new Database(
                            pgUrl
                                    + (pgUrl.contains("?") ? "&" : "?")
                                    + "currentSchema="
                                    + pgSchema);
        }
        transfers = new TransferGovernor(2048, 2);
        server = new Server(db, Map.of("alice", "first", "bob", "second"),
                OidcSettings.configured(db), transfers).start("127.0.0.1", 0);
    }

    @AfterEach
    void stop() throws SQLException {
        if (server != null) server.stop();
        if (pgSchema != null)
            try (var c = java.sql.DriverManager.getConnection(pgUrl);
                    var s = c.createStatement()) {
                s.executeUpdate("DROP SCHEMA " + pgSchema + " CASCADE");
            }
    }

    @Test
    void browserSessionsRestoreAndRevokeWithoutSavingPasswords() throws Exception {
        var created =
                sessionRequest("createSparrowSession", null, "same-origin", "u=alice&p=first");
        var envelope = Responses.JSON.readTree(created.body()).get("subsonic-response");
        assertEquals("alice", envelope.at("/session/username").asText());
        String setCookie = created.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.contains("HttpOnly"));
        assertTrue(setCookie.toLowerCase().contains("samesite=strict"));
        assertTrue(setCookie.contains("Max-Age=2592000"));
        String cookie = setCookie.split(";", 2)[0];
        assertEquals(
                "alice",
                sessionBody(sessionRequest("getSparrowSession", cookie, "same-origin", null))
                        .at("/session/username")
                        .asText());
        assertEquals(
                "ok",
                sessionBody(sessionRequest("ping", cookie, "same-origin", "sessionUser=alice"))
                        .get("status")
                        .asText());
        assertEquals(
                40,
                sessionBody(sessionRequest("ping", cookie, "same-origin", "sessionUser=bob"))
                        .at("/error/code")
                        .asInt());
        assertEquals(
                50,
                sessionBody(sessionRequest("ping", cookie, "same-site", null))
                        .at("/error/code")
                        .asInt());
        assertEquals(
                40,
                sessionBody(sessionRequest("ping", cookie, "same-origin", "u=bob&p=wrong"))
                        .at("/error/code")
                        .asInt());
        assertEquals(
                "ok",
                sessionBody(
                                sessionRequest(
                                        "deleteSparrowSession",
                                        cookie,
                                        "same-origin",
                                        "sessionUser=alice"))
                        .get("status")
                        .asText());
        assertEquals(
                40,
                sessionBody(sessionRequest("getSparrowSession", cookie, "same-origin", null))
                        .at("/error/code")
                        .asInt());

        String apiKey = Accounts.createKey(db, "alice", "browser test");
        String keyCookie =
                sessionRequest("createSparrowSession", null, "same-origin", "apiKey=" + apiKey)
                        .headers()
                        .firstValue("Set-Cookie")
                        .orElseThrow()
                        .split(";", 2)[0];
        assertEquals(
                "alice",
                sessionBody(sessionRequest("getSparrowSession", keyCookie, "same-origin", null))
                        .at("/session/username")
                        .asText());
        db.write(c -> {
            Database.update(c, "DELETE FROM api_key WHERE token_hash=?", Accounts.hash(apiKey));
            return null;
        });
        assertEquals(
                40,
                sessionBody(sessionRequest("getSparrowSession", keyCookie, "same-origin", null))
                        .at("/error/code")
                        .asInt());
    }

    private HttpResponse<String> sessionRequest(
            String method, String cookie, String site, String form) throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:"
                                                + server.port()
                                                + "/rest/"
                                                + method
                                                + ".view?v=1.16.1&c=test&f=json"))
                        .header("Sec-Fetch-Site", site);
        if (cookie != null) request.header("Cookie", cookie);
        if (form != null)
            request.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode sessionBody(HttpResponse<String> response) throws Exception {
        return Responses.JSON.readTree(response.body()).get("subsonic-response");
    }

    @Test
    void mediaArtworkRequiresAuthenticationToIssueAndServesOnlyTheRequestedThumbnail()
            throws Exception {
        Path folder = Files.createDirectory(root.resolve("media-artwork"));
        tagged(folder.resolve("track.flac"), 1, 1, "Opening");
        var image = new java.awt.image.BufferedImage(640, 320, java.awt.image.BufferedImage.TYPE_INT_RGB);
        javax.imageio.ImageIO.write(image, "png", folder.resolve("cover.png").toFile());
        String edition = EditionImporter.scan(db, folder, null);
        String cover = api("alice", "getAlbum", "id=" + edition).at("/album/coverArt").asText();
        String method = "createSparrowMediaArtwork";

        var denied = sessionBody(sessionRequest(method, null, "same-origin", "id=" + cover));
        assertEquals("failed", denied.path("status").asText());
        assertTrue(denied.at("/mediaArtwork/token").isMissingNode());
        var session = sessionRequest("createSparrowSession", null, "same-origin", "u=alice&p=first");
        String cookie = session.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        var issued = sessionRequest(method, cookie, "same-origin", "sessionUser=alice&id=" + cover);
        assertEquals("private, no-store", issued.headers().firstValue("Cache-Control").orElseThrow());
        String token = sessionBody(issued).at("/mediaArtwork/token").asText();
        assertFalse(token.isEmpty());

        URI mediaArtwork = uri("alice", "ping", "").resolve("/rest/media-artwork/" + token);
        var artworkResponse = client.send(
                HttpRequest.newBuilder(mediaArtwork).build(), HttpResponse.BodyHandlers.ofByteArray());
        var coverResponse = client.send(
                HttpRequest.newBuilder(uri("alice", "getCoverArt", "id=" + cover + "&size=320")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, artworkResponse.statusCode());
        assertEquals("image/jpeg", artworkResponse.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("private, no-store", artworkResponse.headers().firstValue("Cache-Control").orElseThrow());
        assertArrayEquals(coverResponse.body(), artworkResponse.body());
        assertArrayEquals(artworkResponse.body(), client.send(
                HttpRequest.newBuilder(URI.create(mediaArtwork + "?id=unrelated&size=0")).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body());
        assertEquals(404, client.send(
                HttpRequest.newBuilder(URI.create(mediaArtwork + "-invalid")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    @Test
    void fiveEditionsOneDiscographyAndIndependentPreferences() throws Exception {
        String preferred = null;
        for (int i = 0; i < 5; i++) {
            Path dir = Files.createDirectory(root.resolve("edition-" + i));
            tagged(dir.resolve("b.flac"), 2, 1, "Disc two");
            tagged(dir.resolve("a.flac"), 1, 2, "Disc one");
            preferred = EditionImporter.scan(db, dir, "Edition " + i);
        }
        var artist = api("alice", "getArtists", "").at("/artists/index/0/artist/0/id").asText();
        var albums = api("alice", "getArtist", "id=" + artist).at("/artist/album");
        assertEquals(5, albums.size());
        var groups =
                api("alice", "getSparrowAlbumGroups", "artistId=" + artist)
                        .at("/albumGroups/group");
        assertEquals(1, groups.size());
        String group = "id=" + groups.get(0).get("id").asText();
        String defaultEdition =
                api("bob", "getSparrowAlbumGroup", group)
                        .at("/albumGroup/resolvedEditionId")
                        .asText();
        assertNotEquals(preferred, defaultEdition);

        api("alice", "setSparrowPreferredEdition", group + "&editionId=" + preferred);
        var view = api("alice", "getSparrowAlbumGroup", group).get("albumGroup");
        assertEquals(5, view.get("edition").size());
        assertEquals(preferred, view.get("resolvedEditionId").asText());
        var aliceSummary = api("alice", "getSparrowAlbumGroups", "artistId=" + artist + "&includeAlbums=true")
                .at("/albumGroups/group/0/album");
        assertEquals(preferred, aliceSummary.path("id").asText());
        assertFalse(aliceSummary.has("song"));
        assertEquals(view.get("album"),
                api("alice", "getSparrowAlbumGroups", "artistId=" + artist + "&includeTracks=true")
                        .at("/albumGroups/group/0/album"));
        var compactAlbum = view.get("album").deepCopy();
        for (var song : compactAlbum.get("song"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) song).remove("sparrowWaveform");
        assertEquals(compactAlbum, api("alice", "getSparrowAlbumGroups",
                "artistId=" + artist + "&includeTracks=true&includeWaveforms=false")
                .at("/albumGroups/group/0/album"));
        assertEquals(defaultEdition,
                api("bob", "getSparrowAlbumGroups", "artistId=" + artist + "&includeAlbums=true")
                        .at("/albumGroups/group/0/album/id").asText());
        var overview = api("alice", "getSparrowLibraryOverview", "").get("libraryOverview");
        assertEquals(1, overview.get("albums").asInt());
        assertEquals(10, overview.get("tracks").asInt());
        assertEquals(1, overview.get("artists").asInt());
        var waveform =
                api("alice", "getSparrowWaveform", "id=" + view.at("/album/song/0/id").asText())
                        .get("waveform");
        assertEquals(96, waveform.get("peak").size());
        assertEquals(512, waveform.get("loudness").size());
        for (var level : waveform.get("loudness")) {
            assertTrue(level.asDouble() >= 0 && level.asDouble() <= 1);
        }
        assertTrue(waveform.get("samplingRate").asInt() > 0);
        assertEquals("Disc one", view.at("/album/song/0/title").asText());
        assertEquals("Disc two", view.at("/album/song/1/title").asText());
        assertEquals(1972, view.at("/album/year").asInt());
        assertEquals(1972, view.at("/album/originalReleaseDate/year").asInt());
        assertEquals(2024, view.at("/album/releaseDate/year").asInt());
        assertEquals(
                defaultEdition,
                api("bob", "getSparrowAlbumGroup", group)
                        .at("/albumGroup/resolvedEditionId")
                        .asText());
        assertEquals(
                5,
                api("alice", "getAlbumList2", "type=byYear&fromYear=1972&toYear=1972")
                        .at("/albumList2/album")
                        .size());
        assertEquals(
                0,
                api("alice", "getAlbumList2", "type=byYear&fromYear=2024&toYear=2024")
                        .at("/albumList2/album")
                        .size());

        Path dir = root.resolve("edition-4");
        Files.delete(dir.resolve("a.flac"));
        Files.delete(dir.resolve("b.flac"));
        EditionImporter.scan(db, dir, null);
        var fallback = api("alice", "getSparrowAlbumGroup", group).get("albumGroup");
        assertEquals(preferred, fallback.get("preferredEditionId").asText());
        assertEquals(defaultEdition, fallback.get("resolvedEditionId").asText());
        assertEquals(defaultEdition,
                api("alice", "getSparrowAlbumGroups", "artistId=" + artist + "&includeAlbums=true")
                        .at("/albumGroups/group/0/album/id").asText());
        assertEquals(fallback.get("album"),
                api("alice", "getSparrowAlbumGroups", "artistId=" + artist + "&includeTracks=true")
                        .at("/albumGroups/group/0/album"));
    }

    @Test
    void managedDownloadsRespectCapacityPermissionsAndRangeResponses() throws Exception {
        Path dir = Files.createDirectory(root.resolve("managed"));
        Path path = dir.resolve("01.flac");
        tagged(path, 1, 1, "Managed");
        String edition = EditionImporter.scan(db, dir, null);
        String track = api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText();
        URI cache = uri("alice", "cacheSparrowAudio", "id=" + track + "&format=raw");
        try (var first = transfers.admit(); var second = transfers.admit()) {
            var busy = client.send(HttpRequest.newBuilder(cache).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(429, busy.statusCode());
            assertEquals("5", busy.headers().firstValue("Retry-After").orElseThrow());
            ApiContract.validatePath("/rest/cacheSparrowAudio", "get", 429, Responses.JSON.readTree(busy.body()));
            var playback = client.send(HttpRequest.newBuilder(uri("alice", "stream", "id=" + track)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertArrayEquals(Files.readAllBytes(path), playback.body());
            assertEquals("ok", api("alice", "ping", "").get("status").asText());
            assertEquals(2, api("alice", "getSparrowTransferStatus", "").at("/transferStatus/activeDownloads").asInt());
        }
        var partial = client.send(HttpRequest.newBuilder(cache).header("Range", "bytes=0-31").build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, partial.statusCode());
        assertArrayEquals(java.util.Arrays.copyOf(Files.readAllBytes(path), 32), partial.body());
        var invalid = client.send(HttpRequest.newBuilder(cache).header("Range", "bytes=999999999-").build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(416, invalid.statusCode());
        assertEquals(0, api("alice", "getSparrowTransferStatus", "").at("/transferStatus/activeDownloads").asInt());
        api("alice", "updateUser", "username=bob&downloadRole=false");
        var denied = client.send(HttpRequest.newBuilder(uri("bob", "cacheSparrowAudio", "id=" + track + "&format=raw")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(50, Responses.JSON.readTree(denied.body()).at("/subsonic-response/error/code").asInt());
        var statusDenied = client.send(HttpRequest.newBuilder(uri("bob", "getSparrowTransferStatus", "")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(50, Responses.JSON.readTree(statusDenied.body()).at("/subsonic-response/error/code").asInt());
        api("alice", "updateUser", "username=alice&maxBitRate=96");
        var capped = client.send(HttpRequest.newBuilder(cache).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("audio/mpeg", capped.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(capped.body().length > 0);
    }

    @Test
    void historySurvivesRenameReplacementAndBackup() throws Exception {
        Path dir = Files.createDirectory(root.resolve("edition"));
        Path path = dir.resolve("01.flac");
        tagged(path, 1, 1, "Original");
        String edition = EditionImporter.scan(db, dir, "My reissue");
        String track = api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText();
        String play = "id=" + track + "&time=1704067200000";
        api("alice", "scrobble", play + "&submission=false");
        assertEquals(
                0,
                api("alice", "getSparrowYearInReview", "year=2024")
                        .at("/yearInReview/album")
                        .size());
        api("alice", "scrobble", play);
        api("alice", "scrobble", play);
        assertEquals(1, api("alice", "getSparrowRecentPlays", "").at("/recentPlays/play").size());
        assertEquals(0, api("bob", "getSparrowRecentPlays", "").at("/recentPlays/play").size());

        Path renamed = Files.move(path, dir.resolve("renamed.flac"));
        EditionImporter.scan(db, dir, null);
        assertEquals(
                track, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText());
        var stream =
                client.send(
                        HttpRequest.newBuilder(uri("alice", "stream", "id=" + track)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(Files.readAllBytes(renamed), stream.body());
        var downloaded =
                client.send(
                        HttpRequest.newBuilder(uri("alice", "download", "id=" + track)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(stream.body(), downloaded.body());
        api("alice", "updateUser", "username=bob&downloadRole=false");
        var denied =
                client.send(
                        HttpRequest.newBuilder(
                                        uri(
                                                "bob",
                                                "downloadSparrowAudio",
                                                "id=" + track + "&format=opus"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        var envelope = Responses.JSON.readTree(denied.body());
        ApiContract.validate("downloadSparrowAudio", "get", envelope);
        assertEquals(50, envelope.at("/subsonic-response/error/code").asInt());
        for (String format : java.util.List.of("opus", "mp3")) {
            URI encoded =
                    uri(
                            "alice",
                            "downloadSparrowAudio",
                            "id=" + track + "&format=" + format + "&maxBitRate=96");
            var full =
                    client.send(
                            HttpRequest.newBuilder(encoded).build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(
                    Catalog.mime(format), full.headers().firstValue("Content-Type").orElseThrow());
            var slice =
                    client.send(
                            HttpRequest.newBuilder(encoded).header("Range", "bytes=0-31").build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, slice.statusCode());
            assertArrayEquals(java.util.Arrays.copyOf(full.body(), 32), slice.body());
        }
        var partial =
                client.send(
                        HttpRequest.newBuilder(uri("alice", "stream", "id=" + track))
                                .header("Range", "bytes=0-31")
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, partial.statusCode());
        assertEquals(
                "bytes 0-31/" + stream.body().length,
                partial.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOf(stream.body(), 32), partial.body());

        Path moved = Files.move(dir, root.resolve("moved"));
        EditionImporter.scan(db, moved, null, edition);
        assertEquals(
                track, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText());
        tagged(moved.resolve("renamed.flac"), 1, 1, "Replacement");
        EditionImporter.scan(db, moved, null);
        assertEquals(
                track, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText());
        assertEquals(
                "Replacement", api("alice", "getSong", "id=" + track).at("/song/title").asText());
        var replace =
                new ProcessBuilder(
                                "ffmpeg",
                                "-loglevel",
                                "error",
                                "-y",
                                "-f",
                                "lavfi",
                                "-i",
                                "sine=duration=0.2",
                                "-metadata",
                                "album=666",
                                moved.resolve("renamed.flac").toString())
                        .inheritIO()
                        .start();
        assertEquals(0, replace.waitFor());
        EditionImporter.scan(db, moved, null);
        assertNotEquals(
                track, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText());
        assertEquals(
                1,
                api("alice", "getSparrowYearInReview", "year=2024")
                        .at("/yearInReview/album/0/plays")
                        .asInt());
        assertEquals(
                0,
                api("bob", "getSparrowYearInReview", "year=2024").at("/yearInReview/album").size());

        Path backup = root.resolve("backup.sqlite");
        db.exportSnapshot(backup);
        assertThrows(
                java.nio.file.FileAlreadyExistsException.class, () -> db.exportSnapshot(backup));
        Path destination = root.resolve("restored.sqlite");
        Database.copySnapshot(backup, destination);
        assertThrows(
                java.nio.file.FileAlreadyExistsException.class,
                () -> Database.copySnapshot(backup, destination));
        Database restored = new Database(destination);
        var listens = restored.read(c -> Database.rows(c, "SELECT * FROM listen"));
        assertEquals(1, listens.size());
        assertEquals(track, listens.getFirst().get("track_id"));
        assertEquals("Original", listens.getFirst().get("title"));
        assertThrows(
                SQLException.class,
                () -> restored.write(c -> Database.update(c, "DELETE FROM listen")));
        assertThrows(
                SQLException.class,
                () -> restored.write(c -> Database.update(c, "UPDATE listen SET listener='bob'")));
    }

    @Test
    void searchRebuildsAndGuestDjReturnsAConcreteAlbum() throws Exception {
        var first = Files.createDirectory(root.resolve("first"));
        tagged(first.resolve("01.flac"), 1, 1, "Opening");
        var id = EditionImporter.scan(db, first, "First");
        var seed = api("alice", "getAlbum", "id=" + id).at("/album/song/0/id").asText();
        assertEquals(1, api("alice", "search3", "query=aphrod").at("/searchResult3/album").size());
        var other = Files.createDirectory(root.resolve("other"));
        var file = other.resolve("01.flac");
        tagged(file, 1, 1, "Other opening");
        var audio = AudioFileIO.read(file.toFile());
        audio.getTag().setField(FieldKey.ALBUM, "Other album");
        audio.commit();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                other.resolve("cover.png").toFile());
        String next = EditionImporter.scan(db, other, "Other edition");
        assertEquals(2, api("alice", "search3", "query=aphrod").at("/searchResult3/album").size());
        assertEquals(
                next,
                api("alice", "search3", "query=other&songCount=0")
                        .at("/searchResult3/album/0/id")
                        .asText());
        var dj = api("alice", "getSparrowGuestDJ", "id=" + seed).at("/guestDJ/album");
        assertEquals(next, dj.get("id").asText());
        String end = dj.at("/song/0/id").asText();
        assertEquals(
                end,
                api("alice", "getSonicSimilarTracks", "id=" + seed)
                        .at("/sonicMatch/0/entry/id")
                        .asText());
        assertEquals(
                end,
                api("alice", "findSonicPath", "startSongId=" + seed + "&endSongId=" + end)
                        .at("/sonicMatch/1/entry/id")
                        .asText());
        var art =
                client.send(
                        HttpRequest.newBuilder(
                                        uri(
                                                "alice",
                                                "getCoverArt",
                                                "size=8&id=" + dj.get("coverArt").asText()))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(
                8,
                javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(art.body()))
                        .getWidth());
        var unchanged = client.send(HttpRequest.newBuilder(uri("alice", "getCoverArt",
                        "size=8&id=" + dj.get("coverArt").asText()))
                .header("If-None-Match", art.headers().firstValue("ETag").orElseThrow())
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, unchanged.statusCode());
        assertEquals(0, unchanged.body().length);
        var transcoded =
                client.send(
                        HttpRequest.newBuilder(uri("alice", "stream", "format=mp3&id=" + seed))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("audio/mpeg", transcoded.headers().firstValue("content-type").orElseThrow());
        assertTrue(transcoded.body().length > 64);
    }

    @Test
    void importsMixedDiscDatesAndKeepsAnEstablishedEditionYear() throws Exception {
        Path folder = Files.createDirectory(root.resolve("mixed-dates"));
        Path first = folder.resolve("disc-one.flac"), second = folder.resolve("disc-two.flac");
        tagged(first, 1, 1, "First disc");
        tagged(second, 2, 1, "Second disc");
        var file = AudioFileIO.read(second.toFile());
        file.getTag().setField(FieldKey.YEAR, "2015");
        ((FlacTag) file.getTag()).setField("ORIGINALDATE", "1975");
        file.commit();
        byte[] original = Files.readAllBytes(second);

        String edition = EditionImporter.scan(db, folder, null);
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        assertEquals(2, album.path("song").size());
        assertFalse(album.has("year"));
        assertEquals(2, album.at("/song/1/discNumber").asInt());
        db.write(c -> {
            Database.update(c, "UPDATE edition SET edition_year=2024 WHERE id=?", edition);
            return null;
        });
        assertEquals(edition, EditionImporter.scan(db, folder, null));
        var rescanned = api("alice", "getAlbum", "id=" + edition).path("album");
        assertEquals(2024, rescanned.path("year").asInt());
        assertEquals(album.at("/song/0/id"), rescanned.at("/song/0/id"));
        assertEquals(album.at("/song/1/id"), rescanned.at("/song/1/id"));
        assertArrayEquals(original, Files.readAllBytes(second));
    }

    @Test
    void recoversPlayableAudioWithoutTrustingItsPartialHash() throws Exception {
        Path folder = Files.createDirectory(root.resolve("recoverable-packet"));
        Path good = folder.resolve("01.flac"), damaged = folder.resolve("02.flac");
        tagged(good, 1, 1, "Intact track");
        assertEquals(0, new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=sample_rate=44100:duration=3", "-metadata", "artist=Aphrodite's Child",
                "-metadata", "album=666", "-metadata", "title=Recoverable track", "-metadata", "track=2",
                damaged.toString()).start().waitFor());
        var probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "a:0",
                "-show_packets", "-show_entries", "packet=pos", "-of", "json", damaged.toString()).start();
        var packets = Responses.JSON.readTree(Audio.output(probe)).path("packets");
        byte[] media = Files.readAllBytes(damaged);
        int packetPosition = packets.get(packets.size() / 2).path("pos").asInt();
        assertTrue(packetPosition > 0);
        media[packetPosition] ^= (byte) 0xff;
        Files.write(damaged, media);
        assertThrows(java.io.IOException.class, () -> Audio.analyze(damaged));

        var warnings = new java.util.ArrayList<Path>();
        String edition = EditionImporter.scan(db, folder, null, null, false, Recognition.configured(db),
                false, path -> {}, (path, warning) -> warnings.add(path));
        assertEquals(List.of(damaged), warnings);
        var tracks = db.read(c -> Database.rows(c, """
                SELECT id,position,audio_hash,sonic_features FROM track WHERE edition_id=? AND available=1
                ORDER BY position
                """, edition));
        assertEquals(2, tracks.size());
        assertNotNull(tracks.getFirst().get("audio_hash"));
        assertNull(tracks.getLast().get("audio_hash"));
        assertNull(tracks.getLast().get("sonic_features"));
        String id = (String) tracks.getLast().get("id");
        var encoded = client.send(HttpRequest.newBuilder(uri("alice", "stream", "format=mp3&id=" + id))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("audio/mpeg", encoded.headers().firstValue("content-type").orElseThrow());
        assertTrue(encoded.body().length > 1024);
        assertEquals(edition, EditionImporter.scan(db, folder, null));
        assertEquals(id, api("alice", "getAlbum", "id=" + edition).at("/album/song/1/id").asText());
        assertArrayEquals(media, Files.readAllBytes(damaged));
    }

    @Test
    void looksUpAndCachesLyricsWithoutChangingTheLocalCatalog() throws Exception {
        Path folder = Files.createDirectory(root.resolve("lyrics"));
        var titles = List.of("Timed", "Plain", "Instrumental", "Unlisted", "Unavailable");
        for (int i = 0; i < titles.size(); i++) tagged(folder.resolve(i + ".flac"), 1, i + 1, titles.get(i));
        byte[] original = Files.readAllBytes(folder.resolve("0.flac"));
        String edition = EditionImporter.scan(db, folder, null);
        db.write(c -> {
            Database.update(c, "UPDATE track SET seconds=123 WHERE edition_id=?", edition);
            return null;
        });
        var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var providers = new OnlineLyrics(db, true, url -> {
            assertTrue(url.getQuery().contains("artist_name=Aphrodite's+Child"));
            assertTrue(url.getQuery().contains("album_name=666&duration=123"));
            String title = url.getQuery().split("&")[0].substring("track_name=".length());
            boolean primary = url.getHost().equals("lrclib.net");
            requests.add((primary ? "LRCLIB" : "Karalyr") + ":" + title);
            if (title.equals("Unavailable")) return new OnlineLyrics.Response(503, 60, null);
            if (title.equals("Unlisted")) return new OnlineLyrics.Response(404, 0, null);
            var body = Responses.JSON.createObjectNode()
                    .put("trackName", title).put("artistName", "Aphrodite's Child").put("albumName", "666")
                    .put("duration", primary && title.equals("Timed") ? 133 : 123);
            switch (title) {
                case "Timed" -> body.put("syncedLyrics", "[offset:200]\n[00:01.50]One\n[00:05.00]Two");
                case "Plain" -> body.put("plainLyrics", "First verse\n\nSecond verse");
                case "Instrumental" -> body.put("instrumental", true);
                default -> throw new AssertionError(title);
            }
            return new OnlineLyrics.Response(200, 0, body);
        });
        server.stop();
        server = new Server(db, Map.of("alice", "first", "bob", "second"),
                OidcSettings.configured(db), transfers, providers).start("127.0.0.1", 0);
        var tracks = api("alice", "getAlbum", "id=" + edition).at("/album/song");
        String timed = "id=" + tracks.get(0).get("id").asText();
        var first = api("alice", "getLyricsBySongId", timed).path("lyricsList");
        assertEquals("Karalyr", first.path("sparrowSource").asText());
        assertEquals(200, first.at("/structuredLyrics/0/offset").asInt());
        assertEquals(1500, first.at("/structuredLyrics/0/line/0/start").asInt());
        assertEquals(first, api("bob", "getLyricsBySongId", timed).path("lyricsList"));

        var plain = api("alice", "getLyricsBySongId", "id=" + tracks.get(1).get("id").asText()).path("lyricsList");
        assertEquals("LRCLIB", plain.path("sparrowSource").asText());
        assertFalse(plain.at("/structuredLyrics/0/synced").asBoolean());
        assertEquals("", plain.at("/structuredLyrics/0/line/1/value").asText());
        var instrumental = api("alice", "getLyricsBySongId", "id=" + tracks.get(2).get("id").asText());
        assertTrue(instrumental.at("/lyricsList/sparrowInstrumental").asBoolean());
        String unlisted = "id=" + tracks.get(3).get("id").asText();
        assertTrue(api("alice", "getLyricsBySongId", unlisted).at("/lyricsList/structuredLyrics").isEmpty());
        assertTrue(api("alice", "getLyricsBySongId", unlisted).at("/lyricsList/structuredLyrics").isEmpty());
        assertEquals(List.of("LRCLIB:Timed", "Karalyr:Timed", "LRCLIB:Plain", "LRCLIB:Instrumental",
                "LRCLIB:Unlisted", "Karalyr:Unlisted"), requests);

        String unavailable = tracks.get(4).get("id").asText();
        var response = client.send(HttpRequest.newBuilder(uri("alice", "getLyricsBySongId", "id=" + unavailable))
                .build(), HttpResponse.BodyHandlers.ofString());
        var failure = Responses.JSON.readTree(response.body()).path("subsonic-response");
        assertEquals("failed", failure.path("status").asText());
        assertEquals("Online lyrics are temporarily unavailable", failure.at("/error/message").asText());
        assertTrue(db.read(c -> Database.rows(c, "SELECT 1 FROM track_lyrics_cache WHERE track_id=?", unavailable)).isEmpty());

        Files.writeString(folder.resolve("0.lrc"), "[00:02.00]My own lyrics");
        assertEquals(edition, EditionImporter.scan(db, folder, null));
        var local = api("alice", "getLyricsBySongId", timed).path("lyricsList");
        assertEquals("Library", local.path("sparrowSource").asText());
        assertEquals("My own lyrics", local.at("/structuredLyrics/0/line/0/value").asText());
        assertArrayEquals(original, Files.readAllBytes(folder.resolve("0.flac")));
    }

    @Test
    void musicCompatibilityEndpointsAndUserIsolation() throws Exception {
        Path folder = Files.createDirectory(root.resolve("metadata"));
        Path first = folder.resolve("01.flac"), second = folder.resolve("02.flac");
        tagged(first, 1, 1, "Opening");
        tagged(second, 1, 2, "Finale");
        var file = AudioFileIO.read(first.toFile());
        file.getTag().setField(FieldKey.GENRE, "Rock");
        file.getTag().setField(FieldKey.LYRICS, "First line\nSecond line");
        file.commit();
        Files.writeString(
                folder.resolve("01.lrc"),
                "[00:00.00]<00:00.00>첫 <00:00.25>line\n[00:01.00]Second line");
        Files.writeString(folder.resolve("01.ko.translation.lrc"), "[00:00.00]번역");
        String album = EditionImporter.scan(db, folder, "Version");
        var detail = api("alice", "getAlbum", "id=" + album).get("album");
        String a = detail.at("/song/0/id").asText(),
                b = detail.at("/song/1/id").asText(),
                artist = detail.get("artistId").asText();
        assertEquals(1, api("alice", "getGenres", "").at("/genres/genre/0/songCount").asInt());
        assertEquals(
                a,
                api("alice", "getSongsByGenre", "genre=Rock")
                        .at("/songsByGenre/song/0/id")
                        .asText());
        assertEquals(
                a,
                api("alice", "getRandomSongs", "genre=Rock").at("/randomSongs/song/0/id").asText());
        assertEquals(
                2, api("alice", "getMusicDirectory", "id=" + album).at("/directory/child").size());
        assertTrue(
                api("alice", "getMusicDirectory", "id=" + artist)
                        .at("/directory/child/0/isDir")
                        .asBoolean());
        assertEquals(
                artist, api("alice", "getIndexes", "").at("/indexes/index/0/artist/0/id").asText());
        assertEquals(2, api("alice", "search", "album=666").at("/searchResult/totalHits").asInt());
        assertTrue(
                api("alice", "search2", "query=666")
                        .at("/searchResult2/album/0/isDir")
                        .asBoolean());
        assertEquals(
                1,
                api("alice", "getAlbumList", "type=byGenre&genre=Rock")
                        .at("/albumList/album")
                        .size());
        assertEquals(
                2,
                api("alice", "getLyricsBySongId", "id=" + a)
                        .at("/lyricsList/structuredLyrics")
                        .size());
        var lyrics =
                api("alice", "getLyricsBySongId", "id=" + a + "&enhanced=true")
                        .at("/lyricsList/structuredLyrics");
        assertEquals(3, lyrics.size());
        assertEquals("첫 line", lyrics.at("/0/cueLine/0/value").asText());
        assertEquals(4, lyrics.at("/0/cueLine/0/cue/1/byteStart").asInt());
        assertEquals("translation", lyrics.get(2).get("kind").asText());
        assertEquals(
                "First line\nSecond line",
                api("alice", "getLyrics", "title=Opening").at("/lyrics/value").asText());
        api("alice", "star", "id=" + a + "&albumId=" + album + "&artistId=" + artist);
        api("alice", "setRating", "id=" + album + "&rating=4");
        assertEquals(4, api("alice", "getAlbum", "id=" + album).at("/album/userRating").asInt());
        assertEquals(
                1, api("alice", "getAlbumList2", "type=highest").at("/albumList2/album").size());
        assertEquals(a, api("alice", "getStarred2", "").at("/starred2/song/0/id").asText());
        assertEquals(0, api("bob", "getStarred2", "").at("/starred2/song").size());
        api("alice", "unstar", "id=" + a);
        assertEquals(0, api("alice", "getStarred", "").at("/starred/song").size());
        db.write(c -> {
            Database.update(c, "INSERT INTO plex_link VALUES('plex-rating-test','liked',?)", b);
            Database.update(c, """
                    INSERT INTO plex_setting(source,source_id,listener,guid,rating,raw_data,item_type)
                    VALUES('plex-rating-test',1,'alice','liked',8,'{}',10)
                    """);
            return null;
        });
        assertEquals(4, api("alice", "getSong", "id=" + b).at("/song/userRating").asInt());
        assertTrue(api("alice", "getSong", "id=" + b).at("/song").has("starred"));
        assertEquals(b, api("alice", "getStarred2", "").at("/starred2/song/0/id").asText());
        assertEquals(1, api("alice", "getSparrowLibraryOverview", "").at("/libraryOverview/favourites").asInt(-1));
        assertEquals(0, api("bob", "getSparrowLibraryOverview", "").at("/libraryOverview/favourites").asInt(-1));
        assertEquals(0, api("bob", "getStarred2", "").at("/starred2/song").size());
        assertEquals(1, api("alice", "getAlbumList2", "type=starred").at("/albumList2/album").size());
        api("alice", "star", "id=" + b);
        assertEquals(4, api("alice", "getSong", "id=" + b).at("/song/userRating").asInt());
        api("alice", "setRating", "id=" + b + "&rating=1");
        assertEquals(0, api("alice", "getSparrowLibraryOverview", "").at("/libraryOverview/favourites").asInt(-1));
        assertFalse(api("alice", "getSong", "id=" + b).at("/song").has("starred"));
        assertEquals(0, api("alice", "getStarred2", "").at("/starred2/song").size());
        api("alice", "star", "id=" + b);
        assertEquals(5, api("alice", "getSong", "id=" + b).at("/song/userRating").asInt());
        api("alice", "unstar", "id=" + b);
        assertFalse(api("alice", "getSong", "id=" + b).at("/song").has("userRating"));
        assertFalse(api("alice", "getSong", "id=" + b).at("/song").has("starred"));
        assertEquals(0, api("alice", "getStarred2", "").at("/starred2/song").size());
        db.write(c -> {
            Database.update(c, "UPDATE plex_setting SET rating=10 WHERE source='plex-rating-test'");
            Database.update(c, "UPDATE annotation SET rating=NULL,starred='2024-01-01T00:00:00Z'"
                    + " WHERE listener='alice' AND item_id=?", a);
            return null;
        });
        assertFalse(api("alice", "getSong", "id=" + b).at("/song").has("userRating"));
        assertEquals(5, api("alice", "getSong", "id=" + a).at("/song/userRating").asInt());
        api("alice", "setRating", "id=" + a + "&rating=3");
        assertEquals(0, api("alice", "getStarred2", "").at("/starred2/song").size());

        String list =
                api(
                                "alice",
                                "createPlaylist",
                                "name=Favorites&songId=" + a + "&songId=" + b + "&songId=" + a)
                        .at("/playlist/id")
                        .asText();
        api(
                "alice",
                "updatePlaylist",
                "playlistId=" + list + "&public=true&songIndexToRemove=1&songIdToAdd=" + b);
        var playlist = api("bob", "getPlaylist", "id=" + list).get("playlist");
        assertEquals(a, playlist.at("/entry/1/id").asText());
        assertEquals(b, playlist.at("/entry/2/id").asText());
        assertTrue(playlist.get("readonly").asBoolean());
        var denial =
                client.send(
                        HttpRequest.newBuilder(uri("bob", "deletePlaylist", "id=" + list)).build(),
                        HttpResponse.BodyHandlers.ofString());
        var failure = Responses.JSON.readTree(denial.body());
        ApiContract.validate("deletePlaylist", "get", failure);
        assertEquals(50, failure.at("/subsonic-response/error/code").asInt());

        api(
                "alice",
                "savePlayQueueByIndex",
                "id=" + a + "&id=" + b + "&id=" + a + "&currentIndex=2&position=123");
        assertEquals(
                2,
                api("alice", "getPlayQueueByIndex", "")
                        .at("/playQueueByIndex/currentIndex")
                        .asInt());
        assertEquals(a, api("alice", "getPlayQueue", "").at("/playQueue/current").asText());
        assertEquals(70, settingsPost("alice", "savePlayQueueByIndex",
                "id=" + a + "&id=missing&currentIndex=0").at("/error/code").asInt());
        var stillSaved = api("alice", "getPlayQueueByIndex", "").path("playQueueByIndex");
        assertEquals(2, stillSaved.path("currentIndex").asInt());
        assertEquals(123, stillSaved.path("position").asInt());
        assertEquals(List.of(a, b, a), stillSaved.path("entry").findValuesAsText("id"));
        assertEquals(0, api("bob", "getPlayQueue", "").at("/playQueue/entry").size());
        api("alice", "createBookmark", "id=" + a + "&position=42&comment=Test");
        assertEquals(
                42, api("alice", "getBookmarks", "").at("/bookmarks/bookmark/0/position").asInt());
        assertEquals(0, api("bob", "getBookmarks", "").at("/bookmarks/bookmark").size());
        api("alice", "deleteBookmark", "id=" + a);
        api("alice", "savePlayQueue", "");
        assertEquals(
                0, api("alice", "getPlayQueueByIndex", "").at("/playQueueByIndex/entry").size());
        api(
                "alice",
                "reportPlayback",
                "mediaType=song&mediaId=" + a + "&state=starting&positionMs=0&ignoreScrobble=true");
        assertEquals(
                "starting",
                api("alice", "getNowPlaying", "").at("/nowPlaying/entry/0/state").asText());
        api(
                "alice",
                "reportPlayback",
                "mediaType=song&mediaId=" + a + "&state=stopped&positionMs=0&ignoreScrobble=true");
        assertEquals(0, api("alice", "getNowPlaying", "").at("/nowPlaying/entry").size());
        assertTrue(api("alice", "getUser", "username=alice").at("/user/adminRole").asBoolean());
        assertFalse(api("bob", "getUser", "username=bob").at("/user/adminRole").asBoolean());
        api("alice", "createUser", "username=newuser&password=secret123&email=new%40example.test");
        assertEquals(3, api("alice", "getUsers", "").at("/users/user").size());
        api("alice", "deleteUser", "username=newuser");
        assertEquals(2, api("alice", "getUsers", "").at("/users/user").size());
        String key = Accounts.createKey(db, "alice", "test");
        URI tokenUri =
                URI.create(
                        "http://127.0.0.1:"
                                + server.port()
                                + "/rest/tokenInfo?f=json&apiKey="
                                + key);
        var token =
                Responses.JSON.readTree(
                        client.send(
                                        HttpRequest.newBuilder(tokenUri).build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .body());
        ApiContract.validate("tokenInfo", "get", token);
        assertEquals("alice", token.at("/subsonic-response/tokenInfo/username").asText());
        api(
                "alice",
                "createInternetRadioStation",
                "name=Radio&streamUrl=https%3A%2F%2Fexample.test%2Flive");
        var station =
                api("bob", "getInternetRadioStations", "")
                        .at("/internetRadioStations/internetRadioStation/0/id")
                        .asText();
        api("alice", "deleteInternetRadioStation", "id=" + station);
        api("alice", "addChatMessage", "message=hello");
        assertEquals(
                "hello",
                api("bob", "getChatMessages", "")
                        .at("/chatMessages/chatMessage/0/message")
                        .asText());
        var share = api("alice", "createShare", "id=" + album).at("/shares/share/0");
        var shared =
                client.send(
                        HttpRequest.newBuilder(URI.create(share.get("url").asText())).build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, shared.statusCode());
        assertTrue(shared.body().startsWith("#EXTM3U"));
        api("alice", "deleteShare", "id=" + share.get("id").asText());
        assertTrue(api("alice", "getPlaylists", "").at("/playlists/playlist/0/sparrowCovers").isArray());
        api("alice", "deletePlaylist", "id=" + list);
        assertEquals(0, api("alice", "getPlaylists", "").at("/playlists/playlist").size());
        assertTrue(api("alice", "getScanStatus", "").at("/scanStatus/count").asInt() >= 2);
    }

    @Test
    void clientProfileNegotiatesAndStreamsAudio() throws Exception {
        Path dir = Files.createDirectory(root.resolve("transcode"));
        tagged(dir.resolve("01.flac"), 1, 1, "Opening");
        String album = EditionImporter.scan(db, dir, null);
        String track = api("alice", "getAlbum", "id=" + album).at("/album/song/0/id").asText();
        String payload =
                """
                {"name":"test","platform":"test","directPlayProfiles":[{"containers":["mp3"],"audioCodecs":["mp3"],"protocols":["http"]}],
                 "transcodingProfiles":[{"container":"mp3","audioCodec":"mp3","protocol":"http","maxAudioChannels":2}]}
                """;
        var reply =
                client.send(
                        HttpRequest.newBuilder(
                                        uri(
                                                "alice",
                                                "getTranscodeDecision",
                                                "mediaType=song&mediaId=" + track))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(payload))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        var envelope = Responses.JSON.readTree(reply.body());
        ApiContract.validate("getTranscodeDecision", "post", envelope);
        var decision = envelope.at("/subsonic-response/transcodeDecision");
        assertTrue(decision.get("canTranscode").asBoolean(), reply.body());
        assertFalse(decision.get("canDirectPlay").asBoolean());
        var audio =
                client.send(
                        HttpRequest.newBuilder(
                                        uri(
                                                "alice",
                                                "getTranscodeStream",
                                                "mediaType=song&mediaId="
                                                        + track
                                                        + "&transcodeParams="
                                                        + decision.get("transcodeParams").asText()))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("audio/mpeg", audio.headers().firstValue("content-type").orElseThrow());
        assertTrue(audio.body().length > 64);
        URI hls = uri("alice", "hls.m3u8", "id=" + track + "&bitRate=64&bitRate=128");
        var manifest =
                client.send(
                        HttpRequest.newBuilder(hls).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, manifest.statusCode());
        var variants = manifest.body().lines().filter(line -> line.startsWith("hls/")).toList();
        assertEquals(2, variants.size(), manifest.body());
        URI variant = hls.resolve(variants.getFirst());
        var index =
                client.send(
                        HttpRequest.newBuilder(variant).build(),
                        HttpResponse.BodyHandlers.ofString());
        assertTrue(index.body().contains("#EXT-X-ENDLIST"));
        String segment =
                index.body().lines().filter(line -> line.endsWith(".ts")).findFirst().orElseThrow();
        var chunk =
                client.send(
                        HttpRequest.newBuilder(variant.resolve(segment)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, chunk.statusCode());
        assertTrue(chunk.body().length > 188);
    }

    @Test
    void podcastManagementStreamsAndKeepsHistoryAfterDeletion() throws Exception {
        var feed =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        byte[] source = Base64.getDecoder().decode(FLAC);
        feed.createContext(
                "/audio.flac",
                request -> {
                    request.sendResponseHeaders(200, source.length);
                    try (var out = request.getResponseBody()) {
                        out.write(source);
                    }
                });
        feed.createContext(
                "/rss",
                request -> {
                    String url = "http://127.0.0.1:" + feed.getAddress().getPort() + "/audio.flac";
                    byte[] xml =
                            ("<rss version=\"2.0\"><channel><title>Fixture"
                                 + " channel</title><description>Example</description><item><title>Fixture"
                                 + " episode</title><guid>unique</guid><enclosure url=\""
                                            + url
                                            + "\" type=\"audio/flac\"/></item></channel></rss>")
                                    .getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, xml.length);
                    try (var out = request.getResponseBody()) {
                        out.write(xml);
                    }
                });
        feed.start();
        try {
            String url =
                    java.net.URLEncoder.encode(
                            "http://127.0.0.1:" + feed.getAddress().getPort() + "/rss",
                            StandardCharsets.UTF_8);
            api("alice", "createPodcastChannel", "url=" + url);
            var channel = api("alice", "getPodcasts", "").at("/podcasts/channel/0");
            String episode = channel.at("/episode/0/id").asText();
            api("alice", "savePlayQueue", "id=" + episode + "&current=" + episode);
            assertEquals(episode, api("alice", "getPlayQueue", "").at("/playQueue/entry/0/id").asText());
            api("alice", "refreshPodcasts", "");
            assertEquals(
                    episode,
                    api("alice", "getPodcasts", "")
                            .at("/podcasts/channel/0/episode/0/id")
                            .asText());
            api("alice", "downloadPodcastEpisode", "id=" + episode);
            assertEquals(
                    "completed",
                    api("alice", "getPodcastEpisode", "id=" + episode)
                            .at("/podcastEpisode/status")
                            .asText());
            var stream =
                    client.send(
                            HttpRequest.newBuilder(uri("alice", "stream", "id=" + episode)).build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertArrayEquals(source, stream.body());
            Path previous = Path.of(api("alice", "getSparrowPodcastStorage", "").at("/podcastStorage/directory").asText());
            Path replacement = root.resolve("new-podcast-storage");
            String encoded = java.net.URLEncoder.encode(replacement.toString(), StandardCharsets.UTF_8);
            assertEquals(50, settingsPost("bob", "setSparrowPodcastStorage", "directory=" + encoded).at("/error/code").asInt());
            assertEquals(replacement.toString(), settingsPost("alice", "setSparrowPodcastStorage", "directory=" + encoded)
                    .at("/podcastStorage/directory").asText());
            assertArrayEquals(source, Files.readAllBytes(replacement.resolve(episode + ".audio")));
            assertArrayEquals(source, Files.readAllBytes(previous.resolve(episode + ".audio")));
            assertArrayEquals(source, client.send(HttpRequest.newBuilder(uri("alice", "stream", "id=" + episode)).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).body());
            Files.deleteIfExists(previous.resolve(episode + ".audio"));
            api("alice", "scrobble", "id=" + episode + "&time=1704067200000");
            api("alice", "scrobble", "id=" + episode + "&time=1704067200000");
            api("alice", "deletePodcastEpisode", "id=" + episode);
            api("alice", "deletePodcastChannel", "id=" + channel.get("id").asText());
            assertEquals(0, api("alice", "getPodcasts", "").at("/podcasts/channel").size());
            assertEquals(1, db.read(c -> Database.rows(c, "SELECT * FROM podcast_listen")).size());
            assertThrows(
                    SQLException.class,
                    () -> db.write(c -> Database.update(c, "DELETE FROM podcast_listen")));
        } finally {
            feed.stop(0);
        }
    }

    @Test
    void libraryRootsAreAdministratorManagedAndBackedUp() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("SPARROW_MUSIC_ROOTS") == null);
        Path library = Files.createDirectory(root.resolve("library"));
        Path album = Files.createDirectory(library.resolve("album"));
        tagged(album.resolve("01.flac"), 1, 1, "Discovered");
        assertEquals(
                0,
                api("alice", "getSparrowLibrarySettings", "").at("/librarySettings/roots").size());
        String encoded = java.net.URLEncoder.encode(library.toString(), StandardCharsets.UTF_8);
        for (String user : java.util.List.of("bob", "alice")) {
            var post = uri(user, "setSparrowLibrarySettings", "root=" + encoded);
            var response =
                    client.send(
                            HttpRequest.newBuilder(URI.create(post.toString().split("\\?")[0]))
                                    .header("Content-Type", "application/x-www-form-urlencoded")
                                    .POST(HttpRequest.BodyPublishers.ofString(post.getRawQuery()))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            var body = Responses.JSON.readTree(response.body());
            ApiContract.validate("setSparrowLibrarySettings", "post", body);
            if (user.equals("bob")) {
                assertEquals(50, body.at("/subsonic-response/error/code").asInt());
            } else {
                assertEquals(
                        library.toRealPath().toString(),
                        body.at("/subsonic-response/librarySettings/roots/0").asText());
            }
        }
        api("alice", "startScan", "");
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (api("alice", "getScanStatus", "").at("/scanStatus/scanning").asBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Scan did not finish");
            Thread.sleep(100);
        }
        assertEquals(
                1, api("alice", "getAlbumList2", "type=newest").at("/albumList2/album").size());
        var report = api("alice", "getSparrowScanReport", "").get("scanStatus");
        assertEquals("Completed", report.get("phase").asText());
        assertEquals(1, report.get("completed").asInt());
        assertEquals(0, report.get("failed").asInt());
        var denied = client.send(HttpRequest.newBuilder(uri("bob", "getSparrowScanReport", "")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(50, Responses.JSON.readTree(denied.body()).at("/subsonic-response/error/code").asInt());
        Path bad = Files.createDirectory(library.resolve("broken"));
        Files.writeString(bad.resolve("broken.flac"), "not audio");
        api("alice", "startScan", "");
        deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (api("alice", "getScanStatus", "").at("/scanStatus/scanning").asBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Incremental scan did not finish");
            Thread.sleep(100);
        }
        report = api("alice", "getSparrowScanReport", "").get("scanStatus");
        assertEquals(1, report.get("unchanged").asInt());
        assertEquals(1, report.get("failed").asInt());
        assertEquals(bad.toString(), report.at("/issues/0/path").asText());
        assertFalse(report.at("/issues/0/reason").asText().isBlank());
        assertEquals("Completed with issues", report.get("phase").asText());
        assertEquals(report.get("issues"), Responses.JSON.valueToTree(new LibraryScan(db).report()).at("/scanStatus/issues"));
        assertEquals(50, settingsPost("bob", "setSparrowScanSettings", "scanOnStart=false&onlineMetadata=false").at("/error/code").asInt());
        assertFalse(settingsPost("alice", "setSparrowScanSettings", "scanOnStart=false&onlineMetadata=false").at("/scanSettings/scanOnStart").asBoolean());
        Path snapshot = root.resolve("library-settings.sqlite");
        db.exportSnapshot(snapshot);
        assertEquals(
                new LibraryScan(db).settings(), new LibraryScan(new Database(snapshot)).settings());
    }

    @Test
    void opusAndRomanizedArtistBrowseKeepIdentity() throws Exception {
        Path album = Files.createDirectory(root.resolve("opus"));
        var process = new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1",
                "-c:a", "libopus", "-metadata", "artist=Би-2", "-metadata", "album_artist=Би-2",
                "-metadata", "album=Example", "-metadata", "title=Track", album.resolve("01.opus").toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        assertEquals(0, process.waitFor());
        String edition = EditionImporter.scan(db, album, null);
        var data = api("alice", "getAlbum", "id=" + edition).get("album");
        String artist = data.get("artistId").asText();
        assertEquals("Би-2", data.get("artist").asText());
        assertEquals("Bi-2", data.get("sparrowRomanizedArtist").asText());
        assertEquals("Bi-2", data.at("/song/0/sparrowRomanizedArtist").asText());
        assertEquals(artist, api("alice", "search3", "query=Bi-2").at("/searchResult3/artist/0/id").asText());
        assertEquals("Би-2", api("alice", "getArtist", "id=" + artist).at("/artist/name").asText());
    }

    @Test
    void providerSettingsPersistWithoutReturningSecrets() throws Exception {
        String secret = "fixture-only-key";
        assertEquals(50, settingsPost("bob", "setSparrowProviderSettings", "acoustIdKey=" + secret).at("/error/code").asInt());
        var updated = settingsPost("alice", "setSparrowProviderSettings",
                "acoustIdKey=" + secret + "&musicBrainzUrl=https%3A%2F%2Fmetadata.example.test%2Fws%2F2");
        assertTrue(updated.at("/providerSettings/acoustIdKeyConfigured").asBoolean());
        assertFalse(updated.toString().contains(secret));
        assertEquals(secret, ProviderSettings.secret(db, "acoustIdKey"));
        assertFalse(ProviderSettings.value(db, "acoustIdKey").contains(secret));
        assertEquals("https://metadata.example.test/ws/2", ProviderSettings.value(db, "musicBrainzUrl"));
        assertFalse(api("alice", "getSparrowProviderSettings", "").toString().contains(secret));
        assertFalse(settingsPost("alice", "setSparrowProviderSettings", "acoustIdKey=").at("/providerSettings/acoustIdKeyConfigured").asBoolean());
        assertEquals("", ProviderSettings.secret(db, "acoustIdKey"));
    }

    @Test
    void alternateEndpointsAndPlayerPreferencesRespectAccountBoundaries() throws Exception {
        String identity =
                api("alice", "getSparrowServerIdentity", "").at("/serverIdentity/id").asText();
        assertFalse(identity.isBlank());
        assertEquals(identity, api("bob", "getSparrowSource", "").at("/source/id").asText());
        assertEquals(
                50,
                settingsPost("bob", "setSparrowSource", "local=http%3A%2F%2F192.168.0.100")
                        .at("/error/code")
                        .asInt());
        var source =
                settingsPost(
                        "alice",
                        "setSparrowSource",
                        "local=http%3A%2F%2F192.168.0.100%3A4040&remote=https%3A%2F%2Fmusic.example.com");
        assertEquals(identity, source.at("/source/id").asText());
        assertEquals("http://192.168.0.100:4040", source.at("/source/local").asText());
        assertEquals(
                10,
                settingsPost("alice", "setSparrowSource", "local=ftp%3A%2F%2Fhost")
                        .at("/error/code")
                        .asInt());

        assertEquals(
                50,
                settingsPost(
                                "bob",
                                "setSparrowPlayerPreferences",
                                "defaults=true&preference=backgroundSaturation%3D30")
                        .at("/error/code")
                        .asInt());
        settingsPost(
                "alice",
                "setSparrowPlayerPreferences",
                "defaults=true&preference=backgroundSaturation%3D30&preference=remotePlaybackQuality%3Dopus%3A192");
        assertEquals(
                "30",
                api("bob", "getSparrowPlayerPreferences", "")
                        .at("/preferences/backgroundSaturation")
                        .asText());
        settingsPost("bob", "setSparrowPlayerPreferences", "preference=backgroundSaturation%3D85");
        String personal = "preference=personalMixes%3D%7B%22pinned%22%3A%5B%22comfort%22%5D%7D";
        assertEquals("{\"pinned\":[\"comfort\"]}", settingsPost("bob", "setSparrowPlayerPreferences", personal)
                .at("/preferences/personalMixes").asText());
        assertTrue(api("alice", "getSparrowPlayerPreferences", "username=bob").at("/preferences/personalMixes").isMissingNode());
        assertEquals(10, settingsPost("alice", "setSparrowPlayerPreferences", "defaults=true&" + personal).at("/error/code").asInt());
        settingsPost(
                "alice",
                "setSparrowPlayerPreferences",
                "defaults=true&preference=backgroundSaturation%3D60");
        assertEquals(
                "85",
                api("bob", "getSparrowPlayerPreferences", "")
                        .at("/preferences/backgroundSaturation")
                        .asText());
        assertEquals(
                "60",
                api("alice", "getSparrowPlayerPreferences", "")
                        .at("/preferences/backgroundSaturation")
                        .asText());
        assertEquals(
                "opus:192",
                api("bob", "getSparrowPlayerPreferences", "")
                        .at("/preferences/remotePlaybackQuality")
                        .asText());
        assertEquals(
                50,
                settingsPost(
                                "bob",
                                "setSparrowPlayerPreferences",
                                "username=alice&preference=tabLabels%3Dtrue")
                        .at("/error/code")
                        .asInt());
        var edited =
                settingsPost(
                        "alice",
                        "setSparrowPlayerPreferences",
                        "username=bob&preference=backgroundSaturation%3D55");
        assertEquals("55", edited.at("/preferences/backgroundSaturation").asText());
        assertEquals(
                10,
                settingsPost(
                                "bob",
                                "setSparrowPlayerPreferences",
                                "preference=backgroundSaturation%3D101")
                        .at("/error/code")
                        .asInt());
    }

    private JsonNode settingsPost(String user, String method, String args) throws Exception {
        var post = uri(user, method, args);
        var response =
                client.send(
                        HttpRequest.newBuilder(URI.create(post.toString().split("\\?")[0]))
                                .header("Content-Type", "application/x-www-form-urlencoded")
                                .POST(HttpRequest.BodyPublishers.ofString(post.getRawQuery()))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        var body = Responses.JSON.readTree(response.body());
        ApiContract.validate(method, "post", body);
        return body.get("subsonic-response");
    }

    @Test
    void catalogOverridesSurviveRescansAndWritebackRequiresExplicitPreview() throws Exception {
        Path artistFolder = Files.createDirectory(root.resolve("Aphrodite's Child"));
        Path albumFolder = Files.createDirectories(artistFolder.resolve("666/First pressing"));
        Path song = albumFolder.resolve("track.flac");
        tagged(song, 1, 1, "Original title");
        var file = AudioFileIO.read(song.toFile());
        file.getTag().setField(FieldKey.MUSICBRAINZ_RELEASE_TYPE, "EP");
        file.commit();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(10, 10, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                artistFolder.resolve("artist.png").toFile());
        byte[] original = Files.readAllBytes(song);
        String edition = EditionImporter.scan(db, albumFolder, "First pressing");
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        String artist = album.path("artistId").asText();
        String group = album.path("sparrowAlbumGroupId").asText();
        String track = album.at("/song/0/id").asText();
        assertEquals("EP", album.at("/releaseTypes/0").asText());
        assertEquals(1972, album.at("/originalReleaseDate/year").asInt());
        assertTrue(album.at("/song/0/samplingRate").asInt() > 0);
        assertTrue(album.path("sparrowArtistCoverArt").asText().startsWith("artist:" + artist));
        assertEquals(
                album.path("sparrowArtistCoverArt").asText(),
                api("alice", "getArtist", "id=" + artist).at("/artist/coverArt").asText());
        String detectedArt = album.path("sparrowArtistCoverArt").asText();
        var replacement =
                new java.awt.image.BufferedImage(10, 10, java.awt.image.BufferedImage.TYPE_INT_RGB);
        replacement.setRGB(0, 0, 0xFFFFFF);
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(replacement, "png", image);
        String encoded =
                java.net.URLEncoder.encode(
                        Base64.getEncoder().encodeToString(image.toByteArray()),
                        StandardCharsets.UTF_8);
        assertTrue(
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=artist&id=" + artist + "&portrait=" + encoded)
                        .at("/metadata/overridePortrait")
                        .asBoolean());
        String manualArt =
                api("alice", "getArtist", "id=" + artist).at("/artist/coverArt").asText();
        assertNotEquals(detectedArt, manualArt);
        assertEquals(
                50,
                settingsPost(
                                "bob",
                                "setSparrowMetadata",
                                "scope=track&id=" + track + "&field=title%3DNo")
                        .at("/error/code")
                        .asInt());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=artist&id=" + artist + "&field=name%3DCorrected")
                        .path("status")
                        .asText());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=release&id=" + group + "&field=releaseTypes%3DAlbum")
                        .path("status")
                        .asText());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=edition&id=" + edition + "&field=label%3DRemaster")
                        .path("status")
                        .asText());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=track&id=" + track + "&field=title%3DCorrected%20title")
                        .path("status")
                        .asText());
        assertArrayEquals(original, Files.readAllBytes(song));
        EditionImporter.scan(db, albumFolder, null);
        album = api("alice", "getAlbum", "id=" + edition).path("album");
        assertEquals("Album", album.at("/releaseTypes/0").asText());
        assertEquals("Corrected", album.path("artist").asText());
        assertEquals("Remaster", album.path("version").asText());
        assertEquals(track, album.at("/song/0/id").asText());
        assertEquals("Corrected title", album.at("/song/0/title").asText());
        assertEquals(manualArt, album.path("sparrowArtistCoverArt").asText());
        assertFalse(
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=artist&id=" + artist + "&revertPortrait=true")
                        .at("/metadata/overridePortrait")
                        .asBoolean());
        assertEquals(
                detectedArt,
                api("alice", "getArtist", "id=" + artist).at("/artist/coverArt").asText());
        var metadata =
                api("alice", "getSparrowMetadata", "scope=track&id=" + track).path("metadata");
        assertEquals("Original title", metadata.at("/fields/title/detected").asText());
        assertEquals("Corrected title", metadata.at("/fields/title/override").asText());
        assertFalse(
                api("alice", "getSparrowMetadataSettings", "")
                        .at("/metadataSettings/writeback")
                        .asBoolean());
        assertEquals(
                50,
                settingsPost("alice", "writeSparrowTags", "id=" + track + "&token=invalid")
                        .at("/error/code")
                        .asInt());
        assertEquals(
                50,
                settingsPost("bob", "setSparrowMetadataSettings", "writeback=true")
                        .at("/error/code")
                        .asInt());
        assertEquals(
                "ok",
                settingsPost("alice", "setSparrowMetadataSettings", "writeback=true")
                        .path("status")
                        .asText());
        var preview = api("alice", "getSparrowTagPreview", "id=" + track).path("tagPreview");
        assertEquals("Original title", preview.at("/before/title").asText());
        assertArrayEquals(original, Files.readAllBytes(song));
        assertEquals(
                10,
                settingsPost("alice", "writeSparrowTags", "id=" + track + "&token=invalid")
                        .at("/error/code")
                        .asInt());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "writeSparrowTags",
                                "id=" + track + "&token=" + preview.path("token").asText())
                        .path("status")
                        .asText());
        assertEquals(
                "Corrected title",
                AudioFileIO.read(song.toFile()).getTag().getFirst(FieldKey.TITLE));
        EditionImporter.scan(db, albumFolder, null);
        assertEquals(
                track, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/id").asText());
        assertEquals(
                "ok",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=release&id=" + group + "&revert=releaseTypes")
                        .path("status")
                        .asText());
        assertEquals(
                "EP",
                api("alice", "getAlbum", "id=" + edition).at("/album/releaseTypes/0").asText());
    }

    @Test
    void metadataWorkspaceUploadsCoversAndCorrectsMatchesWithoutReplacingLocalTracks() throws Exception {
        Path folder = Files.createDirectory(root.resolve("workspace"));
        Path file = folder.resolve("track.flac");
        tagged(file, 1, 1, "Local title");
        String edition = EditionImporter.scan(db, folder, "My copy");
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        String group = album.path("sparrowAlbumGroupId").asText();
        String track = album.at("/song/0/id").asText();
        String wrong = "aaaaaaaa-0000-4000-8000-000000000001";
        String correct = "aaaaaaaa-0000-4000-8000-000000000002";
        db.write(c -> {
            Database.update(c, "UPDATE edition SET release_mbid=? WHERE id=?", wrong, edition);
            return null;
        });
        byte[] original = Files.readAllBytes(file);
        var image = new java.awt.image.BufferedImage(500, 500, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var entropy = new java.util.Random(17);
        for (int y = 0; y < 500; y++) for (int x = 0; x < 500; x++) image.setRGB(x, y, entropy.nextInt());
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", png);
        assertTrue(png.size() > 512 * 1024);
        var upload = client.send(HttpRequest.newBuilder(uri("alice", "uploadSparrowArtwork", "scope=edition&id=" + edition))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(png.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
        var uploaded = Responses.JSON.readTree(upload.body());
        ApiContract.validate("uploadSparrowArtwork", "post", uploaded);
        assertTrue(uploaded.at("/subsonic-response/metadata/uploadedArtwork").asBoolean(), uploaded.toString());
        String cover = uploaded.at("/subsonic-response/metadata/coverArt").asText();
        assertFalse(cover.isBlank());
        assertEquals(cover, api("alice", "getAlbum", "id=" + edition).at("/album/song/0/coverArt").asText());
        var edits = List.of(Map.of("scope", "track", "id", track, "fields", Map.of("title", "My track title")),
                Map.of("scope", "release", "id", group, "fields", Map.of("originalYear", "1999")));
        assertEquals(2, settingsPost("alice", "setSparrowMetadataBatch", "edits="
                + Recognition.enc(PlexImport.json(edits))).path("metadataBatch").size());
        var invalid = List.of(Map.of("scope", "track", "id", track, "fields", Map.of("title", "Should roll back")),
                Map.of("scope", "track", "id", "missing", "fields", Map.of("title", "Missing")));
        assertEquals("failed", settingsPost("alice", "setSparrowMetadataBatch", "edits="
                + Recognition.enc(PlexImport.json(invalid))).path("status").asText());
        assertEquals("My track title", api("alice", "getAlbum", "id=" + edition).at("/album/song/0/title").asText());
        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var release = new AtomicReference<>((ObjectNode) Responses.JSON.readTree("""
                {"id":"%s","title":"Correct album","date":"2001-02-03",
                "artist-credit":[{"name":"Correct artist"}],
                "release-group":{"id":"aaaaaaaa-0000-4000-8000-000000000003","title":"Correct album","primary-type":"Album","first-release-date":"2000"},
                "media":[{"position":1,"track-count":1,"tracks":[{"id":"aaaaaaaa-0000-4000-8000-000000000004",
                "title":"Local title","position":1,"recording":{"id":"aaaaaaaa-0000-4000-8000-000000000005"}}]}]}
                """.formatted(correct)));
        provider.createContext("/ws/2/release", exchange -> {
            boolean search = exchange.getRequestURI().getPath().equals("/ws/2/release");
            String detail = release.get().toString();
            byte[] body = (search ? "{\"releases\":[" + detail + "]}" : detail).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        provider.start();
        try {
            String providerUrl = "http://127.0.0.1:" + provider.getAddress().getPort() + "/ws/2";
            db.write(c -> {
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES('provider.musicBrainzUrl',?)", providerUrl);
                return null;
            });
            var denied = client.send(HttpRequest.newBuilder(uri("bob", "searchSparrowMetadataMatches",
                            "scope=edition&id=" + edition + "&title=Local")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(50, Responses.JSON.readTree(denied.body()).at("/subsonic-response/error/code").asInt());
            var found = api("alice", "searchSparrowMetadataMatches", "scope=edition&id=" + edition + "&title=Correct");
            assertEquals(correct, found.at("/metadataMatches/0/id").asText(), found.toString());
            String params = "scope=edition&id=" + edition + "&matchId=" + correct;
            var preview = api("alice", "getSparrowMetadataMatch", params).path("metadataMatchPreview");
            assertEquals(1, preview.path("changes").size(), preview.toString());
            assertEquals(wrong, api("alice", "getAlbum", "id=" + edition).at("/album/musicBrainzId").asText());
            String apply = params + "&token=" + preview.path("token").asText();
            var reordered = release.get().deepCopy();
            reordered.set("id", reordered.remove("id"));
            var reorderedTrack = (ObjectNode) reordered.at("/media/0/tracks/0");
            reorderedTrack.set("title", reorderedTrack.remove("title"));
            assertEquals(release.get(), reordered);
            assertNotEquals(release.get().toString(), reordered.toString());

            var changed = reordered.deepCopy();
            ((ObjectNode) changed.at("/media/0/tracks/0"))
                    .put("title", "Changed after review");
            release.set(changed);
            assertEquals(10, settingsPost("alice", "setSparrowMetadataMatch", apply).at("/error/code").asInt());
            assertEquals(wrong, api("alice", "getAlbum", "id=" + edition).at("/album/musicBrainzId").asText());

            release.set(reordered);
            assertEquals("manual", settingsPost("alice", "setSparrowMetadataMatch", apply)
                    .at("/metadata/matchStatus").asText());
            EditionImporter.scan(db, folder, null, null, true);
            var corrected = api("alice", "getAlbum", "id=" + edition).path("album");
            assertEquals(correct, corrected.path("musicBrainzId").asText());
            assertEquals("Correct album", corrected.path("name").asText());
            assertEquals("Correct artist", corrected.path("artist").asText());
            assertEquals(1999, corrected.at("/originalReleaseDate/year").asInt());
            assertEquals(cover, corrected.path("coverArt").asText());
            assertEquals(track, corrected.at("/song/0/id").asText());
            assertEquals("My track title", corrected.at("/song/0/title").asText());
            assertEquals("unmatched", settingsPost("alice", "setSparrowMetadataMatch", "scope=edition&id="
                    + edition + "&remove=true").at("/metadata/matchStatus").asText());
            EditionImporter.scan(db, folder, null, null, true);
            var unmatched = api("alice", "getAlbum", "id=" + edition).path("album");
            assertEquals("", unmatched.path("musicBrainzId").asText());
            assertEquals(album.path("name"), unmatched.path("name"));
            assertEquals(cover, unmatched.path("coverArt").asText());
            settingsPost("alice", "setSparrowMetadata", "scope=edition&id=" + edition + "&revertArtwork=true");
            assertFalse(api("alice", "getAlbum", "id=" + edition).path("album").has("coverArt"));
            assertArrayEquals(original, Files.readAllBytes(file));
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void missingPortraitPassChecksEachEligibleArtistOnce() throws Exception {
        db.write(c -> {
            for (String artist : List.of("primary", "alias", "missing", "suppressed", "retired"))
                Database.update(c, "INSERT INTO artist(id,name) VALUES(?,?)", artist, artist);
            Database.update(c, "INSERT INTO artist_merge(artist_id,primary_id) VALUES('alias','primary')");
            Database.update(c, "INSERT INTO artist_art_override(artist_id,mime,image,revision) VALUES('alias',?,?,?)",
                    "image/png", new byte[] {1}, "fixture");
            Database.update(c, """
                    INSERT INTO artwork_option(id,scope,entity_id,priority,label,source,mime,image)
                    VALUES('preview','artist','missing',10000,'Preview','fixture','image/png',?)
                    """, new byte[] {1});
            Database.update(c, """
                    INSERT INTO metadata_match(scope,entity_id,field,value,source)
                    VALUES('artist','suppressed','mbid','','fixture')
                    """);
            for (String artist : List.of("primary", "missing", "suppressed", "retired")) {
                Database.update(c, "INSERT INTO album_group(id,artist_id,title) VALUES(?,?,?)", artist, artist, artist);
            }
            for (String edition : List.of("primary", "missing", "second-edition", "suppressed", "retired")) {
                String artist = edition.equals("second-edition") ? "missing" : edition;
                Database.update(c, "INSERT INTO edition(id,group_id,folder,label,created) VALUES(?,?,?,?,?)",
                        edition, artist, "/fixture/" + edition, edition, "2026-01-01");
                Database.update(c, """
                        INSERT INTO track(id,edition_id,path,available,sha256,title,artist,disc,position,seconds,bytes,suffix)
                        VALUES(?,?,?,?,?,'Track',?,1,1,120,1,'flac')
                        """, edition, edition, "/fixture/" + edition + "/track.flac",
                        edition.equals("retired") ? 0 : 1, edition, artist);
                Database.update(c, """
                        INSERT INTO metadata_match(scope,entity_id,field,value,source)
                        VALUES('edition',?,'mbid','','fixture')
                        """, edition);
            }
            return null;
        });

        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/artist", request -> {
            try (request) {
                byte[] result = "{}".getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, result.length);
                request.getResponseBody().write(result);
            }
        });
        provider.start();
        try {
            db.write(c -> {
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES('provider.musicBrainzUrl',?)",
                        "http://127.0.0.1:" + provider.getAddress().getPort());
                return null;
            });
            var progress = new java.util.ArrayList<OnlineMetadata.Progress>();
            new OnlineMetadata(db, (url, limit) -> null).refresh(null, null, true, null, progress::add,
                    (path, error) -> fail(error), link -> {}, summary -> {});
            assertTrue(progress.stream().anyMatch(p -> p.phase().equals("Preparing artist portrait checks")
                    && p.current().isEmpty() && p.completed() == 0 && p.total() == 0));
            var checked = progress.stream().filter(p -> p.phase().equals("Checking artist portraits")
                    && p.completed() > 0).toList();
            assertEquals(List.of(new OnlineMetadata.Progress("Checking artist portraits",
                    "Portrait: missing", 1, 1, 1)), checked);
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void artworkSearchUsesVerifiedAliasesAndKeepsChoicesWhenAProviderFails() throws Exception {
        Path folder = Files.createDirectory(root.resolve("artwork-sources"));
        Path track = folder.resolve("track.flac");
        tagged(track, 1, 1, "Our track");
        byte[] media = Files.readAllBytes(track);
        String edition = EditionImporter.scan(db, folder, null);
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        String primary = album.path("artistId").asText();
        String group = album.path("sparrowAlbumGroupId").asText();
        String title = album.path("name").asText();
        String slug = title.toLowerCase(java.util.Locale.ROOT).replace(' ', '-');
        String alias = "artwork-alias";
        String primaryMb = "aaaaaaaa-0000-4000-8000-000000000071";
        String aliasMb = "aaaaaaaa-0000-4000-8000-000000000072";
        String releaseMb = "aaaaaaaa-0000-4000-8000-000000000073";
        String groupMb = "aaaaaaaa-0000-4000-8000-000000000074";
        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/ws/2/", exchange -> {
            var path = exchange.getRequestURI().getPath();
            String body = "{}";
            if (path.endsWith("/artist/" + aliasMb))
                body = """
                        {"relations":[{"url":{"resource":"https://fixture.bandcamp.com/"}}]}
                        """;
            if (path.endsWith("/release/" + releaseMb))
                body = """
                        {"relations":[{"url":{"resource":"https://www.discogs.com/release/12345"}}]}
                        """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        provider.start();
        try {
            db.write(c -> {
                Database.update(c, "UPDATE artist SET musicbrainz_id=? WHERE id=?", primaryMb, primary);
                Database.update(c, "INSERT INTO artist(id,name,musicbrainz_id) VALUES(?,?,?)", alias, "Fixture Alias", aliasMb);
                Database.update(c, "INSERT INTO artist_merge(artist_id,primary_id) VALUES(?,?)", alias, primary);
                Database.update(c, "UPDATE edition SET release_mbid=? WHERE id=?", releaseMb, edition);
                Database.update(c, "UPDATE album_group SET release_group_mbid=? WHERE id=?", groupMb, group);
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES('provider.musicBrainzUrl',?)",
                        "http://127.0.0.1:" + provider.getAddress().getPort() + "/ws/2");
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES('provider.fanartKey','')");
                return null;
            });
            var image = new java.io.ByteArrayOutputStream();
            var pixels = new java.awt.image.BufferedImage(24, 24, java.awt.image.BufferedImage.TYPE_INT_RGB);
            javax.imageio.ImageIO.write(pixels, "png", image);
            pixels.setRGB(0, 0, 0xffffff);
            var bandcampImage = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(pixels, "png", bandcampImage);
            String bandcamp = "https://fixture.bandcamp.com/album/" + slug;
            var search = new OnlineMetadata(db, (url, limit) -> {
                if (url.startsWith("https://api.deezer.com/")) throw new javax.net.ssl.SSLHandshakeException("fixture");
                if (url.equals("https://fixture.bandcamp.com/music"))
                    return ("<html><body><a href='/album/" + slug + "'>Record</a></body></html>")
                            .getBytes(StandardCharsets.UTF_8);
                if (url.equals(bandcamp))
                    return """
                            <html><head><meta property='og:type' content='album'>
                            <meta property='og:image' content='https://f4.bcbits.com/img/a123_5.png'>
                            </head><body data-tralbum='{&quot;current&quot;:{&quot;title&quot;:&quot;%s&quot;},
                            &quot;artist&quot;:&quot;Fixture Alias&quot;,
                            &quot;trackinfo&quot;:[{&quot;title&quot;:&quot;Our track&quot;}]}'></body></html>
                            """.formatted(title).getBytes(StandardCharsets.UTF_8);
                if (url.endsWith("album-mb.php?i=" + groupMb))
                    return """
                            {"album":[{"idAlbum":"101","strMusicBrainzID":"%s",
                            "strAlbumThumb":"https://r2.theaudiodb.com/images/media/album/thumb/fixture.png"}]}
                            """.formatted(groupMb).getBytes(StandardCharsets.UTF_8);
                if (url.endsWith("artist-mb.php?i=" + aliasMb))
                    return """
                            {"artists":[{"idArtist":"101","strMusicBrainzID":"%s",
                            "strArtistThumb":"https://r2.theaudiodb.com/images/media/artist/thumb/fixture.png"}]}
                            """.formatted(aliasMb).getBytes(StandardCharsets.UTF_8);
                if (url.equals("https://f4.bcbits.com/img/a123_5.png")) return bandcampImage.toByteArray();
                if (url.startsWith("https://r2.theaudiodb.com/") && url.endsWith("fixture.png")) return image.toByteArray();
                return null;
            });
            var issues = new java.util.ArrayList<String>();
            var links = new java.util.ArrayList<OnlineMetadata.SourceLink>();
            var summary = new AtomicReference<OnlineMetadata.ArtworkSummary>();
            search.refresh("edition", edition, true, null, progress -> {}, (path, e) -> issues.add(e.getMessage()),
                    links::add, summary::set);
            assertEquals(List.of("Deezer unavailable (TLS connection failed)"), issues);
            assertEquals(List.of(new OnlineMetadata.SourceLink("Exact edition on Discogs",
                    "https://www.discogs.com/release/12345")), links);
            assertEquals(1, summary.get().needsChoice());
            var updated = api("alice", "getAlbum", "id=" + edition).path("album");
            assertEquals(releaseMb, updated.path("musicBrainzId").asText());
            assertEquals(album.at("/song/0/id"), updated.at("/song/0/id"));
            assertFalse(updated.has("coverArt"));
            assertArrayEquals(media, Files.readAllBytes(track));

            var options = api("alice", "getSparrowMetadata", "scope=edition&id=" + edition).at("/metadata/artworkOptions");
            assertEquals(2, options.size(), options.toString());
            assertEquals("Same release · TheAudioDB", options.at("/0/label").asText());
            assertEquals("Artist’s official release page · Bandcamp", options.at("/1/label").asText());
            search.refresh("edition", edition, true, ArtworkHttp.bandcamp(bandcamp, true), progress -> {},
                    (path, e) -> fail(e), link -> {}, summary::set);
            assertEquals(1, summary.get().needsChoice());
            search.refresh("artist", primary, true, null, progress -> {}, (path, e) -> {}, link -> {}, summary::set);
            var portrait = api("alice", "getSparrowMetadata", "scope=artist&id=" + primary).at("/metadata/artworkOptions/0");
            assertEquals("TheAudioDB artist photo · Fixture Alias", portrait.path("label").asText());

            assertEquals(10, settingsPost("alice", "refreshSparrowMetadata", "scope=edition&id=" + edition
                    + "&bandcampUrl=" + Recognition.enc("https://fixture.bandcamp.com.not-bandcamp.invalid/album/record"))
                    .at("/error/code").asInt());
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void onlineArtworkChoicesRemainAvailableAfterRescan() throws Exception {
        Path folder = Files.createDirectory(root.resolve("artwork"));
        tagged(folder.resolve("track.flac"), 1, 1, "Track");
        String edition = EditionImporter.scan(db, folder, "Original");
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        String artist = album.path("artistId").asText();
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(10, 10, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                image);
        db.write(c -> {
            for (String option : java.util.List.of("exact", "alternative")) {
                Database.update(
                        c,
                        "INSERT INTO artwork_option VALUES(?,?,?,?,?,?,?,?)",
                        option,
                        "edition",
                        edition,
                        option.equals("exact") ? 0 : 100,
                        option,
                        "source",
                        "image/png",
                        image.toByteArray());
            }
            return null;
        });
        assertEquals(
                "edition:" + edition + ":exact",
                api("alice", "getAlbum", "id=" + edition).at("/album/coverArt").asText());
        assertEquals(
                2,
                api("alice", "getSparrowMetadata", "scope=edition&id=" + edition)
                        .at("/metadata/artworkOptions")
                        .size());
        assertEquals(
                10,
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=artist&id=" + artist + "&artworkOption=alternative")
                        .at("/error/code")
                        .asInt());
        assertEquals(
                "alternative",
                settingsPost(
                                "alice",
                                "setSparrowMetadata",
                                "scope=edition&id=" + edition + "&artworkOption=alternative")
                        .at("/metadata/selectedArtwork")
                        .asText());
        Files.write(folder.resolve("cover.png"), image.toByteArray());
        EditionImporter.scan(db, folder, null);
        assertEquals(
                "edition:" + edition + ":alternative",
                api("alice", "getAlbum", "id=" + edition).at("/album/coverArt").asText());
        settingsPost(
                "alice",
                "setSparrowMetadata",
                "scope=edition&id=" + edition + "&revertArtwork=true");
        assertEquals(
                edition, api("alice", "getAlbum", "id=" + edition).at("/album/coverArt").asText());
        var oldCover = client.send(HttpRequest.newBuilder(uri("alice", "getCoverArt",
                        "size=8&id=" + edition)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("image/jpeg", oldCover.headers().firstValue("Content-Type").orElseThrow());
        var replacement = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        javax.imageio.ImageIO.write(replacement, "png", folder.resolve("cover.png").toFile());
        EditionImporter.scan(db, folder, null);
        var changedCover = client.send(HttpRequest.newBuilder(uri("alice", "getCoverArt",
                        "size=8&id=" + edition))
                .header("If-None-Match", oldCover.headers().firstValue("ETag").orElseThrow())
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, changedCover.statusCode());
        assertNotEquals(oldCover.headers().firstValue("ETag"), changedCover.headers().firstValue("ETag"));
        assertEquals("image/png", changedCover.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(0, javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(changedCover.body())).getRGB(0, 0) >>> 24);
        Files.delete(folder.resolve("cover.png"));
        EditionImporter.scan(db, folder, null);
        assertEquals(
                "edition:" + edition + ":exact",
                api("alice", "getAlbum", "id=" + edition).at("/album/coverArt").asText());
    }

    @Test
    void artistMergePreservesOriginalIdentitiesAcrossRescansAndCanBeSeparated() throws Exception {
        Path first = Files.createDirectory(root.resolve("first-artist"));
        Path second = Files.createDirectory(root.resolve("second-artist"));
        tagged(first.resolve("track.flac"), 1, 1, "Opening");
        Path bandTrack = second.resolve("track.flac");
        tagged(bandTrack, 1, 1, "Band opening");
        var file = AudioFileIO.read(bandTrack.toFile());
        file.getTag().setField(FieldKey.ARTIST, "Side Band");
        file.getTag().setField(FieldKey.ALBUM_ARTIST, "Side Band");
        file.commit();
        Path guestTrack = second.resolve("guest.flac");
        tagged(guestTrack, 1, 2, "Guest opening");
        var guest = AudioFileIO.read(guestTrack.toFile());
        guest.getTag().setField(FieldKey.ARTIST, "Guest Musician");
        guest.getTag().setField(FieldKey.ALBUM_ARTIST, "Side Band");
        guest.commit();
        tagged(first.resolve("matched.flac"), 1, 2, "Matched track");
        byte[] original = Files.readAllBytes(bandTrack);
        String edition = EditionImporter.scan(db, first, null);
        String bandEdition = EditionImporter.scan(db, second, null);
        var album = api("alice", "getAlbum", "id=" + edition).path("album");
        var band = api("alice", "getAlbum", "id=" + bandEdition).path("album");
        String primary = album.path("artistId").asText();
        String alias = band.path("artistId").asText();
        String group = band.path("sparrowAlbumGroupId").asText();
        String track = band.at("/song/0/id").asText();
        String matchedId = album.at("/song/1/id").asText();
        db.write(c -> Database.update(c, """
                INSERT INTO metadata_match(scope,entity_id,field,value,source)
                VALUES('track',?,'artist','Side Band',?)
                """, matchedId, edition));
        assertNotEquals(primary, alias);
        assertNotEquals(album.path("sparrowAlbumGroupId"), band.path("sparrowAlbumGroupId"));
        api("alice", "star", "artistId=" + alias);
        api("alice", "setSparrowPreferredEdition", "id=" + group + "&editionId=" + bandEdition);
        api("alice", "scrobble", "id=" + track + "&time=1704067200000");
        var history = db.read(c -> Database.rows(c, "SELECT * FROM listen"));
        api("alice", "search3", "query=Side%20Band");
        assertEquals(
                50,
                settingsPost("bob", "setSparrowArtistMerge", "id=" + primary + "&mergeId=" + alias)
                        .at("/error/code")
                        .asInt());
        var merged =
                settingsPost(
                                "alice",
                                "setSparrowArtistMerge",
                                "id=" + primary + "&mergeId=" + alias)
                        .path("artistMerge");
        assertEquals(alias, merged.at("/mergedArtists/0/id").asText());
        assertEquals(primary, api("alice", "getArtist", "id=" + alias).at("/artist/id").asText());
        assertEquals(
                2, api("alice", "getArtist", "id=" + primary).at("/artist/albumCount").asInt());
        assertEquals(
                2,
                api("alice", "getSparrowAlbumGroups", "artistId=" + alias)
                        .at("/albumGroups/group")
                        .size());
        assertEquals(
                1,
                api("alice", "getSparrowLibraryOverview", "")
                        .at("/libraryOverview/artists")
                        .asInt());
        assertEquals(
                primary,
                api("alice", "search3", "query=Side%20Band")
                        .at("/searchResult3/artist/0/id")
                        .asText());
        assertEquals(primary, api("alice", "getStarred2", "").at("/starred2/artist/0/id").asText());
        assertEquals(primary, api("alice", "getSong", "id=" + track).at("/song/artistId").asText());
        assertEquals(
                "Aphrodite's Child",
                api("alice", "getSong", "id=" + track).at("/song/artist").asText());
        band = api("alice", "getAlbum", "id=" + bandEdition).path("album");
        assertEquals("Guest Musician", band.at("/song/1/artist").asText());
        assertTrue(band.at("/song/1/artistId").isMissingNode());
        var matched = api("alice", "getAlbum", "id=" + edition).at("/album/song/1");
        assertEquals("Side Band", matched.path("artist").asText());
        assertEquals(primary, matched.path("artistId").asText());
        String matchedParams = "scope=track&id=" + matchedId;
        assertEquals("ok", settingsPost("alice", "setSparrowMetadata",
                matchedParams + "&field=artist=Side%20Band%20feat.%20Guest%20Musician").path("status").asText());
        var featured = api("alice", "getAlbum", "id=" + edition).at("/album/song/1");
        assertEquals("Side Band feat. Guest Musician", featured.path("artist").asText());
        assertTrue(featured.path("artistId").isMissingNode());
        assertEquals("ok", settingsPost("alice", "setSparrowMetadata", matchedParams + "&revert=artist")
                .path("status").asText());
        EditionImporter.scan(db, second, null);
        band = api("alice", "getAlbum", "id=" + bandEdition).path("album");
        assertEquals(primary, band.path("artistId").asText());
        assertEquals(group, band.path("sparrowAlbumGroupId").asText());
        assertEquals(track, band.at("/song/0/id").asText());
        assertArrayEquals(original, Files.readAllBytes(bandTrack));
        assertEquals(history, db.read(c -> Database.rows(c, "SELECT * FROM listen")));
        assertEquals(
                bandEdition,
                api("alice", "getSparrowAlbumGroup", "id=" + group)
                        .at("/albumGroup/preferredEditionId")
                        .asText());
        assertEquals(
                "Side Band",
                db.read(c ->
                        Database.one(
                                        c,
                                        "SELECT a.name FROM artist a JOIN album_group g ON"
                                                + " g.artist_id=a.id WHERE g.id=?",
                                        group)
                                .get("name")));
        Path newRelease = Files.createDirectory(root.resolve("new-band-release"));
        Path newTrack = newRelease.resolve("track.flac");
        tagged(newTrack, 1, 1, "New song");
        var newFile = AudioFileIO.read(newTrack.toFile());
        newFile.getTag().setField(FieldKey.ARTIST, "Side Band");
        newFile.getTag().setField(FieldKey.ALBUM, "New record");
        newFile.commit();
        String newEdition = EditionImporter.scan(db, newRelease, null);
        assertEquals(
                primary,
                api("alice", "getAlbum", "id=" + newEdition).at("/album/artistId").asText());
        settingsPost("alice", "setSparrowArtistMerge", "id=" + primary + "&separateId=" + alias);
        assertEquals(
                alias,
                api("alice", "getAlbum", "id=" + bandEdition).at("/album/artistId").asText());
        assertEquals(
                alias, api("alice", "getAlbum", "id=" + newEdition).at("/album/artistId").asText());
        var separated = api("alice", "getAlbum", "id=" + edition).at("/album/song/1");
        assertEquals(matchedId, separated.path("id").asText());
        assertEquals("Side Band", separated.path("artist").asText());
        assertTrue(separated.path("artistId").isMissingNode());
        assertEquals(alias, api("alice", "getStarred2", "").at("/starred2/artist/0/id").asText());
        assertEquals(
                2,
                api("alice", "getSparrowLibraryOverview", "")
                        .at("/libraryOverview/artists")
                        .asInt());
    }

    @Test
    void discoveryIsPublicButLibraryAndWritesRequireAuthentication() throws Exception {
        var discovery =
                URI.create(
                        "http://127.0.0.1:"
                                + server.port()
                                + "/rest/getOpenSubsonicExtensions.view");
        var xml =
                client.send(
                                HttpRequest.newBuilder(discovery).build(),
                                HttpResponse.BodyHandlers.ofString())
                        .body();
        assertTrue(xml.contains("xmlns=\"http://subsonic.org/restapi\""));
        assertTrue(xml.contains("name=\"sparrowEditions\""));
        var bad =
                URI.create(
                        "http://127.0.0.1:"
                                + server.port()
                                + "/rest/getArtists?f=json&u=alice&t=bad&s=salt");
        var response =
                client.send(
                        HttpRequest.newBuilder(bad).build(), HttpResponse.BodyHandlers.ofString());
        var body = Responses.JSON.readTree(response.body());
        ApiContract.validate("getArtists", "get", body);
        assertEquals(40, body.at("/subsonic-response/error/code").asInt());
        var documentation = URI.create("http://127.0.0.1:" + server.port() + "/openapi.yaml");
        var spec =
                client.send(
                        HttpRequest.newBuilder(documentation).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, spec.statusCode());
        try (var bundled = getClass().getResourceAsStream("/openapi.yaml")) {
            assertNotNull(bundled);
            assertArrayEquals(bundled.readAllBytes(), spec.body());
        }
        var post = uri("alice", "search3", "query=&albumCount=0");
        var reply =
                client.send(
                        HttpRequest.newBuilder(URI.create(post.toString().split("\\?")[0]))
                                .header("Content-Type", "application/x-www-form-urlencoded")
                                .POST(HttpRequest.BodyPublishers.ofString(post.getRawQuery()))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        var result = Responses.JSON.readTree(reply.body());
        ApiContract.validate("search3", "post", result);
        assertEquals("ok", result.at("/subsonic-response/status").asText());
    }

    @Test
    void upstreamMethodInventoryHasDocumentedLiveRoutes() throws Exception {
        // OpenSubsonic API overview plus the independently documented extension methods.
        String inventory =
                """
                addChatMessage changePassword createBookmark createInternetRadioStation createPlaylist createPodcastChannel
                createShare createUser deleteBookmark deleteInternetRadioStation deletePlaylist deletePodcastChannel
                deletePodcastEpisode deleteShare deleteUser download downloadPodcastEpisode getAlbum getAlbumInfo
                getAlbumInfo2 getAlbumList getAlbumList2 getArtist getArtistInfo getArtistInfo2 getArtists getAvatar
                getBookmarks getCaptions getChatMessages getCoverArt getGenres getIndexes getInternetRadioStations
                getLicense getLyrics getLyricsBySongId getMusicDirectory getMusicFolders getNewestPodcasts getNowPlaying
                getOpenSubsonicExtensions getPlaylist getPlaylists getPlayQueue getPodcasts getRandomSongs getScanStatus
                getShares getSimilarSongs getSimilarSongs2 getSong getSongsByGenre getStarred getStarred2 getTopSongs
                getUser getUsers getVideoInfo getVideos hls jukeboxControl ping refreshPodcasts savePlayQueue scrobble
                search search2 search3 setRating star startScan stream tokenInfo unstar updateInternetRadioStation
                updatePlaylist updateShare updateUser getPodcastEpisode getPlayQueueByIndex savePlayQueueByIndex
                getSonicSimilarTracks findSonicPath reportPlayback getTranscodeDecision getTranscodeStream
                """;
        for (String method : inventory.strip().split("\\s+")) {
            String verb = method.equals("getTranscodeDecision") ? "post" : "get";
            ApiContract.requireOperation(method, verb);
            ApiContract.requireOperation(method, "post");
            var request = HttpRequest.newBuilder(uri("alice", method, ""));
            if (verb.equals("post"))
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"));
            var message = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (method.equals("hls")) {
                assertTrue(message.body().contains("<error"), message.body());
                continue;
            }
            if (method.equals("getTranscodeStream")) {
                assertEquals(400, message.statusCode());
                continue;
            }
            var body = Responses.JSON.readTree(message.body());
            ApiContract.validate(method, verb, body);
            assertNotEquals(
                    "Unsupported endpoint",
                    body.at("/subsonic-response/error/message").asText(),
                    method);
        }
    }

    private void tagged(Path path, int disc, int track, String title) throws Exception {
        Files.write(path, Base64.getDecoder().decode(FLAC));
        var file = AudioFileIO.read(path.toFile());
        var tag = (FlacTag) file.getTag();
        tag.setField(FieldKey.ALBUM, "666");
        tag.setField(FieldKey.ARTIST, "Aphrodite's Child");
        tag.setField(FieldKey.TITLE, title);
        tag.setField(FieldKey.YEAR, "2024");
        tag.setField("ORIGINALDATE", "1972-06");
        tag.setField(FieldKey.DISC_NO, Integer.toString(disc));
        tag.setField(FieldKey.TRACK, Integer.toString(track));
        file.commit();
    }

    private URI uri(String user, String method, String args) throws Exception {
        String password = user.equals("alice") ? "first" : "second";
        byte[] token =
                MessageDigest.getInstance("MD5")
                        .digest((password + "abcdef").getBytes(StandardCharsets.UTF_8));
        return URI.create(
                "http://127.0.0.1:"
                        + server.port()
                        + "/rest/"
                        + method
                        + ".view?v=1.16.1&c=test&f=json&u="
                        + user
                        + "&s=abcdef&t="
                        + HexFormat.of().formatHex(token)
                        + "&"
                        + args);
    }

    private JsonNode api(String user, String method, String args) throws Exception {
        var response =
                client.send(
                        HttpRequest.newBuilder(uri(user, method, args)).build(),
                        HttpResponse.BodyHandlers.ofString());
        var body = Responses.JSON.readTree(response.body());
        ApiContract.validate(method, "get", body);
        var envelope = body.get("subsonic-response");
        assertEquals("ok", envelope.get("status").asText(), response.body());
        return envelope;
    }
}
