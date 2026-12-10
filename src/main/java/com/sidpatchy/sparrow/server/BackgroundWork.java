package com.sidpatchy.sparrow.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Cooperative priority for library maintenance. Interactive requests never wait for this gate. */
final class BackgroundWork {
    private static final ScopedValue<BackgroundWork> CURRENT = ScopedValue.newInstance();
    private static final long QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private int interactive;
    private long quietAfter = System.nanoTime();

    synchronized void beginInteractive() {
        interactive++;
    }

    synchronized void endInteractive() {
        interactive--;
        touch();
    }

    synchronized void touch() {
        quietAfter = System.nanoTime() + QUIET_NANOS;
        notifyAll();
    }

    private synchronized void awaitQuiet(BooleanSupplier requested) throws InterruptedException {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (requested.getAsBoolean()) return;
            long remaining = quietAfter - System.nanoTime();
            if (interactive > 0) wait();
            else if (remaining > 0) TimeUnit.NANOSECONDS.timedWait(this, remaining);
            else return;
        }
    }

    void run(Runnable task) {
        ScopedValue.where(CURRENT, this).run(task);
    }

    <T> T call(Callable<T> task) throws Exception {
        return ScopedValue.where(CURRENT, this).call(task::call);
    }

    static void checkpoint() throws InterruptedException {
        checkpoint(() -> false);
    }

    static void checkpoint(BooleanSupplier requested) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (CURRENT.isBound()) CURRENT.get().awaitQuiet(requested);
    }

    static void stop(Thread task) {
        if (task == null) return;
        task.interrupt();
        boolean interrupted = Thread.interrupted();
        while (task.isAlive()) {
            try {
                task.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    InputStream prioritize(InputStream input) {
        return new FilterInputStream(input) {
            @Override public int read() throws IOException {
                beginInteractive();
                try {
                    return super.read();
                } finally {
                    endInteractive();
                }
            }

            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                beginInteractive();
                try {
                    return super.read(buffer, offset, length);
                } finally {
                    endInteractive();
                }
            }
        };
    }

    /** Limit background decoder parallelism and let the OS prioritize interactive audio and I/O. */
    static ProcessBuilder audioTool(List<String> command) {
        if (!CURRENT.isBound()) return new ProcessBuilder(command);
        var args = new ArrayList<String>();
        if (Files.isExecutable(Path.of("/usr/bin/nice")))
            args.addAll(List.of("/usr/bin/nice", "-n", "15"));
        if (Files.isExecutable(Path.of("/usr/bin/ionice")))
            args.addAll(List.of("/usr/bin/ionice", "-c", "3"));
        args.add(command.getFirst());
        if (command.getFirst().equals("ffmpeg"))
            args.addAll(List.of("-threads", "1", "-filter_threads", "1"));
        args.addAll(command.subList(1, command.size()));
        return new ProcessBuilder(args);
    }
}
