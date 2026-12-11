package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

final class EditionImporter {
    private static final Set<String> FORMATS =
            Set.of("flac", "mp3", "m4a", "ogg", "opus", "wav", "aif", "aiff");

    record Song(
            Path path,
            String hash,
            Audio audio,
            long bytes,
            String suffix,
            String title,
            String artist,
            String albumArtist,
            String album,
            Integer year,
            Integer originalYear,
            String releaseId,
            String groupId,
            String recordingId,
            String releaseTrackId,
            int disc,
            int position,
            int seconds,
            Integer samplingRate,
            Integer bitDepth,
            Integer bitRate) {
        String recognitionKey() {
            return audio.hash() == null ? "file:" + hash : audio.hash();
        }
    }

    record LocalTags(String title, String artist, String albumArtist, String album,
                     Integer year, Integer originalYear, Integer disc, Integer position) {}

    static LocalTags localTags(Path path) throws Exception {
        if (OpusTags.supports(path)) {
            var tags = OpusTags.read(path);
            return new LocalTags(tags.text("TITLE"), tags.text("ARTIST"), tags.text("ALBUMARTIST"), tags.text("ALBUM"),
                    number(tags.text("DATE")), number(tags.text("ORIGINALDATE")),
                    number(tags.text("DISCNUMBER")), number(tags.text("TRACKNUMBER")));
        }
        var tag = AudioFileIO.read(path.toFile()).getTag();
        return new LocalTags(text(tag, FieldKey.TITLE), text(tag, FieldKey.ARTIST),
                text(tag, FieldKey.ALBUM_ARTIST), text(tag, FieldKey.ALBUM), number(text(tag, FieldKey.YEAR)),
                originalYear(tag), number(text(tag, FieldKey.DISC_NO)), number(text(tag, FieldKey.TRACK)));
    }

    static String scan(Database database, Path directory, String label) throws Exception {
        return scan(database, directory, label, null);
    }

    static String scan(Database database, Path directory, String label, String relocatedEdition)
            throws Exception {
        return scan(database, directory, label, relocatedEdition, false);
    }

    static String scan(
            Database database,
            Path directory,
            String label,
            String relocatedEdition,
            boolean identify)
            throws Exception {
        return scan(
                database, directory, label, relocatedEdition, identify, Recognition.configured(database));
    }

    static String scan(
            Database database,
            Path directory,
            String label,
            String relocatedEdition,
            boolean identify,
            Recognition provider)
            throws Exception {
        return scan(database, directory, label, relocatedEdition, identify, provider, true, path -> {},
                (path, warning) -> org.slf4j.LoggerFactory.getLogger(EditionImporter.class)
                        .warn("{}: {}", path, warning.getMessage()));
    }

