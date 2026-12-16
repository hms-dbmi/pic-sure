package edu.harvard.dbmi.avillach.secretscanning.process;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.AutoRevoke;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.TokenType;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaClient;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Found;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Inactive;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.LookupResult;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.RevokeResult;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Revoked;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Unknown;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaUnavailableException;
import edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens;
import edu.harvard.dbmi.avillach.secretscanning.tokens.TokenTypeRegistry;
import edu.harvard.dbmi.avillach.secretscanning.web.Match;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The per-match policy and what GitHub is told, with a stubbed PSAMA client. Nothing here waits for time to pass: the deadline is far away
 * unless a test moves the delivery's arrival back, and a slow PSAMA is one that blocks until the test lets it go.
 */
class MatchProcessorTest {

    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final Duration DEADLINE = Duration.ofHours(1);
    private static final Duration GRACE = Duration.ofHours(1);

    private static final String LONG_TERM = SyntheticTokens.jwt("picsure_l_");
    private static final String ALWAYS_REVOKED = SyntheticTokens.jwt("picsure_a_");
    private static final String NEVER_REVOKED = SyntheticTokens.jwt("picsure_i_");

    private static final Owner OWNER = new Owner(Optional.of("Synthetic Owner"), Optional.of("owner@example.org"), Optional.empty());
    private static final Revoked REVOKED = new Revoked("synthetic-key-id", "3tr27SAb", OWNER);
    private static final Found FOUND = new Found("synthetic-key-id", "3tr27SAb", OWNER);
    private static final Inactive INACTIVE = new Inactive("synthetic-key-id", "3tr27SAb", OWNER);

    private final PsamaClient psama = mock(PsamaClient.class);
    private final BlockingQueue<Outcome> outcomes = new LinkedBlockingQueue<>();

    private static SecretScanningProperties properties(boolean autoRevokeByDefault) {
        Map<String, TokenType> types = Map.of(
            "api-key-user", new TokenType("picsure_u_", "api-key", Format.API_KEY_CHECKSUM, null, true), "long-term",
            new TokenType("picsure_l_", "long-term-token", Format.JWT, null, true), "auth",
            new TokenType("picsure_a_", "auth-token", Format.JWT, true, true), "introspection",
            new TokenType("picsure_i_", "introspection-token", Format.JWT, false, false)
        );
        return new SecretScanningProperties(
            null, null, new AutoRevoke(autoRevokeByDefault), types, null, List.of(), null, false, DEADLINE, "", "", ""
        );
    }

