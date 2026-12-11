package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sidpatchy.sparrow.server.EditionImporter.Song;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Only import/explicit identification calls a provider. The release response is stored locally. */
final class Recognition {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final String mb, acoustid, key;
    private final String userAgent;
    private static long lastRequest;

    Recognition(String mb, String acoustid, String key) {
        this(mb, acoustid, key, System.getenv().getOrDefault("SPARROW_USER_AGENT", "SparrowServer/0.2 (https://github.com/Sidpatchy/sparrow-server)"));
    }

    private Recognition(String mb, String acoustid, String key, String userAgent) {
        this.mb = mb;
        this.acoustid = acoustid;
        this.key = key;
        this.userAgent = userAgent;
    }

    static Recognition configured(Database db) throws java.sql.SQLException {
        return new Recognition(ProviderSettings.value(db, "musicBrainzUrl"),
                ProviderSettings.value(db, "acoustIdUrl"),
                ProviderSettings.secret(db, "acoustIdKey"),
                ProviderSettings.value(db, "userAgent"));
    }

    static String enc(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

    JsonNode musicbrainz(String path) throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return request(mb + path, null);
            } catch (ProviderBusy e) {
                if (attempt == 2) throw e;
                Thread.sleep(3000L * (attempt + 1));
            }
        }
    }

    private static final class ProviderBusy extends IOException {
        ProviderBusy(int status) { super("Metadata provider returned HTTP " + status); }
    }

    private JsonNode request(String url, String body) throws IOException, InterruptedException {
        throttle();
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("User-Agent", userAgent)
                .header("Accept", "application/json");
        if (body != null) builder.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        var response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() == 404) return Responses.JSON.createObjectNode();
            if (response.statusCode() == 429 || response.statusCode() == 503)
                throw new ProviderBusy(response.statusCode());
            if (response.statusCode() != 200) throw new IOException("Metadata provider returned HTTP " + response.statusCode());
            var json = Responses.JSON.readTree(stream);
            if (json == null || !json.isObject()) throw new IOException("Expected a JSON object from metadata provider");
            return json;
        }
    }

    private static synchronized void throttle() throws InterruptedException {
        long remaining = 1100 - (System.nanoTime() / 1_000_000 - lastRequest);
        if (remaining > 0) Thread.sleep(remaining);
        lastRequest = System.nanoTime() / 1_000_000;
    }

    ObjectNode identify(List<Song> songs) throws IOException, InterruptedException {
        var evidence = Responses.JSON.createObjectNode();
        evidence.put("status", "unresolved");
        var fingerprints = evidence.putObject("recordings");
        var ids = new LinkedHashSet<String>();
        for (Song s : songs) if (s.releaseId() != null) ids.add(s.releaseId());
        boolean explicit = !ids.isEmpty();
        if (ids.size() > 1) return evidence.put("reason", "Conflicting tagged releases");
        Song first = songs.getFirst();
        String artist = Objects.requireNonNullElse(first.albumArtist(), Objects.toString(first.artist(), ""));
        if (!explicit && first.album() != null && !artist.isBlank()) {
            String query = "release:\"" + escaped(first.album()) + "\" AND artist:\"" + escaped(artist) + "\"";
            var result = request(mb + "/release?fmt=json&limit=50&query=" + enc(query), null);
            if (result.path("count").asInt() <= 8) collectIds(ids, result);
            if (result.path("count").asInt() == result.path("releases").size()) {
                var groups = new HashSet<String>();
                for (var release : result.path("releases")) {
                    if (!normalized(first.album()).equals(normalized(release.path("title").asText()))
                            || !normalized(artist).equals(normalized(credit(release,"")))) continue;
                    groups.add(release.path("release-group").path("id").asText());
                }
                if (groups.size() == 1 && !groups.contains("")) evidence.put("albumGroupId",groups.iterator().next());
            }
        }
        var releases = new HashMap<String,JsonNode>();
        var matches = matches(songs,ids,releases,fingerprints,explicit);
        if (matches.size() == 1) return accept(evidence,matches.getFirst(),songs,fingerprints,explicit);
        if (key != null && !key.isBlank() && !explicit) {
            for (Song s : songs) {
                if (s.audio().hash() == null || s.recordingId() != null || s.seconds() < 10) continue;
                String fp = Audio.output(Audio.ffmpeg(s.path(), "-t", "120", "-ac", "2", "-f", "chromaprint", "pipe:1"));
                var result = request(acoustid, "client=" + enc(key) + "&meta=recordings&duration=" + s.seconds()
                        + "&fingerprint=" + enc(fp));
                if (!"ok".equals(result.path("status").asText())) throw new IOException("AcoustID rejected lookup");
                var recordings = new HashSet<String>();
                for (var hit : result.path("results")) if (hit.path("score").asDouble() >= .9) {
                    for (var recording : hit.path("recordings")) recordings.add(recording.path("id").asText());
                }
                if (recordings.size() == 1) fingerprints.put(s.recognitionKey(), recordings.iterator().next());
            }
        }
        if (!explicit && matches.isEmpty()) {
            for (Song song : songs) {
                String recording = fingerprints.path(song.recognitionKey()).asText(song.recordingId());
                if (recording == null) continue;
                var result = request(mb + "/release?fmt=json&limit=8&recording=" + enc(recording), null);
                if (result.path("release-count").asInt() <= 8 && !result.path("releases").isEmpty()) {
                    collectIds(ids, result);
                    break;
                }
            }
        }
        matches = matches(songs,ids,releases,fingerprints,explicit);
        var candidates = evidence.putArray("candidates");
        for (var release : matches) candidates.add(release.path("id").asText());
        if (matches.size() == 1) return accept(evidence,matches.getFirst(),songs,fingerprints,explicit);
        evidence.put("reason", matches.isEmpty() ? "No consistent release tracklist" : "Several editions fit");
        return evidence;
    }

    private List<JsonNode> matches(List<Song> songs, Set<String> ids, Map<String,JsonNode> cache,
                                   ObjectNode fingerprints, boolean explicit) throws IOException, InterruptedException {
        var matched = new ArrayList<JsonNode>();
        for (String id : ids) {
            if (!id.matches("[0-9a-fA-F-]{36}")) continue;
            var release = cache.get(id);
            if (release == null) {
                release = request(mb + "/release/" + id + "?fmt=json&inc=recordings+artist-credits+release-groups", null);
                cache.put(id,release);
            }
            if (!explicit && fingerprints.isEmpty() && songs.stream().noneMatch(s -> s.recordingId() != null || s.releaseTrackId() != null)) {
                var first = songs.getFirst();
                String artist = Objects.requireNonNullElse(first.albumArtist(),Objects.toString(first.artist(),""));
                if (!normalized(artist).equals(normalized(credit(release,"")))
                        || !normalized(Objects.toString(first.album(),"")).equals(normalized(release.path("title").asText()))) continue;
            }
            if (align(songs, release, fingerprints, explicit).size() == songs.size()) matched.add(release);
        }
        return matched;
    }

    private static ObjectNode accept(ObjectNode evidence, JsonNode release, List<Song> songs, ObjectNode fingerprints, boolean explicit) {
        var slots = align(songs,release,fingerprints,explicit);
        var recordings = new HashMap<String,Set<String>>();
        for (int i=0; i<slots.size(); i++) {
            String id = slots.get(i).track().path("recording").path("id").asText();
            recordings.computeIfAbsent(songs.get(i).recognitionKey(),k -> new HashSet<>()).add(id);
        }
        recordings.forEach((hash,ids) -> {
            if (ids.size() == 1 && !ids.contains("")) fingerprints.put(hash,ids.iterator().next());
        });
        evidence.put("status", "matched");
        evidence.set("release",release);
        return evidence;
    }

    static String normalized(String text) {
        return java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKD)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }

    static String escaped(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\""); }

    private static void collectIds(Set<String> ids, JsonNode result) {
        for (var release : result.path("releases")) ids.add(release.path("id").asText());
    }

    private record Slot(int disc, JsonNode track) {}

    private static List<Slot> align(List<Song> songs, JsonNode release, JsonNode fingerprints, boolean taggedRelease) {
        var slots = new ArrayList<Slot>();
        for (var medium : release.path("media")) {
            for (var track : medium.path("tracks")) slots.add(new Slot(medium.path("position").asInt(), track));
        }
        var found = new ArrayList<Slot>();
        for (var song : songs) {
            String recording = fingerprints.path(song.recognitionKey()).asText(song.recordingId());
            var matches = slots.stream().filter(slot -> {
                var t = slot.track();
                if (song.releaseTrackId() != null && !song.releaseTrackId().equals(t.path("id").asText())) return false;
                if (recording != null && !recording.equals(t.path("recording").path("id").asText())) return false;
                if (song.position() > 0 && (song.disc() != slot.disc() || song.position() != t.path("position").asInt())) return false;
                int length = t.path("length").asInt();
                if (length > 0 && Math.abs(length / 1000 - song.seconds()) > 4) return false;
                if (recording != null || song.releaseTrackId() != null) return true;
                if (song.title() != null) return normalized(song.title()).equals(normalized(t.path("title").asText()));
                return taggedRelease && song.position() > 0 && length > 0;
            }).toList();
            if (matches.size() != 1) return List.of();
            found.add(matches.getFirst());
            slots.remove(matches.getFirst());
        }
        return found;
    }

    static List<Song> apply(List<Song> songs, JsonNode evidence) {
        var release = evidence.path("release");
        var fps = evidence.path("recordings");
        var slots = align(songs, release, fps, true);
        var result = new ArrayList<Song>();
        for (int i = 0; i < songs.size(); i++) {
            var s = songs.get(i);
            boolean matched = !slots.isEmpty();
            var t = matched ? slots.get(i).track() : Responses.JSON.createObjectNode();
            var g = release.path("release-group");
            String recording = fps.path(s.recognitionKey()).asText(s.recordingId());
            result.add(new Song(s.path(), s.hash(), s.audio(), s.bytes(), s.suffix(), t.path("title").asText(s.title()),
                    credit(t, s.artist()), matched ? credit(release, s.albumArtist()) : s.albumArtist(),
                    matched ? g.path("title").asText(release.path("title").asText(s.album())) : s.album(),
                    matched ? year(release.path("date"), s.year()) : s.year(),
                    matched ? year(g.path("first-release-date"), s.originalYear()) : s.originalYear(),
                    matched ? release.path("id").asText() : s.releaseId(), matched ? g.path("id").asText(s.groupId()) : evidence.path("albumGroupId").asText(s.groupId()),
                    t.path("recording").path("id").asText(recording), t.path("id").asText(s.releaseTrackId()),
                    matched ? slots.get(i).disc() : s.disc(), t.path("position").asInt(s.position()), s.seconds(),
                    s.samplingRate(), s.bitDepth(), s.bitRate()));
        }
        return result;
    }

    private static Integer year(JsonNode date, Integer fallback) {
        String value = date.asText();
        if (value.matches("[0-9]{4}.*")) return Integer.valueOf(value.substring(0, 4));
        return fallback;
    }

    static String credit(JsonNode node, String fallback) {
        var text = new StringBuilder();
        for (var part : node.path("artist-credit")) text.append(part.path("name").asText()).append(part.path("joinphrase").asText());
        return text.isEmpty() ? fallback : text.toString();
    }
}
