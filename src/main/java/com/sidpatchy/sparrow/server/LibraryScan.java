package com.sidpatchy.sparrow.server;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class LibraryScan {
    private final Database db;
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final AtomicLong count = new AtomicLong();
    private volatile String failure;
    private volatile Thread worker;

    LibraryScan(Database db) {
        this.db = db;
    }

    private List<String> roots() throws java.sql.SQLException {
        String configured = System.getenv("SPARROW_MUSIC_ROOTS");
        if (configured != null)
            return Arrays.stream(configured.split(java.io.File.pathSeparator))
                    .filter(root -> !root.isBlank())
                    .toList();
        return db.read(c -> {
            var rows = Database.rows(c, "SELECT value FROM server_setting WHERE name='musicRoots'");
            if (rows.isEmpty()) return List.of();
            try {
                return Responses.JSON.readValue(
                        (String) rows.getFirst().get("value"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            } catch (java.io.IOException e) {
                throw new java.sql.SQLException("Invalid stored library roots", e);
            }
        });
    }

    Map<String, ?> settings() throws java.sql.SQLException {
        return Map.of(
                "librarySettings",
                Map.of(
                        "roots",
                        roots(),
                        "operatorManaged",
                        System.getenv("SPARROW_MUSIC_ROOTS") != null));
    }

    Map<String, ?> setRoots(List<String> requested) throws java.sql.SQLException {
        if (System.getenv("SPARROW_MUSIC_ROOTS") != null)
            throw new Server.ApiError(50, "Library roots are managed by the server environment");
        var roots = new LinkedHashSet<String>();
        for (String root : requested) {
            try {
                Path path = Path.of(root);
                if (!path.isAbsolute() || !Files.isDirectory(path) || !Files.isReadable(path))
                    throw new Server.ApiError(
                            10, "Each library root must be a readable absolute directory");
                roots.add(path.toRealPath().toString());
            } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
                throw new Server.ApiError(10, "Invalid library root");
            }
        }
        db.write(c -> {
            Database.update(
                    c,
                    """
                    INSERT INTO server_setting(name,value) VALUES('musicRoots',?)
                    ON CONFLICT(name) DO UPDATE SET value=excluded.value
                    """,
                    PlexImport.json(roots));
            return null;
        });
        return settings();
    }

    Map<String, ?> status() throws java.sql.SQLException {
        long tracks =
                scanning.get()
                        ? count.get()
                        : db.read(c ->
                                ((Number)
                                                Database.one(
                                                                c,
                                                                "SELECT count(*) AS n FROM track"
                                                                        + " WHERE available=1")
                                                        .get("n"))
                                        .longValue());
        var result = new LinkedHashMap<String, Object>();
        result.put("scanning", scanning.get());
        result.put("count", tracks);
        if (failure != null) result.put("error", failure);
        return Map.of("scanStatus", result);
    }

    synchronized Map<String, ?> start() throws java.sql.SQLException {
        if (scanning.compareAndSet(false, true)) {
            count.set(0);
            failure = null;
            worker = Thread.startVirtualThread(this::run);
        }
        return status();
    }

    synchronized Map<String, ?> enrich(String scope, String id) throws java.sql.SQLException {
        if (!scanning.compareAndSet(false, true))
            throw new Server.ApiError(10, "A library scan or metadata refresh is already running");
        count.set(0);
        failure = null;
        worker =
                Thread.startVirtualThread(() -> {
                    try {
                        new OnlineMetadata(db).refresh(scope, id);
                    } catch (Exception e) {
                        failure = "Online metadata refresh incomplete; see server log";
                        org.slf4j.LoggerFactory.getLogger(LibraryScan.class)
                                .warn("Online metadata refresh failed", e);
                    } finally {
                        scanning.set(false);
                    }
                });
        return status();
    }

    private void run() {
        try {
            var folders = new LinkedHashSet<Path>();
            var registered =
                    db.read(c -> Database.rows(c, "SELECT id,folder FROM edition ORDER BY folder"));
            for (var row : registered) {
                Path dir = Path.of((String) row.get("folder"));
                if (Files.isDirectory(dir)) folders.add(dir);
                // An absent directory may be an unmounted remote library. Do not retire it
                // automatically.
            }
            for (String root : roots()) {
                Path base = Path.of(root).toRealPath();
                try (var files = Files.walk(base)) {
                    for (Path path :
                            files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                                    .filter(EditionImporter::supported)
                                    .toList()) {
                        Path folder = path.getParent();
                        if (!folder.equals(base)
                                && folder.getFileName()
                                        .toString()
                                        .toLowerCase(Locale.ROOT)
                                        .matches("(cd|disc|disk)[ _.-]*\\d+.*"))
                            folder = folder.getParent();
                        Path candidate = folder;
                        if (folders.stream().noneMatch(candidate::startsWith)) folders.add(folder);
                    }
                }
            }
            for (Path folder : folders) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    String id = EditionImporter.scan(db, folder, null);
                    count.addAndGet(
                            db.read(c ->
                                    ((Number)
                                                    Database.one(
                                                                    c,
                                                                    "SELECT count(*) AS n FROM"
                                                                            + " track WHERE"
                                                                            + " edition_id=? AND"
                                                                            + " available=1",
                                                                    id)
                                                            .get("n"))
                                            .longValue()));
                } catch (Exception e) {
                    failure = "One or more album directories could not be scanned; see server log";
                    org.slf4j.LoggerFactory.getLogger(LibraryScan.class)
                            .warn("Scan failed for {}", folder, e);
                }
            }
            if (!Boolean.parseBoolean(System.getenv("SPARROW_OFFLINE"))) {
                try {
                    new OnlineMetadata(db).refresh(null, null);
                } catch (Exception e) {
                    failure = "Online metadata refresh incomplete; see server log";
                    org.slf4j.LoggerFactory.getLogger(LibraryScan.class)
                            .warn("Online metadata refresh failed", e);
                }
            }
        } catch (Exception e) {
            failure = "Library scan failed; see server log";
            org.slf4j.LoggerFactory.getLogger(LibraryScan.class).warn("Library scan failed", e);
        } finally {
            scanning.set(false);
        }
    }

    void stop() {
        if (worker != null) worker.interrupt();
    }
}
