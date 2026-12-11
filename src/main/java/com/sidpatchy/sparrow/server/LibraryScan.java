package com.sidpatchy.sparrow.server;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ConcurrentHashMap;

final class LibraryScan {
    private final Database db;
    private final AtomicBoolean scanning = new AtomicBoolean();
    private volatile Thread worker;
    private volatile String phase = "Ready to scan";
    private volatile String operation = "scan";
    private volatile String current = "";
    private volatile long startedAt, finishedAt, updatedAt;
    private long savedAt;
    private volatile int discovered, completed, unchanged, failed;
    private volatile int phaseCompleted, phaseTotal;
    private volatile int metadataChecked;
    private volatile OnlineMetadata.ArtworkSummary artworkSummary;
    private final Map<Path, String> activeFiles = new ConcurrentHashMap<>();
    private final List<Issue> issues = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Set<OnlineMetadata.SourceLink> artworkLinks = new java.util.concurrent.CopyOnWriteArraySet<>();
    record Issue(String phase, String path, String reason) {}

    LibraryScan(Database db) throws SQLException {
        this.db = db;
        var saved = db.read(c -> Database.rows(c, "SELECT payload FROM scan_report WHERE id=1"));
        if (!saved.isEmpty()) {
            try {
                var report = Responses.JSON.readTree((String) saved.getFirst().get("payload"));
                phase = report.path("scanning").asBoolean() ? "Interrupted" : report.path("phase").asText();
                operation = report.path("operation").asText("scan");
                metadataChecked = report.path("metadataChecked").asInt();
                startedAt = report.path("startedAt").asLong();
                finishedAt = report.path("finishedAt").asLong();
                updatedAt = report.path("updatedAt").asLong();
                if (finishedAt == 0) finishedAt = updatedAt;
                current = report.path("currentPath").asText();
                discovered = report.path("discovered").asInt();
                completed = report.path("completed").asInt();
                unchanged = report.path("unchanged").asInt();
                failed = report.path("failed").asInt();
                phaseCompleted = report.path("phaseCompleted").asInt();
                phaseTotal = report.path("phaseTotal").asInt();
                for (var item : report.path("issues"))
                    issues.add(Responses.JSON.treeToValue(item, Issue.class));
                for (var item : report.path("artworkLinks"))
                    artworkLinks.add(Responses.JSON.treeToValue(item, OnlineMetadata.SourceLink.class));
                if (report.hasNonNull("artworkSummary")) artworkSummary = Responses.JSON.treeToValue(
                        report.get("artworkSummary"), OnlineMetadata.ArtworkSummary.class);
            } catch (IOException e) {
                throw new SQLException("Cannot read last scan report", e);
            }
        }
    }

    private List<String> roots() throws java.sql.SQLException {
        return db.read(c -> {
            var rows = Database.rows(c, "SELECT value FROM server_setting WHERE name='musicRoots'");
            if (rows.isEmpty()) {
                String configured = System.getenv("SPARROW_MUSIC_ROOTS");
                return configured == null ? List.of() :
                        Arrays.stream(configured.split(java.io.File.pathSeparator))
                                .filter(root -> !root.isBlank()).toList();
            }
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
                        false));
    }

    Map<String, ?> setRoots(List<String> requested) throws java.sql.SQLException {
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
        return Map.of("scanStatus", statusFields());
    }

    private LinkedHashMap<String, Object> statusFields() throws SQLException {
        long tracks = db.read(c ->
                                ((Number)
                                                Database.one(
                                                                c,
                                                                "SELECT count(*) AS n FROM track"
                                                                        + " WHERE available=1")
                                                        .get("n"))
                                        .longValue());
        var result = snapshot();
        result.put("count", tracks);
        return result;
    }

