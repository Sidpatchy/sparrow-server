package com.sidpatchy.sparrow.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TransferGovernorTest {
    private static long rate(TransferGovernor governor) {
        return ((Number) governor.status().get("effectiveKbps")).longValue();
    }

    @Test
    void playbackAndSlowForegroundRequestsReduceOnlyTheDownloadBudget() throws Exception {
        var governor = new TransferGovernor(2048, 2);
        assertEquals(2048, rate(governor));
        try (var playback = governor.playback(new ByteArrayInputStream(new byte[64_000]))) {
            assertEquals(512, rate(governor));
            governor.beginForeground();
            assertEquals(256, rate(governor));
            governor.endForeground(TimeUnit.MILLISECONDS.toNanos(600));
            assertEquals(128, rate(governor));
            assertEquals(64_000, playback.readAllBytes().length);
            assertEquals(0L, governor.status().get("bytesPaced"));
        }
        assertEquals(0, governor.status().get("activePlayback"));
        assertEquals(128, rate(governor));
        var idle = new TransferGovernor(2048, 1);
        idle.beginForeground();
        idle.endForeground(TimeUnit.MILLISECONDS.toNanos(10));
        assertEquals(256, rate(idle));
        Thread.sleep(800);
        assertEquals(2048, rate(idle));
    }

    @Test
    void aggregatePacingAndAdmissionSurviveHandlerReturnAndCancellation() throws Exception {
        var governor = new TransferGovernor(1024, 2);
        var first = governor.admit();
        var second = governor.admit();
        var data = new byte[64 * 1024];
        try (var a = first.wrap(new ByteArrayInputStream(data));
                var b = second.wrap(new ByteArrayInputStream(data));
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            first.close();
            second.close();
            assertThrows(TransferGovernor.Busy.class, governor::admit);
            long started = System.nanoTime();
            var x = threads.submit(a::readAllBytes);
            var y = threads.submit(b::readAllBytes);
            assertArrayEquals(data, x.get(5, TimeUnit.SECONDS));
            assertArrayEquals(data, y.get(5, TimeUnit.SECONDS));
            // Two copies share 128,000 bytes/sec, allowing only one initial 8 KiB burst.
            assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(900));
            assertEquals(2, governor.status().get("activeDownloads"));
            assertEquals(2L * data.length, governor.status().get("bytesPaced"));
        }
        assertEquals(0, governor.status().get("activeDownloads"));
        try (var unused = governor.admit()) {
            assertEquals(1, governor.status().get("activeDownloads"));
        }
        assertEquals(0, governor.status().get("activeDownloads"));
    }
}