    static String scan(
            Database database, Path directory, String label, String relocatedEdition,
            boolean identify, Recognition provider, boolean waveforms,
            java.util.function.Consumer<Path> progress,
            java.util.function.BiConsumer<Path, Exception> warning)
            throws Exception {
        Path folder = directory.toRealPath();
        if (!Files.isDirectory(folder))
            throw new IllegalArgumentException("Expected one edition directory");
        var songs = new ArrayList<Song>();
        try (var paths = Files.walk(folder)) {
            for (Path path :
                    paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                            .filter(EditionImporter::supported)
                            .sorted()
                            .toList()) {
                BackgroundWork.checkpoint();
                progress.accept(path);
                songs.add(readSong(database, path));
            }
        }
        var previous =
                database.read(c ->
                        rows(
                                c,
                                """
                                SELECT e.recognition,CASE WHEN EXISTS(
                                    SELECT 1 FROM metadata_match m WHERE m.field='mbid'
                                    AND m.scope='edition' AND m.entity_id=e.id)
                                    THEN 1 ELSE 0 END AS edition_locked,
                                    CASE WHEN EXISTS(SELECT 1 FROM metadata_match m WHERE
                                        m.field='mbid' AND m.scope='release' AND m.entity_id=e.group_id)
                                    OR EXISTS(SELECT 1 FROM metadata_override m WHERE
                                        m.scope='release' AND m.entity_id=e.group_id)
                                    THEN 1 ELSE 0 END AS group_locked
                                FROM edition e WHERE e.folder=? OR e.id=?
                                """,
                                folder.toString(),
                                relocatedEdition));
        var evidence = Responses.JSON.createObjectNode();
        boolean editionLocked = !previous.isEmpty()
                && ((Number) previous.getFirst().get("edition_locked")).intValue() == 1;
        if (editionLocked) {
            evidence.put("status", "manual");
        } else if (!identify
                && !previous.isEmpty()
                && previous.getFirst().get("recognition") instanceof String saved) {
            evidence =
                    (com.fasterxml.jackson.databind.node.ObjectNode) Responses.JSON.readTree(saved);
        } else if (!songs.isEmpty()
                && (identify || ScanSettings.get(database).onlineMetadata())) {
            try {
                evidence = provider.identify(songs);
            } catch (java.io.IOException e) {
                evidence.put("status", "unavailable")
                        .put("reason", Objects.toString(e.getMessage(), "Lookup failed"));
                if (!previous.isEmpty()
                        && previous.getFirst().get("recognition") instanceof String saved) {
                    var prior =
                            (com.fasterxml.jackson.databind.node.ObjectNode)
                                    Responses.JSON.readTree(saved);
                    if (prior.has("release")) {
                        prior.set("lastAttempt", evidence);
                        evidence = prior;
                    }
                }
                org.slf4j.LoggerFactory.getLogger(EditionImporter.class)
                        .warn("Metadata lookup unavailable for {}", folder);
            }
        } else {
            evidence.put("status", "offline");
        }
        var resolved = editionLocked ? songs : Recognition.apply(songs, evidence);
        var localMetadata = new HashMap<Path, Lyrics>();
        for (Song song : songs) {
            BackgroundWork.checkpoint();
            localMetadata.put(song.path(), Lyrics.read(song.path()));
        }
        BackgroundWork.checkpoint();
        var art = CoverArt.find(folder, songs);
        var portrait = CoverArt.artist(folder);
        String albumArtist = albumArtist(resolved);
        for (Path parent = folder.getParent();
                portrait == null && parent != null && parent.getFileName() != null;
                parent = parent.getParent()) {
            if (parent.getFileName().toString().equalsIgnoreCase(albumArtist))
                portrait = CoverArt.artist(parent);
        }
        var artistArt = portrait;
        String report = evidence.toString();
        var releaseCredit = evidence.path("release").path("artist-credit");
        boolean confirmed =
                evidence.has("release")
                        && !resolved.isEmpty()
                        && evidence.path("release")
                                .path("id")
                                .asText()
                                .equals(resolved.getFirst().releaseId());
        String releaseTypes =
                releaseTypes(
                        songs, confirmed ? evidence.path("release").path("release-group") : null);
        BackgroundWork.checkpoint();
        String scanned =
                database.write(db -> {
                    if (relocatedEdition != null) {
                        var old =
                                one(db, "SELECT folder FROM edition WHERE id=?", relocatedEdition);
                        if (Files.exists(Path.of((String) old.get("folder")))) {
                            throw new IllegalArgumentException(
                                    "Old edition directory still exists; import a copy separately");
                        }
                        if (songs.isEmpty())
                            throw new IllegalArgumentException(
                                    "Destination has no supported audio files");
                        update(
                                db,
                                "UPDATE edition SET folder=? WHERE id=?",
                                folder.toString(),
                                relocatedEdition);
                    }
                    boolean groupLocked = editionLocked || (!previous.isEmpty()
                            && ((Number) previous.getFirst().get("group_locked")).intValue() == 1);
                    String edition = saveEdition(db, folder, label, resolved, confirmed, groupLocked);
                    if (releaseTypes != null)
                        update(
                                db,
                                "UPDATE album_group SET release_types=?,release_type_source=? WHERE"
                                    + " id=(SELECT group_id FROM edition WHERE id=?) AND (?=1 OR"
                                    + " release_type_source IS NULL OR"
                                    + " release_type_source<>'musicbrainz')",
                                releaseTypes,
                                confirmed ? "musicbrainz" : "tags",
                                edition,
                                confirmed ? 1 : 0);
                    if (artistArt != null)
                        update(
                                db,
                                """
                                INSERT INTO artist_art(artist_id,mime,image,revision)
                                SELECT g.artist_id,?,?,? FROM edition e JOIN album_group g ON g.id=e.group_id WHERE e.id=?
                                ON CONFLICT(artist_id) DO UPDATE SET mime=excluded.mime,image=excluded.image,revision=excluded.revision
                                """,
                                artistArt.mime(),
                                artistArt.bytes(),
                                artistArt.revision(),
                                edition);
                    if (confirmed
                            && releaseCredit.size() == 1
                            && releaseCredit.get(0).path("artist").path("id").isTextual())
                        update(
                                db,
                                "UPDATE artist SET musicbrainz_id=coalesce(musicbrainz_id,?) WHERE"
                                    + " id=(SELECT g.artist_id FROM edition e JOIN album_group g ON"
                                    + " g.id=e.group_id WHERE e.id=?)",
                                releaseCredit.get(0).path("artist").path("id").asText(),
                                edition);
                    for (var item : localMetadata.entrySet()) {
                        var tags = item.getValue();
                        update(
                                db,
                                "UPDATE track SET genre=?,lyrics=?,lyrics_synced=?,lyrics_layers=?"
                                    + " WHERE edition_id=? AND path=? AND available=1",
                                tags.genre(),
                                tags.plain(),
                                tags.synced(),
                                tags.layers().isEmpty() ? null : PlexImport.json(tags.layers()),
                                edition,
                                item.getKey().toString());
                    }
                    if (art != null) {
                        update(
                                db,
                                "INSERT INTO edition_art VALUES(?,?,?) ON CONFLICT(edition_id) DO"
                                    + " UPDATE SET mime=excluded.mime,image=excluded.image",
                                edition,
                                art.mime(),
                                art.bytes());
                    } else if (!songs.isEmpty()) {
                        update(db, "DELETE FROM edition_art WHERE edition_id=?", edition);
                    }
                    if (!songs.isEmpty())
                        update(db, "UPDATE edition SET recognition=? WHERE id=?", report, edition);
                    update(
                            db,
                            "UPDATE catalog_state SET revision=revision+1,modified=?",
                            System.currentTimeMillis());
                    return edition;
                });
        for (var song : songs)
            if (song.audio().hash() == null)
                warning.accept(song.path(), new java.io.IOException(
                        "Track imported; decoder recovered audio with errors. Acoustic analysis skipped."));
        if (waveforms) Waveforms.backfill(database, scanned);
        return scanned;
    }

