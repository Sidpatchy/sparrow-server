package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Recognition.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** Enrich existing identities without reconciling tracks or changing edition selections. */
final class OnlineMetadata {
    private static final String CAA = "https://coverartarchive.org";
    private static final HttpClient HTTP =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
    private static final String ACTIVE =
            " EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1)";
    private final Database db;
    private final Recognition mb;
    private final String userAgent;

    record Progress(String phase, String current, int completed, int total, int checked) {}

    OnlineMetadata(Database db) throws java.sql.SQLException {
        this.db = db;
        this.mb = Recognition.configured(db);
        this.userAgent = ProviderSettings.value(db, "userAgent");
    }

    void refresh(String scope, String id) throws Exception {
        var failures = new ArrayList<Exception>();
        refresh(scope, id, progress -> {}, (path, e) -> {
            failures.add(e);
            org.slf4j.LoggerFactory.getLogger(OnlineMetadata.class).warn("Metadata failed for {}", path, e);
        });
        if (!failures.isEmpty()) throw new IOException(failures.size() + " online metadata lookups failed", failures.getFirst());
    }

    void refresh(String scope, String id, java.util.function.Consumer<Progress> progress,
                 java.util.function.BiConsumer<String, Exception> issue) throws Exception {
        boolean all = scope == null;
        var groups = all
                ? db.read(c ->
                        rows(
                                c,
                                """
                                SELECT DISTINCT g.*,a.name AS artist FROM album_group g JOIN catalog_artist a ON a.id=g.artist_id
                                JOIN edition e ON e.group_id=g.id WHERE NOT EXISTS(
                                    SELECT 1 FROM metadata_match m WHERE m.scope='release'
                                    AND m.entity_id=g.id AND m.field='mbid') AND
                                """
                                        + ACTIVE
                                        + " AND (g.release_types IS NULL OR"
                                        + " g.release_group_mbid IS NULL OR"
                                        + " a.musicbrainz_id IS NULL OR"
                                        + " g.release_type_source IS NULL OR"
                                        + " g.release_type_source<>'musicbrainz')"))
                : List.<Map<String, Object>>of();
        String phase = "Checking release metadata";
        int checked = 0;
        progress.accept(new Progress(phase, "", 0, groups.size(), checked));
        for (var group : groups) {
            BackgroundWork.checkpoint();
            String path = "Release: " + group.get("artist") + " — " + group.get("title");
            progress.accept(new Progress(phase, path, checked, groups.size(), checked));
            try {
                enrichGroup(group);
            } catch (IOException e) {
                issue.accept(path, e);
            }
            checked++;
            progress.accept(new Progress(phase, path, checked, groups.size(), checked));
        }
        var editions =
                db.read(c ->
                        rows(
                                c,
                                """
                                SELECT e.*,g.release_group_mbid,g.title FROM catalog_edition e JOIN catalog_group g ON g.id=e.group_id
                                WHERE
                                """
                                        + ACTIVE
                                        + (all
                                                ? """
                                                  AND NOT EXISTS(SELECT 1 FROM catalog_edition_art a WHERE a.edition_id=e.id)
                                                  AND NOT EXISTS(SELECT 1 FROM metadata_match m WHERE m.scope='edition'
                                                      AND m.entity_id=e.id AND m.field='mbid' AND m.value='')
                                                """
                                                : scope.equals("edition")
                                                        ? " AND e.id=?"
                                                        : " AND 1=0"),
                                !all && scope.equals("edition")
                                        ? new Object[] {id}
                                        : new Object[0]));
        phase = "Checking album covers";
        int done = 0;
        progress.accept(new Progress(phase, "", done, editions.size(), checked));
        for (var edition : editions) {
            BackgroundWork.checkpoint();
            String path = "Cover: " + edition.get("title") + " — " + edition.get("folder");
            progress.accept(new Progress(phase, path, done, editions.size(), checked));
            try {
                covers(edition, !all);
            } catch (IOException e) {
                issue.accept(path, e);
            }
            checked++;
            progress.accept(new Progress(phase, path, ++done, editions.size(), checked));
        }
        var artists =
                db.read(c ->
                        rows(
                                c,
                                """
                                SELECT DISTINCT a.* FROM catalog_artist a JOIN catalog_group g ON g.artist_id=a.id
                                JOIN edition e ON e.group_id=g.id WHERE
                                """
                                        + ACTIVE
                                        + (all
                                                ? """
                                                  AND NOT EXISTS(SELECT 1 FROM catalog_artist_art x WHERE x.artist_id=a.id)
                                                  AND NOT EXISTS(SELECT 1 FROM metadata_match m WHERE m.scope='artist'
                                                      AND m.entity_id=a.id AND m.field='mbid' AND m.value='')
                                                """
                                                : scope.equals("artist")
                                                        ? " AND a.id=?"
                                                        : " AND 1=0"),
                                !all && scope.equals("artist")
                                        ? new Object[] {id}
                                        : new Object[0]));
        phase = "Checking artist portraits";
        done = 0;
        progress.accept(new Progress(phase, "", done, artists.size(), checked));
        for (var artist : artists) {
            BackgroundWork.checkpoint();
            String path = "Portrait: " + artist.get("name");
            progress.accept(new Progress(phase, path, done, artists.size(), checked));
            try {
                portraits(artist, !all);
            } catch (IOException e) {
                issue.accept(path, e);
            }
            checked++;
            progress.accept(new Progress(phase, path, ++done, artists.size(), checked));
        }
    }