    private synchronized LinkedHashMap<String, Object> snapshot() {
        var result = new LinkedHashMap<String, Object>();
        result.put("scanning", scanning.get());
        result.put("phase", phase);
        result.put("operation", operation);
        result.put("metadataChecked", metadataChecked);
        result.put("startedAt", startedAt);
        result.put("finishedAt", finishedAt);
        result.put("updatedAt", updatedAt);
        result.put("discovered", discovered);
        result.put("completed", completed);
        result.put("unchanged", unchanged);
        result.put("failed", failed);
        result.put("phaseCompleted", phaseCompleted);
        result.put("phaseTotal", phaseTotal);
        result.put("issueCount", issues.size());
        if (!artworkLinks.isEmpty())
            result.put("artworkLinks", artworkLinks.stream()
                    .map(link -> Map.of("label", link.label(), "url", link.url())).toList());
        if (artworkSummary != null) {
            var summary = artworkSummary;
            result.put("artworkSummary", Map.of("found", summary.found(), "needsChoice", summary.needsChoice(),
                    "noImage", summary.noImage(), "unavailable", summary.unavailable()));
        }
        if (!issues.isEmpty()) result.put("error", issues.size() + " scan issues");
        return result;
    }

    synchronized Map<String, ?> report() throws SQLException {
        var result = statusFields();
        result.put("currentPath", current);
        result.put("issues", List.copyOf(issues));
        return Map.of("scanStatus", result);
    }

    private synchronized void saveReport() throws SQLException {
        updatedAt = System.currentTimeMillis();
        savedAt = updatedAt;
        var report = snapshot();
        report.put("currentPath", current);
        report.put("issues", List.copyOf(issues));
        db.write(c -> {
            Database.update(c, "INSERT INTO scan_report(id,payload) VALUES(1,?)"
                    + " ON CONFLICT(id) DO UPDATE SET payload=excluded.payload", PlexImport.json(report));
            return null;
        });
    }

    private void reset() {
        operation = "scan";
        metadataChecked = 0;
        phase = "Discovering music";
        current = "";
        startedAt = updatedAt = System.currentTimeMillis();
        finishedAt = 0;
        discovered = completed = unchanged = failed = 0;
        phaseCompleted = phaseTotal = 0;
        issues.clear();
        artworkLinks.clear();
        artworkSummary = null;
        activeFiles.clear();
    }

    synchronized Map<String, ?> start() throws SQLException {
        return start(false);
    }

    synchronized Map<String, ?> start(boolean full) throws SQLException {
        if (scanning.compareAndSet(false, true)) {
            reset();
            worker = Thread.startVirtualThread(() -> db.background.run(() -> run(full)));
        }
        return status();
    }

    boolean isScanning() {
        return scanning.get();
    }

    synchronized Map<String, ?> enrich(String scope, String id, boolean artworkOnly, URI bandcamp)
            throws java.sql.SQLException {
        if (!scanning.compareAndSet(false, true))
            throw new Server.ApiError(10, "A library scan or metadata refresh is already running");
        reset();
        operation = "metadata";
        phase = "Preparing metadata refresh";
        worker =
                Thread.startVirtualThread(() -> db.background.run(() -> {
                    try {
                        saveReport();
                     new OnlineMetadata(db).refresh(scope, id, artworkOnly, bandcamp, this::metadataProgress,
                             this::issue, artworkLinks::add, summary -> artworkSummary = summary);
                        phase = issues.isEmpty() ? "Completed" : "Completed with issues";
                    } catch (InterruptedException e) {
                        phase = "Interrupted";
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        issue(id == null ? "Library" : id, e);
                        phase = "Failed";
                        org.slf4j.LoggerFactory.getLogger(LibraryScan.class)
                                .warn("Online metadata refresh failed", e);
                    } finally {
                        finish();
                    }
                }));
        return status();
    }

    private synchronized void activity(String path) {
        current = path;
        updatedAt = System.currentTimeMillis();
        if (updatedAt - savedAt >= 5000) {
            try {
                saveReport();
            } catch (SQLException e) {
                org.slf4j.LoggerFactory.getLogger(LibraryScan.class).warn("Cannot checkpoint scan progress", e);
            }
        }
    }

