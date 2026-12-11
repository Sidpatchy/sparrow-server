package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Recognition.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Enrich existing identities without reconciling tracks or changing edition selections. */
final class OnlineMetadata {
    private static final String CAA = "https://coverartarchive.org";
    private static final String AUDIODB = "https://www.theaudiodb.com/api/v1/json/123/";
    private static final String ACTIVE =
            " EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1)";
    private final Database db;
    private final Recognition mb;
    private final ArtworkHttp.Fetch fetch;

    record Progress(String phase, String current, int completed, int total, int checked) {}
    record SourceLink(String label, String url) {}
    record ArtworkSummary(int found, int needsChoice, int noImage, int unavailable) {
        ArtworkSummary with(Search search) {
            return new ArtworkSummary(found + (search.installed ? 1 : 0),
                    needsChoice + (!search.installed && search.options ? 1 : 0),
                    noImage + (!search.options && !search.unavailable ? 1 : 0),
                    unavailable + (!search.options && search.unavailable ? 1 : 0));
        }
    }

    OnlineMetadata(Database db) throws java.sql.SQLException {
        this(db, new ArtworkHttp(ProviderSettings.value(db, "userAgent"))::fetch);
    }

    OnlineMetadata(Database db, ArtworkHttp.Fetch fetch) throws java.sql.SQLException {
        this.db = db;
        this.mb = Recognition.configured(db);
        this.fetch = fetch;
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
        refresh(scope, id, false, null, progress, issue, link -> {}, summary -> {});
    }

