package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import org.sqlite.SQLiteConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Imports a consistent read-only Plex SQLite snapshot. Source IDs, not filenames, identify plays.
 */
final class PlexImport {
    record Mapping(
            String source,
            Map<String, String> users,
            Map<String, String> paths,
            Set<Long> sections,
            boolean includeUnassigned) {
        Mapping(String source, Map<String, String> users, Map<String, String> paths) {
            this(source, users, paths, null, true);
        }
    }

    private final Mapping mapping;
    private final Map<String, Map<String, Integer>> report = new TreeMap<>();
    private final Set<String> linked = new HashSet<>();

    PlexImport(Mapping mapping) {
        if (mapping.source() == null
                || mapping.source().isBlank()
                || mapping.users() == null
                || mapping.users().entrySet().stream()
                        .anyMatch(e ->
                                e.getKey() == null
                                        || e.getKey().isBlank()
                                        || e.getValue() == null
                                        || e.getValue().isBlank())) {
            throw new IllegalArgumentException(
                    "Plex mapping requires a stable source name and account-to-user mappings");
        }
        this.mapping = mapping;
    }

    private String sectionFilter(String column) {
        if (mapping.sections() == null) return "1=1";
        if (mapping.sections().isEmpty())
            throw new IllegalArgumentException("Select at least one Plex library");
        String ids =
                mapping.sections().stream()
                        .map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(","));
        return "("
                + column
                + " IN ("
                + ids
                + ")"
                + (mapping.includeUnassigned() ? " OR " + column + " IS NULL" : "")
                + ")";
    }

    /**
     * Read only the identity and ownership information needed to make an explicit import mapping.
     */
    static Map<String, ?> inventory(Database target, Path snapshot, String source)
            throws Exception {
        if (source.isBlank())
            throw new IllegalArgumentException("Source identifier cannot be blank");
        Map<String, Map<String, Object>> accounts;
        try (var plex = openSnapshot(snapshot)) {
            accounts = sourceAccounts(plex);
        }
        return target.read(db -> {
            var saved =
                    rows(
                            db,
                            "SELECT account_id,listener FROM plex_account WHERE source=? ORDER BY"
                                    + " account_id",
                            source);
            var mappings = new LinkedHashMap<String, String>();
            for (var row : saved) {
                String id = (String) row.get("account_id");
                String listener = (String) row.get("listener");
                mappings.put(id, listener);
                var account = accounts.get(id);
                if (account != null) account.put("mappedUsername", listener);
            }
            var profiles =
                    rows(
                            db,
                            """
                            SELECT a.username,a.active,i.provider_username AS "providerUsername",i.issuer
                            FROM account a LEFT JOIN oidc_identity i ON i.username=a.username ORDER BY a.username
                            """);
            var known = new HashSet<String>();
            for (var profile : profiles) {
                known.add((String) profile.get("username"));
                boolean active = ((Number) profile.remove("active")).intValue() == 1;
                profile.put("status", active ? "active" : "disabled");
                profile.put("authProvider", profile.containsKey("issuer") ? "oidc" : "local");
            }
            for (String listener : new TreeSet<>(mappings.values())) {
                if (!known.contains(listener)) {
                    profiles.add(Map.of("username", listener, "status", "reserved"));
                }
            }
            return Map.of(
                    "source",
                    source,
                    "plexAccounts",
                    accounts.values().stream().toList(),
                    "sparrowProfiles",
                    profiles,
                    "savedMappings",
                    mappings);
        });
    }

    static Connection openSnapshot(Path snapshot) throws Exception {
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        var plex =
                DriverManager.getConnection(
                        "jdbc:sqlite:" + snapshot.toRealPath(), config.toProperties());
        try {
            plex.setAutoCommit(false);
            if (!table(plex, "metadata_item_views") || !table(plex, "metadata_items"))
                throw new SQLException("Not a Plex library database");
            return plex;
        } catch (SQLException e) {
            plex.close();
            throw e;
        }
    }

    private static Map<String, Map<String, Object>> sourceAccounts(Connection plex)
            throws SQLException {
        var accounts = new TreeMap<String, Map<String, Object>>();
        if (table(plex, "accounts")) {
            for (var row : rows(plex, "SELECT id,name FROM accounts ORDER BY id")) {
                var account = sourceAccount(accounts, row.get("id"));
                if (row.containsKey("name")) account.put("name", row.get("name"));
            }
        }
        for (var row :
                rows(
                        plex,
                        """
                        SELECT account_id,count(*) AS plays FROM metadata_item_views WHERE metadata_type=10 GROUP BY account_id
                        """)) {
            sourceAccount(accounts, row.get("account_id")).put("musicPlays", row.get("plays"));
        }
        if (table(plex, "metadata_item_settings")) {
            for (var row : rows(plex, "SELECT DISTINCT account_id FROM metadata_item_settings")) {
                sourceAccount(accounts, row.get("account_id"));
            }
        }
        if (table(plex, "metadata_item_accounts")) {
            for (var row :
                    rows(
                            plex,
                            """
                            SELECT a.account_id,count(*) AS playlists FROM metadata_item_accounts a
                            JOIN metadata_items m ON m.id=a.metadata_item_id WHERE m.metadata_type=15 GROUP BY a.account_id
                            """)) {
                sourceAccount(accounts, row.get("account_id"))
                        .put("ownedPlaylists", row.get("playlists"));
            }
        }
        return accounts;
    }

    private static Map<String, Object> sourceAccount(
            Map<String, Map<String, Object>> accounts, Object id) {
        String accountId = String.valueOf(id);
        return accounts.computeIfAbsent(
                accountId,
                key ->
                        new LinkedHashMap<>(
                                Map.of("accountId", key, "musicPlays", 0, "ownedPlaylists", 0)));
    }

    /**
     * Plan media imports by Plex album, including disc subdirectories; never scan a common library
     * root.
     */
    Map<String, Integer> media(Database target, Path snapshot, boolean preview) throws Exception {
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        Map<Long, Set<Path>> albums = new LinkedHashMap<>();
        try (var plex =
                DriverManager.getConnection(
                        "jdbc:sqlite:" + snapshot.toRealPath(), config.toProperties())) {
            each(
                    plex,
                    """
                    SELECT m.parent_id,p.file FROM metadata_items m JOIN media_items i ON i.metadata_item_id=m.id
                    JOIN media_parts p ON p.media_item_id=i.id WHERE m.metadata_type=10 AND m.parent_id IS NOT NULL
                    AND p.file IS NOT NULL ORDER BY m.parent_id,p.file
                    """,
                    row ->
                            albums.computeIfAbsent(
                                            ((Number) row.get("parent_id")).longValue(),
                                            k -> new HashSet<>())
                                    .add(
                                            Path.of(mappedPath((String) row.get("file")))
                                                    .toAbsolutePath()
                                                    .normalize()));
        }
        var counts = new TreeMap<String, Integer>();
        for (var files : albums.values()) {
            String outcome;
            if (files.stream().anyMatch(p -> !Files.isRegularFile(p)))
                outcome = "missingMediaAlbums";
            else {
                Path folder = files.iterator().next().getParent();
                for (Path file : files)
                    while (!file.startsWith(folder)) folder = folder.getParent();
                Path albumRoot = folder;
                if (!files.stream()
                        .allMatch(p ->
                                p.getParent().equals(albumRoot)
                                        || albumRoot.equals(p.getParent().getParent())
                                                && p.getParent()
                                                        .getFileName()
                                                        .toString()
                                                        .toLowerCase(Locale.ROOT)
                                                        .matches("(cd|disc|disk)[ _.-]*\\d+.*"))) {
                    counts.merge("scatteredAlbums", 1, Integer::sum);
                    continue;
                }
                // Prove this directory contains precisely the album's media, not other editions.
                boolean exact;
                try (var paths = Files.walk(folder)) {
                    exact =
                            paths.filter(EditionImporter::supported)
                                            .filter(Files::isRegularFile)
                                            .allMatch(files::contains)
                                    && files.stream().allMatch(EditionImporter::supported);
                }
                if (!exact) outcome = "sharedOrUnsupportedAlbums";
                else if (preview) outcome = "readyAlbums";
                else {
                    EditionImporter.scan(target, folder, null);
                    outcome = "importedAlbums";
                }
            }
            counts.merge(outcome, 1, Integer::sum);
        }
        return counts;
    }

    Map<String, Map<String, Integer>> run(Database target, Path snapshot, boolean dryRun)
            throws Exception {
        return run(target, snapshot, dryRun, false);
    }

    Map<String, Map<String, Integer>> run(
            Database target, Path snapshot, boolean dryRun, boolean allowUnprovisioned)
            throws Exception {
        return run(target, snapshot, dryRun, allowUnprovisioned, null);
    }

    Map<String, Map<String, Integer>> run(
            Database target,
            Path snapshot,
            boolean dryRun,
            boolean allowUnprovisioned,
            PlexAdmin.Archive archive)
            throws Exception {
        report.clear();
        linked.clear();
        try (var plex = openSnapshot(snapshot)) {
            var sourceAccounts = sourceAccounts(plex);
            try {
                target.write(db -> {
                    validateMappings(db, sourceAccounts.keySet(), allowUnprovisioned);
                    importCatalog(plex, db);
                    linkTracks(plex, db);
                    importViews(plex, db);
                    importSettings(plex, db);
                    importPlaylists(plex, db);
                    importActivity(plex, db);
                    if (dryRun) throw new PreviewComplete();
                    if (archive != null) PlexAdmin.saveArchive(db, archive, mapping);
                    return null;
                });
            } catch (PreviewComplete expected) {
                // Database.write rolled the entire preview back, including newly discovered links.
            }
        }
        return report;
    }

    private void validateMappings(
            Connection db, Set<String> sourceAccounts, boolean allowUnprovisioned)
            throws SQLException {
        for (var account : mapping.users().entrySet()) {
            String id = account.getKey();
            String username = account.getValue();
            var saved =
                    rows(
                            db,
                            "SELECT listener FROM plex_account WHERE source=? AND account_id=?",
                            mapping.source(),
                            id);
            if (!saved.isEmpty()) {
                String existing = (String) saved.getFirst().get("listener");
                if (!existing.equals(username))
                    throw new IllegalArgumentException(
                            "Plex account "
                                    + id
                                    + " is already mapped to "
                                    + existing
                                    + "; cannot change it to "
                                    + username);
                continue;
            }
            if (!sourceAccounts.contains(id))
                throw new IllegalArgumentException(
                        "Unknown Plex account ID "
                                + id
                                + "; use plex-accounts to inspect the snapshot");
            if (!allowUnprovisioned
                    && rows(db, "SELECT username FROM account WHERE username=?", username)
                            .isEmpty())
                throw new IllegalArgumentException(
                        "Plex account "
                                + id
                                + " targets unknown Sparrow profile "
                                + username
                                + "; use plex-accounts to check profiles, or --allow-unprovisioned"
                                + " to reserve a listener explicitly");
            update(db, "INSERT INTO plex_account VALUES(?,?,?)", mapping.source(), id, username);
        }
    }

    private static final class PreviewComplete extends RuntimeException {}

    private void count(String key, String counter) {
        report.computeIfAbsent(key, k -> new TreeMap<>()).merge(counter, 1, Integer::sum);
    }

    private void count(String key, String counter, int amount) {
        report.computeIfAbsent(key, k -> new TreeMap<>()).merge(counter, amount, Integer::sum);
    }

    private String listener(Object account, String kind) {
        String user = mapping.users().get(String.valueOf(account));
        if (user == null) count("unmapped Plex account " + account, kind);
        return user;
    }

    static boolean table(Connection db, String name) throws SQLException {
        return !rows(db, "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", name)
                .isEmpty();
    }

    private void linkTracks(Connection plex, Connection db) throws SQLException {
        var candidates = new HashMap<String, Set<String>>();
        if (table(plex, "media_parts") && table(plex, "media_items")) {
            // More than one possible local track for a GUID is not an edition-level match.
            each(
                    plex,
                    """
                    SELECT m.guid,m.title,p.file FROM metadata_items m JOIN media_items i ON i.metadata_item_id=m.id
                    JOIN media_parts p ON p.media_item_id=i.id WHERE m.metadata_type=10 AND m.guid IS NOT NULL
                    """
                            + " AND "
                            + sectionFilter("m.library_section_id"),
                    row -> {
                        String file = (String) row.get("file");
                        if (file == null) return;
                        String path = mappedPath(file);
                        var match =
                                rows(
                                        db,
                                        "SELECT id FROM track WHERE path=? AND available=1 AND"
                                                + " lower(title)=lower(?)",
                                        path,
                                        row.get("title"));
                        var ids =
                                candidates.computeIfAbsent(
                                        (String) row.get("guid"), unused -> new HashSet<>());
                        ids.add(match.isEmpty() ? "" : (String) match.getFirst().get("id"));
                    });
            for (var entry : candidates.entrySet()) {
                if (entry.getValue().size() != 1 || entry.getValue().contains("")) continue;
                int inserted =
                        update(
                                db,
                                "INSERT INTO plex_link VALUES(?,?,?) ON CONFLICT DO NOTHING",
                                mapping.source(),
                                entry.getKey(),
                                entry.getValue().iterator().next());
                count("links", inserted > 0 ? "pathMatches" : "existingMatches");
            }
        }
        // A Plex library may have MP3s while the same releases are stored as FLAC in Sparrow.
        // Require matching artist, release, title, track position and duration, and never choose
        // between multiple possible local editions.
        var columns =
                rows(plex, "PRAGMA table_info(metadata_items)").stream()
                        .map(r -> r.get("name"))
                        .toList();
        if (columns.contains("duration") && columns.contains("index"))
            linkMetadata(plex, db, candidates);
        for (var link : rows(db, "SELECT guid FROM plex_link WHERE source=?", mapping.source()))
            linked.add((String) link.get("guid"));
    }

    private record TrackMatch(String id, int position, int seconds) {}

    private void linkMetadata(Connection plex, Connection db, Map<String, Set<String>> paths)
            throws SQLException {
        var names = new HashMap<String, Set<String>>();
        for (var row :
                rows(
                        db,
                        "SELECT i.primary_id,a.name FROM artist_identity i JOIN artist a ON"
                                + " a.id=i.id"))
            names.computeIfAbsent((String) row.get("primary_id"), unused -> new HashSet<>())
                    .add(Recognition.normalized((String) row.get("name")));
        var index = new HashMap<String, List<TrackMatch>>();
        for (var row :
                rows(
                        db,
                        """
                        SELECT t.id,t.title,t.position,t.seconds,g.title AS album,i.primary_id FROM track t
                        JOIN edition e ON e.id=t.edition_id JOIN album_group g ON g.id=e.group_id
                        JOIN artist_identity i ON i.id=g.artist_id WHERE t.available=1
                        """)) {
            for (String name : names.getOrDefault((String) row.get("primary_id"), Set.of())) {
                String key =
                        name
                                + "|"
                                + normalizedAlbum((String) row.get("album"))
                                + "|"
                                + Recognition.normalized((String) row.get("title"));
                index.computeIfAbsent(key, unused -> new ArrayList<>())
                        .add(
                                new TrackMatch(
                                        (String) row.get("id"),
                                        ((Number) row.get("position")).intValue(),
                                        ((Number) row.get("seconds")).intValue()));
            }
        }
        var matches = new HashMap<String, Set<String>>();
        boolean mediaDuration =
                rows(plex, "PRAGMA table_info(media_items)").stream()
                        .anyMatch(row -> "duration".equals(row.get("name")));
        String duration =
                mediaDuration ? "coalesce(nullif(m.duration,0),i.duration)" : "m.duration";
        String mediaJoin =
                mediaDuration ? " LEFT JOIN media_items i ON i.metadata_item_id=m.id " : " ";
        each(
                plex,
                "SELECT m.guid,m.title,m.\"index\" AS position,"
                        + duration
                        + " AS duration,p.title AS album,a.title AS artist FROM metadata_items m"
                        + " JOIN metadata_items p ON p.id=m.parent_id JOIN metadata_items a ON"
                        + " a.id=p.parent_id"
                        + mediaJoin
                        + " WHERE m.metadata_type=10 AND m.guid IS NOT NULL AND "
                        + duration
                        + ">0 AND m.\"index\">0 AND "
                        + sectionFilter("m.library_section_id"),
                row -> {
                    String guid = (String) row.get("guid");
                    if (paths.getOrDefault(guid, Set.of()).stream().anyMatch(id -> !id.isEmpty()))
                        return;
                    if (row.get("artist") == null
                            || row.get("album") == null
                            || row.get("title") == null) return;
                    String key =
                            Recognition.normalized((String) row.get("artist"))
                                    + "|"
                                    + normalizedAlbum((String) row.get("album"))
                                    + "|"
                                    + Recognition.normalized((String) row.get("title"));
                    int position = ((Number) row.get("position")).intValue();
                    double seconds = ((Number) row.get("duration")).doubleValue() / 1000d;
                    var ids = matches.computeIfAbsent(guid, unused -> new HashSet<>());
                    var possible =
                            index.getOrDefault(key, List.of()).stream()
                                    .filter(t ->
                                            t.position() == position
                                                    && Math.abs(t.seconds() - seconds)
                                                            <= Math.max(2, seconds * .015))
                                    .toList();
                    if (possible.isEmpty()) ids.add("");
                    else possible.forEach(t -> ids.add(t.id()));
                });
        for (var entry : matches.entrySet()) {
            if (entry.getValue().size() != 1 || entry.getValue().contains("")) {
                count(
                        "links",
                        entry.getValue().size() > 1
                                ? "ambiguousMetadataMatches"
                                : "unmatchedMetadata");
                continue;
            }
            int inserted =
                    update(
                            db,
                            "INSERT INTO plex_link VALUES(?,?,?) ON CONFLICT DO NOTHING",
                            mapping.source(),
                            entry.getKey(),
                            entry.getValue().iterator().next());
            count("links", inserted > 0 ? "metadataMatches" : "existingMatches");
        }
    }

    private static String normalizedAlbum(String title) {
        return Recognition.normalized(
                title.replaceFirst("(?i)\\s*\\(\\d+\\s*bit\\s*[/_-]\\s*[\\d.]+\\s*kHz\\)$", ""));
    }

    private String mappedPath(String file) {
        String normalized = file.replace('\\', '/');
        if (mapping.paths() != null) {
            var prefix =
                    mapping.paths().keySet().stream()
                            .filter(p -> normalized.startsWith(p.endsWith("/") ? p : p + "/"))
                            .max(Comparator.comparingInt(String::length));
            if (prefix.isPresent()) {
                String tail = normalized.substring(prefix.get().length()).replaceFirst("^/+", "");
                return Path.of(mapping.paths().get(prefix.get()))
                        .resolve(tail)
                        .normalize()
                        .toString();
            }
        }
        return normalized;
    }

    private void importViews(Connection plex, Connection db) throws SQLException {
        if (mapping.sections() != null)
            count(
                    "excluded libraries or unassigned",
                    "trackPlayRows",
                    ((Number)
                                    one(
                                                    plex,
                                                    "SELECT count(*) AS n FROM metadata_item_views"
                                                            + " WHERE metadata_type=10 AND NOT"
                                                            + " coalesce("
                                                            + sectionFilter("library_section_id")
                                                            + ",0)")
                                            .get("n"))
                            .intValue());
        each(
                plex,
                "SELECT * FROM metadata_item_views WHERE metadata_type=10 AND "
                        + sectionFilter("library_section_id")
                        + " ORDER BY id",
                row -> {
                    String user = listener(row.get("account_id"), "views");
                    if (user == null) return;
                    count(user, "views");
                    if (!linked.contains(row.get("guid"))) count(user, "unlinkedViews");
                    Long time = timestamp(row.get("viewed_at"));
                    if (time == null) count(user, "undatedViews");
                    int inserted =
                            update(
                                    db,
                                    """
                                    INSERT INTO plex_event(source,source_id,listener,guid,played_at,artist,album,title,raw_data,release_year)
                                    VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_id) DO NOTHING
                                    """,
                                    mapping.source(),
                                    row.get("id"),
                                    user,
                                    row.get("guid"),
                                    time,
                                    row.get("grandparent_title"),
                                    row.get("parent_title"),
                                    row.get("title"),
                                    json(row),
                                    releaseYear(row.get("originally_available_at")));
                    if (inserted == 0) {
                        var saved =
                                one(
                                        db,
                                        "SELECT listener,guid,played_at FROM plex_event WHERE"
                                                + " source=? AND source_id=?",
                                        mapping.source(),
                                        row.get("id"));
                        if (!user.equals(saved.get("listener"))
                                || !Objects.equals(saved.get("guid"), row.get("guid"))
                                || !Objects.equals(
                                        time,
                                        saved.get("played_at") instanceof Number t
                                                ? t.longValue()
                                                : null)) {
                            throw new SQLException(
                                    "Plex history ID collision; verify source identifier: "
                                            + row.get("id"));
                        }
                    }
                    count(user, inserted == 0 ? "previousViews" : "newViews");
                });
    }

    private void importSettings(Connection plex, Connection db) throws SQLException {
        if (!table(plex, "metadata_item_settings")) return;
        String selection =
                mapping.sections() == null
                        ? ""
                        : " AND (EXISTS(SELECT 1 FROM metadata_items m WHERE m.guid=s.guid AND "
                                + sectionFilter("m.library_section_id")
                                + ") OR EXISTS(SELECT 1 FROM metadata_item_views v WHERE"
                                + " v.guid=s.guid AND "
                                + sectionFilter("v.library_section_id")
                                + ")"
                                + (mapping.includeUnassigned()
                                        ? " OR (NOT EXISTS(SELECT 1 FROM metadata_items m WHERE"
                                                + " m.guid=s.guid AND m.library_section_id IS NOT"
                                                + " NULL) AND NOT EXISTS(SELECT 1 FROM"
                                                + " metadata_item_views v WHERE v.guid=s.guid AND"
                                                + " v.library_section_id IS NOT NULL))"
                                        : "")
                                + ") AND NOT EXISTS(SELECT 1 FROM metadata_items m WHERE"
                                + " m.guid=s.guid AND m.library_section_id IS NOT NULL AND NOT "
                                + sectionFilter("m.library_section_id")
                                + ") AND NOT EXISTS(SELECT 1 FROM metadata_item_views v WHERE"
                                + " v.guid=s.guid AND v.library_section_id IS NOT NULL AND NOT "
                                + sectionFilter("v.library_section_id")
                                + ")";
        each(
                plex,
                """
                WITH types AS (SELECT guid,metadata_type FROM metadata_items
                               UNION SELECT guid,metadata_type FROM metadata_item_views),
                     known AS (SELECT guid,min(metadata_type) AS item_type FROM types GROUP BY guid)
                SELECT s.*,k.item_type FROM metadata_item_settings s LEFT JOIN known k ON k.guid=s.guid
                WHERE (k.item_type IS NULL OR k.item_type IN (8,9,10))
                """
                        + selection,
                row -> {
                    Integer type = (Integer) row.get("item_type");
                    if (type == null) {
                        String guid = Objects.toString(row.get("guid"), "");
                        if (guid.startsWith("plex://track/")) type = 10;
                        else if (guid.startsWith("plex://album/")) type = 9;
                        else if (guid.startsWith("plex://artist/")) type = 8;
                        else if (guid.matches("plex://(episode|movie|show|season)/.*")) return;
                    }
                    String user = listener(row.get("account_id"), "settings");
                    if (user == null) return;
                    count(user, "settings");
                    if (type == null) count(user, "unclassifiedSettings");
                    if (row.containsKey("rating")) count(user, "ratings");
                    if (row.get("skip_count") instanceof Number n && n.longValue() > 0)
                        count(user, "settingsWithSkips");
                    if (row.get("view_offset") instanceof Number n && n.longValue() > 0)
                        count(user, "settingsWithResumeOffsets");
                    if (!linked.contains(row.get("guid"))) count(user, "unlinkedSettings");
                    var prior =
                            rows(
                                    db,
                                    "SELECT listener,guid FROM plex_setting WHERE source=? AND"
                                            + " source_id=?",
                                    mapping.source(),
                                    row.get("id"));
                    if (!prior.isEmpty()
                            && (!user.equals(prior.getFirst().get("listener"))
                                    || !Objects.equals(
                                            row.get("guid"), prior.getFirst().get("guid"))))
                        throw new SQLException(
                                "Plex setting ID collision; verify source identifier: "
                                        + row.get("id"));
                    update(
                            db,
                            """
                            INSERT INTO plex_setting(source,source_id,listener,guid,rating,play_count,last_played,raw_data,item_type,skip_count,last_skipped,resume_offset,last_rated)
                            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_id)
                            DO UPDATE SET rating=excluded.rating,
                                play_count=CASE WHEN plex_setting.play_count>coalesce(excluded.play_count,-1)
                                    THEN plex_setting.play_count ELSE excluded.play_count END,
                                last_played=CASE WHEN plex_setting.last_played>coalesce(excluded.last_played,-1)
                                    THEN plex_setting.last_played ELSE excluded.last_played END,
                                raw_data=excluded.raw_data,item_type=excluded.item_type,
                                skip_count=CASE WHEN plex_setting.skip_count>coalesce(excluded.skip_count,-1) THEN plex_setting.skip_count ELSE excluded.skip_count END,
                                last_skipped=excluded.last_skipped,resume_offset=excluded.resume_offset,last_rated=excluded.last_rated
                            """,
                            mapping.source(),
                            row.get("id"),
                            user,
                            row.get("guid"),
                            row.get("rating"),
                            row.get("view_count"),
                            timestamp(row.get("last_viewed_at")),
                            json(row),
                            type,
                            row.get("skip_count"),
                            timestamp(row.get("last_skipped_at")),
                            row.get("view_offset"),
                            timestamp(row.get("last_rated_at")));
                });
    }

    private void importCatalog(Connection plex, Connection db) throws SQLException {
        each(
                plex,
                """
                SELECT m.*,p.title AS parent_title,g.title AS grandparent_title
                FROM metadata_items m LEFT JOIN metadata_items p ON p.id=m.parent_id
                LEFT JOIN metadata_items g ON g.id=p.parent_id
                WHERE m.metadata_type IN(8,9,10) AND
                """
                        + sectionFilter("m.library_section_id"),
                row -> {
                    int type = ((Number) row.get("metadata_type")).intValue();
                    Object artist =
                            type == 8
                                    ? row.get("title")
                                    : type == 9
                                            ? row.get("parent_title")
                                            : row.get("grandparent_title");
                    Object album =
                            type == 9
                                    ? row.get("title")
                                    : type == 10 ? row.get("parent_title") : null;
                    Object year = row.get("year");
                    if (year == null) year = releaseYear(row.get("originally_available_at"));
                    update(
                            db,
                            """
                            INSERT INTO plex_music_item(source,source_id,guid,item_type,section_id,artist,album,title,release_year,duration,raw_data)
                            VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_id) DO UPDATE SET
                            guid=excluded.guid,item_type=excluded.item_type,section_id=excluded.section_id,artist=excluded.artist,
                            album=excluded.album,title=excluded.title,release_year=excluded.release_year,duration=excluded.duration,raw_data=excluded.raw_data
                            """,
                            mapping.source(),
                            row.get("id"),
                            row.get("guid"),
                            type,
                            row.get("library_section_id"),
                            artist,
                            album,
                            row.get("title"),
                            year,
                            row.get("duration"),
                            json(row));
                    count("catalog", "musicItems");
                });
    }

    private static Integer releaseYear(Object value) {
        if (value == null) return null;
        String text = value.toString();
        if (text.matches("\\d{4}-.*")) return Integer.valueOf(text.substring(0, 4));
        Long date = timestamp(value);
        return date == null ? null : Instant.ofEpochMilli(date).atZone(ZoneOffset.UTC).getYear();
    }

    private void importActivity(Connection plex, Connection db) throws SQLException {
        if (!table(plex, "statistics_media")) return;
        each(
                plex,
                "SELECT * FROM statistics_media WHERE metadata_type=10",
                row -> {
                    String user = listener(row.get("account_id"), "activitySummaries");
                    if (user == null) return;
                    update(
                            db,
                            """
                            INSERT INTO plex_activity(source,source_id,listener,device_id,timespan,at,play_count,duration,raw_data)
                            VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_id) DO UPDATE SET
                            play_count=excluded.play_count,duration=excluded.duration,raw_data=excluded.raw_data
                            """,
                            mapping.source(),
                            row.get("id"),
                            user,
                            Objects.toString(row.get("device_id"), null),
                            row.get("timespan"),
                            timestamp(row.get("at")),
                            row.get("count"),
                            row.get("duration"),
                            json(row));
                    count(user, "activitySummaries");
                });
    }

    private void importPlaylists(Connection plex, Connection db) throws SQLException {
        if (!table(plex, "metadata_item_accounts") || !table(plex, "play_queue_generators")) return;
        each(
                plex,
                """
                SELECT m.*,a.account_id FROM metadata_items m JOIN metadata_item_accounts a ON a.metadata_item_id=m.id
                WHERE m.metadata_type=15
                """,
                list -> {
                    String user = listener(list.get("account_id"), "playlists");
                    if (user == null) return;
                    var entries =
                            rows(
                                    plex,
                                    """
                                    SELECT p.*,m.guid,m.title,m.metadata_type\
                                    """
                                            + (mapping.sections() == null
                                                    ? ""
                                                    : ",m.library_section_id")
                                            + """
                                             FROM play_queue_generators p
                                            LEFT JOIN metadata_items m ON m.id=p.metadata_item_id WHERE p.playlist_id=? ORDER BY p."order",p.id
                                            """,
                                    list.get("id"));
                    if (entries.stream()
                            .anyMatch(r ->
                                    r.containsKey("metadata_type")
                                            && ((Number) r.get("metadata_type")).intValue()
                                                    != 10)) {
                        count(user, "nonTrackPlaylists");
                        return;
                    }
                    if (mapping.sections() != null
                            && entries.stream()
                                    .anyMatch(r ->
                                            r.get("library_section_id") instanceof Number section
                                                    && !mapping.sections()
                                                            .contains(section.longValue()))) {
                        count(user, "excludedMixedPlaylists");
                        return;
                    }
                    String id =
                            UUID.nameUUIDFromBytes(
                                            json(List.of(mapping.source(), list.get("id"), user))
                                                    .getBytes(StandardCharsets.UTF_8))
                                    .toString();
                    Instant now = Instant.now();
                    Long created = timestamp(list.get("created_at"));
                    Long changed = timestamp(list.get("updated_at"));
                    update(
                            db,
                            """
                            INSERT INTO plex_playlist VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id)
                            DO UPDATE SET title=excluded.title,definition=excluded.definition,changed=excluded.changed
                            """,
                            id,
                            mapping.source(),
                            list.get("id"),
                            user,
                            Objects.toString(list.get("title"), "Untitled"),
                            json(list),
                            created == null
                                    ? now.toString()
                                    : Instant.ofEpochMilli(created).toString(),
                            changed == null
                                    ? now.toString()
                                    : Instant.ofEpochMilli(changed).toString());
                    update(db, "DELETE FROM plex_entry WHERE playlist_id=?", id);
                    int position = 0;
                    for (var entry : entries) {
                        update(
                                db,
                                "INSERT INTO plex_entry VALUES(?,?,?,?,?,?)",
                                id,
                                ++position,
                                entry.get("guid"),
                                entry.get("title"),
                                entry.get("metadata_item_id"),
                                json(entry));
                        if (!linked.contains(entry.get("guid")))
                            count(user, "unlinkedPlaylistEntries");
                    }
                    count(user, "playlists");
                });
    }

    private interface RowConsumer {
        void accept(Map<String, Object> row) throws SQLException;
    }

    private static void each(Connection db, String sql, RowConsumer consumer) throws SQLException {
        try (var s = db.createStatement();
                var r = s.executeQuery(sql)) {
            var meta = r.getMetaData();
            while (r.next()) {
                var row = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    Object value = r.getObject(i);
                    if (value != null) row.put(meta.getColumnLabel(i), value);
                }
                consumer.accept(row);
            }
        }
    }

    private static Long timestamp(Object value) {
        if (value == null) return null;
        String text = value.toString().strip();
        if (text.matches("-?\\d+")) {
            long number = Long.parseLong(text);
            return Math.abs(number) < 100_000_000_000L ? number * 1000 : number;
        }
        try {
            return Instant.parse(text.replace(' ', 'T')).toEpochMilli();
        } catch (java.time.format.DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(text.replace(' ', 'T'))
                        .toInstant(ZoneOffset.UTC)
                        .toEpochMilli();
            } catch (java.time.format.DateTimeParseException invalid) {
                return null; // Preserve the original value in raw_data, without inventing a year.
            }
        }
    }

    static String json(Object obj) throws SQLException {
        try {
            return Responses.JSON.writeValueAsString(obj);
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot preserve Plex record", e);
        }
    }
}