    private static String suffix(Path path) {
        String name = path.getFileName().toString();
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static String releaseTypes(
            List<Song> songs, com.fasterxml.jackson.databind.JsonNode group) throws Exception {
        var types = new LinkedHashSet<String>();
        if (group != null) {
            if (group.path("primary-type").isTextual())
                types.add(group.path("primary-type").asText());
            for (var type : group.path("secondary-types")) types.add(type.asText());
        }
        if (types.isEmpty() && !songs.isEmpty()) {
            Path path = songs.getFirst().path();
            List<String> values;
            if (OpusTags.supports(path)) {
                String type = OpusTags.read(path).text("RELEASETYPE");
                values = type == null ? List.of() : List.of(type);
            } else {
                var tag = AudioFileIO.read(path.toFile()).getTag();
                values = tag == null ? List.of() : tag.getAll(FieldKey.MUSICBRAINZ_RELEASE_TYPE);
            }
            for (String value : values)
                    for (String type : value.split("[;,/]"))
                        if (!type.isBlank()) types.add(type.strip());
        }
        return types.isEmpty() ? null : String.join(";", types);
    }

    static boolean supported(Path path) {
        return FORMATS.contains(suffix(path));
    }

    private static Song readSong(Database database, Path path) throws Exception {
        var modified = Files.getLastModifiedTime(path);
        var opus = OpusTags.supports(path) ? OpusTags.read(path) : null;
        var file = opus == null ? AudioFileIO.read(path.toFile()) : null;
        var tag = file == null ? null : file.getTag();
        var digest = MessageDigest.getInstance("SHA-256");
        long bytes = 0;
        try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
            byte[] buffer = new byte[256 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                bytes += count;
                BackgroundWork.checkpoint();
            }
        }
        String hash = HexFormat.of().formatHex(digest.digest());
        var cached =
                database.read(c ->
                        rows(
                                c,
                                "SELECT audio_hash,sonic_features FROM track WHERE sha256=? AND"
                                        + " audio_hash IS NOT NULL LIMIT 1",
                                hash));
        Audio audio =
                cached.isEmpty()
                        ? Audio.analyzeForImport(path)
                        : new Audio(
                                (String) cached.getFirst().get("audio_hash"),
                                (String) cached.getFirst().get("sonic_features"));
        if (!modified.equals(Files.getLastModifiedTime(path)) || bytes != Files.size(path)) {
            throw new IllegalStateException("File changed during import: " + path);
        }
        if (opus != null) {
            return new Song(path, hash, audio, bytes, suffix(path),
                    opus.text("TITLE"), opus.text("ARTIST"), opus.text("ALBUMARTIST"), opus.text("ALBUM"),
                    number(opus.text("DATE")), number(opus.text("ORIGINALDATE")),
                    opus.text("MUSICBRAINZ_ALBUMID"), opus.text("MUSICBRAINZ_RELEASEGROUPID"),
                    opus.text("MUSICBRAINZ_TRACKID"), opus.text("MUSICBRAINZ_RELEASETRACKID"),
                    Objects.requireNonNullElse(number(opus.text("DISCNUMBER")), 1),
                    Objects.requireNonNullElse(number(opus.text("TRACKNUMBER")), 0),
                    (int) opus.format().path("duration").asDouble(),
                    positive(opus.stream().path("sample_rate").asInt()), null,
                    positive(opus.format().path("bit_rate").asInt() / 1000));
        }
        return new Song(
                path,
                hash,
                audio,
                bytes,
                suffix(path),
                text(tag, FieldKey.TITLE),
                text(tag, FieldKey.ARTIST),
                text(tag, FieldKey.ALBUM_ARTIST),
                text(tag, FieldKey.ALBUM),
                number(text(tag, FieldKey.YEAR)),
                originalYear(tag),
                text(tag, FieldKey.MUSICBRAINZ_RELEASEID),
                text(tag, FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID),
                text(tag, FieldKey.MUSICBRAINZ_TRACK_ID),
                text(tag, FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID),
                Objects.requireNonNullElse(number(text(tag, FieldKey.DISC_NO)), 1),
                Objects.requireNonNullElse(number(text(tag, FieldKey.TRACK)), 0),
                file.getAudioHeader().getTrackLength(),
                positive(file.getAudioHeader().getSampleRateAsNumber()),
                file.getAudioHeader().isLossless()
                        ? positive(file.getAudioHeader().getBitsPerSample())
                        : null,
                positive((int) file.getAudioHeader().getBitRateAsNumber()));
    }

