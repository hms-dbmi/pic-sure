package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.AutoRevoke;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.OwnerEmail;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.TokenType;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.tokens.LeakedToken;
import edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens;
import edu.harvard.dbmi.avillach.secretscanning.tokens.TokenTypeRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

/**
 * Sending, retrying and the startup check. Retries pause for no time at all, and the tests wait on what the notifiers saw, not on a clock.
 */
@ExtendWith(OutputCaptureExtension.class)
class NotificationDispatcherTest {

    private static final SecretScanningProperties PROPERTIES = new SecretScanningProperties(
        null, null, new AutoRevoke(true),
        Map.of("api-key-user", new TokenType("picsure_u_", "api-key", Format.API_KEY_CHECKSUM, null, true)), new OwnerEmail(List.of()),
        List.of("security@example.org"), null, false, null, "", "", ""
    );
    private static final LeakedToken TOKEN =
        new LeakedToken(SyntheticTokens.USER_KEY, new TokenTypeRegistry(PROPERTIES).classify(SyntheticTokens.USER_KEY));
    private static final Outcome FAILED =
        new Outcome(TOKEN, Action.FAILED, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

    private NotificationDispatcher dispatcher;

    @AfterEach
    void close() throws InterruptedException {
        if (dispatcher != null) {
            dispatcher.close();
        }
    }

    private NotificationDispatcher dispatcher(Notifier... notifiers) {
        LifecycleProperties lifecycle = new LifecycleProperties();
        lifecycle.setTimeoutPerShutdownPhase(Duration.ofSeconds(30));
        dispatcher =
            new NotificationDispatcher(new NotificationPolicy(PROPERTIES), List.of(notifiers), PROPERTIES, lifecycle, Duration.ZERO);
        return dispatcher;
    }

    @Test
    void aNotifierThatFailsTwiceThenSucceedsIsCalledThreeTimes() throws InterruptedException {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch sent = new CountDownLatch(1);

        dispatcher(notification -> {
            if (calls.incrementAndGet() < 3) {
                throw new IllegalStateException("synthetic failure");
            }
            sent.countDown();
        }).onOutcome("test-request", FAILED);

        assertThat(sent.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(calls).hasValue(3);
    }

    @Test
    void aNotifierThatAlwaysFailsDoesNotStopAnotherAndIsLoggedWithTheSha256(CapturedOutput output) throws InterruptedException {
        AtomicInteger calls = new AtomicInteger();
        BlockingQueue<Notification> received = new LinkedBlockingQueue<>();

        dispatcher(notification -> {
            calls.incrementAndGet();
            throw new IllegalStateException("synthetic failure quoting " + notification.recipients());
        }, received::add).onOutcome("test-request", FAILED);

        assertThat(received.poll(30, TimeUnit.SECONDS)).extracting(Notification::sha256).isEqualTo(TOKEN.sha256());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(
            () -> assertThat(output.getOut()).contains(
                "gave up on the ALERT notification for sha256 " + TOKEN.sha256() + " after 3 attempts: java.lang.IllegalStateException"
            )
        );
        assertThat(calls).hasValue(3);
        assertThat(output.getOut()).doesNotContain("synthetic failure", "security@example.org");
    }

    @Test
    void anOutcomeIsHandedOverWithoutWaitingForTheNotifiers() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(1);

        dispatcher(notification -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            sent.countDown();
        }).onOutcome("test-request", FAILED);

        assertThat(sent.getCount()).isEqualTo(1);
        release.countDown();
        assertThat(sent.await(30, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void requireNotifierWithOnlyTheLogNotifierFailsStartup() {
        assertRequireNotifierFails(startup().withPropertyValues("secret-scanning.require-notifier=true"));
        assertRequireNotifierFails(startup().withPropertyValues("REQUIRE_NOTIFIER=true"));
    }

    @Test
    void requireNotifierIsMetByAnyOtherNotifier() {
        startup().withPropertyValues("REQUIRE_NOTIFIER=true").withUserConfiguration(AnotherNotifier.class)
            .run(context -> assertThat(context).hasNotFailed());
        startup().run(context -> assertThat(context).hasNotFailed());
    }

    private static void assertRequireNotifierFails(ApplicationContextRunner runner) {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                .hasStackTraceContaining("require-notifier is true, but no notifier other than the log notifier is configured");
        });
    }

    /** The shipped application.yml without the OS environment, as {@code SecretScanningPropertiesTest} loads it. */
    private static ApplicationContextRunner startup() {
        return new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment().getPropertySources().remove(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withInitializer(new ConfigDataApplicationContextInitializer()).withUserConfiguration(NotifyConfig.class)
            .withPropertyValues("PSAMA_APPLICATION_TOKEN=test-application-token");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({SecretScanningProperties.class, LifecycleProperties.class})
    @Import({NotificationDispatcher.class, NotificationPolicy.class, LogNotifier.class})
    static class NotifyConfig {
    }

    @Configuration(proxyBeanMethods = false)
    static class AnotherNotifier {

        @Bean
        Notifier anotherNotifier() {
            return notification -> {
            };
        }
    }
}
