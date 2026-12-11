package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** On-demand lookups, shared by every player connected to this server. */
final class OnlineLyrics {
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final long MISS_TTL_MS = Duration.ofHours(6).toMillis();
    private static final String UNAVAILABLE = "Online lyrics are temporarily unavailable";

    record Match(String source, String plain, String synced, boolean instrumental) {
        private static final Match MISSING = new Match("", null, null, false);
    }

    private record Signature(String title, String artist, String album, int seconds, String audioHash) {
        String key() throws SQLException {
            return PlexImport.json(List.of(title, artist, album, seconds, audioHash));
        }

        String query() {
            return "?track_name=" + Recognition.enc(title) + "&artist_name=" + Recognition.enc(artist)
                    + "&album_name=" + Recognition.enc(album) + "&duration=" + seconds;
        }

        boolean matches(JsonNode result) {
            return comparable(title).equals(comparable(text(result, "trackName")))
                    && comparable(artist).equals(comparable(text(result, "artistName")))
                    && (album.isBlank() || comparable(album).equals(comparable(text(result, "albumName"))))
                    && result.path("duration").isNumber()
                    && Math.abs(seconds - result.path("duration").doubleValue()) <= 2;
        }
    }

    record Response(int status, long retryAfterSeconds, JsonNode body) {}

    @FunctionalInterface
    interface Fetch {
        Response get(URI uri) throws IOException;
    }

    private final Database db;
    private final boolean enabled;
    private final Fetch fetch;
    private final ReentrantLock lookup = new ReentrantLock(true);
    private final Provider lrclib = new Provider("LRCLIB", "https://lrclib.net/api/get");
    private final Provider karalyr = new Provider("Karalyr", "https://www.karalyr.com/api/get");

    OnlineLyrics(Database db, Map<String, String> env) {
        this(db, Boolean.parseBoolean(env.getOrDefault("SPARROW_LYRICS_ONLINE",
                Boolean.toString(!Boolean.parseBoolean(env.get("SPARROW_OFFLINE"))))), OnlineLyrics::request);
    }

    OnlineLyrics(Database db, boolean enabled, Fetch fetch) {
        this.db = db;
        this.enabled = enabled;
        this.fetch = fetch;
    }

    Match find(String id, Map<String, Object> song) throws SQLException {
        var signature = new Signature(
                Objects.toString(song.get("title"), ""), Objects.toString(song.get("artist"), ""),
                Objects.toString(song.get("album"), ""), ((Number) song.get("seconds")).intValue(),
                Objects.toString(song.get("audio_hash"), Objects.toString(song.get("sha256"), "")));
        String key = signature.key();
        var cached = cached(id, key);
        if (cached != null) return cached;
        if (!enabled || signature.title().isBlank() || signature.artist().isBlank()
                || signature.seconds() < 1 || signature.seconds() > 3600) return Match.MISSING;

        try {
            // Slow or rate-limited providers must not tie up an unbounded backlog of requests.
            if (!lookup.tryLock(4, TimeUnit.SECONDS)) throw new IOException(UNAVAILABLE);
            try {
                cached = cached(id, key);
                if (cached != null) return cached;
                var primary = lrclib.find(signature);
                var match = primary != null ? primary : karalyr.find(signature);
                var result = match != null ? match : Match.MISSING;
                db.write(c -> {
                    update(c, """
                            INSERT INTO track_lyrics_cache(track_id,signature,source,instrumental,plain,synced,expires_at)
                            SELECT id,?,?,?,?,?,? FROM track WHERE id=?
                            ON CONFLICT(track_id) DO UPDATE SET signature=excluded.signature,source=excluded.source,
                            instrumental=excluded.instrumental,plain=excluded.plain,synced=excluded.synced,
                            expires_at=excluded.expires_at
                            """, key, result.source(), result.instrumental() ? 1 : 0, result.plain(), result.synced(),
                            match == null ? System.currentTimeMillis() + MISS_TTL_MS : Long.MAX_VALUE, id);
                    return null;
                });
                return result;
            } finally {
                lookup.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Server.ApiError(0, UNAVAILABLE);
        } catch (IOException e) {
            throw new Server.ApiError(0, UNAVAILABLE);
        }
    }

    private Match cached(String id, String signature) throws SQLException {
        return db.read(c -> {
            var rows = rows(c, """
                    SELECT source,instrumental,plain,synced FROM track_lyrics_cache
                    WHERE track_id=? AND signature=? AND expires_at>?
                    """, id, signature, System.currentTimeMillis());
            if (rows.isEmpty()) return null;
            var row = rows.getFirst();
            return new Match((String) row.get("source"), (String) row.get("plain"), (String) row.get("synced"),
                    ((Number) row.get("instrumental")).intValue() != 0);
        });
    }

    private final class Provider {
        private final String source;
        private final String endpoint;
        private long nextRequest;

        Provider(String source, String endpoint) {
            this.source = source;
            this.endpoint = endpoint;
        }

        Match find(Signature signature) throws IOException, InterruptedException {
            long wait = nextRequest - System.currentTimeMillis();
            if (wait > 300) throw new IOException(UNAVAILABLE);
            if (wait > 0) Thread.sleep(wait);
            Response response;
            try {
                response = fetch.get(URI.create(endpoint + signature.query()));
            } finally {
                nextRequest = System.currentTimeMillis() + 300;
            }
            if (response.status() == 429 || response.status() == 503) {
                long seconds = response.retryAfterSeconds() > 0 ? response.retryAfterSeconds()
                        : response.status() == 429 ? 60 : 1;
                long delay = TimeUnit.SECONDS.toMillis(seconds);
                long now = System.currentTimeMillis();
                long jitter = ThreadLocalRandom.current().nextLong(300);
                nextRequest = now + Math.min(delay, Long.MAX_VALUE - now - jitter) + jitter;
            }
            if (response.status() == 404) return null;
            var body = response.body();
            if (response.status() != 200 || body == null || !body.isObject()) throw new IOException(UNAVAILABLE);
            if (!signature.matches(body)) return null;
            if (body.path("instrumental").asBoolean(false)) return new Match(source, null, null, true);
            String plain = text(body, "plainLyrics"), synced = text(body, "syncedLyrics");
            if (!Lyrics.hasTimedText(synced)) synced = null;
            if (plain == null && synced == null) throw new IOException(UNAVAILABLE);
            return new Match(source, plain, synced, false);
        }
    }

    private static String comparable(String text) {
        return Normalizer.normalize(Objects.requireNonNullElse(text, ""), Normalizer.Form.NFKC)
                .strip().replaceAll("(?U)\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode body, String name) {
        var field = body.path(name);
        return field.isTextual() && !field.textValue().isBlank() ? field.textValue() : null;
    }

    private static Response request(URI uri) throws IOException {
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3500);
            connection.setRequestProperty("User-Agent", "SparrowServer/0.2 (https://github.com/Sidpatchy/sparrow-server)");
            connection.setRequestProperty("Accept", "application/json");
            int status = connection.getResponseCode();
            long retryAfter = 0;
            try {
                retryAfter = Long.parseLong(connection.getHeaderField("Retry-After"));
            } catch (NumberFormatException ignored) {
                // These providers document Retry-After in seconds.
            }
            if (status != 200) return new Response(status, retryAfter, null);
            try (var stream = connection.getInputStream()) {
                var bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) throw new IOException(UNAVAILABLE);
                return new Response(status, retryAfter, Responses.JSON.readTree(bytes));
            }
        } finally {
            connection.disconnect();
        }
    }
}
