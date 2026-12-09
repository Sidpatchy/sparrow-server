package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.sonic.AudioAnalyzer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.SonicAnalysisStore.ANALYSIS_VERSION;

/** Single CPU analysis worker. SQL owns the queue; decoding never holds a transaction. */
final class SonicBackfill implements AutoCloseable {
    private final Database db;
    private final java.util.function.BooleanSupplier scanning;
    private volatile Thread worker;
    private volatile String currentPath;
    private volatile String currentHash;
    private volatile String workerError;

    private record Job(String hash, List<Map<String, Object>> sources) {}

    SonicBackfill(Database db, java.util.function.BooleanSupplier scanning) {
        this.db = db;
        this.scanning = scanning;
    }

    synchronized void start() throws SQLException {
        if (worker != null && worker.isAlive()) return;
        if (!db.read(c -> EmbeddedSonic.enabled(c)
                && !EmbeddedSonic.setting(c, "sonic.paused"))) return;
        db.write(c -> {
            // A process restart may interrupt a decode. Reclaim unfinished work.
            update(c, "UPDATE sonic_job SET status='pending',updated=?"
                    + " WHERE version=? AND status='running'", System.currentTimeMillis(), ANALYSIS_VERSION);
            return null;
        });
        workerError = null;
        worker = Thread.startVirtualThread(() -> db.background.run(this::run));
    }

    synchronized Map<String, ?> enable(boolean enabled) throws SQLException {
        db.write(c -> {
            EmbeddedSonic.set(c, "sonic.enabled", enabled);
            return null;
        });
        if (enabled) start();
        else close();
        return status();
    }

    synchronized Map<String, ?> pause(boolean paused) throws SQLException {
        db.write(c -> {
            EmbeddedSonic.set(c, "sonic.paused", paused);
            return null;
        });
        if (paused) close();
        else start();
        return status();
    }

    synchronized Map<String, ?> retry() throws SQLException {
        db.write(c -> {
            update(c, """
                    UPDATE sonic_job SET status='pending',error=NULL,updated=?
                    WHERE version=? AND status='failed'
                    """, System.currentTimeMillis(), ANALYSIS_VERSION);
            return null;
        });
        start();
        return status();
    }

    Map<String, ?> status() throws SQLException {
        return db.read(c -> {
            var counts = one(c, """
                    WITH available AS (
                        SELECT DISTINCT audio_hash FROM track WHERE available=1 AND audio_hash IS NOT NULL
                    )
                    SELECT count(*) AS total,
                        coalesce(sum(CASE WHEN a.features IS NOT NULL THEN 1 ELSE 0 END),0) AS baseline,
                        coalesce(sum(CASE WHEN a.opening IS NOT NULL AND a.closing IS NOT NULL THEN 1 ELSE 0 END),0) AS completed,
                        coalesce(sum(CASE WHEN j.status='running' THEN 1 ELSE 0 END),0) AS running,
                        coalesce(sum(CASE WHEN j.status='failed' THEN 1 ELSE 0 END),0) AS failed
                    FROM available h
                    LEFT JOIN sonic_analysis a ON a.audio_hash=h.audio_hash AND a.version=?
                    LEFT JOIN sonic_job j ON j.audio_hash=h.audio_hash AND j.version=?
                    """, ANALYSIS_VERSION, ANALYSIS_VERSION);
            var result = new LinkedHashMap<String, Object>(counts);
            result.put("enabled", EmbeddedSonic.enabled(c));
            result.put("paused", EmbeddedSonic.setting(c, "sonic.paused"));
            result.put("active", worker != null && worker.isAlive());
            result.put("analysisVersion", ANALYSIS_VERSION);
            result.put("pending", ((Number) counts.get("total")).longValue()
                    - ((Number) counts.get("completed")).longValue()
                    - ((Number) counts.get("running")).longValue()
                    - ((Number) counts.get("failed")).longValue());
            result.put("unhashedTracks", one(c, """
                    SELECT count(*) AS n FROM track WHERE available=1 AND audio_hash IS NULL
                    """).get("n"));
            if (currentPath != null) result.put("currentPath", currentPath);
            if (currentHash != null) result.put("currentAudioHash", currentHash);
            if (workerError != null) result.put("workerError", workerError);
            return Map.of("sonicAnalysisStatus", result);
        });
    }

    Map<String, ?> failures(int limit, int offset) throws SQLException {
        return db.read(c -> Map.of("sonicAnalysisFailures", Map.of("failure", rows(c, """
                SELECT j.audio_hash AS "audioHash",j.version,j.attempts,j.error,j.updated,
                    (SELECT min(t.path) FROM track t WHERE t.audio_hash=j.audio_hash AND t.available=1) AS path
                FROM sonic_job j WHERE version=? AND status='failed'
                ORDER BY updated DESC,audio_hash LIMIT ? OFFSET ?
                """, ANALYSIS_VERSION, limit, offset))));
    }

