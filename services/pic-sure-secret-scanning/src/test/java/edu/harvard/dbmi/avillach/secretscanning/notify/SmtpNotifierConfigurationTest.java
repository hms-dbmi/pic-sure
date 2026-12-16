package edu.harvard.dbmi.avillach.secretscanning.notify;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Smtp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

/** Whether the SMTP notifier exists, through the environment names the shipped application.yml maps. Nothing here opens a socket. */
@ExtendWith(OutputCaptureExtension.class)
class SmtpNotifierConfigurationTest {

    private static final String[] CONFIGURED = {"SMTP_HOST=smtp.example.org", "SMTP_FROM=secret-scanning@example.org",
        "SMTP_USERNAME=test-smtp-user", "SMTP_PASSWORD=test-smtp-password", "ALERT_RECIPIENTS=security@example.org"};

    @Test
    void theShippedBlankSettingsLeaveSmtpOffWithAWarning(CapturedOutput output) {
        startup().run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(SmtpNotifier.class);
            assertThat(output.getOut()).contains(
                "The SMTP notifier is off because these settings are blank: secret-scanning.notifiers.smtp.host (SMTP_HOST), "
                    + "secret-scanning.notifiers.smtp.from (SMTP_FROM)"
            );
        });
    }

    @Test
    void aBlankSenderLeavesSmtpOffAndNamesOnlyTheSender(CapturedOutput output) {
        startup().withPropertyValues(CONFIGURED).withPropertyValues("SMTP_FROM=").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(SmtpNotifier.class);
            assertThat(output.getOut())
                .contains("The SMTP notifier is off because these settings are blank: secret-scanning.notifiers.smtp.from (SMTP_FROM)")
                .doesNotContain("(SMTP_HOST)", "test-smtp-password", "test-smtp-user", "security@example.org");
        });
    }

    @Test
    void aMalformedSenderFailsStartup() {
        startup().withPropertyValues(CONFIGURED).withPropertyValues("SMTP_FROM=not an address").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("notifiers.smtp.from");
        });
    }

    @Test
    void aHostAndSenderTurnSmtpOnWithoutAWarning(CapturedOutput output) {
        startup().withPropertyValues(CONFIGURED).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(SmtpNotifier.class);
            assertThat(output.getOut()).doesNotContain("SMTP notifier is off", "test-smtp-password");
        });
    }

    @Test
    void requireNotifierFailsStartupWhenTheSmtpHostIsBlankAndTheWarningNamesIt(CapturedOutput output) {
        startup().withPropertyValues(CONFIGURED).withPropertyValues("SMTP_HOST=", "REQUIRE_NOTIFIER=true").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                .hasStackTraceContaining("require-notifier is true, but no notifier other than the log notifier is configured");
            assertThat(output.getOut())
                .contains("The SMTP notifier is off because these settings are blank: secret-scanning.notifiers.smtp.host (SMTP_HOST)");
        });
    }

    @Test
    void requireNotifierIsMetBySmtp() {
        startup().withPropertyValues(CONFIGURED).withPropertyValues("REQUIRE_NOTIFIER=true")
            .run(context -> assertThat(context).hasNotFailed().hasSingleBean(SmtpNotifier.class));
    }

    @Test
    void smtpWithoutAlertRecipientsFailsStartup() {
        startup().withPropertyValues(CONFIGURED).withPropertyValues("ALERT_RECIPIENTS=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("secret-scanning.alert-recipients (ALERT_RECIPIENTS) is empty");
        });
    }

    @Test
    void theMailSessionRequiresStartTlsAndTimesOut() {
        var sender = SmtpNotifierConfiguration
            .mailSender(new Smtp("smtp.example.org", 587, "test-smtp-user", "test-smtp-password", "secret-scanning@example.org"));

        assertThat(sender.getHost()).isEqualTo("smtp.example.org");
        assertThat(sender.getPort()).isEqualTo(587);
        assertThat(sender.getUsername()).isEqualTo("test-smtp-user");
        assertThat(sender.getPassword()).isEqualTo("test-smtp-password");
        assertThat(sender.getJavaMailProperties()).containsEntry("mail.smtp.starttls.enable", "true")
            .containsEntry("mail.smtp.starttls.required", "true").containsEntry("mail.smtp.ssl.checkserveridentity", "true")
            .containsEntry("mail.smtp.auth", "true").containsEntry("mail.smtp.connectiontimeout", "2000")
            .containsEntry("mail.smtp.timeout", "5000").containsEntry("mail.smtp.writetimeout", "5000");
    }

    @Test
    void aBlankUsernameSendsWithoutAuthentication() {
        var sender = SmtpNotifierConfiguration.mailSender(new Smtp("smtp.example.org", 25, "", "", "secret-scanning@example.org"));

        assertThat(sender.getUsername()).isNull();
        assertThat(sender.getJavaMailProperties()).containsEntry("mail.smtp.auth", "false")
            .containsEntry("mail.smtp.starttls.required", "true");
    }

    /** The shipped application.yml without the OS environment, as {@code NotificationDispatcherTest} loads it. */
    private static ApplicationContextRunner startup() {
        return new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment().getPropertySources().remove(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withInitializer(new ConfigDataApplicationContextInitializer()).withUserConfiguration(NotifyConfig.class)
            .withPropertyValues("PSAMA_APPLICATION_TOKEN=test-application-token");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({SecretScanningProperties.class, LifecycleProperties.class})
    @Import({NotificationDispatcher.class, NotificationPolicy.class, LogNotifier.class, SmtpNotifierConfiguration.class})
    static class NotifyConfig {
    }
}