    private void enrichGroup(Map<String, Object> group) throws Exception {
        String id = (String) group.get("id");
        String mbid = uuid(group.get("release_group_mbid"));
        String artist = (String) group.get("artist");
        String title =
                ((String) group.get("title"))
                        .replaceFirst("(?i)\\s*\\(\\d+\\s*bit\\s*[/_-]\\s*[\\d.]+\\s*kHz\\)$", "");
        if (mbid == null) {
            var releases =
                    db.read(c ->
                            rows(
                                    c,
                                    "SELECT DISTINCT release_mbid FROM edition WHERE group_id=?",
                                    id));
            var ids = new LinkedHashSet<String>();
            for (var release : releases) {
                String releaseId = uuid(release.get("release_mbid"));
                if (releaseId == null) continue;
                var result =
                        mb.musicbrainz("/release/" + releaseId + "?fmt=json&inc=release-groups");
                String found = uuid(result.path("release-group").path("id").asText());
                if (found != null) ids.add(found);
            }
            if (ids.size() > 1) return;
            if (ids.size() == 1) mbid = ids.iterator().next();
        }
        if (mbid == null) {
            var query =
                    "releasegroup:\""
                            + escaped(title)
                            + "\" AND artist:\""
                            + escaped(artist)
                            + "\"";
            var result = mb.musicbrainz("/release-group?fmt=json&limit=100&query=" + enc(query));
            var candidates = result.path("release-groups");
            if (result.path("count").asInt() != candidates.size()) return;
            var ids = new LinkedHashSet<String>();
            for (var candidate : candidates) {
                if (!normalized(title).equals(normalized(candidate.path("title").asText()))
                        || !normalized(artist).equals(normalized(credit(candidate, "")))) continue;
                String found = uuid(candidate.path("id").asText());
                if (found != null) ids.add(found);
            }
            if (ids.size() != 1) return;
            mbid = ids.iterator().next();
        }
        var result = mb.musicbrainz("/release-group/" + mbid + "?fmt=json&inc=artist-credits");
        if (!mbid.equals(result.path("id").asText())) return;
        var types = new LinkedHashSet<String>();
        if (result.path("primary-type").isTextual())
            types.add(result.path("primary-type").asText());
        for (var type : result.path("secondary-types"))
            if (type.isTextual()) types.add(type.asText());
        var credit = result.path("artist-credit");
        String artistId =
                credit.size() == 1
                                && (normalized(artist)
                                                .equals(
                                                        normalized(
                                                                credit.get(0)
                                                                        .path("name")
                                                                        .asText()))
                                        || normalized(artist)
                                                .equals(
                                                        normalized(
                                                                credit.get(0)
                                                                        .path("artist")
                                                                        .path("name")
                                                                        .asText())))
                        ? uuid(credit.get(0).path("artist").path("id").asText())
                        : null;
        String found = mbid;
        db.write(c -> {
            update(
                    c,
                    """
                    UPDATE album_group SET release_group_mbid=coalesce(release_group_mbid,?),
                    release_types=coalesce(?,release_types),
                    release_type_source=coalesce(?,release_type_source) WHERE id=?
                    """,
                    found,
                    types.isEmpty() ? null : String.join(";", types),
                    types.isEmpty() ? null : "musicbrainz",
                    id);
            if (artistId != null)
                update(
                        c,
                        "UPDATE artist SET musicbrainz_id=coalesce(musicbrainz_id,?) WHERE id=?",
                        artistId,
                        group.get("artist_id"));
            MetadataEditor.changed(c);
            return null;
        });
    }