    private static void enqueue(Connection c) throws SQLException {
        update(c, """
                INSERT INTO sonic_job(audio_hash,version,status,attempts,updated)
                SELECT DISTINCT t.audio_hash,?,'pending',0,?
                FROM track t LEFT JOIN sonic_analysis a ON a.audio_hash=t.audio_hash AND a.version=?
                WHERE t.available=1 AND t.audio_hash IS NOT NULL
                    AND (a.opening IS NULL OR a.closing IS NULL)
                ON CONFLICT(audio_hash,version) DO NOTHING
                """, ANALYSIS_VERSION, System.currentTimeMillis(), ANALYSIS_VERSION);
    }

    private Job claim(Connection c) throws SQLException {
        var jobs = rows(c, """
                SELECT j.audio_hash FROM sonic_job j
                WHERE j.version=? AND j.status='pending'
                    AND EXISTS(SELECT 1 FROM track t WHERE t.audio_hash=j.audio_hash AND t.available=1)
                ORDER BY j.updated,j.audio_hash LIMIT 1
                """, ANALYSIS_VERSION);
        if (jobs.isEmpty()) return null;
        String hash = (String) jobs.getFirst().get("audio_hash");
        update(c, """
                UPDATE sonic_job SET status='running',attempts=attempts+1,error=NULL,updated=?
                WHERE audio_hash=? AND version=?
                """, System.currentTimeMillis(), hash, ANALYSIS_VERSION);
        return new Job(hash, rows(c, """
                SELECT id,path,sha256,bytes FROM track WHERE audio_hash=? AND available=1 ORDER BY id
                """, hash));
    }

    private void run() {
        long revision = -1;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                // Indexing already has its own workers. Resume analysis automatically when it finishes.
                if (scanning.getAsBoolean()) {
                    Thread.sleep(500);
                    continue;
                }
                BackgroundWork.checkpoint();
                if (scanning.getAsBoolean()) continue;
                long next = db.read(c -> ((Number) one(c, "SELECT revision FROM catalog_state").get("revision")).longValue());
                if (revision != next) {
                    db.write(c -> { enqueue(c); return null; });
                    revision = next;
                }
                Job job = db.write(this::claim);
                if (job == null) {
                    Thread.sleep(5000);
                    continue;
                }
                process(job);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            workerError = Objects.toString(e.getMessage(), "Analysis worker failed");
            org.slf4j.LoggerFactory.getLogger(SonicBackfill.class).warn("Sonic analysis worker stopped", e);
        } finally {
            currentPath = null;
            currentHash = null;
        }
    }

    private void process(Job job) throws SQLException, InterruptedException {
        currentHash = job.hash();
        String problem = "No available source";
        try {
            for (var source : job.sources()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                String id = (String) source.get("id");
                currentPath = (String) source.get("path");
                Path file = Path.of(currentPath);
                try {
                    long size = ((Number) source.get("bytes")).longValue();
                    if (!Files.isRegularFile(file) || !file.equals(file.toRealPath())
                            || Files.size(file) != size)
                        throw new IOException("File missing or changed; rescan the edition");
                    var analysis = new AudioAnalyzer().analyze(file);
                    if (!job.hash().equals(analysis.getAudioHash()) || analysis.getVersion() != ANALYSIS_VERSION)
                        throw new IOException("Decoded identity changed; rescan the edition");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    boolean saved = db.write(c -> {
                        if (rows(c, """
                                SELECT 1 FROM track WHERE id=? AND available=1 AND path=? AND sha256=? AND audio_hash=?
                                """, id, file.toString(), source.get("sha256"), job.hash()).isEmpty()) return false;
                        SonicAnalysisStore.save(c, analysis);
                        finish(c, job.hash(), "completed", null);
                        return true;
                    });
                    if (saved) return;
                    // The catalog may have moved this recording while it was decoded.
                    db.write(c -> { finish(c, job.hash(), "pending", null); return null; });
                    return;
                } catch (InterruptedException e) {
                    throw e;
                } catch (IOException | RuntimeException e) {
                    problem = file + ": " + Objects.toString(e.getMessage(), "Audio analysis failed");
                }
            }
            String reason = problem;
            db.write(c -> { finish(c, job.hash(), "failed", reason); return null; });
        } catch (InterruptedException e) {
            // Persist the retry even when the decoder leaves the interrupt flag set.
            Thread.interrupted();
            try {
                db.write(c -> { finish(c, job.hash(), "pending", null); return null; });
            } finally {
                Thread.currentThread().interrupt();
            }
            throw e;
        } finally {
            currentPath = null;
            currentHash = null;
        }
    }

    private static void finish(Connection c, String hash, String state, String error) throws SQLException {
        update(c, """
                UPDATE sonic_job SET status=?,error=?,updated=?
                WHERE audio_hash=? AND version=?
                """, state, error, System.currentTimeMillis(), hash, ANALYSIS_VERSION);
    }

    @Override
    public synchronized void close() {
        BackgroundWork.stop(worker);
        worker = null;
    }
}
