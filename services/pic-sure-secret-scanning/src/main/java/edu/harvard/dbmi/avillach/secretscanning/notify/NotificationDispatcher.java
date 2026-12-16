package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome;
import edu.harvard.dbmi.avillach.secretscanning.process.OutcomeListener;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Sends the notifications for each outcome through every {@link Notifier}, off the thread that processes the delivery, so that notifying
 * never delays or changes GitHub's answer. Each notifier sends each notification on a virtual thread of its own and gets three attempts, a
 * short pause apart; one that keeps failing is logged with the token's SHA-256 and does not hold up the others. Startup fails when
 * {@code require-notifier} is on and the log notifier is the only notifier.
 */
@Component
class NotificationDispatcher implements OutcomeListener {

    private static final int ATTEMPTS = 3;
    private static final Duration BACKOFF = Duration.ofSeconds(2);
    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);

    private final ExecutorService executor =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("secret-scanning-notify-", 0).factory());
    private final NotificationPolicy policy;
    private final List<Notifier> notifiers;
    private final Duration shutdownGrace;
    private final Duration backoff;

    @Autowired
    NotificationDispatcher(
        NotificationPolicy policy, List<Notifier> notifiers, SecretScanningProperties properties, LifecycleProperties lifecycle
    ) {
        this(policy, notifiers, properties, lifecycle, BACKOFF);
    }

    NotificationDispatcher(
        NotificationPolicy policy, List<Notifier> notifiers, SecretScanningProperties properties, LifecycleProperties lifecycle,
        Duration backoff
    ) {
        if (properties.requireNotifier() && notifiers.stream().allMatch(LogNotifier.class::isInstance)) {
            throw new IllegalStateException(
                "secret-scanning.require-notifier is true, but no notifier other than the log notifier is configured"
            );
        }
        this.policy = policy;
        this.notifiers = List.copyOf(notifiers);
        this.shutdownGrace = lifecycle.getTimeoutPerShutdownPhase();
        this.backoff = backoff;
    }

    @Override
    public void onOutcome(String requestId, Outcome outcome) {
        List<Notification> notifications = policy.notificationsFor(outcome);
        for (Notification notification : notifications) {
            for (Notifier notifier : notifiers) {
                executor.execute(() -> send(requestId, notifier, notification));
            }
        }
    }

    /** Stops taking notifications and gives the ones still being sent the graceful-shutdown period to finish. */
    @PreDestroy
    void close() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(shutdownGrace.toNanos(), TimeUnit.NANOSECONDS)) {
            log.warn("Shutting down with secret scanning notifications still being sent after {}: they are lost", shutdownGrace);
        }
    }

    private void send(String requestId, Notifier notifier, Notification notification) {
        String name = notifier.getClass().getSimpleName();
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                notifier.send(notification);
                return;
            } catch (RuntimeException e) {
                if (attempt == ATTEMPTS) {
                    log.error(
                        "Secret scanning request {}: {} gave up on the {} notification for sha256 {} after {} attempts: {}", requestId,
                        name, notification.audience(), notification.sha256(), ATTEMPTS, e.getClass().getName()
                    );
                    return;
                }
                log.warn(
                    "Secret scanning request {}: {} failed attempt {} of the {} notification for sha256 {}: {}", requestId, name, attempt,
                    notification.audience(), notification.sha256(), e.getClass().getName()
                );
                if (!pause()) {
                    return;
                }
            }
        }
    }

    private boolean pause() {
        try {
            Thread.sleep(backoff);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