    private void covers(Map<String, Object> edition, boolean choices) throws Exception {
        String id = (String) edition.get("id");
        String release = uuid(edition.get("release_mbid"));
        String group = uuid(edition.get("release_group_mbid"));
        boolean found =
                release != null
                        && caa(id, CAA + "/release/" + release, "Exact edition", 0, choices);
        if (found && !choices) return;
        if (group != null) {
            found |= caa(id, CAA + "/release-group/" + group, "Release group cover", 100, choices);
            if (found && !choices) return;
            JsonNode releases;
            try {
                releases =
                        mb.musicbrainz("/release?release-group=" + group + "&fmt=json&limit=100");
            } catch (IOException e) {
                log("Alternative editions", edition.get("title"), e);
                releases = Responses.JSON.createObjectNode();
            }
            int rank = 200;
            for (var alternative : releases.path("releases")) {
                String other = uuid(alternative.path("id").asText());
                if (other == null || other.equals(release)) continue;
                String label =
                        "Other edition · "
                                + alternative.path("date").asText("")
                                + " "
                                + alternative.path("country").asText("");
                found |= caa(id, CAA + "/release/" + other, label.strip(), rank, choices);
                rank += 10;
                if (found && !choices) return;
                if (rank >= 280) break;
            }
        }
        var local =
                db.read(c ->
                        rows(
                                c,
                                """
                                SELECT e.id,e.label,a.mime,a.image FROM edition e JOIN edition_art a ON a.edition_id=e.id
                                WHERE e.group_id=? AND e.id<>? ORDER BY e.id
                                """,
                                edition.get("group_id"),
                                id));
        for (var art : local) {
            store(
                    "edition",
                    id,
                    300,
                    "Other local edition · " + art.get("label"),
                    "Sparrow edition " + art.get("id"),
                    new CoverArt((String) art.get("mime"), (byte[]) art.get("image")), choices);
            if (!choices) return;
        }
        if (found && !choices) return;
        digitalCovers(edition, choices);
    }