    private synchronized void metadataProgress(OnlineMetadata.Progress progress) {
        boolean changedPhase = !phase.equals(progress.phase());
        phase = progress.phase();
        phaseCompleted = progress.completed();
        phaseTotal = progress.total();
        metadataChecked = progress.checked();
        current = progress.current();
        if (changedPhase) {
            try {
                saveReport();
            } catch (SQLException e) {
                org.slf4j.LoggerFactory.getLogger(LibraryScan.class).warn("Cannot checkpoint metadata progress", e);
            }
        } else activity(current);
    }

    private void issue(String path, Exception e) {
        issues.add(new Issue(phase, path, Objects.toString(e.getMessage(), e.getClass().getSimpleName())));
        org.slf4j.LoggerFactory.getLogger(LibraryScan.class).warn("Scan issue for {}", path, e);
    }

    private synchronized void finish() {
        finishedAt = System.currentTimeMillis();
        scanning.set(false);
        try {
            saveReport();
        } catch (SQLException e) {
            org.slf4j.LoggerFactory.getLogger(LibraryScan.class).warn("Cannot save scan report", e);
        }
    }

    private void run(boolean full) {
        try {
            saveReport();
            var folders = new LinkedHashSet<Path>();
            var registeredFolders = new HashSet<Path>();
            var registered =
                    db.read(c -> Database.rows(c, "SELECT id,folder FROM edition ORDER BY folder"));
            for (var row : registered) {
                BackgroundWork.checkpoint();
                Path dir = Path.of((String) row.get("folder"));
                if (Files.isDirectory(dir)) {
                    folders.add(dir);
                    registeredFolders.add(dir);
                }
                else issue(dir.toString(), new IOException("Previously imported directory is unavailable"));
                // An absent directory may be an unmounted remote library. Do not retire it
                // automatically.
            }
            for (String root : roots()) {
                try {
                    Path base = Path.of(root).toRealPath();
                    Files.walkFileTree(base, new SimpleFileVisitor<>() {
                        @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!discoveryCheckpoint()) return FileVisitResult.TERMINATE;
                            activity(dir.toString());
                            return Thread.currentThread().isInterrupted() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
                            if (!discoveryCheckpoint()) return FileVisitResult.TERMINATE;
                            if (!attrs.isRegularFile() || !EditionImporter.supported(path))
                                return FileVisitResult.CONTINUE;
                        Path folder = path.getParent();
                        if (!folder.equals(base)
                                && folder.getFileName()
                                        .toString()
                                        .toLowerCase(Locale.ROOT)
                                        .matches("(cd|disc|disk)[ _.-]*\\d+.*"))
                            folder = folder.getParent();
                            Path candidate = folder;
                            if (folders.stream().noneMatch(candidate::startsWith)) folders.add(folder);
                            discovered = folders.size();
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFileFailed(Path path, IOException error) {
                            issue(path.toString(), error);
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException e) {
                    issue(root, e);
                }
            }
            BackgroundWork.checkpoint();
            discovered = folders.size();
            phase = "Indexing albums";
            var checkpoints = db.read(c -> Database.rows(c, "SELECT folder,fingerprint FROM scan_checkpoint"));
            var signatures = new HashMap<String, String>();
            for (var row : checkpoints) signatures.put((String) row.get("folder"), (String) row.get("fingerprint"));
            Recognition provider = Recognition.configured(db);
            int workers = ScanSettings.get(db).workers();
            if (folders.stream().anyMatch(folder -> folders.stream()
                    .anyMatch(other -> !folder.equals(other) && folder.startsWith(other)))) workers = 1;
            try (var pool = Executors.newFixedThreadPool(workers,
                    Thread.ofPlatform().name("sparrow-scan-", 0).priority(Thread.MIN_PRIORITY).factory())) {
                var results = new ExecutorCompletionService<ScanResult>(pool);
                for (Path folder : folders)
                    results.submit(() -> db.background.call(() -> scanFolder(folder,
                            !full && registeredFolders.contains(folder) ? signatures.get(folder.toString()) : null,
                            provider)));
                try {
                    for (int i = 0; i < folders.size(); i++) {
                        switch (results.take().get()) {
                            case UNCHANGED -> unchanged++;
                            case FAILED -> failed++;
                            case IMPORTED -> {}
                        }
                        completed++;
                        activity(current);
                    }
                } catch (InterruptedException e) {
                    pool.shutdownNow();
                    throw e;
                } catch (java.util.concurrent.ExecutionException e) {
                    pool.shutdownNow();
                    throw e;
                }
            }
            phase = "Generating waveforms";
            saveReport();
            Waveforms.backfill(db, null, this::activity, (done, total) -> {
                phaseCompleted = done;
                phaseTotal = total;
            }, this::issue);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (ScanSettings.get(db).onlineMetadata()) {
                try {
                    phase = "Refreshing online metadata";
                    phaseCompleted = phaseTotal = 0;
                    saveReport();
                    new OnlineMetadata(db).refresh(null, null, this::metadataProgress, this::issue);
                } catch (Exception e) {
                    issue("Library", e);
                }
            }
            phase = issues.isEmpty() ? "Completed" : "Completed with issues";
        } catch (InterruptedException e) {
            phase = "Interrupted";
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            phase = "Failed";
            issue(current, e);
        } finally {
            finish();
        }
    }

    private enum ScanResult { IMPORTED, UNCHANGED, FAILED }

    private static boolean discoveryCheckpoint() {
        try {
            BackgroundWork.checkpoint();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private ScanResult scanFolder(Path folder, String previous, Recognition provider) throws InterruptedException {
        try {
            BackgroundWork.checkpoint();
            progress(folder, folder);
            String signature = fingerprint(folder);
            if (signature.equals(previous)) return ScanResult.UNCHANGED;
            BackgroundWork.checkpoint();
            db.write(c -> {
                Database.update(c, "DELETE FROM scan_checkpoint WHERE folder=?", folder.toString());
                return null;
            });
            EditionImporter.scan(db, folder, null, null, false, provider, false,
                    path -> progress(folder, path), (path, warning) -> issue(path.toString(), warning));
            if (signature.equals(fingerprint(folder))) {
                BackgroundWork.checkpoint();
                db.write(c -> {
                    Database.update(c, "INSERT INTO scan_checkpoint VALUES(?,?)"
                            + " ON CONFLICT(folder) DO UPDATE SET fingerprint=excluded.fingerprint",
                            folder.toString(), signature);
                    return null;
                });
            } else {
                issue(folder.toString(), new IOException("Files changed during scan; retry this folder"));
                return ScanResult.FAILED;
            }
            return ScanResult.IMPORTED;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            issue(folder.toString(), e);
            return ScanResult.FAILED;
        } finally {
            activeFiles.remove(folder);
        }
    }

    private void progress(Path folder, Path file) {
        activeFiles.put(folder, file.toString());
        activity(String.join("\n", activeFiles.values()));
    }

    private static String fingerprint(Path folder) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var paths = Files.walk(folder)) {
            for (Path path : paths.sorted().toList()) {
                BackgroundWork.checkpoint();
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                String value = path + "\0" + attrs.size() + "\0" + attrs.lastModifiedTime() + "\0";
                digest.update(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        // Artist portraits can live above the album directory.
        for (Path parent = folder.getParent(); parent != null; parent = parent.getParent())
            for (String name : List.of("artist.jpg", "artist.jpeg", "artist.png")) {
                Path path = parent.resolve(name);
                if (Files.exists(path)) {
                    var attrs = Files.readAttributes(path, BasicFileAttributes.class);
                    digest.update((path + "\0" + attrs.size() + "\0" + attrs.lastModifiedTime() + "\0")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        return HexFormat.of().formatHex(digest.digest());
    }

    void stop() {
        BackgroundWork.stop(worker);
    }
}
