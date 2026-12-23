package edu.harvard.hms.dbmi.avillach.testsupport.logging;

import ch.qos.logback.classic.Level;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Runs small fixture tests through the JUnit engine with extension autodetection on, the way every reactor module runs, and checks which of
 * them the extension fails.
 */
class NoCredentialsInLogsExtensionTest {

    private static final String BEARER = "Bearer abcdefghijklmnopqrstuvwxyz";
    private static final String JWT = fakeJwt("fixture-subject");
    private static final String API_KEY = "picsure_u_0000000000000000003tr27S";
    private static final String TOKEN_PAIR = "{\"id_token\":\"opaque-id-token-value\"}";

    @Test
    void failsATestThatLogsABearerTokenAtADisabledLevel() {
        Events events = run(DebugBearerFixture.class);

        events.assertStatistics(stats -> stats.failed(1).succeeded(0));
        String message = failureMessage(events);
        assertTrue(message.contains("DebugBearerFixture.logsBearerAtDebug"), message);
        assertTrue(message.contains(DebugBearerFixture.class.getName() + " logged a bearer token at DEBUG"), message);
        assertFalse(message.contains(BEARER), "the failure must not repeat the credential: " + message);
    }

    @Test
    void failsATestThatLogsAJwtInsideAThrowable() {
        Events events = run(ThrowableJwtFixture.class);

        events.assertStatistics(stats -> stats.failed(1));
        String message = failureMessage(events);
        assertTrue(message.contains("logged a JWT at ERROR"), message);
        assertFalse(message.contains(JWT), message);
    }

    @Test
    void failsATestThatLogsAnApiKeyOrTokenPairThroughTheFluentApi() {
        Events events = run(FluentFixture.class);

        events.assertStatistics(stats -> stats.failed(2));
    }

    @Test
    void passesATestThatLogsOnlyOrdinaryText() {
        run(CleanFixture.class).assertStatistics(stats -> stats.succeeded(1).failed(0));
    }

    @Test
    void passesATestThatOptsOutWithAReason() {
        run(OptOutFixture.class).assertStatistics(stats -> stats.succeeded(1).failed(0));
    }

    @Test
    void failsAnOptOutWithABlankReason() {
        Events events = run(BlankReasonFixture.class);

        events.assertStatistics(stats -> stats.failed(1));
        assertTrue(failureMessage(events).contains("needs a reason"));
    }

    @Test
    void doesNotCarryASightingIntoTheNextTest() {
        run(DebugBearerFixture.class);

        run(CleanFixture.class).assertStatistics(stats -> stats.succeeded(1).failed(0));
    }

    @Test
    void matchesEachCredentialShapeAndLeavesOrdinaryTextAlone() {
        assertEquals(CredentialPattern.BEARER_TOKEN, CredentialPattern.firstMatch("Authorization: " + BEARER).orElseThrow());
        assertEquals(CredentialPattern.JWT, CredentialPattern.firstMatch("token " + JWT).orElseThrow());
        assertEquals(
            CredentialPattern.JWT, CredentialPattern.firstMatch("unsigned " + JWT.substring(0, JWT.lastIndexOf('.') + 1)).orElseThrow()
        );
        assertEquals(CredentialPattern.PICSURE_API_KEY, CredentialPattern.firstMatch("key " + API_KEY).orElseThrow());
        assertEquals(CredentialPattern.OAUTH_TOKEN_PAIR, CredentialPattern.firstMatch(TOKEN_PAIR).orElseThrow());
        assertEquals(
            CredentialPattern.OAUTH_TOKEN_PAIR,
            CredentialPattern.firstMatch("{\"refresh_token\" : \"r-1\", \"scope\":\"openid\"}").orElseThrow()
        );
        for (
            String ordinary : List.of(
                "Bearer token missing", "uses the Bearer scheme", "displayPrefix=3tr27S00", "the \"access_token\" field was empty",
                "{\"access_token\":\"\"}", "token response fields: [id_token, scope, token_type]", "user okta-ras|subject logged in"
            )
        ) {
            assertTrue(CredentialPattern.firstMatch(ordinary).isEmpty(), ordinary);
        }
    }

    private static String fakeJwt(String subject) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(subject.getBytes(StandardCharsets.UTF_8));
    }

    private static Events run(Class<?> fixture) {
        return EngineTestKit.engine("junit-jupiter").configurationParameter("junit.jupiter.extensions.autodetection.enabled", "true")
            .selectors(selectClass(fixture)).execute().testEvents();
    }

    private static String failureMessage(Events events) {
        return events.failed().stream().findFirst().orElseThrow().getRequiredPayload(TestExecutionResult.class).getThrowable().orElseThrow()
            .getMessage();
    }

    static class DebugBearerFixture {
        private static final Logger LOGGER = LoggerFactory.getLogger(DebugBearerFixture.class);

        @Test
        void logsBearerAtDebug() {
            ((ch.qos.logback.classic.Logger) LOGGER).setLevel(Level.INFO);
            LOGGER.debug("incoming header {}", BEARER);
        }
    }

    static class ThrowableJwtFixture {
        private static final Logger LOGGER = LoggerFactory.getLogger(ThrowableJwtFixture.class);

        @Test
        void logsJwtInCause() {
            LOGGER.error("request failed", new IllegalStateException("wrapped", new IllegalArgumentException("bad token " + JWT)));
        }
    }

    static class FluentFixture {
        private static final Logger LOGGER = LoggerFactory.getLogger(FluentFixture.class);

        @Test
        void logsApiKey() {
            LOGGER.atWarn().log("rejected key {}", API_KEY);
        }

        @Test
        void logsTokenPair() {
            LOGGER.atInfo().log("token response {}", TOKEN_PAIR);
        }
    }

    static class CleanFixture {
        private static final Logger LOGGER = LoggerFactory.getLogger(CleanFixture.class);

        @Test
        void logsOrdinaryText() {
            LOGGER.info("token response fields: {}", List.of("id_token", "scope"));
            LOGGER.error("Bearer token missing", new IllegalStateException("no Authorization header"));
        }
    }

    static class OptOutFixture {
        private static final Logger LOGGER = LoggerFactory.getLogger(OptOutFixture.class);

        @Test
        @AllowsCredentialsInLogs(reason = "fixture for the opt-out")
        void logsOnPurpose() {
            LOGGER.info("documented example {}", JWT);
        }
    }

    static class BlankReasonFixture {

        @Test
        @AllowsCredentialsInLogs(reason = " ")
        void optsOutWithoutSayingWhy() {
            LoggerFactory.getLogger(BlankReasonFixture.class).info("nothing to see");
        }
    }
}