    private void digitalCovers(Map<String, Object> edition, boolean choices) throws Exception {
        String id = (String) edition.get("id");
        String title = (String) edition.get("title");
        var tracks =
                db.read(c ->
                        rows(
                                c,
                                "SELECT title FROM catalog_track WHERE edition_id=? AND available=1 ORDER"
                                        + " BY disc,position,path",
                                id));
        if (tracks.size() < 3) return;
        var data = json("https://api.deezer.com/search/album?q=" + enc(title));
        int rank = 400;
        for (var candidate : data.path("data")) {
            if (!normalized(title).equals(normalized(candidate.path("title").asText()))) continue;
            String albumId = candidate.path("id").asText();
            if (!albumId.matches("[0-9]+")) continue;
            var album = json("https://api.deezer.com/album/" + albumId);
            var songs = album.path("tracks").path("data");
            if (songs.size() != tracks.size()) continue;
            int matching = 0;
            for (int i = 0; i < tracks.size(); i++)
                if (normalized((String) tracks.get(i).get("title"))
                        .equals(normalized(songs.get(i).path("title").asText()))) matching++;
            // A digital edition may append a credit or mix label to one track title.
            if (matching < 3 || matching * 100 < tracks.size() * 80) continue;
            var art = image(album.path("cover_xl").asText());
            if (art != null) {
                store(
                        "edition",
                        id,
                        rank++,
                        "Matching digital edition · Deezer",
                        "https://www.deezer.com/album/" + albumId,
                        art, choices);
                if (!choices || rank >= 405) return;
            }
        }
    }

    private boolean caa(String id, String url, String label, int rank, boolean choices)
            throws Exception {
        boolean found = false;
        var data = json(url);
        int index = 0;
        for (var image : data.path("images")) {
            if (!image.path("front").asBoolean() || !image.path("approved").asBoolean(true))
                continue;
            String source = data.path("release").asText(url);
            String thumbnail = image.path("thumbnails").path("500").asText();
            if (thumbnail.isBlank()) thumbnail = image.path("image").asText();
            var art = image(thumbnail);
            if (art == null) continue;
            store("edition", id, rank + index++, label, source, art, choices);
            found = true;
            if (!choices || index >= 5) break;
        }
        return found;
    }