    private static Integer positive(int value) {
        return value > 0 ? value : null;
    }

    private static Integer originalYear(Tag tag) {
        if (tag == null) return null;
        Integer year = number(text(tag, FieldKey.ORIGINAL_YEAR));
        if (year != null) return year;
        // Picard writes ORIGINALDATE to Vorbis comments (including FLAC).
        if (tag instanceof org.jaudiotagger.tag.flac.FlacTag
                || tag instanceof org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag) {
            year = number(tag.getFirst("ORIGINALDATE"));
            if (year == null) year = number(tag.getFirst("ORIGINALYEAR"));
        }
        return year;
    }

    private static String text(Tag tag, FieldKey key) {
        if (tag == null) return null;
        String value = tag.getFirst(key);
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static Integer number(String tag) {
        if (tag == null) return null;
        String prefix = tag.split("[-/]", 2)[0].strip();
        try {
            return Integer.valueOf(prefix);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static <T> T shared(List<Song> songs, Function<Song, T> field, String name) {
        var values = songs.stream().map(field).filter(Objects::nonNull).distinct().toList();
        if (values.size() > 1)
            throw new IllegalArgumentException(
                    "Conflicting " + name + " tags: " + values + ". Files: "
                            + songs.stream().filter(song -> field.apply(song) != null)
                                    .map(song -> song.path().getFileName() + " = " + field.apply(song))
                                    .collect(Collectors.joining("; ")));
        return values.isEmpty() ? null : values.getFirst();
    }

    private static String albumArtist(List<Song> songs) {
        String artist = shared(songs, Song::albumArtist, "album artist");
        if (artist != null) return artist;
        var credits = songs.stream().map(Song::artist).filter(Objects::nonNull).distinct().toList();
        return credits.size() == 1 ? credits.getFirst() : "Unknown Album Artist";
    }

    private static String saveEdition(
            Connection db, Path folder, String label, List<Song> songs, boolean confirmed, boolean matchLocked)
            throws SQLException {
        var existing =
                rows(
                        db,
                        """
                        SELECT e.id,e.group_id,g.title,g.release_group_mbid FROM edition e
                        JOIN album_group g ON e.group_id=g.id WHERE e.folder=?
                        """,
                        folder.toString());
        if (songs.isEmpty()) {
            if (existing.isEmpty())
                throw new IllegalArgumentException("No supported audio files in " + folder);
            String id = (String) existing.getFirst().get("id");
            update(db, "UPDATE track SET available=0 WHERE edition_id=?", id);
            return id;
        }
        String artist = albumArtist(songs);
        String album = shared(songs, Song::album, "album");
        String release = shared(songs, Song::releaseId, "release ID");
        String groupMbid = shared(songs, Song::groupId, "release group ID");
        // Dates can vary by disc or recording without changing the release's identity.
        var originalYears = songs.stream().map(Song::originalYear).filter(Objects::nonNull).distinct().toList();
        var years = songs.stream().map(Song::year).filter(Objects::nonNull).distinct().toList();
        Integer originalYear = originalYears.size() == 1 ? originalYears.getFirst() : null;
        Integer year = years.size() == 1 ? years.getFirst() : null;
        String edition;
        if (existing.isEmpty()) {
            String group =
                    findGroup(
                            db,
                            artist,
                            Objects.requireNonNullElse(album, folder.getFileName().toString()),
                            groupMbid,
                            originalYear);
            edition = UUID.randomUUID().toString();
            update(
                    db,
                    "INSERT INTO"
                            + " edition(id,group_id,folder,label,edition_year,release_mbid,created)"
                            + " VALUES(?,?,?,?,?,?,?)",
                    edition,
                    group,
                    folder.toString(),
                    Objects.requireNonNullElse(label, folder.getFileName().toString()),
                    year,
                    release,
                    Instant.now().toString());
        } else {
            var old = existing.getFirst();
            if (confirmed && !matchLocked) {
                String group = findGroup(db, artist, album, groupMbid, originalYear);
                if (!group.equals(old.get("group_id"))) {
                    update(db, "UPDATE edition SET group_id=? WHERE id=?", group, old.get("id"));
                    update(
                            db,
                            "INSERT INTO preference SELECT listener,?,edition_id FROM preference"
                                    + " WHERE group_id=? AND edition_id=? ON CONFLICT DO NOTHING",
                            group,
                            old.get("group_id"),
                            old.get("id"));
                    update(
                            db,
                            "DELETE FROM preference WHERE group_id=? AND edition_id=?",
                            old.get("group_id"),
                            old.get("id"));
                    old.put("group_id", group);
                }
            } else if (!matchLocked && groupMbid != null && old.containsKey("release_group_mbid")) {
                if (!groupMbid.equals(old.get("release_group_mbid"))) {
                    throw new IllegalArgumentException(
                            "This folder now contains a different release group; import it"
                                    + " separately");
                }
            } else if (!matchLocked && album != null && !album.equalsIgnoreCase((String) old.get("title"))) {
                throw new IllegalArgumentException(
                        "Album title changed; check the edition before reimporting");
            }
            edition = (String) old.get("id");
            update(
                    db,
                    """
                    UPDATE album_group SET original_year=coalesce(original_year,?),
                        release_group_mbid=coalesce(release_group_mbid,?) WHERE id=?
                    """,
                    originalYear,
                    groupMbid,
                    existing.getFirst().get("group_id"));
            update(
                    db,
                    "UPDATE edition SET label=coalesce(?,label),"
                            + " edition_year=CASE WHEN ?=1 THEN edition_year ELSE ? END, release_mbid=?"
                            + " WHERE id=?",
                    label,
                    years.size() > 1 ? 1 : 0,
                    year,
                    release,
                    edition);
        }
        reconcileTracks(db, edition, artist, songs);
        return edition;
    }

    private static String findGroup(
            Connection db, String artist, String title, String mbid, Integer year)
            throws SQLException {
        var matches =
                rows(
                        db,
                        """
                        SELECT g.id FROM album_group g JOIN artist a ON a.id=g.artist_id
                        WHERE g.release_group_mbid=? OR
                          (lower(a.name)=lower(?) AND lower(g.title)=lower(?) AND
                          (g.release_group_mbid IS NULL OR cast(? AS TEXT) IS NULL))
                        """,
                        mbid,
                        artist,
                        title,
                        mbid);
        if (matches.size() > 1)
            throw new IllegalArgumentException("Ambiguous album group; check release group tags");
        if (!matches.isEmpty()) {
            String id = (String) matches.getFirst().get("id");
            update(
                    db,
                    "UPDATE album_group SET release_group_mbid=coalesce(release_group_mbid,?),"
                            + " original_year=coalesce(original_year,?) WHERE id=?",
                    mbid,
                    year,
                    id);
            return id;
        }
        var artists = rows(db, "SELECT id FROM artist WHERE lower(name)=lower(?)", artist);
        String artistId;
        if (artists.isEmpty()) {
            artistId = UUID.randomUUID().toString();
            update(db, "INSERT INTO artist(id,name) VALUES(?,?)", artistId, artist);
        } else {
            artistId = (String) artists.getFirst().get("id");
        }
        String id = UUID.randomUUID().toString();
        update(
                db,
                "INSERT INTO album_group(id,artist_id,title,original_year,release_group_mbid)"
                        + " VALUES(?,?,?,?,?)",
                id,
                artistId,
                title,
                year,
                mbid);
        return id;
    }

    private static void reconcileTracks(
            Connection db, String edition, String albumArtist, List<Song> songs)
            throws SQLException {
        var previous =
                rows(
                        db,
                        "SELECT id,path,sha256,audio_hash FROM track WHERE edition_id=? ORDER BY"
                                + " available DESC,id",
                        edition);
        var byHash = previous.stream().collect(Collectors.groupingBy(row -> row.get("sha256")));
        var byAudio =
                previous.stream()
                        .filter(row -> row.containsKey("audio_hash"))
                        .collect(Collectors.groupingBy(row -> row.get("audio_hash")));
        var counts =
                songs.stream().filter(song -> song.audio().hash() != null)
                        .collect(
                                Collectors.groupingBy(
                                        s -> s.audio().hash(), Collectors.counting()));
        var fileCounts =
                songs.stream().collect(Collectors.groupingBy(Song::hash, Collectors.counting()));
        var currentPaths = songs.stream().map(s -> s.path().toString()).collect(Collectors.toSet());
        update(db, "UPDATE track SET available=0 WHERE edition_id=?", edition);
        for (var song : songs) {
            var candidates = byHash.getOrDefault(song.hash(), List.of());
            String path = song.path().toString();
            var match = candidates.stream().filter(row -> path.equals(row.get("path"))).findFirst();
            // A hash alone is a safe move only if the old and new location are both unambiguous.
            var audioMatches = byAudio.getOrDefault(song.audio().hash(), List.of());
            if (match.isEmpty())
                match =
                        audioMatches.stream()
                                .filter(row -> path.equals(row.get("path")))
                                .findFirst();
            if (match.isEmpty()
                    && candidates.size() == 1
                    && fileCounts.get(song.hash()) == 1
                    && !currentPaths.contains(candidates.getFirst().get("path"))) {
                match = Optional.of(candidates.getFirst());
            }
            if (match.isEmpty() && counts.getOrDefault(song.audio().hash(), 0L) == 1L) {
                if (candidates.size() == 1) match = Optional.of(candidates.getFirst());
                else if (audioMatches.size() == 1) match = Optional.of(audioMatches.getFirst());
            }
            String id =
                    match.map(row -> (String) row.get("id"))
                            .orElseGet(() -> UUID.randomUUID().toString());
            update(
                    db,
                    """
                    INSERT INTO track(id,edition_id,path,available,sha256,title,artist,disc,position,seconds,bytes,suffix,recording_mbid,release_track_mbid,audio_hash,sonic_features,sampling_rate,bit_depth,bit_rate)
                    VALUES(?,?,?,1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(id) DO UPDATE SET path=excluded.path,available=1,sha256=excluded.sha256,
                       audio_hash=excluded.audio_hash,sonic_features=excluded.sonic_features,bytes=excluded.bytes,
                       title=excluded.title,artist=excluded.artist,disc=excluded.disc,position=excluded.position,
                        seconds=excluded.seconds,suffix=excluded.suffix,sampling_rate=excluded.sampling_rate,
                        bit_depth=excluded.bit_depth,bit_rate=excluded.bit_rate,
                       recording_mbid=coalesce(excluded.recording_mbid,track.recording_mbid),
                       release_track_mbid=coalesce(excluded.release_track_mbid,track.release_track_mbid)
                    """,
                    id,
                    edition,
                    path,
                    song.hash(),
                    Objects.requireNonNullElse(song.title(), song.path().getFileName().toString()),
                    Objects.requireNonNullElse(song.artist(), albumArtist),
                    song.disc(),
                    song.position(),
                    song.seconds(),
                    song.bytes(),
                    song.suffix(),
                    song.recordingId(),
                    song.releaseTrackId(),
                    song.audio().hash(),
                    song.audio().features(),
                    song.samplingRate(),
                    song.bitDepth(),
                    song.bitRate());
            SonicAnalysisStore.recordBaseline(db, song.audio());
        }
    }
}
