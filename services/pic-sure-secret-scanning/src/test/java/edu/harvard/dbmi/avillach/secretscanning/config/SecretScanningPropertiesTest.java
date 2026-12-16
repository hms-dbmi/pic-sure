package edu.harvard.dbmi.avillach.secretscanning.config;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.TokenType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

/** Binds the shipped application.yml, with test overrides on top, the way the running service does. */
class SecretScanningPropertiesTest {

    /** Leaves out the OS environment, so a developer's exported settings can't change what the shipped defaults bind to. */
    private static final ApplicationContextRunner WITHOUT_ENVIRONMENT = new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().getPropertySources().remove(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
        .withInitializer(new ConfigDataApplicationContextInitializer()).withUserConfiguration(PropertiesConfig.class);

    private final ApplicationContextRunner runner =
        WITHOUT_ENVIRONMENT.withPropertyValues("PSAMA_APPLICATION_TOKEN=test-application-token");

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SecretScanningProperties.class)
    static class PropertiesConfig {
    }

    @Test
    void shippedSettingsBindWithTheFiveTokenTypes() {
        runner.run(context -> {
            SecretScanningProperties properties = context.getBean(SecretScanningProperties.class);

            assertThat(properties.types()).containsOnlyKeys("api-key-user", "api-key-platform", "long-term", "auth", "introspection");
            assertThat(properties.types().get("api-key-user"))
                .isEqualTo(new TokenType("picsure_u_", "api-key", Format.API_KEY_CHECKSUM, null, true));
            assertThat(properties.types().get("api-key-platform"))
                .isEqualTo(new TokenType("picsure_p_", "api-key", Format.API_KEY_CHECKSUM, null, true));
            assertThat(properties.types().get("long-term"))
                .isEqualTo(new TokenType("picsure_l_", "long-term-token", Format.JWT, null, true));
            assertThat(properties.types().get("auth")).isEqualTo(new TokenType("picsure_a_", "auth-token", Format.JWT, null, true));
            assertThat(properties.types().get("introspection"))
                .isEqualTo(new TokenType("picsure_i_", "introspection-token", Format.JWT, false, false));

            assertThat(properties.github().keysUrl()).isEqualTo(URI.create("https://api.github.com/meta/public_keys/secret_scanning"));
            assertThat(properties.github().keyCacheTtl()).isEqualTo(Duration.ofHours(1));
            assertThat(properties.psama().baseUrl()).isEqualTo(URI.create("http://psama:8090/auth"));
            assertThat(properties.psama().applicationToken()).isEqualTo("test-application-token");
            assertThat(properties.alertRecipients()).isEmpty();
            assertThat(properties.ownerEmail().connections()).isEmpty();
            assertThat(properties.notifiers().smtp().port()).isEqualTo(587);
            assertThat(properties.requireNotifier()).isFalse();
            assertThat(properties.responseDeadline()).isEqualTo(Duration.ofSeconds(10));
            assertThat(properties.deploymentName()).isEmpty();
            assertThat(properties.runbookUrl()).isEmpty();
            assertThat(properties.supportContact()).isEmpty();
        });
    }

    @Test
    void messageSettingsBindFromTheEnvironment() {
        runner.withPropertyValues(
            "DEPLOYMENT_NAME=Test Deployment", "RUNBOOK_URL=https://runbook.example.org/secret-scanning", "SUPPORT_CONTACT=help@example.org"
        ).run(context -> {
            SecretScanningProperties properties = context.getBean(SecretScanningProperties.class);

            assertThat(properties.deploymentName()).isEqualTo("Test Deployment");
            assertThat(properties.runbookUrl()).isEqualTo("https://runbook.example.org/secret-scanning");
            assertThat(properties.supportContact()).isEqualTo("help@example.org");
        });
    }

    @Test
    void aTypeWithoutItsOwnSettingFollowsTheAutoRevokeDefault() {
        runner.withPropertyValues("AUTO_REVOKE_DEFAULT=false").run(context -> {
            SecretScanningProperties properties = context.getBean(SecretScanningProperties.class);

            assertThat(properties.autoRevokeFor(properties.types().get("api-key-user"))).isFalse();
            assertThat(properties.autoRevokeFor(properties.types().get("introspection"))).isFalse();
        });
        runner.run(context -> {
            SecretScanningProperties properties = context.getBean(SecretScanningProperties.class);

            assertThat(properties.autoRevokeFor(properties.types().get("api-key-user"))).isTrue();
            assertThat(properties.autoRevokeFor(properties.types().get("introspection"))).isFalse();
        });
    }

    @Test
    void listsBindFromCommaSeparatedEnvironmentValues() {
        runner.withPropertyValues("ALERT_RECIPIENTS=security@example.org, ops@example.org", "OWNER_EMAIL_CONNECTIONS=fence,okta")
            .run(context -> {
                SecretScanningProperties properties = context.getBean(SecretScanningProperties.class);

                assertThat(properties.alertRecipients()).containsExactly("security@example.org", "ops@example.org");
                assertThat(properties.ownerEmail().connections()).containsExactly("fence", "okta");
            });
    }

    @Test
    void missingApplicationTokenFailsStartup() {
        WITHOUT_ENVIRONMENT.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("psama.applicationToken': rejected value []");
        });
    }

    @Test
    void blankPrefixFailsStartup() {
        assertStartupFails("types[auth].prefix': rejected value []", "secret-scanning.types.auth.prefix=");
    }

    @Test
    void duplicatePrefixFailsStartup() {
        assertStartupFails("have the same prefix picsure_u_", "secret-scanning.types.auth.prefix=picsure_u_");
    }

    @Test
    void prefixThatStartsAnotherFailsStartup() {
        assertStartupFails(
            "the prefix picsure_ of catch-all is the start of the prefix", "secret-scanning.types.catch-all.prefix=picsure_",
            "secret-scanning.types.catch-all.psama-type=api-key", "secret-scanning.types.catch-all.format=jwt"
        );
    }

    @Test
    void blankPsamaTypeFailsStartup() {
        assertStartupFails("types[auth].psamaType': rejected value []", "secret-scanning.types.auth.psama-type=");
    }

    @Test
    void unknownFormatFailsStartup() {
        assertStartupFails("No enum constant", "secret-scanning.types.auth.format=pem");
    }

    @Test
    void alertRecipientThatIsNotAnEmailAddressFailsStartup() {
        assertStartupFails("alertRecipients[1]': rejected value [not-an-address]", "ALERT_RECIPIENTS=security@example.org,not-an-address");
    }

    private void assertStartupFails(String expectedMessage, String... properties) {
        runner.withPropertyValues(properties).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining(expectedMessage);
        });
    }
}
