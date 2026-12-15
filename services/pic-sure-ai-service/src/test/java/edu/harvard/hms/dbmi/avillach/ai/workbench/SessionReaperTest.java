package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionReaperTest {

    @Test
    void runsTheFirstTaskOnceThenThePeriodicTaskRepeatedly() throws Exception {
        AtomicInteger first = new AtomicInteger();
        CountDownLatch periodic = new CountDownLatch(3);
        try (SessionReaper reaper = SessionReaper.start(first::incrementAndGet, periodic::countDown, Duration.ofMillis(20))) {
            assertTrue(periodic.await(5, TimeUnit.SECONDS));
            assertEquals(1, first.get());
            assertTrue(reaper.running());
        }
    }

    @Test
    void aFailingTaskDoesNotStopTheSchedule() throws Exception {
        CountDownLatch runs = new CountDownLatch(3);
        try (SessionReaper reaper = SessionReaper.start(() -> {
            throw new IllegalStateException("sweep failed");
        }, () -> {
            runs.countDown();
            throw new IllegalStateException("expiry failed");
        }, Duration.ofMillis(20))) {
            assertTrue(runs.await(5, TimeUnit.SECONDS), "kept running after failures");
        }
    }

    @Test
    void closeStopsTheScheduleAndItsThread() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        SessionReaper reaper = SessionReaper.start(() -> {
        }, runs::incrementAndGet, Duration.ofMillis(10));
        Thread.sleep(80);
        reaper.close();
        int atClose = runs.get();
        Thread.sleep(80);
        assertEquals(atClose, runs.get());
        assertFalse(reaper.running());
    }

    @Test
    void aNonPositiveIntervalIsRefused() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> SessionReaper.start(() -> {
        }, () -> {
        }, Duration.ZERO));
    }
}
