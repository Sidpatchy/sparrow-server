package com.sidpatchy.sparrow.server;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** A shared, bounded bandwidth budget for non-interactive audio transfers. */
final class TransferGovernor {
    static final int CHUNK = 8 * 1024;
    static final int RETRY_SECONDS = 5;
    private static final long QUIET = TimeUnit.MILLISECONDS.toNanos(750);
    private static final long SLOW = TimeUnit.SECONDS.toNanos(8);
    private static final long SLOW_REQUEST = TimeUnit.MILLISECONDS.toNanos(500);
    private final long maximum;
    private final long minimum;
    private final int maxActive;
    private final Semaphore turns = new Semaphore(1, true);
    private int downloads, playback, interactive;
    private long quietUntil, slowUntil, deferred, bytesPaced;
    private long lastRefill = System.nanoTime();
    private double tokens = CHUNK;

    TransferGovernor(int maxKbps, int maxActive) {
        if (maxKbps < 64 || maxKbps > 1_000_000 || maxActive < 1 || maxActive > 16)
            throw new IllegalArgumentException("Invalid background download limits");
        maximum = maxKbps * 125L;
        minimum = Math.max(8_000, maximum / 16);
        this.maxActive = maxActive;
        quietUntil = slowUntil = lastRefill;
    }

    static TransferGovernor configured(Map<String, String> env) {
        return new TransferGovernor(
                Integer.parseInt(env.getOrDefault("SPARROW_DOWNLOAD_MAX_KBPS", "2048")),
                Integer.parseInt(env.getOrDefault("SPARROW_DOWNLOAD_MAX_ACTIVE", "2")));
    }

    static final class Busy extends RuntimeException {
        Busy() { super("Background transfer capacity busy; retry shortly"); }
    }

    synchronized Transfer admit() {
        if (downloads >= maxActive) throw new Busy();
        downloads++;
        return new Transfer();
    }

    synchronized void recordDeferred() {
        deferred++;
    }

    synchronized void beginForeground() {
        refill(System.nanoTime());
        interactive++;
        notifyAll();
    }

    synchronized void endForeground(long elapsedNanos) {
        long now = System.nanoTime();
        refill(now);
        interactive--;
        quietUntil = now + QUIET;
        if (elapsedNanos >= SLOW_REQUEST) slowUntil = now + SLOW;
        notifyAll();
    }

    private synchronized void backpressure() {
        long now = System.nanoTime();
        refill(now);
        slowUntil = now + SLOW;
        notifyAll();
    }

    InputStream playback(InputStream input) {
        synchronized (this) {
            refill(System.nanoTime());
            playback++;
            notifyAll();
        }
        return new FilterInputStream(input) {
            private boolean closed;

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    super.close();
                } finally {
                    synchronized (TransferGovernor.this) {
                        refill(System.nanoTime());
                        playback--;
                        TransferGovernor.this.notifyAll();
                    }
                }
            }
        };
    }

    private long rate(long now) {
        long rate = maximum;
        if (playback > 0) rate = Math.min(rate, maximum / 4);
        if (interactive > 0 || now - quietUntil < 0) rate = Math.min(rate, maximum / 8);
        if (now - slowUntil < 0) rate = Math.min(rate, maximum / 16);
        return Math.max(minimum, rate);
    }

    private void refill(long now) {
        tokens = Math.min(CHUNK, tokens + (now - lastRefill) * (double) rate(now) / 1_000_000_000);
        lastRefill = now;
    }

    private void pace(int bytes) throws IOException {
        try {
            turns.acquire();
            try {
                synchronized (this) {
                    while (true) {
                        long now = System.nanoTime();
                        refill(now);
                        if (tokens >= bytes) {
                            tokens -= bytes;
                            bytesPaced += bytes;
                            return;
                        }
                        long wait = (long) Math.ceil((bytes - tokens) * 1_000_000_000 / rate(now));
                        TimeUnit.NANOSECONDS.timedWait(this,
                                Math.max(1, Math.min(wait, TimeUnit.MILLISECONDS.toNanos(100))));
                    }
                }
            } finally {
                turns.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Background transfer interrupted");
        }
    }

    synchronized Map<String, Object> status() {
        return Map.of(
                "maximumKbps", maximum / 125,
                "effectiveKbps", rate(System.nanoTime()) / 125,
                "maxActive", maxActive,
                "activeDownloads", downloads,
                "activePlayback", playback,
                "interactiveRequests", interactive,
                "deferredTransfers", deferred,
                "bytesPaced", bytesPaced);
    }

    final class Transfer implements AutoCloseable {
        private boolean attached, released;

        InputStream wrap(InputStream input) {
            if (attached || released) throw new IllegalStateException("Transfer already attached");
            attached = true;
            return new FilterInputStream(input) {
                private long returnedAt;

                private void checkBackpressure() {
                    // Javalin reads the next chunk only after handing the previous one to Jetty.
                    if (returnedAt != 0 && System.nanoTime() - returnedAt >= SLOW_REQUEST)
                        backpressure();
                }

                @Override public int read() throws IOException {
                    checkBackpressure();
                    int value = super.read();
                    if (value >= 0) {
                        pace(1);
                        returnedAt = System.nanoTime();
                    }
                    return value;
                }

                @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                    checkBackpressure();
                    int count = super.read(buffer, offset, Math.min(length, CHUNK));
                    if (count > 0) {
                        pace(count);
                        returnedAt = System.nanoTime();
                    }
                    return count;
                }

                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        release();
                    }
                }
            };
        }

        private void release() {
            synchronized (TransferGovernor.this) {
                if (released) return;
                released = true;
                downloads--;
                TransferGovernor.this.notifyAll();
            }
        }

        /** Once attached, the HTTP response stream owns the admission slot until close. */
        @Override public void close() {
            if (!attached) release();
        }
    }
}