    private MatchProcessor processor(boolean autoRevokeByDefault, Duration shutdownGrace, OutcomeListener... listeners) {
        SecretScanningProperties properties = properties(autoRevokeByDefault);
        return new MatchProcessor(
            new TokenTypeRegistry(properties), psama, List.of(listeners), properties, shutdownPhaseTimeout(shutdownGrace),
            Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    private static LifecycleProperties shutdownPhaseTimeout(Duration timeout) {
        LifecycleProperties lifecycle = new LifecycleProperties();
        lifecycle.setTimeoutPerShutdownPhase(timeout);
        return lifecycle;
    }

    private MatchProcessor processor(boolean autoRevokeByDefault) {
        return processor(autoRevokeByDefault, GRACE, (requestId, outcome) -> outcomes.add(outcome));
    }

    private static Match match(String token) {
        return new Match(token, "https://github.com/example/repo/blob/main/leak.txt", "commit", "example_secret_type");
    }

    private static HttpStatus deliver(MatchProcessor processor, String... tokens) {
        return processor.handle("test-request", NOW, Stream.of(tokens).map(MatchProcessorTest::match).toList());
    }

    /** Holds a stubbed PSAMA call until the test lets it go. The bound only keeps a broken build from hanging. */
    private static void awaitRelease(CountDownLatch release) throws InterruptedException {
        release.await(1, TimeUnit.MINUTES);
    }

    private List<Action> actions() {
        return outcomes.stream().map(Outcome::action).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTokenThatIsNotOursEndsNotOursAndPsamaIsNotAsked(boolean autoRevokeByDefault) {
        HttpStatus status = deliver(processor(autoRevokeByDefault), "not-one-of-our-tokens", "picsure_u_");

        assertThat(status).isEqualTo(HttpStatus.OK);
        assertThat(actions()).containsExactly(Action.NOT_OURS, Action.NOT_OURS);
        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome.typeName()).isEmpty());
        verifyNoInteractions(psama);
    }

    @ParameterizedTest
    @MethodSource("revokeAnswers")
    void withAutoRevokeOnTheTokenIsRevokedAndNeverLookedUp(RevokeResult answer, Action expected) {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(answer);

        deliver(processor(true), SyntheticTokens.USER_KEY);

        assertThat(actions()).containsExactly(expected);
        verify(psama).revoke("api-key", SyntheticTokens.USER_KEY);
        verifyNoMoreInteractions(psama);
    }

    static Stream<Arguments> revokeAnswers() {
        return Stream
            .of(arguments(REVOKED, Action.REVOKED), arguments(INACTIVE, Action.INACTIVE), arguments(new Unknown(), Action.UNKNOWN));
    }

    @ParameterizedTest
    @MethodSource("lookupAnswers")
    void withAutoRevokeOffTheTokenIsOnlyLookedUp(LookupResult answer, Action expected) {
        when(psama.lookup("api-key", SyntheticTokens.USER_KEY)).thenReturn(answer);

        deliver(processor(false), SyntheticTokens.USER_KEY);

        assertThat(actions()).containsExactly(expected);
        verify(psama).lookup("api-key", SyntheticTokens.USER_KEY);
        verifyNoMoreInteractions(psama);
    }

    static Stream<Arguments> lookupAnswers() {
        return Stream
            .of(arguments(FOUND, Action.NOT_REVOKED), arguments(INACTIVE, Action.INACTIVE), arguments(new Unknown(), Action.UNKNOWN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPsamaFailureEndsFailed(boolean autoRevokeByDefault) {
        when(psama.revoke(anyString(), anyString())).thenThrow(new PsamaUnavailableException("PSAMA could not be reached"));
        when(psama.lookup(anyString(), anyString())).thenThrow(new PsamaUnavailableException("PSAMA could not be reached"));

        HttpStatus status = deliver(processor(autoRevokeByDefault), SyntheticTokens.USER_KEY);

        assertThat(status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(actions()).containsExactly(Action.FAILED);
    }

    @Test
    void aTypesOwnAutoRevokeSettingBeatsTheDefault() {
        when(psama.lookup("introspection-token", NEVER_REVOKED)).thenReturn(FOUND);
        when(psama.revoke("auth-token", ALWAYS_REVOKED)).thenReturn(REVOKED);

        deliver(processor(true), NEVER_REVOKED);
        deliver(processor(false), ALWAYS_REVOKED);

        assertThat(actions()).containsExactly(Action.NOT_REVOKED, Action.REVOKED);
        verify(psama).lookup("introspection-token", NEVER_REVOKED);
        verify(psama).revoke("auth-token", ALWAYS_REVOKED);
        verifyNoMoreInteractions(psama);
    }

    @Test
    void anOutcomeCarriesTheTokenItsTypeWhatPsamaSaidAndWhereGitHubFoundIt() {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);
        when(psama.revoke("long-term-token", LONG_TERM)).thenReturn(new Unknown());

        processor(true).handle(
            "test-request", NOW, List.of(match(SyntheticTokens.USER_KEY), new Match(LONG_TERM, "", null, "example_secret_type"))
        );

        Outcome revoked = outcomes.remove();
        assertThat(revoked.token().value()).isEqualTo(SyntheticTokens.USER_KEY);
        assertThat(revoked.typeName()).contains("api-key-user");
        assertThat(revoked.owner()).contains(OWNER);
        assertThat(revoked.psamaDisplayPrefix()).contains("3tr27SAb");
        assertThat(revoked.url()).contains("https://github.com/example/repo/blob/main/leak.txt");
        assertThat(revoked.source()).contains("commit");

        Outcome unknown = outcomes.remove();
        assertThat(unknown.typeName()).contains("long-term");
        assertThat(unknown.owner()).isEmpty();
        assertThat(unknown.psamaDisplayPrefix()).isEmpty();
        assertThat(unknown.url()).isEmpty();
        assertThat(unknown.source()).isEmpty();
    }

    @Test
    void aDeliveryWhoseMatchesAllSucceedIs200() {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);
        when(psama.revoke("long-term-token", LONG_TERM)).thenReturn(INACTIVE);
        when(psama.lookup("introspection-token", NEVER_REVOKED)).thenReturn(new Unknown());

        HttpStatus status = deliver(processor(true), SyntheticTokens.USER_KEY, LONG_TERM, NEVER_REVOKED, "not-one-of-our-tokens");

        assertThat(status).isEqualTo(HttpStatus.OK);
        assertThat(actions()).containsExactly(Action.REVOKED, Action.INACTIVE, Action.UNKNOWN, Action.NOT_OURS);
    }

    @Test
    void oneFailedMatchIs503AndTheOthersAreStillProcessed() {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);
        when(psama.revoke("long-term-token", LONG_TERM)).thenThrow(new PsamaUnavailableException("PSAMA answered with an error"));
        when(psama.revoke("auth-token", ALWAYS_REVOKED)).thenReturn(REVOKED);

        HttpStatus status = deliver(processor(true), SyntheticTokens.USER_KEY, LONG_TERM, ALWAYS_REVOKED);

        assertThat(status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(actions()).containsExactly(Action.REVOKED, Action.FAILED, Action.REVOKED);
    }

    @Test
    void anUnexpectedFailureOnOneMatchIsFailedAndTheOthersAreStillProcessed() {
        when(psama.revoke("long-term-token", LONG_TERM)).thenThrow(new IllegalStateException("not a PSAMA failure"));
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);

        HttpStatus status = deliver(processor(true), LONG_TERM, SyntheticTokens.USER_KEY);

        assertThat(status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(actions()).containsExactly(Action.FAILED, Action.REVOKED);
    }

    @Test
    void aPsamaCallSlowerThanTheDeadlineIs200AndItsOutcomeStillReachesTheListener() throws InterruptedException {
        CountDownLatch psamaMayAnswer = new CountDownLatch(1);
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenAnswer(invocation -> {
            awaitRelease(psamaMayAnswer);
            return REVOKED;
        });

        HttpStatus status = processor(true).handle("test-request", NOW.minus(DEADLINE), List.of(match(SyntheticTokens.USER_KEY)));

        assertThat(status).isEqualTo(HttpStatus.OK);
        assertThat(outcomes).isEmpty();
        psamaMayAnswer.countDown();
        assertThat(outcomes.poll(1, TimeUnit.MINUTES)).extracting(Outcome::action).isEqualTo(Action.REVOKED);
    }

    @Test
    void aFailureAfterTheDeadlineDoesNotChangeThe200() throws InterruptedException {
        CountDownLatch psamaMayAnswer = new CountDownLatch(1);
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenAnswer(invocation -> {
            awaitRelease(psamaMayAnswer);
            throw new PsamaUnavailableException("PSAMA could not be reached");
        });

        HttpStatus status = processor(true).handle("test-request", NOW.minus(DEADLINE), List.of(match(SyntheticTokens.USER_KEY)));

        assertThat(status).isEqualTo(HttpStatus.OK);
        psamaMayAnswer.countDown();
        assertThat(outcomes.poll(1, TimeUnit.MINUTES)).extracting(Outcome::action).isEqualTo(Action.FAILED);
    }

    @Test
    void theSameTokenDeliveredTwiceIsRevokedThenInactive() {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED, INACTIVE);
        MatchProcessor processor = processor(true);

        HttpStatus first = deliver(processor, SyntheticTokens.USER_KEY);
        HttpStatus second = deliver(processor, SyntheticTokens.USER_KEY);

        assertThat(List.of(first, second)).containsExactly(HttpStatus.OK, HttpStatus.OK);
        assertThat(actions()).containsExactly(Action.REVOKED, Action.INACTIVE);
    }

    @Test
    void aListenerThatThrowsStopsNeitherTheOtherListenersNorTheOtherMatches() {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);
        when(psama.revoke("long-term-token", LONG_TERM)).thenReturn(INACTIVE);
        MatchProcessor processor = processor(true, GRACE, (requestId, outcome) -> {
            throw new IllegalStateException("listener failure");
        }, (requestId, outcome) -> outcomes.add(outcome));

        HttpStatus status = deliver(processor, SyntheticTokens.USER_KEY, LONG_TERM);

        assertThat(status).isEqualTo(HttpStatus.OK);
        assertThat(actions()).containsExactly(Action.REVOKED, Action.INACTIVE);
    }

    @Test
    void shutdownStopsWaitingForADeliveryAfterTheGracefulPeriod() throws InterruptedException {
        CountDownLatch psamaMayAnswer = new CountDownLatch(1);
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenAnswer(invocation -> {
            awaitRelease(psamaMayAnswer);
            return REVOKED;
        });
        MatchProcessor processor = processor(true, Duration.ZERO, (requestId, outcome) -> outcomes.add(outcome));
        processor.handle("test-request", NOW.minus(DEADLINE), List.of(match(SyntheticTokens.USER_KEY)));

        processor.close();

        assertThat(outcomes).isEmpty();
        psamaMayAnswer.countDown();
    }

    /**
     * Closes a Spring context that holds the processor, so the wait is the one the application's shutdown makes. The test polls the closing
     * thread's state rather than the clock: that thread is only ever parked with a timeout while it waits for the delivery.
     */
    @Test
    void closingTheApplicationContextWaitsForADeliveryThatIsStillBeingProcessed() {
        CountDownLatch psamaMayAnswer = new CountDownLatch(1);
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenAnswer(invocation -> {
            awaitRelease(psamaMayAnswer);
            return REVOKED;
        });

        new ApplicationContextRunner().withBean(LifecycleProperties.class, () -> shutdownPhaseTimeout(GRACE))
            .withBean(SecretScanningProperties.class, () -> properties(true)).withBean(TokenTypeRegistry.class)
            .withBean(PsamaClient.class, () -> psama).withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
            .withBean(OutcomeListener.class, () -> (requestId, outcome) -> outcomes.add(outcome))
            .withUserConfiguration(MatchProcessor.class).run(context -> {
                try {
                    context.getBean(MatchProcessor.class)
                        .handle("test-request", NOW.minus(DEADLINE), List.of(match(SyntheticTokens.USER_KEY)));

                    Thread closing = Thread.ofPlatform().start(context::close);
                    await().atMost(1, TimeUnit.MINUTES).until(() -> closing.getState() == Thread.State.TIMED_WAITING || !closing.isAlive());
                    assertThat(closing.isAlive()).isTrue();
                    assertThat(outcomes).isEmpty();
                    psamaMayAnswer.countDown();
                    closing.join();

                    assertThat(actions()).containsExactly(Action.REVOKED);
                } finally {
                    psamaMayAnswer.countDown();
                }
            });
    }
}
