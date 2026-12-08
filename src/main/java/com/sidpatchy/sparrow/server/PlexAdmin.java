package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Administrator-owned, staged snapshot, dry-run report, and explicit commit. */
final class PlexAdmin implements AutoCloseable {
    record Archive(Path path, String checksum, String filename, long bytes) {}

    private final Database db;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private static final class Session {
        final String id = UUID.randomUUID().toString();
        final String owner, source;
        final Archive archive;
        final Map<String, ?> inventory;
        volatile String state = "inspected";
        volatile String error;
        volatile Object report;
        PlexImport.Mapping mapping;
        long revision;
        Thread worker;

        Session(String owner, String source, Archive archive, Map<String, ?> inventory) {
            this.owner = owner;
            this.source = source;
            this.archive = archive;
            this.inventory = inventory;
        }

        synchronized Map<String, ?> status() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id);
            result.put("state", state);
            result.put("checksum", archive.checksum());
            result.put("bytes", archive.bytes());
            result.put("filename", archive.filename());
            result.put("inventory", inventory);
            if (report != null) result.put("report", report);
            if (error != null) result.put("error", error);
            return Map.of("plexImport", result);
        }
    }

    PlexAdmin(Database db) {
        this.db = db;
    }

    Map<String, ?> handle(String method, String user, Context ctx) throws Exception {
        if (!method.equals("getSparrowPlexImport")) MetadataEditor.requirePost(ctx);
        if (method.equals("inspectSparrowPlexImport"))
            return inspect(user, required(ctx, "path"), required(ctx, "source"));
        if (method.equals("uploadSparrowPlexImport")) return upload(user, ctx);
        var session = sessions.get(required(ctx, "id"));
        if (session == null || !session.owner.equals(user))
            throw new Missing("Plex import session not found");
        synchronized (session) {
            switch (method) {
                case "getSparrowPlexImport" -> {
                    return session.status();
                }
                case "cancelSparrowPlexImport" -> {
                    if (session.state.equals("previewing") || session.state.equals("importing"))
                        throw new ApiError(10, "Import is running");
                    sessions.remove(session.id);
                    discard(session.archive);
                    return Map.of();
                }
                case "previewSparrowPlexImport" -> {
                    if (session.state.equals("previewing")
                            || session.state.equals("importing")
                            || session.state.equals("imported"))
                        throw new ApiError(10, "Import is not ready for preview");
                    var mapping =
                            Responses.JSON.readValue(
                                    required(ctx, "mapping"), PlexImport.Mapping.class);
                    if (!session.source.equals(mapping.source())
                            || mapping.sections() == null
                            || mapping.sections().isEmpty()
                            || mapping.users() == null
                            || mapping.users().isEmpty())
                        throw new ApiError(10, "Select libraries and map at least one account");
                    try (var plex = PlexImport.openSnapshot(session.archive.path())) {
                        var ids = new HashSet<Long>();
                        for (var row :
                                rows(plex, "SELECT id FROM library_sections WHERE section_type=8"))
                            ids.add(((Number) row.get("id")).longValue());
                        if (!ids.containsAll(mapping.sections()))
                            throw new ApiError(10, "Choose music-schema library sections");
                    }
                    session.mapping = mapping;
                    session.revision = revision();
                    start(session, true);
                }
                case "commitSparrowPlexImport" -> {
                    if (session.state.equals("imported")) return session.status();
                    if (!session.state.equals("previewed"))
                        throw new ApiError(10, "Preview the import before confirming");
                    if (session.revision != revision())
                        throw new ApiError(10, "Catalog changed; preview again");
                    start(session, false);
                }
                default -> throw new ApiError(10, "Unknown Plex import action");
            }
            return session.status();
        }
    }

    private long revision() throws SQLException {
        return db.read(c ->
                ((Number) one(c, "SELECT revision FROM catalog_state").get("revision"))
                        .longValue());
    }

    private void reserve(String user) throws IOException {
        // Reclaim abandoned, finished sessions before allowing another staged copy.
        for (var s : List.copyOf(sessions.values()))
            if (s.owner.equals(user) && !Set.of("previewing", "importing").contains(s.state)) {
                sessions.remove(s.id);
                discard(s.archive);
            }
        if (sessions.size() >= 4) throw new ApiError(10, "Too many active Plex import sessions");
    }

    private synchronized Map<String, ?> upload(String user, Context ctx) throws Exception {
        String source = required(ctx, "source");
        String filename = required(ctx, "filename");
        if (filename.length() > 255 || filename.contains("/") || filename.contains("\\"))
            throw new ApiError(10, "Invalid snapshot filename");
        if (!"application/octet-stream".equals(ctx.contentType()))
            throw new ApiError(10, "Expected a standalone SQLite database");
        long limit = 8L * 1024 * 1024 * 1024;
        long length = ctx.req().getContentLengthLong();
        if (length > limit || length == 0)
            throw new ApiError(10, "Choose a snapshot no larger than 8 GiB");
        reserve(user);
        Path staged =
                Files.createTempDirectory(db.keyPath().getParent(), "plex-stage-")
                        .resolve("snapshot.sqlite");
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (var in = new DigestInputStream(ctx.req().getInputStream(), digest);
                    var out = Files.newOutputStream(staged)) {
                byte[] buffer = new byte[1024 * 1024];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    size += count;
                    if (size > limit) throw new ApiError(10, "Snapshot exceeds 8 GiB");
                    out.write(buffer, 0, count);
                }
            }
            if (size == 0 || (length >= 0 && size != length))
                throw new ApiError(10, "Incomplete snapshot upload");
            return inspectArchive(
                    user,
                    source,
                    new Archive(staged, HexFormat.of().formatHex(digest.digest()), filename, size));
        } catch (Exception e) {
            discard(staged);
            throw e;
        }
    }

    private synchronized Map<String, ?> inspect(String user, String path, String source)
            throws Exception {
        reserve(user);
        Path original = Path.of(path).toRealPath();
        if (!Files.isRegularFile(original) || Files.size(original) == 0)
            throw new ApiError(10, "Select a standalone Plex SQLite snapshot on the server");
        Path wal = Path.of(original + "-wal");
        if (Files.exists(wal) && Files.size(wal) > 0)
            throw new ApiError(
                    10,
                    "The source has an active WAL; create a consistent standalone backup first");
        Path directory = Files.createTempDirectory(db.keyPath().getParent(), "plex-stage-");
        Path staged = directory.resolve("snapshot.sqlite");
        try {
            var modified = Files.getLastModifiedTime(original);
            long size = Files.size(original);
            var digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(original), digest);
                    var out = Files.newOutputStream(staged)) {
                in.transferTo(out);
            }
            if (Files.size(staged) != size
                    || Files.size(original) != size
                    || (Files.exists(wal) && Files.size(wal) > 0)
                    || !modified.equals(Files.getLastModifiedTime(original)))
                throw new ApiError(10, "Source changed while copying");
            var archive =
                    new Archive(
                            staged,
                            HexFormat.of().formatHex(digest.digest()),
                            original.getFileName().toString(),
                            size);
            return inspectArchive(user, source, archive);
        } catch (Exception e) {
            discard(staged);
            throw e;
        }
    }

    private Map<String, ?> inspectArchive(String user, String source, Archive archive)
            throws Exception {
        Path staged = archive.path();
        var inventory = new LinkedHashMap<String, Object>(PlexImport.inventory(db, staged, source));
        try (var plex = PlexImport.openSnapshot(staged)) {
            try {
                if (!one(plex, "PRAGMA quick_check").values().iterator().next().equals("ok"))
                    throw new ApiError(10, "Plex database integrity check failed");
                inventory.put("integrity", "SQLite quick check passed");
            } catch (SQLException e) {
                if (!Objects.toString(e.getMessage(), "").contains("tokenizer")
                        && !Objects.toString(e.getMessage(), "").contains("collation")) throw e;
                inventory.put(
                        "integrity",
                        "Plex-specific tokenizer prevents full SQLite quick check; readable"
                                + " tables will be validated during preview.");
            }
            inventory.put(
                    "libraries",
                    rows(
                            plex,
                            """
                            SELECT l.id,l.name,l.section_type AS "sectionType",
                            (SELECT count(*) FROM metadata_items m WHERE m.library_section_id=l.id AND m.metadata_type=10) AS tracks,
                            (SELECT count(*) FROM metadata_item_views v WHERE v.library_section_id=l.id AND v.metadata_type=10) AS plays
                            FROM library_sections l WHERE section_type=8 ORDER BY l.name
                            """));
            inventory.put(
                    "unassignedPlays",
                    one(
                                    plex,
                                    "SELECT count(*) AS n FROM metadata_item_views WHERE"
                                            + " metadata_type=10 AND library_section_id IS NULL")
                            .get("n"));
            if (PlexImport.table(plex, "section_locations"))
                inventory.put(
                        "roots",
                        rows(
                                plex,
                                "SELECT library_section_id AS \"libraryId\",root_path AS path"
                                        + " FROM section_locations ORDER BY"
                                        + " library_section_id,id"));
            var tables = new ArrayList<Map<String, Object>>();
            for (var row :
                    rows(
                            plex,
                            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT"
                                    + " LIKE 'sqlite_%' ORDER BY name")) {
                String name = (String) row.get("name");
                var item = new LinkedHashMap<String, Object>();
                item.put("table", name);
                item.put(
                        "coverage",
                        switch (name) {
                            case "metadata_items" ->
                                    "Music identities, release years, durations and playlist"
                                            + " definitions; all original fields preserved";
                            case "metadata_item_views" ->
                                    "Track play events, account, GUID, names, date and release"
                                            + " year; all original fields preserved";
                            case "metadata_item_settings" ->
                                    "Play counters, ratings, skips, resume offsets and"
                                            + " timestamps; all original fields preserved";
                            case "statistics_media" ->
                                    "Track-type activity by device, time bucket, count and"
                                            + " duration; all original fields preserved";
                            case "metadata_item_accounts", "play_queue_generators" ->
                                    "Playlist ownership, order and definitions; all originals"
                                            + " preserved";
                            case "media_items", "media_parts" ->
                                    "Path and media matching; all originals preserved";
                            case "accounts", "library_sections", "section_locations" ->
                                    "Import selection and mapping; all originals preserved";
                            default -> "Preserved in full snapshot; not yet interpreted";
                        });
                try {
                    item.put(
                            "rows",
                            one(
                                            plex,
                                            "SELECT count(*) AS n FROM \""
                                                    + name.replace("\"", "\"\"")
                                                    + "\"")
                                    .get("n"));
                } catch (SQLException ignored) {
                }
                tables.add(item);
            }
            inventory.put("tables", tables);
        }
        var session = new Session(user, source, archive, inventory);
        sessions.put(session.id, session);
        return session.status();
    }

    private void start(Session s, boolean preview) {
        s.state = preview ? "previewing" : "importing";
        s.error = null;
        s.report = null;
        s.worker =
                Thread.startVirtualThread(() -> {
                    try {
                        var report =
                                new PlexImport(s.mapping)
                                        .run(db, s.archive.path(), preview, false, s.archive);
                        synchronized (s) {
                            s.report = report;
                            s.state = preview ? "previewed" : "imported";
                        }
                        if (!preview) discard(s.archive);
                    } catch (Exception e) {
                        s.error = Objects.toString(e.getMessage(), "Plex import failed");
                        s.state = "failed";
                    }
                });
    }

    static void saveArchive(Connection c, Archive archive, PlexImport.Mapping mapping)
            throws SQLException {
        var existing =
                rows(c, "SELECT source FROM plex_snapshot WHERE checksum=?", archive.checksum());
        if (!existing.isEmpty()) {
            if (!mapping.source().equals(existing.getFirst().get("source")))
                throw new SQLException(
                        "This snapshot was imported with a different source identifier");
            return;
        }
        update(
                c,
                "INSERT INTO plex_snapshot VALUES(?,?,?,?,?,?)",
                archive.checksum(),
                mapping.source(),
                archive.filename(),
                archive.bytes(),
                System.currentTimeMillis(),
                PlexImport.json(mapping));
        try (var in = Files.newInputStream(archive.path())) {
            int position = 0;
            byte[] data;
            while ((data = in.readNBytes(1024 * 1024)).length != 0)
                update(
                        c,
                        "INSERT INTO plex_snapshot_chunk VALUES(?,?,?)",
                        archive.checksum(),
                        position++,
                        data);
        } catch (IOException e) {
            throw new SQLException("Failed to preserve snapshot", e);
        }
    }

    static void exportArchive(Database db, String checksum, Path destination) throws Exception {
        if (Files.exists(destination)) throw new IOException("Destination already exists");
        var expected =
                db.read(c -> one(c, "SELECT bytes FROM plex_snapshot WHERE checksum=?", checksum));
        var digest = MessageDigest.getInstance("SHA-256");
        long size;
        boolean created = false;
        try {
            try (var out =
                    new DigestOutputStream(
                            Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW),
                            digest)) {
                created = true;
                size =
                        db.read(c -> {
                            long copied = 0;
                            try (var s =
                                    c.prepareStatement(
                                            "SELECT data FROM plex_snapshot_chunk WHERE checksum=?"
                                                    + " ORDER BY position")) {
                                s.setString(1, checksum);
                                s.setFetchSize(4);
                                try (var r = s.executeQuery()) {
                                    while (r.next()) {
                                        byte[] bytes = r.getBytes(1);
                                        out.write(bytes);
                                        copied += bytes.length;
                                    }
                                }
                            } catch (IOException e) {
                                throw new SQLException("Could not export archived snapshot", e);
                            }
                            return copied;
                        });
            }
            if (size != ((Number) expected.get("bytes")).longValue()
                    || !checksum.equals(HexFormat.of().formatHex(digest.digest())))
                throw new IOException("Archived snapshot checksum mismatch");
        } catch (Exception e) {
            if (created) Files.deleteIfExists(destination);
            throw e;
        }
    }

    private static void discard(Archive archive) {
        discard(archive.path());
    }

    private static void discard(Path staged) {
        try {
            // Only the server's own staged copy and SQLite sidecars are removed.
            for (String suffix : List.of("-wal", "-shm", "-journal", ""))
                Files.deleteIfExists(Path.of(staged + suffix));
            Files.deleteIfExists(staged.getParent());
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        for (var s : sessions.values())
            if (!Set.of("previewing", "importing").contains(s.state)) discard(s.archive);
    }
}
