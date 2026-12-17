package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs a task once at start and another on a fixed delay, on one daemon thread. A task that throws does not stop the schedule. */
final class SessionReaper implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionReaper.class);

    private final ScheduledExecutorService executor;

    private SessionReaper(ScheduledExecutorService executor) {
        this.executor = executor;
    }

    static SessionReaper start(Runnable first, Runnable periodic, Duration every) {
        if (every == null || every.isZero() || every.isNegative()) {
            throw new IllegalArgumentException("The reaper interval must be positive.");
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "sbx-reaper");
            thread.setDaemon(true);
            return thread;
        });
        executor.execute(safely(first));
        executor.scheduleWithFixedDelay(safely(periodic), every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
        return new SessionReaper(executor);
    }

    boolean running() {
        return !executor.isShutdown();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private static Runnable safely(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.warn("A background task of the analysis workbench failed");
            }
        };
    }
}