    private void portraits(Map<String, Object> artist, boolean choices) throws Exception {
        String id = (String) artist.get("id");
        String mbid = uuid(artist.get("musicbrainz_id"));
        String name = (String) artist.get("name");
        if (mbid == null) {
            JsonNode result;
            try {
                result =
                        mb.musicbrainz(
                                "/artist?fmt=json&limit=100&query="
                                        + enc("artist:\"" + escaped(name) + "\""));
            } catch (IOException e) {
                deezerSearchPortrait(artist, choices);
                throw e;
            }
            var exact = new HashSet<String>();
            if (result.path("count").asInt() != result.path("artists").size()) return;
            for (var candidate : result.path("artists"))
                if (normalized(name).equals(normalized(candidate.path("name").asText()))) {
                    String found = uuid(candidate.path("id").asText());
                    if (found != null) exact.add(found);
                }
            if (exact.size() != 1) {
                if (exact.isEmpty()) deezerSearchPortrait(artist, choices);
                return;
            }
            mbid = exact.iterator().next();
            String found = mbid;
            if (!choices) db.write(c -> {
                update(
                        c,
                        "UPDATE artist SET musicbrainz_id=coalesce(musicbrainz_id,?) WHERE id=?",
                        found,
                        id);
                return null;
            });
        }
        JsonNode result;
        try {
            result = mb.musicbrainz("/artist/" + mbid + "?fmt=json&inc=url-rels");
        } catch (IOException e) {
            deezerSearchPortrait(artist, choices);
            throw e;
        }
        var files = new LinkedHashSet<String>();
        var deezer = new LinkedHashSet<String>();
        var spotify = new LinkedHashSet<String>();
        for (var relation : result.path("relations")) {
            String link = relation.path("url").path("resource").asText();
            if (link.matches("https?://www\\.wikidata\\.org/wiki/Q[0-9]+")) {
                String qid = link.substring(link.lastIndexOf('/') + 1);
                try {
                    var entity =
                            json(
                                    "https://www.wikidata.org/wiki/Special:EntityData/"
                                            + qid
                                            + ".json");
                    for (var claim : entity.path("entities").path(qid).path("claims").path("P18"))
                        if (!"deprecated".equals(claim.path("rank").asText()))
                            files.add(
                                    claim.path("mainsnak")
                                            .path("datavalue")
                                            .path("value")
                                            .asText());
                } catch (IOException e) {
                    log("Wikidata", name, e);
                }
            } else if (link.matches("https?://commons\\.wikimedia\\.org/wiki/File:.+")) {
                files.add(URI.create(link).getPath().substring("/wiki/File:".length()));
            } else if (link.matches("https?://www\\.deezer\\.com/(?:[a-z]{2}/)?artist/[0-9]+/?")) {
                deezer.add(link.replaceAll("/$", "").replaceAll(".*/", ""));
            } else if (link.matches("https://open\\.spotify\\.com/artist/[A-Za-z0-9]+")) {
                spotify.add(link);
            }
        }
        int rank = 0;
        for (String file : files) {
            if (file.isBlank()) continue;
            String source =
                    "https://commons.wikimedia.org/wiki/File:" + enc(file).replace("+", "%20");
            try {
                var art =
                        image(
                                "https://commons.wikimedia.org/wiki/Special:FilePath/"
                                        + enc(file).replace("+", "%20")
                                        + "?width=800");
                if (art != null) {
                    store("artist", id, rank++, "Wikimedia Commons", source, art, choices);
                    if (!choices) return;
                }
            } catch (IOException e) {
                log("Commons", name, e);
            }
        }
        String key = ProviderSettings.secret(db, "fanartKey");
        if (key != null && !key.isBlank()) {
            try {
                var data =
                        json(
                                "https://webservice.fanart.tv/v3/music/"
                                        + mbid
                                        + "?api_key="
                                        + enc(key));
                for (var candidate : data.path("artistthumb")) {
                    var art = image(candidate.path("url").asText());
                    if (art != null) {
                        store(
                                "artist",
                                id,
                                100 + rank++,
                                "fanart.tv",
                                "https://fanart.tv/artist/" + mbid,
                                art, choices);
                        if (!choices || rank >= 10) return;
                    }
                }
            } catch (IOException e) {
                log("fanart.tv", name, e);
            }
        }
        for (String link : spotify) {
            try {
                var data = json("https://open.spotify.com/oembed?url=" + enc(link));
                String url = data.path("thumbnail_url").asText();
                // Spotify uses different image identifiers for artist portraits and album covers.
                if (!url.matches("https://[^/]+/image/ab676161[0-9a-f]+")) continue;
                var art = image(url);
                if (art != null) {
                    store("artist", id, 200 + rank++, "Spotify artist photo", link, art, choices);
                    if (!choices) return;
                }
            } catch (IOException e) {
                log("Spotify", name, e);
            }
        }
        for (String dz : deezer) {
            var data = json("https://api.deezer.com/artist/" + dz);
            if (!dz.equals(data.path("id").asText())) continue;
            String url = data.path("picture_xl").asText();
            var albums =
                    json("https://api.deezer.com/artist/" + dz + "/albums?limit=100").path("data");
            if (!deezerPortrait(url, albums)) continue;
            var art = image(url);
            if (art != null) {
                store(
                        "artist",
                        id,
                        300 + rank++,
                        "Deezer artist photo",
                        "https://www.deezer.com/artist/" + dz,
                        art, choices);
                if (!choices) return;
            }
        }
        if (rank == 0) deezerSearchPortrait(artist, choices);
    }