    void refresh(String scope, String id, boolean artworkOnly, URI bandcamp, Consumer<Progress> progress,
                 BiConsumer<String, Exception> issue, Consumer<SourceLink> links,
                 Consumer<ArtworkSummary> report) throws Exception {
        boolean all = scope == null;
        var groups = all && !artworkOnly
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
                                SELECT e.*,g.release_group_mbid,g.original_year,g.title,g.artist_id
                                FROM catalog_edition e JOIN catalog_group g ON g.id=e.group_id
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
        var summary = new ArtworkSummary(0, 0, 0, 0);
        progress.accept(new Progress(phase, "", done, editions.size(), checked));
        for (var edition : editions) {
            BackgroundWork.checkpoint();
            String path = "Cover: " + edition.get("title") + " — " + edition.get("folder");
            progress.accept(new Progress(phase, path, done, editions.size(), checked));
            var search = new Search("edition", (String) edition.get("id"), !all, path, issue, links);
            covers(edition, search, bandcamp);
            summary = summary.with(search);
            report.accept(summary);
            checked++;
            progress.accept(new Progress(phase, path, ++done, editions.size(), checked));
        }
        progress.accept(new Progress("Preparing artist portrait checks", "", 0, 0, checked));
        // For a presence check, collect portrait IDs once. The display view ranks full images
        // across merged artists and is too costly to run for every candidate.
        var artists =
                db.read(c ->
                        rows(
                                c,
                                """
                                WITH active_artists AS (
                                    SELECT DISTINCT g.artist_id FROM catalog_group g JOIN edition e ON e.group_id=g.id
                                    WHERE %s
                                )
                                SELECT a.* FROM active_artists g JOIN catalog_artist a ON a.id=g.artist_id
                                WHERE
                                """.formatted(ACTIVE)
                                        + (all ? """
                                                a.id NOT IN (SELECT i.primary_id FROM artist_identity i
                                                    JOIN catalog_artist_art art ON art.artist_id=i.id)
                                                AND NOT EXISTS(SELECT 1 FROM metadata_match m WHERE m.scope='artist'
                                                    AND m.entity_id=a.id AND m.field='mbid' AND m.value='')
                                                """ : scope.equals("artist") ? " a.id=?" : " 1=0"),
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
            var search = new Search("artist", (String) artist.get("id"), !all, path, issue, links);
            var identities = search.choices ? artistIdentities(search.id) : List.of(artist);
            for (var identity : identities) {
                boolean alias = !search.id.equals(identity.get("id"));
                portraits(identity, search, alias ? " · " + identity.get("name") : "");
            }
            summary = summary.with(search);
            report.accept(summary);
            checked++;
            progress.accept(new Progress(phase, path, ++done, artists.size(), checked));
        }
    }

    @FunctionalInterface
    private interface Lookup<T> {
        T get() throws Exception;
    }

    private final class Search {
        final String scope, id, path;
        final boolean choices;
        final BiConsumer<String, Exception> issue;
        final Consumer<SourceLink> links;
        final Set<String> failed = new HashSet<>();
        final Map<String, JsonNode> artistRecords = new HashMap<>();
        boolean options, installed, unavailable;

        Search(String scope, String id, boolean choices, String path,
               BiConsumer<String, Exception> issue, Consumer<SourceLink> links) {
            this.scope = scope;
            this.id = id;
            this.choices = choices;
            this.path = path;
            this.issue = issue;
            this.links = links;
        }

        <T> T from(String provider, Lookup<T> lookup) throws Exception {
            try {
                return lookup.get();
            } catch (IOException e) {
                unavailable = true;
                if (failed.add(provider)) {
                    String detail = e instanceof javax.net.ssl.SSLException ? " (TLS connection failed)" : "";
                    issue.accept(path, new IOException(provider + " unavailable" + detail));
                }
                return null;
            }
        }

        void add(int rank, String label, String source, CoverArt art, boolean confirmed) throws Exception {
            if (art == null) return;
            boolean preview = choices || !confirmed;
            store(scope, id, rank, label, source, art, preview);
            options = true;
            if (!preview) installed = true;
        }

        void link(String label, String url) {
            if (choices) links.accept(new SourceLink(label, url));
        }

        JsonNode artistRecord(String mbid) throws Exception {
            if (!artistRecords.containsKey(mbid)) artistRecords.put(mbid, from("MusicBrainz",
                    () -> mb.musicbrainz("/artist/" + mbid + "?fmt=json&inc=url-rels")));
            return artistRecords.get(mbid);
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

    private List<Map<String, Object>> artistIdentities(String primary) throws java.sql.SQLException {
        return db.read(c -> rows(c, """
                SELECT a.*, original.name AS tagged_name FROM artist_identity i
                JOIN catalog_artist a ON a.id=i.id JOIN artist original ON original.id=i.id
                WHERE i.primary_id=? ORDER BY CASE WHEN i.id=i.primary_id THEN 0 ELSE 1 END,i.id
                """, primary));
    }

    private record Release(String title, List<String> artists, List<String> tracks, int year) {
        boolean sameTitle(String other) { return releaseTitle(title).equals(releaseTitle(other)); }
        boolean sameArtist(String other) {
            String name = normalized(other);
            return !name.isEmpty() && artists.stream().anyMatch(a -> normalized(a).equals(name));
        }
    }

    private static String releaseTitle(String title) {
        return normalized(title.replaceFirst("(?i)\\s*[-–]\\s*(?:ep|single)\\s*$", ""));
    }

    private void covers(Map<String, Object> edition, Search search, URI supplied) throws Exception {
        var identities = artistIdentities((String) edition.get("artist_id"));
        var names = new LinkedHashSet<String>();
        for (var a : identities) {
            names.add((String) a.get("name"));
            names.add((String) a.get("tagged_name"));
        }
        var tracks = db.read(c -> rows(c, """
                SELECT title FROM catalog_track WHERE edition_id=? AND available=1
                ORDER BY disc,position,path LIMIT 120
                """, search.id)).stream().map(t -> (String) t.get("title")).toList();
        int year = edition.get("original_year") instanceof Number n ? n.intValue()
                : edition.get("edition_year") instanceof Number n ? n.intValue() : 0;
        var album = new Release((String) edition.get("title"), List.copyOf(names), tracks, year);
        if (supplied != null) {
            bandcampCover(search, album, supplied, false);
            return;
        }

        String release = uuid(edition.get("release_mbid"));
        String group = uuid(edition.get("release_group_mbid"));
        boolean linkedGroup = group != null;
        if (release != null) caa(search, CAA + "/release/" + release, "Exact edition · Cover Art Archive", 0, true);
        if (search.installed) return;
        if (group == null && release != null) {
            var record = search.from("MusicBrainz", () -> mb.musicbrainz("/release/" + release + "?fmt=json&inc=release-groups"));
            if (record != null) {
                group = uuid(record.path("release-group").path("id").asText());
                linkedGroup = group != null;
            }
        }
        if (group == null) group = findReleaseGroup(search, album);
        if (group != null)
            caa(search, CAA + "/release-group/" + group, "Same release, different edition · Cover Art Archive", 100, linkedGroup);
        if (search.installed) return;

        var local = db.read(c -> rows(c, """
                SELECT e.id,e.label,a.mime,a.image FROM edition e JOIN edition_art a ON a.edition_id=e.id
                WHERE e.group_id=? AND e.id<>? ORDER BY e.id LIMIT 5
                """, edition.get("group_id"), search.id));
        for (var art : local) {
            search.add(200, "Other local edition · " + art.get("label"), "Sparrow edition " + art.get("id"),
                    new CoverArt((String) art.get("mime"), (byte[]) art.get("image")), true);
            if (search.installed) return;
        }
        if (group != null) fanartAlbum(search, group, linkedGroup);
        if (search.installed) return;

        // A verified release link is useful independently of whether Discogs serves its restricted images.
        var direct = new LinkedHashSet<URI>();
        if (release != null) {
            var record = search.from("MusicBrainz", () -> mb.musicbrainz("/release/" + release + "?fmt=json&inc=url-rels"));
            for (String link : urls(record)) {
                discogs(search, link, "release", "Exact edition on Discogs");
                var page = ArtworkHttp.bandcamp(link, true);
                if (page != null) direct.add(page);
            }
        }
        for (var url : direct) bandcampCover(search, album, url, true);
        if (search.installed) return;
        if (!search.options || search.choices)
            bandcampFromArtists(search, album, identities);
        if (search.installed) return;
        audioDbAlbum(search, album, group, linkedGroup);
        if (search.installed) return;
        digitalCovers(search, album);
        if (search.installed) return;

        if (group != null) {
            final String groupId = group;
            var releases = search.from("MusicBrainz", () ->
                    mb.musicbrainz("/release?release-group=" + groupId + "&fmt=json&limit=12"));
            int rank = 110;
            if (releases != null) for (var alternative : releases.path("releases")) {
                var other = uuid(alternative.path("id").asText());
                if (other == null || other.equals(release)) continue;
                var info = (alternative.path("date").asText("") + " " + alternative.path("country").asText("")).strip();
                caa(search, CAA + "/release/" + other, "Same release, different edition · " + info,
                        rank, linkedGroup);
                if (search.installed || (rank += 5) >= 140) break;
            }
        }
    }

    private String findReleaseGroup(Search search, Release album) throws Exception {
        if (album.artists().isEmpty()) return null;
        String artists = album.artists().stream().limit(4).map(a -> "artist:\"" + escaped(a) + "\"")
                .collect(java.util.stream.Collectors.joining(" OR "));
        var result = search.from("MusicBrainz", () -> mb.musicbrainz("/release-group?fmt=json&limit=20&query="
                + enc("releasegroup:\"" + escaped(album.title()) + "\" AND (" + artists + ")")));
        if (result == null || result.path("count").asInt() > result.path("release-groups").size()) return null;
        var ids = new LinkedHashSet<String>();
        var dated = new LinkedHashSet<String>();
        for (var candidate : result.path("release-groups")) {
            if (!album.sameTitle(candidate.path("title").asText()) || !album.sameArtist(credit(candidate, ""))) continue;
            var id = uuid(candidate.path("id").asText());
            if (id == null) continue;
            ids.add(id);
            if (year(candidate.path("first-release-date").asText()) == album.year()) dated.add(id);
        }
        if (dated.size() == 1 && album.year() > 0) return dated.getFirst();
        return ids.size() == 1 ? ids.getFirst() : null;
    }

    private void caa(Search search, String url, String label, int rank, boolean confirmed) throws Exception {
        var data = search.from("Cover Art Archive", () -> json(url));
        if (data == null) return;
        int count = 0;
        for (var candidate : data.path("images")) {
            if (!candidate.path("front").asBoolean() || !candidate.path("approved").asBoolean(true)) continue;
            String thumbnail = candidate.path("thumbnails").path("500").asText();
            if (thumbnail.isBlank()) thumbnail = candidate.path("image").asText();
            search.add(rank + count, label, url, candidateImage(search, "Cover Art Archive", thumbnail), confirmed);
            if (search.installed || ++count >= 4) break;
        }
    }

    private void fanartAlbum(Search search, String group, boolean linked) throws Exception {
        String key = ProviderSettings.secret(db, "fanartKey");
        if (key == null || key.isBlank()) return;
        var data = search.from("fanart.tv", () -> json("https://webservice.fanart.tv/v3/music/albums/" + group
                + "?api_key=" + enc(key)));
        if (data == null) return;
        int rank = 240;
        for (var candidate : data.path("albums").path(group).path("albumcover")) {
            search.add(rank++, "Same release · fanart.tv", "https://fanart.tv/music/" + group,
                    candidateImage(search, "fanart.tv", candidate.path("url").asText()), linked);
            if (search.installed || rank >= 244) break;
        }
    }

    private void audioDbAlbum(Search search, Release album, String group, boolean linked) throws Exception {
        JsonNode data = group == null ? null : search.from("TheAudioDB",
                () -> json(AUDIODB + "album-mb.php?i=" + group));
        if (data != null) for (var row : data.path("album")) {
            if (!group.equalsIgnoreCase(row.path("strMusicBrainzID").asText())) continue;
            audioDbCover(search, row, 260, linked);
            if (search.installed) return;
        }
        if (search.failed.contains("TheAudioDB") || search.options || album.artists().isEmpty()) return;
        for (String name : album.artists().stream().limit(3).toList()) {
            var result = search.from("TheAudioDB", () ->
                    json(AUDIODB + "searchalbum.php?s=" + enc(name) + "&a=" + enc(album.title())));
            if (result == null) return;
            for (var row : result.path("album")) {
                if (!album.sameTitle(row.path("strAlbum").asText()) || !album.sameArtist(row.path("strArtist").asText())) continue;
                int penalty = year(row.path("intYearReleased").asText()) == album.year() ? 0 : 5;
                audioDbCover(search, row, 290 + penalty, false);
                if (search.options) return;
            }
        }
    }

    private void audioDbCover(Search search, JsonNode row, int rank, boolean linked) throws Exception {
        String id = row.path("idAlbum").asText();
        if (!id.matches("[0-9]+")) return;
        search.add(rank, (linked ? "Same release" : "Matching title and artist") + " · TheAudioDB",
                "https://www.theaudiodb.com/album/" + id,
                candidateImage(search, "TheAudioDB", row.path("strAlbumThumb").asText()), linked);
    }

    private void digitalCovers(Search search, Release album) throws Exception {
        var queries = new LinkedHashSet<String>();
        for (String artist : album.artists().stream().limit(3).toList())
            queries.add("artist:\"" + escaped(artist) + "\" album:\"" + escaped(album.title()) + "\"");
        queries.add(album.title());
        var seen = new LinkedHashSet<String>();
        for (String query : queries) {
            var data = search.from("Deezer", () -> json("https://api.deezer.com/search/album?q=" + enc(query)));
            if (data == null) return;
            for (var candidate : data.path("data")) {
                if (!album.sameTitle(candidate.path("title").asText())
                        || !album.sameArtist(candidate.path("artist").path("name").asText())) continue;
                String id = candidate.path("id").asText();
                if (!id.matches("[0-9]+") || !seen.add(id)) continue;
                var detail = search.from("Deezer", () -> json("https://api.deezer.com/album/" + id));
                if (detail == null) continue;
                var songs = titles(detail.path("tracks").path("data"));
                int matches = matchingTracks(album.tracks(), songs, album.artists());
                boolean matched = matches > 0 && matches * 5 >= Math.min(album.tracks().size(), songs.size()) * 4;
                boolean exact = matched && songs.size() == album.tracks().size() && matches >= 3
                        && year(detail.path("release_date").asText()) == album.year();
                String label = matched ? "Same release, digital edition · Deezer" : "Matching title and artist · Deezer";
                search.add((matched ? 330 : 380) + seen.size(), label, "https://www.deezer.com/album/" + id,
                        candidateImage(search, "Deezer", detail.path("cover_xl").asText()), exact);
                if (search.installed || seen.size() >= 5) return;
            }
            if (!seen.isEmpty()) return;
        }
    }

    private void bandcampFromArtists(Search search, Release album, List<Map<String, Object>> identities) throws Exception {
        var visited = new HashSet<String>();
        for (var artist : identities.stream().limit(4).toList()) {
            String id = uuid(artist.get("musicbrainz_id"));
            if (id == null) continue;
            for (String relation : urls(search.artistRecord(id))) {
                URI root = ArtworkHttp.bandcamp(relation, false);
                if (root == null || !visited.add(root.getHost())) continue;
                var music = root.resolve("/music");
                var page = search.from("Bandcamp", () -> BandcampArtwork.read(fetch, music));
                if (page == null) continue;
                String title = releaseTitle(album.title());
                if (title.isEmpty()) continue;
                int checked = 0;
                for (var link : page.releases()) {
                    String slug = link.getPath().substring(link.getPath().lastIndexOf('/') + 1);
                    if (!releaseTitle(slug.replace('-', ' ')).equals(title)) continue;
                    bandcampCover(search, album, link, true);
                    if (search.installed || ++checked >= 3) return;
                }
            }
        }
    }

    private void bandcampCover(Search search, Release album, URI url, boolean verifiedLink) throws Exception {
        var page = search.from("Bandcamp", () -> BandcampArtwork.read(fetch, url));
        if (page == null || !Set.of("album", "song", "track").contains(page.type())
                || !album.sameTitle(page.title()) || !BandcampArtwork.artwork(page.image())) return;
        var tracks = titles(page.release().path("trackinfo"));
        int matches = matchingTracks(album.tracks(), tracks, album.artists());
        boolean corroborated = matches > 0 && matches == album.tracks().size();
        boolean artistMatches = album.sameArtist(page.artist());
        if (!artistMatches && !(corroborated && matches >= 3)) return;
        search.add(280, verifiedLink ? "Artist’s official release page · Bandcamp" : "Provided release link · Bandcamp",
                url.toString(), candidateImage(search, "Bandcamp", page.image()),
                verifiedLink && corroborated && artistMatches);
    }

    private static List<String> urls(JsonNode record) {
        var links = new ArrayList<String>();
        if (record != null) for (var relation : record.path("relations")) {
            String link = relation.path("url").path("resource").asText();
            if (!link.isBlank()) links.add(link);
        }
        return links;
    }

    private static void discogs(Search search, String link, String kind, String label) {
        URI uri = ArtworkHttp.https(link);
        if (uri == null || !Set.of("www.discogs.com", "discogs.com").contains(uri.getHost())) return;
        var match = java.util.regex.Pattern.compile("/" + kind + "/([0-9]+)(?:-[^/]*)?/?$").matcher(uri.getPath());
        if (match.find()) search.link(label, "https://www.discogs.com/" + kind + "/" + match.group(1));
    }

    private static int year(String date) {
        return date.matches("[0-9]{4}.*") ? Integer.parseInt(date.substring(0, 4)) : 0;
    }

    private static List<String> titles(JsonNode tracks) {
        var titles = new ArrayList<String>();
        for (var track : tracks) {
            if (titles.size() >= 120) break;
            titles.add(track.path("title").asText());
        }
        return titles;
    }

    private static String trackTitle(String title, List<String> knownArtists) {
        int start = title.lastIndexOf(" (");
        if (start >= 0 && title.endsWith(")")) {
            String suffix = normalized(title.substring(start + 2, title.length() - 1));
            if (knownArtists.stream().anyMatch(name -> normalized(name).equals(suffix)))
                title = title.substring(0, start);
        }
        return normalized(title);
    }

    private static int matchingTracks(List<String> local, List<String> remote, List<String> artists) {
        var a = local.stream().map(t -> trackTitle(t, artists)).toList();
        var b = remote.stream().map(t -> trackTitle(t, artists)).toList();
        int[] matches = new int[b.size() + 1];
        for (String title : a) {
            int previous = 0;
            for (int j = 1; j < matches.length; j++) {
                int saved = matches[j];
                matches[j] = !title.isBlank() && title.equals(b.get(j - 1))
                        ? previous + 1 : Math.max(matches[j], matches[j - 1]);
                previous = saved;
            }
        }
        return matches[b.size()];
    }

    private void portraits(Map<String, Object> artist, Search search, String alias) throws Exception {
        String mbid = uuid(artist.get("musicbrainz_id"));
        String name = (String) artist.get("name");
        if (mbid == null) {
            var result = search.from("MusicBrainz", () -> mb.musicbrainz(
                    "/artist?fmt=json&limit=25&query=" + enc("artist:\"" + escaped(name) + "\"")));
            var exact = new HashSet<String>();
            if (result != null && result.path("count").asInt() <= result.path("artists").size())
                for (var candidate : result.path("artists"))
                if (normalized(name).equals(normalized(candidate.path("name").asText()))) {
                    String found = uuid(candidate.path("id").asText());
                    if (found != null) exact.add(found);
                }
            if (exact.size() == 1) mbid = exact.iterator().next();
        }
        final String artistMbid = mbid;
        boolean confirmed = alias.isEmpty() && uuid(artist.get("musicbrainz_id")) != null;
        var files = new LinkedHashSet<String>();
        var deezer = new LinkedHashSet<String>();
        var spotify = new LinkedHashSet<String>();
        for (String link : artistMbid == null ? List.<String>of() : urls(search.artistRecord(artistMbid))) {
            discogs(search, link, "artist", "Artist on Discogs" + alias);
            if (link.matches("https?://www\\.wikidata\\.org/wiki/Q[0-9]+")) {
                String qid = link.substring(link.lastIndexOf('/') + 1);
                var entity = search.from("Wikidata", () ->
                        json("https://www.wikidata.org/wiki/Special:EntityData/" + qid + ".json"));
                if (entity != null) {
                    for (var claim : entity.path("entities").path(qid).path("claims").path("P18"))
                        if (!"deprecated".equals(claim.path("rank").asText())) files.add(
                                claim.path("mainsnak").path("datavalue").path("value").asText());
                }
            } else if (link.matches("https?://commons\\.wikimedia\\.org/wiki/File:.+")) {
                var uri = ArtworkHttp.https(link);
                if (uri != null) files.add(uri.getPath().substring("/wiki/File:".length()));
            } else if (link.matches("https?://www\\.deezer\\.com/(?:[a-z]{2}/)?artist/[0-9]+/?")) {
                deezer.add(link.replaceAll("/$", "").replaceAll(".*/", ""));
            } else if (link.matches("https://open\\.spotify\\.com/artist/[A-Za-z0-9]+")) {
                spotify.add(link);
            }
        }
        int rank = alias.isEmpty() ? 0 : 600;
        for (String file : files.stream().limit(5).toList()) {
            if (file.isBlank()) continue;
            String filename = enc(file).replace("+", "%20");
            search.add(rank++, "Wikimedia Commons" + alias, "https://commons.wikimedia.org/wiki/File:" + filename,
                    candidateImage(search, "Wikimedia Commons",
                            "https://commons.wikimedia.org/wiki/Special:FilePath/" + filename + "?width=800"), confirmed);
            if (search.installed) return;
        }
        String key = ProviderSettings.secret(db, "fanartKey");
        if (artistMbid != null && key != null && !key.isBlank()) {
            var data = search.from("fanart.tv", () -> json(
                    "https://webservice.fanart.tv/v3/music/" + artistMbid + "?api_key=" + enc(key)));
            int count = 0;
            if (data != null) for (var candidate : data.path("artistthumb")) {
                search.add(100 + rank++, "fanart.tv" + alias, "https://fanart.tv/artist/" + artistMbid,
                        candidateImage(search, "fanart.tv", candidate.path("url").asText()), confirmed);
                if (search.installed) return;
                if (++count >= 5) break;
            }
        }
        audioDbPortrait(search, artist, artistMbid, alias, rank, confirmed);
        if (search.installed) return;
        for (String link : spotify.stream().limit(3).toList()) {
            var data = search.from("Spotify", () -> json("https://open.spotify.com/oembed?url=" + enc(link)));
            if (data == null) continue;
            String url = data.path("thumbnail_url").asText();
            // Spotify uses different image identifiers for artist portraits and album covers.
            if (!url.matches("https://[^/]+/image/ab676161[0-9a-f]+")) continue;
            search.add(200 + rank++, "Spotify artist photo" + alias, link,
                    candidateImage(search, "Spotify", url), confirmed);
            if (search.installed) return;
        }
        for (String dz : deezer.stream().limit(3).toList()) {
            var data = search.from("Deezer", () -> json("https://api.deezer.com/artist/" + dz));
            if (data == null || !dz.equals(data.path("id").asText())) continue;
            String url = data.path("picture_xl").asText();
            var albums = search.from("Deezer", () -> json("https://api.deezer.com/artist/" + dz + "/albums?limit=100"));
            if (albums == null || !deezerPortrait(url, albums.path("data"))) continue;
            search.add(300 + rank++, "Deezer artist photo" + alias, "https://www.deezer.com/artist/" + dz,
                    candidateImage(search, "Deezer", url), confirmed);
            if (search.installed) return;
        }
        if (!search.options && !search.failed.contains("Deezer")) deezerSearchPortrait(artist, search, alias);
    }

    private void audioDbPortrait(Search search, Map<String, Object> artist, String mbid, String alias, int rank,
                                 boolean confirmed) throws Exception {
        String name = (String) artist.get("name");
        var data = search.from("TheAudioDB", () -> json(AUDIODB + (mbid == null
                ? "search.php?s=" + enc(name) : "artist-mb.php?i=" + mbid)));
        if (data == null) return;
        for (var candidate : data.path("artists")) {
            String id = candidate.path("idArtist").asText();
            if (!id.matches("[0-9]+")) continue;
            boolean sameId = mbid != null && mbid.equalsIgnoreCase(candidate.path("strMusicBrainzID").asText());
            if (!sameId) {
                if (mbid != null || !normalized(name).equals(normalized(candidate.path("strArtist").asText()))) continue;
                var discography = search.from("TheAudioDB", () -> json(AUDIODB + "album.php?i=" + id));
                if (discography == null || !discographyMatches(search.id, discography.path("album"), "strAlbum")) continue;
            }
            search.add(160 + rank, "TheAudioDB artist photo" + alias,
                    "https://www.theaudiodb.com/artist/" + id,
                    candidateImage(search, "TheAudioDB", candidate.path("strArtistThumb").asText()), sameId && confirmed);
            return;
        }
    }

    private boolean discographyMatches(String primary, JsonNode remote, String field) throws java.sql.SQLException {
        var local = db.read(c -> rows(c, "SELECT title FROM catalog_group WHERE artist_id=?", primary));
        var titles = new HashSet<String>();
        for (var row : remote) titles.add(releaseTitle(row.path(field).asText()));
        titles.removeAll(Set.of("", "greatesthits", "thebestof", "live", "anthology", "collection"));
        return local.stream().anyMatch(row -> titles.contains(releaseTitle((String) row.get("title"))));
    }

    private void deezerSearchPortrait(Map<String, Object> artist, Search search, String alias) throws Exception {
        String name = (String) artist.get("name");
        var result = search.from("Deezer", () -> json("https://api.deezer.com/search/artist?q=" + enc(name)));
        if (result == null) return;
        int checked = 0;
        for (var candidate : result.path("data")) {
            if (!normalized(name).equals(normalized(candidate.path("name").asText()))) continue;
            String dz = candidate.path("id").asText();
            if (!dz.matches("[0-9]+")) continue;
            if (++checked > 4) return;
            var data = search.from("Deezer", () -> json("https://api.deezer.com/artist/" + dz + "/albums?limit=100"));
            if (data == null) return;
            var albums = data.path("data");
            String url = candidate.path("picture_xl").asText();
            if (!deezerPortrait(url, albums) || !discographyMatches(search.id, albums, "title")) continue;
            search.add(400, "Deezer artist photo · matched discography" + alias,
                    "https://www.deezer.com/artist/" + dz, candidateImage(search, "Deezer", url), false);
        }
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
        byte[] data = fetch.get(url, 4 * 1024 * 1024);
        if (data == null) return Responses.JSON.createObjectNode();
        var result = Responses.JSON.readTree(data);
        if (result == null || !result.isObject() || result.has("error")) throw new IOException("Invalid provider response");
        return result;
    }

    private CoverArt candidateImage(Search search, String provider, String url) throws Exception {
        if (!ArtworkHttp.imageUrl(url)) return null;
        return search.from(provider, () -> {
            var art = CoverArt.identify(fetch.get(ArtworkHttp.https(url).toString(), 16 * 1024 * 1024));
            return art == null ? null : art.thumbnail(1000);
        });
    }
}
