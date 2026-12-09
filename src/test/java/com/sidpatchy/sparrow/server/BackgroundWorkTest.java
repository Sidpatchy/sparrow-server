package com.sidpatchy.sparrow.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BackgroundWorkTest {
    @Test
    void backgroundWaitsForInteractiveRequestsAndResumes() throws Exception {
        var work = new BackgroundWork();
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        work.beginInteractive();
        Thread scan = Thread.startVirtualThread(() -> work.run(() -> {
            entered.countDown();
            try {
                BackgroundWork.checkpoint();
                finished.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertFalse(finished.await(100, TimeUnit.MILLISECONDS));
            work.endInteractive();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
        } finally {
            scan.interrupt();
            scan.join();
        }
    }

    @Test
    void interruptReleasesWaitingMaintenance() throws Exception {
        var work = new BackgroundWork();
        var entered = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        work.beginInteractive();
        Thread scan = Thread.startVirtualThread(() -> work.run(() -> {
            entered.countDown();
            try {
                BackgroundWork.checkpoint();
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        }));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            scan.interrupt();
            scan.join(2000);
            assertFalse(scan.isAlive());
            assertTrue(interrupted.get());
        } finally {
            work.endInteractive();
            scan.interrupt();
            scan.join();
        }
    }

    @Test
    void activeAudioReadTakesPriorityOverMaintenance() throws Exception {
        var work = new BackgroundWork();
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var input = work.prioritize(new InputStream() {
            @Override public int read() throws IOException {
                reading.countDown();
                try {
                    release.await();
                    return -1;
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        });
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var playback = threads.submit(() -> { return input.read(); });
            try {
                assertTrue(reading.await(2, TimeUnit.SECONDS));
                var scan = threads.submit(() -> work.call(() -> {
                    BackgroundWork.checkpoint();
                    finished.countDown();
                    return null;
                }));
                assertFalse(finished.await(100, TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals(-1, playback.get(2, TimeUnit.SECONDS));
                scan.get(2, TimeUnit.SECONDS);
                assertEquals(0, finished.getCount());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void decoderLimitsOnlyApplyInsideBackgroundScope() throws Exception {
        var command = List.of("ffmpeg", "-version");
        assertEquals(command, BackgroundWork.audioTool(command).command());
        var work = new BackgroundWork();
        var background = work.call(() -> BackgroundWork.audioTool(command).command());
        int decoder = background.indexOf("ffmpeg");
        assertEquals(List.of("ffmpeg", "-threads", "1", "-filter_threads", "1", "-version"),
                background.subList(decoder, background.size()));
        try (var input = work.prioritize(new ByteArrayInputStream(new byte[] {1, 2, 3}))) {
            assertArrayEquals(new byte[] {1, 2, 3}, input.readAllBytes());
        }
        work.call(() -> {
            BackgroundWork.checkpoint();
            return null;
        });
    }
}
