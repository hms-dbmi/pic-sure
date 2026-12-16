package edu.harvard.dbmi.avillach.secretscanning.tokens;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.NotOurs;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.atomic.AtomicReference;

import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.HEADER;
import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.PAYLOAD;
import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.SIGNATURE;
import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.USER_KEY;
import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.jwt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

/** Classifies against the token types in the shipped application.yml, the way the running service does. */
class TokenTypeRegistryTest {

    /** Leaves out the OS environment, so a developer's exported settings can't change the shipped defaults. */
    private static final ApplicationContextRunner RUNNER = new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().getPropertySources().remove(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
        .withInitializer(new ConfigDataApplicationContextInitializer()).withUserConfiguration(RegistryConfig.class)
        .withBean(TokenTypeRegistry.class).withPropertyValues("PSAMA_APPLICATION_TOKEN=test-application-token");

    private static final TokenTypeRegistry REGISTRY = registry();

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SecretScanningProperties.class)
    static class RegistryConfig {
    }

    /** Minted by running PSAMA's {@code ApiKeyService.checksum} over fixed bodies; the old Go port's vectors. */
    @ParameterizedTest
    @CsvSource(
        {"picsure_u_00000000000000000000000000000000000000000003tr27S, api-key-user",
            "picsure_u_zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz3LBIiN, api-key-user",
            "picsure_u_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju, api-key-user",
            "picsure_u_AbCdEfGhIjKlMnOpQrStUvWxYz0123456789aBcDeFg00bnVS, api-key-user",
            "picsure_p_00000000000000000000000000000000000000000002jbA3t, api-key-platform",
            "picsure_p_zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz4VTNHU, api-key-platform",
            "picsure_p_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR4E1Jzt, api-key-platform",
            "picsure_p_AbCdEfGhIjKlMnOpQrStUvWxYz0123456789aBcDeFg1Bbs5F, api-key-platform"}
    )
    void javaMintedApiKeysAreRecognised(String token, String typeName) {
        assertThat(REGISTRY.classify(token)).isInstanceOfSatisfying(Recognised.class, type -> {
            assertThat(type.name()).isEqualTo(typeName);
            assertThat(type.psamaType()).isEqualTo("api-key");
        });
    }

    @Test
    void apiKeyTypesCarryTheirSettings() {
        assertThat(REGISTRY.classify(USER_KEY))
            .isEqualTo(new Recognised("api-key-user", "picsure_u_", Format.API_KEY_CHECKSUM, "api-key", true, true));
    }

    /** The last value has the right checksum for its non-base62 body, from PSAMA's {@code ApiKeyServiceTest}. */
    @ParameterizedTest
    @ValueSource(
        strings = {"picsure_u_3tr27SAbQx9LmN0pVwYzX2345abcdeFGHIJklmnoPQR339Uju",
            "picsure_u_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uj", "picsure_u_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju0",
            "picsure_u_3tr27SAbQx9LmN0pVwYz-2345abcdeFGHIJklmnoPQR339Uju", "picsure_p_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju",
            "picsure_u_", "picsure_u_!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!2GIGVO"}
    )
    void apiKeyWithAChangedCharacterWrongLengthOrNonBase62CharacterIsNotOurs(String token) {
        assertThat(REGISTRY.classify(token)).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"picsure_s_3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju", "3tr27SAbQx9LmN0pVwYz12345abcdeFGHIJklmnoPQR339Uju", ""}
    )
    void tokenWithNoConfiguredPrefixIsNotOurs(String token) {
        assertThat(REGISTRY.classify(token)).isEqualTo(new NotOurs(Reason.UNKNOWN_PREFIX));
    }

    @ParameterizedTest
    @CsvSource(
        {"picsure_l_, long-term, long-term-token, true, true", "picsure_a_, auth, auth-token, true, true",
            "picsure_i_, introspection, introspection-token, false, false"}
    )
    void eachJwtPrefixIsRecognised(String prefix, String name, String psamaType, boolean autoRevoke, boolean notifyOwner) {
        assertThat(REGISTRY.classify(jwt(prefix))).isEqualTo(new Recognised(name, prefix, Format.JWT, psamaType, autoRevoke, notifyOwner));
    }

    @Test
    void jwtWithTwoSegmentsAnEmptySegmentOrNoJsonHeaderIsNotOurs() {
        String prefix = "picsure_l_";
        assertThat(REGISTRY.classify(prefix + HEADER + "." + PAYLOAD)).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + HEADER + "." + PAYLOAD + ".")).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + HEADER + ".." + SIGNATURE)).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + "." + PAYLOAD + "." + SIGNATURE)).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + "eyJ." + PAYLOAD + "." + SIGNATURE)).isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + PAYLOAD.replaceFirst("^eyJ", "abc") + "." + PAYLOAD + "." + SIGNATURE))
            .isEqualTo(new NotOurs(Reason.BAD_FORMAT));
        assertThat(REGISTRY.classify(prefix + HEADER + "." + PAYLOAD + "." + SIGNATURE + "." + SIGNATURE))
            .isEqualTo(new NotOurs(Reason.BAD_FORMAT));
    }

    @Test
    void aTypesOwnAutoRevokeSettingBeatsTheDefault() {
        var defaultOff = registry("AUTO_REVOKE_DEFAULT=false", "secret-scanning.types.long-term.auto-revoke=true");
        assertThat(defaultOff.classify(jwt("picsure_l_")))
            .isInstanceOfSatisfying(Recognised.class, type -> assertThat(type.autoRevoke()).isTrue());
        assertThat(defaultOff.classify(jwt("picsure_a_")))
            .isInstanceOfSatisfying(Recognised.class, type -> assertThat(type.autoRevoke()).isFalse());

        var defaultOn = registry("AUTO_REVOKE_DEFAULT=true");
        assertThat(defaultOn.classify(jwt("picsure_i_")))
            .isInstanceOfSatisfying(Recognised.class, type -> assertThat(type.autoRevoke()).isFalse());
    }

    private static TokenTypeRegistry registry(String... properties) {
        var registry = new AtomicReference<TokenTypeRegistry>();
        RUNNER.withPropertyValues(properties).run(context -> registry.set(context.getBean(TokenTypeRegistry.class)));
        return registry.get();
    }
}