    private void deezerSearchPortrait(Map<String, Object> artist, boolean choices) throws Exception {
        String name = (String) artist.get("name");
        String id = (String) artist.get("id");
        var candidates = json("https://api.deezer.com/search/artist?q=" + enc(name)).path("data");
        var exact = new ArrayList<JsonNode>();
        for (var candidate : candidates)
            if (normalized(name).equals(normalized(candidate.path("name").asText())))
                exact.add(candidate);
        if (exact.size() != 1) return;
        var match = exact.getFirst();
        String dz = match.path("id").asText();
        if (!dz.matches("[0-9]+")) return;
        var local = db.read(c -> rows(c, "SELECT title FROM album_group WHERE artist_id=?", id));
        var albums = json("https://api.deezer.com/artist/" + dz + "/albums?limit=100").path("data");
        boolean corroborated = false;
        for (var album : albums)
            for (var group : local)
                if (normalized((String) group.get("title"))
                        .equals(normalized(album.path("title").asText()))) corroborated = true;
        if (!corroborated) return;
        String url = match.path("picture_xl").asText();
        if (!deezerPortrait(url, albums)) return;
        var art = image(url);
        if (art != null)
            store(
                    "artist",
                    id,
                    400,
                    "Deezer artist photo · matched discography",
                    "https://www.deezer.com/artist/" + dz,
                     art, choices);
    }

    private static boolean deezerPortrait(String url, JsonNode albums) {
        var match = java.util.regex.Pattern.compile("/images/artist/([0-9a-f]{32})/").matcher(url);
        if (!match.find() || albums.isEmpty()) return false;
        String hash = match.group(1);
        if (hash.equals("00000000000000000000000000000000")) return false;
        // When no photo is available Deezer sometimes presents an album cover as artist artwork.
        for (var album : albums)
            if (album.path("cover_xl").asText().contains("/" + hash + "/")) return false;
        return true;
    }

    private void store(
             String scope, String entity, int rank, String label, String source, CoverArt art, boolean choices)
            throws Exception {
        art = art.thumbnail(1000);
        String id =
                UUID.nameUUIDFromBytes(
                                (scope + ":" + entity + ":" + art.revision())
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString();
        CoverArt saved = art;
        db.write(c -> {
            int changed =
                    update(
                            c,
                            """
                            INSERT INTO artwork_option(id,scope,entity_id,priority,label,source,mime,image)
                            VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                            priority=excluded.priority,label=excluded.label,source=excluded.source
                            WHERE artwork_option.priority>excluded.priority
                            """,
                            id,
                            scope,
                            entity,
                             choices ? 10000 + rank : rank,
                            label,
                            source,
                            saved.mime(),
                            saved.bytes());
             if (changed > 0 && !choices) MetadataEditor.changed(c);
            return null;
        });
    }

    private static String uuid(Object value) {
        return value instanceof String text
                        && text.matches(
                                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
                ? text
                : null;
    }

    private JsonNode json(String url) throws IOException, InterruptedException {
        byte[] data = fetch(url, 4 * 1024 * 1024);
        return data == null ? Responses.JSON.createObjectNode() : Responses.JSON.readTree(data);
    }

    private CoverArt image(String url) throws IOException, InterruptedException {
        if (url.isBlank()) return null;
        URI uri = URI.create(url.replaceFirst("^http:", "https:"));
        String host = uri.getHost();
        if (host == null
                || !(host.equals("coverartarchive.org")
                        || host.equals("archive.org")
                        || host.endsWith(".archive.org")
                        || host.equals("commons.wikimedia.org")
                        || host.equals("upload.wikimedia.org")
                        || host.endsWith(".dzcdn.net")
                        || host.endsWith(".fanart.tv")
                        || host.endsWith(".spotifycdn.com")
                        || host.equals("i.scdn.co"))) return null;
        return CoverArt.identify(fetch(uri.toString(), 16 * 1024 * 1024));
    }

    private byte[] fetch(String url, int limit) throws IOException, InterruptedException {
        var response =
                HTTP.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(15))
                                .header(
                                        "User-Agent",
                                        userAgent)
                                .build(),
                        HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200)
                throw new IOException("Provider returned HTTP " + response.statusCode());
            byte[] bytes = body.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("Provider response too large");
            return bytes;
        }
    }

    private static void log(String kind, Object name, IOException e) {
        org.slf4j.LoggerFactory.getLogger(OnlineMetadata.class)
                .warn("{} lookup for {}: {}", kind, name, e.getMessage());
    }
}
