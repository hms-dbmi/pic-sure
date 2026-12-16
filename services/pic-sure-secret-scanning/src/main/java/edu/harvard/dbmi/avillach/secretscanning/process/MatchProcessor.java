package edu.harvard.dbmi.avillach.secretscanning.process;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaClient;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Found;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Inactive;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Revoked;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Unknown;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaUnavailableException;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.NotOurs;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import edu.harvard.dbmi.avillach.secretscanning.tokens.LeakedToken;
import edu.harvard.dbmi.avillach.secretscanning.tokens.TokenTypeRegistry;
import edu.harvard.dbmi.avillach.secretscanning.web.Match;
import edu.harvard.dbmi.avillach.secretscanning.web.MatchHandler;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Acts on a delivery's matches and decides what GitHub is told. Each delivery is processed on its own virtual thread, one match after
 * another: a token of ours is revoked through PSAMA when auto-revoke is on for its type and only looked up when it is off, and every
 * {@link Outcome} goes to every {@link OutcomeListener}. The request waits for that until {@code response-deadline} after the delivery
 * arrived, then answers 200 while the processing carries on. Nothing is remembered between deliveries, and every PSAMA call is safe to
 * repeat, so GitHub's retry of a 503 is the retry.
 */
@Component
class MatchProcessor implements MatchHandler {

    private static final Logger log = LoggerFactory.getLogger(MatchProcessor.class);

    private final ExecutorService executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("secret-scanning-", 0).factory());
    private final TokenTypeRegistry registry;
    private final PsamaClient psama;
    private final List<OutcomeListener> listeners;
    private final Duration responseDeadline;
    private final Duration shutdownGrace;
    private final Clock clock;

    MatchProcessor(
        TokenTypeRegistry registry, PsamaClient psama, List<OutcomeListener> listeners, SecretScanningProperties properties,
        LifecycleProperties lifecycle, Clock clock
    ) {
        this.registry = registry;
        this.psama = psama;
        this.listeners = List.copyOf(listeners);
        this.responseDeadline = properties.responseDeadline();
        this.shutdownGrace = lifecycle.getTimeoutPerShutdownPhase();
        this.clock = clock;
    }

    /**
     * Answers 200 when every match was processed and none ended {@code FAILED}, 503 when one did, so that GitHub sends the delivery again,
     * and 200 when the deadline passes while matches are still being processed: what fails after that is only logged.
     */
    @Override
    public HttpStatus handle(String requestId, Instant arrivedAt, List<Match> matches) {
        Future<Boolean> processing = executor.submit(() -> processAll(requestId, matches));
        Duration remaining = responseDeadline.minus(Duration.between(arrivedAt, clock.instant()));
        try {
            boolean anyFailed = processing.get(Math.max(0, remaining.toNanos()), TimeUnit.NANOSECONDS);
            return anyFailed ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.OK;
        } catch (TimeoutException e) {
            log.warn(
                "Secret scanning request {} is still being processed at the response deadline: answering 200, and failures from here on are only logged",
                requestId
            );
            return HttpStatus.OK;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Secret scanning request {} was interrupted while waiting for its matches to be processed", requestId);
            return HttpStatus.SERVICE_UNAVAILABLE;
        } catch (ExecutionException e) {
            log.error("Secret scanning request {} stopped being processed: {}", requestId, e.getCause().getClass().getName());
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
    }

    /** Stops taking deliveries and gives the ones still being processed the graceful-shutdown period to finish. */
    @PreDestroy
    void close() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(shutdownGrace.toNanos(), TimeUnit.NANOSECONDS)) {
            log.warn(
                "Shutting down with secret scanning deliveries still being processed after {}: their remaining matches are lost",
                shutdownGrace
            );
        }
    }

    private boolean processAll(String requestId, List<Match> matches) {
        boolean anyFailed = false;
        for (Match match : matches) {
            Outcome outcome = process(requestId, match);
            publish(requestId, outcome);
            anyFailed |= outcome.action() == Action.FAILED;
        }
        return anyFailed;
    }

    private Outcome process(String requestId, Match match) {
        LeakedToken token = new LeakedToken(match.token(), registry.classify(match.token()));
        return switch (token.classification()) {
            case NotOurs notOurs -> outcome(token, match, Action.NOT_OURS);
            case Recognised type -> {
                try {
                    yield afterPsama(
                        token, match,
                        type.autoRevoke() ? psama.revoke(type.psamaType(), token.value()) : psama.lookup(type.psamaType(), token.value())
                    );
                } catch (PsamaUnavailableException e) {
                    log.warn("Secret scanning request {} could not process {}: {}", requestId, token, e.getMessage());
                    yield outcome(token, match, Action.FAILED);
                } catch (RuntimeException e) {
                    log.error("Secret scanning request {} could not process {}: {}", requestId, token, e.getClass().getName());
                    yield outcome(token, match, Action.FAILED);
                }
            }
        };
    }

    private static Outcome afterPsama(LeakedToken token, Match match, PsamaResult result) {
        return switch (result) {
            case Revoked revoked -> outcome(token, match, Action.REVOKED, revoked.owner(), revoked.displayPrefix());
            case Found found -> outcome(token, match, Action.NOT_REVOKED, found.owner(), found.displayPrefix());
            case Inactive inactive -> outcome(token, match, Action.INACTIVE, inactive.owner(), inactive.displayPrefix());
            case Unknown unknown -> outcome(token, match, Action.UNKNOWN);
        };
    }

    private static Outcome outcome(LeakedToken token, Match match, Action action) {
        return new Outcome(token, action, Optional.empty(), Optional.empty(), present(match.url()), present(match.source()));
    }

    private static Outcome outcome(LeakedToken token, Match match, Action action, Owner owner, String psamaDisplayPrefix) {
        return new Outcome(
            token, action, Optional.of(owner), Optional.of(psamaDisplayPrefix), present(match.url()), present(match.source())
        );
    }

    private static Optional<String> present(String value) {
        return Optional.ofNullable(value).filter(StringUtils::hasText);
    }

    private void publish(String requestId, Outcome outcome) {
        for (OutcomeListener listener : listeners) {
            try {
                listener.onOutcome(requestId, outcome);
            } catch (RuntimeException e) {
                log.error(
                    "Secret scanning request {}: {} failed on the {} outcome of {}: {}", requestId, listener.getClass().getSimpleName(),
                    outcome.action(), outcome.token(), e.getClass().getName()
                );
            }
        }
    }
}
