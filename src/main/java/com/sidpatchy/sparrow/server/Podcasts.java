package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import org.w3c.dom.*;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

import javax.xml.parsers.DocumentBuilderFactory;

/** Server-owned RSS subscriptions. Explicit administrator actions perform network I/O. */
final class Podcasts {
    private static final HttpClient HTTP =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
    private static final long MAX_AUDIO = 512L * 1024 * 1024;
    private final Database db;
    private volatile Path directory;

    Podcasts(Database db) throws SQLException {
        this.db = db;
        String configured = db.read(c -> {
            var rows = rows(c, "SELECT value FROM server_setting WHERE name='podcast.directory'");
            return rows.isEmpty() ? System.getenv().getOrDefault("SPARROW_PODCAST_DIR",
                    db.keyPath().getParent().resolve("podcasts").toString()) : (String) rows.getFirst().get("value");
        });
        directory = Path.of(configured).toAbsolutePath().normalize();
    }

    Map<String, ?> storage() {
        return Map.of("podcastStorage", Map.of("directory", directory.toString()));
    }

    synchronized Map<String, ?> setStorage(String requested) throws Exception {
        Path target;
        try {
            target = Path.of(requested);
            if (!target.isAbsolute()) throw new IllegalArgumentException();
            Files.createDirectories(target);
            target = target.toRealPath();
            if (!Files.isWritable(target)) throw new IOException("Directory is not writable");
        } catch (IllegalArgumentException | IOException e) {
            throw new ApiError(10, "Choose a writable absolute podcast directory");
        }
        if (target.equals(directory)) return storage();
        var episodes = db.read(c -> rows(c, "SELECT id,bytes,sha256 FROM podcast_episode WHERE status='completed' AND deleted=0"));
        for (var episode : episodes) {
            String id = (String) episode.get("id");
            Path source = file(id), destination = target.resolve(id + ".audio");
            long bytes = ((Number) episode.get("bytes")).longValue();
            String expected = (String) episode.get("sha256");
            if (!Files.isRegularFile(source) || Files.size(source) != bytes)
                throw new ApiError(0, "Missing podcast audio for " + id + "; storage unchanged");
            if (!Files.exists(destination)) {
                Path temporary = Files.createTempFile(target, "episode-move-", ".part");
                try {
                    Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
                    if (!fileHash(temporary).equals(expected))
                        throw new ApiError(0, "Podcast copy failed verification for " + id);
                    Files.move(temporary, destination);
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            if (Files.size(destination) != bytes || !fileHash(destination).equals(expected))
                throw new ApiError(0, "Conflicting podcast file at " + destination + "; storage unchanged");
        }
        String value = target.toString();
        db.write(c -> {
            update(c, "INSERT INTO server_setting(name,value) VALUES('podcast.directory',?)"
                    + " ON CONFLICT(name) DO UPDATE SET value=excluded.value", value);
            return null;
        });
        directory = target;
        return storage();
    }

    private static String fileHash(Path path) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static URI uri(String value) {
        try {
            URI parsed = URI.create(value);
            if (List.of("http", "https").contains(parsed.getScheme())
                    && parsed.getHost() != null
                    && parsed.getUserInfo() == null) return parsed;
        } catch (IllegalArgumentException ignored) {
        }
        throw new ApiError(10, "Expected an HTTP(S) podcast URL");
    }

    private static InputStream request(URI url) throws Exception {
        var response =
                HTTP.send(
                        HttpRequest.newBuilder(url)
                                .timeout(Duration.ofMinutes(2))
                                .header("User-Agent", "SparrowServer/0.2")
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("Podcast HTTP " + response.statusCode());
        }
        return response.body();
    }

    Map<String, ?> handle(String method, String user, Context ctx) throws Exception {
        switch (method) {
            case "getPodcasts" -> {
                return db.read(
                        c -> channels(c, param(ctx, "id"), flag(ctx, "includeEpisodes", true)));
            }
            case "getNewestPodcasts" -> {
                return db.read(c ->
                        Map.of(
                                "newestPodcasts",
                                Map.of(
                                        "episode",
                                        episodes(
                                                c,
                                                "WHERE c.deleted=0 AND p.deleted=0 ORDER BY"
                                                    + " p.published DESC NULLS LAST,p.created"
                                                    + " DESC,p.id LIMIT ?",
                                                integer(ctx, "count", 20, 0, 500)))));
            }
            case "getPodcastEpisode" -> {
                return db.read(c -> Map.of("podcastEpisode", episode(c, required(ctx, "id"))));
            }
        }
        db.read(c -> {
            Accounts.requireRole(c, user, "podcast_role");
            return null;
        });
        synchronized (this) {
            switch (method) {
                case "createPodcastChannel" -> {
                    String url = uri(required(ctx, "url")).toString();
                    String id =
                            db.write(c -> {
                                var existing =
                                        rows(c, "SELECT id FROM podcast_channel WHERE url=?", url);
                                if (!existing.isEmpty()) {
                                    String old = (String) existing.getFirst().get("id");
                                    update(
                                            c,
                                            "UPDATE podcast_channel SET deleted=0 WHERE id=?",
                                            old);
                                    return old;
                                }
                                String fresh = UUID.randomUUID().toString();
                                update(
                                        c,
                                        "INSERT INTO podcast_channel"
                                            + " VALUES(?,?,?,'',NULL,'new',NULL,0)",
                                        fresh,
                                        url,
                                        url);
                                return fresh;
                            });
                    refresh(id, url);
                }
                case "refreshPodcasts" -> {
                    for (var channel :
                            db.read(c ->
                                    rows(c, "SELECT id,url FROM podcast_channel WHERE deleted=0")))
                        refresh((String) channel.get("id"), (String) channel.get("url"));
                }
                case "downloadPodcastEpisode" -> download(required(ctx, "id"));
                case "deletePodcastEpisode" -> {
                    String id = required(ctx, "id");
                    db.write(c -> {
                        one(c, "SELECT id FROM podcast_episode WHERE id=?", id);
                        update(
                                c,
                                "UPDATE podcast_episode SET deleted=1,status='deleted' WHERE id=?",
                                id);
                        update(
                                c,
                                "DELETE FROM now_playing WHERE track_id=? AND media_type='podcast'",
                                id);
                        return null;
                    });
                    Files.deleteIfExists(file(id));
                }
                case "deletePodcastChannel" -> {
                    String id = required(ctx, "id");
                    var items =
                            db.write(c -> {
                                one(c, "SELECT id FROM podcast_channel WHERE id=?", id);
                                update(
                                        c,
                                        "UPDATE podcast_channel SET deleted=1,status='deleted'"
                                            + " WHERE id=?",
                                        id);
                                update(
                                        c,
                                        "UPDATE podcast_episode SET status='deleted',deleted=1"
                                            + " WHERE channel_id=?",
                                        id);
                                update(
                                        c,
                                        "DELETE FROM now_playing WHERE media_type='podcast' AND"
                                            + " track_id IN(SELECT id FROM podcast_episode WHERE"
                                            + " channel_id=?)",
                                        id);
                                return rows(
                                        c, "SELECT id FROM podcast_episode WHERE channel_id=?", id);
                            });
                    for (var item : items) Files.deleteIfExists(file((String) item.get("id")));
                }
                default -> throw new ApiError(0, "Unsupported podcast operation");
            }
            return Map.of();
        }
    }

    private static String text(Element node, String tag, String fallback) {
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling())
            if (child instanceof Element e && tag.equals(e.getTagName()))
                return e.getTextContent().strip();
        return fallback;
    }

    private static String date(String raw) {
        if (raw == null) return null;
        try {
            return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toString();
        } catch (java.time.format.DateTimeParseException ignored) {
            try {
                return Instant.parse(raw).toString();
            } catch (java.time.format.DateTimeParseException e) {
                return null;
            }
        }
    }

    private void refresh(String id, String url) throws Exception {
        try {
            byte[] data;
            try (var input = request(uri(url))) {
                data = input.readNBytes(8 * 1024 * 1024 + 1);
            }
            if (data.length > 8 * 1024 * 1024) throw new IOException("Podcast feed too large");
            var parser = DocumentBuilderFactory.newInstance();
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            parser.setFeature("http://xml.org/sax/features/external-general-entities", false);
            parser.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            parser.setXIncludeAware(false);
            parser.setExpandEntityReferences(false);
            var document = parser.newDocumentBuilder().parse(new ByteArrayInputStream(data));
            if (!(document.getElementsByTagName("channel").item(0) instanceof Element channel))
                throw new IOException("Expected an RSS channel");
            var items = channel.getElementsByTagName("item");
            String image = null;
            if (channel.getElementsByTagName("image").item(0) instanceof Element img)
                image = text(img, "url", null);
            String finalImage = image;
            db.write(c -> {
                update(
                        c,
                        "UPDATE podcast_channel SET"
                            + " title=?,description=?,image_url=?,status='completed',error=NULL"
                            + " WHERE id=?",
                        text(channel, "title", url),
                        text(channel, "description", ""),
                        finalImage,
                        id);
                for (int i = 0; i < items.getLength(); i++) {
                    if (!(items.item(i) instanceof Element item)
                            || !(item.getElementsByTagName("enclosure").item(0)
                                    instanceof Element enclosure)) continue;
                    String audio;
                    try {
                        audio =
                                uri(URI.create(url)
                                                .resolve(enclosure.getAttribute("url"))
                                                .toString())
                                        .toString();
                    } catch (IllegalArgumentException | ApiError invalid) {
                        continue;
                    }
                    String guid = text(item, "guid", audio);
                    update(
                            c,
                            """
                            INSERT INTO podcast_episode(id,channel_id,guid,url,title,description,published,created,status,deleted)
                            VALUES(?,?,?,?,?,?,?,?,'new',0) ON CONFLICT(channel_id,guid) DO UPDATE SET
                            title=excluded.title,description=excluded.description,published=excluded.published,
                            url=CASE WHEN podcast_episode.status='completed' THEN podcast_episode.url ELSE excluded.url END
                            """,
                            UUID.randomUUID().toString(),
                            id,
                            guid,
                            audio,
                            text(item, "title", "Untitled"),
                            text(item, "description", ""),
                            date(text(item, "pubDate", null)),
                            Instant.now().toString());
                }
                return null;
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            db.write(c -> {
                update(
                        c,
                        "UPDATE podcast_channel SET status='error',error=? WHERE id=?",
                        "Unable to refresh RSS feed",
                        id);
                return null;
            });
            org.slf4j.LoggerFactory.getLogger(Podcasts.class)
                    .warn("Podcast refresh failed for channel {}", id, e);
        }
    }

    private Path file(String id) {
        return directory.resolve(id + ".audio");
    }

    private void download(String id) throws Exception {
        var row =
                db.read(c ->
                        one(
                                c,
                                "SELECT p.* FROM podcast_episode p JOIN podcast_channel c ON"
                                    + " c.id=p.channel_id WHERE p.id=? AND c.deleted=0",
                                id));
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "episode-", ".part");
        try {
            db.write(c -> {
                update(
                        c,
                        "UPDATE podcast_episode SET status='downloading',deleted=0 WHERE id=?",
                        id);
                return null;
            });
            var hash = MessageDigest.getInstance("SHA-256");
            long bytes = 0;
            try (var in = new DigestInputStream(request(uri((String) row.get("url"))), hash);
                    var out = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    bytes += read;
                    if (bytes > MAX_AUDIO) throw new IOException("Episode exceeds 512 MiB");
                    out.write(buffer, 0, read);
                }
            }
            var probe =
                    new ProcessBuilder(
                                    "ffprobe",
                                    "-v",
                                    "error",
                                    "-protocol_whitelist",
                                    "file,pipe",
                                    "-show_streams",
                                    "-show_format",
                                    "-of",
                                    "json",
                                    temporary.toString())
                            .start();
            var info = Responses.JSON.readTree(Audio.output(probe));
            var stream = info.path("streams");
            if (!stream.isArray()
                    || stream.isEmpty()
                    || !stream.get(0).path("codec_type").asText().equals("audio")
                    || java.util.stream.StreamSupport.stream(stream.spliterator(), false)
                            .anyMatch(s ->
                                    s.path("codec_type").asText().equals("video")
                                            && s.path("disposition").path("attached_pic").asInt()
                                                    == 0))
                throw new IOException("Only podcast audio is supported");
            String format = info.path("format").path("format_name").asText();
            String suffix =
                    format.contains("mp3")
                            ? "mp3"
                            : format.contains("mp4") || format.contains("mov")
                                    ? "m4a"
                                    : format.contains("ogg")
                                            ? "ogg"
                                            : format.contains("flac")
                                                    ? "flac"
                                                    : format.contains("wav")
                                                            ? "wav"
                                                            : format.contains("aac") ? "aac" : null;
            if (suffix == null) throw new IOException("Unsupported podcast audio format");
            int seconds = Math.max(0, (int) info.path("format").path("duration").asDouble());
            String digest = HexFormat.of().formatHex(hash.digest());
            Files.move(temporary, file(id), StandardCopyOption.REPLACE_EXISTING);
            long size = bytes;
            db.write(c -> {
                update(
                        c,
                        "UPDATE podcast_episode SET"
                            + " bytes=?,sha256=?,suffix=?,seconds=?,status='completed',deleted=0"
                            + " WHERE id=?",
                        size,
                        digest,
                        suffix,
                        seconds,
                        id);
                return null;
            });
        } catch (Exception e) {
            db.write(c -> {
                update(c, "UPDATE podcast_episode SET status='error' WHERE id=?", id);
                return null;
            });
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiError(0, "Podcast download failed");
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Map<String, ?> channels(Connection c, String id, boolean include)
            throws SQLException {
        var channels =
                rows(
                        c,
                        "SELECT id,url,title,description,image_url AS"
                            + " \"originalImageUrl\",status,error AS \"errorMessage\" FROM"
                            + " podcast_channel WHERE deleted=0 AND (cast(? AS TEXT) IS NULL OR"
                            + " id=?) ORDER BY title,id",
                        id,
                        id);
        if (id != null && channels.isEmpty()) throw new Missing("Podcast channel not found");
        if (include)
            for (var channel : channels)
                channel.put(
                        "episode",
                        episodes(
                                c,
                                "WHERE c.deleted=0 AND p.deleted=0 AND p.channel_id=? ORDER BY"
                                    + " p.published DESC NULLS LAST,p.created DESC,p.id",
                                channel.get("id")));
        return Map.of("podcasts", Map.of("channel", channels));
    }

    private static List<Map<String, Object>> episodes(Connection c, String clause, Object... args)
            throws SQLException {
        var result =
                rows(
                        c,
                        """
                        SELECT p.id,p.channel_id AS "channelId",p.channel_id AS parent,p.title,p.description,p.published AS "publishDate",
                        p.created,p.status,p.bytes AS size,p.suffix,p.seconds AS duration,c.title AS album,c.title AS artist
                        FROM podcast_episode p JOIN podcast_channel c ON c.id=p.channel_id
                        """
                                + clause,
                        args);
        for (var item : result) {
            item.put("isDir", false);
            item.put("type", "podcast");
            item.put("mediaType", "podcast");
            if ("completed".equals(item.get("status"))) {
                item.put("streamId", item.get("id"));
                item.put("contentType", Catalog.mime((String) item.get("suffix")));
            }
        }
        return result;
    }

    static Map<String, Object> episode(Connection c, String id) throws SQLException {
        return episodes(c, "WHERE p.id=?", id).stream()
                .findFirst()
                .orElseThrow(() -> new Missing("Podcast episode not found"));
    }

    Map<String, Object> media(Connection c, String id) throws SQLException {
        var item =
                one(
                        c,
                        "SELECT p.suffix,p.bytes,p.sha256 FROM podcast_episode p JOIN"
                            + " podcast_channel c ON c.id=p.channel_id WHERE p.id=? AND"
                            + " p.status='completed' AND p.deleted=0 AND c.deleted=0",
                        id);
        item.put("path", file(id).toString());
        return item;
    }

    static void scrobble(Connection c, String user, String id, long time) throws SQLException {
        one(c, "SELECT id FROM podcast_episode WHERE id=?", id);
        update(
                c,
                """
                INSERT INTO podcast_listen(id,listener,played_at,episode_id,channel_title,title,sha256)
                SELECT ?,?,?,p.id,c.title,p.title,p.sha256 FROM podcast_episode p JOIN podcast_channel c ON c.id=p.channel_id
                WHERE p.id=? ON CONFLICT(listener,episode_id,played_at) DO NOTHING
                """,
                UUID.randomUUID().toString(),
                user,
                time,
                id);
    }
}
