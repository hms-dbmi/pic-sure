package edu.harvard.dbmi.avillach.secretscanning.github;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Invalid;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.KeysUnavailable;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Verified;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class GitHubSignatureVerifierTest {

    private static final String KEYS_PATH = "/meta/public_keys/secret_scanning";
    private static final GitHubSampleRequest SAMPLE = GitHubSampleRequest.load();

    /** Plain HTTP/2 is off because the JDK's HTTP client and WireMock disagree about the h2c upgrade. */
    @RegisterExtension
    static WireMockExtension github =
        WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true)).build();

    private final GitHubSignatureVerifier verifier = new GitHubSignatureVerifier(
        GitHubSigningKeysTest.signingKeys(github.url(KEYS_PATH), "", new MutableClock(Instant.parse("2026-12-15T12:00:00Z")))
    );

    private static void gitHubPublishes(String keyList) {
        github.stubFor(get(urlEqualTo(KEYS_PATH)).willReturn(okJson(keyList)));
    }

    @Test
    void gitHubsPublishedSampleVerifiesAgainstItsPublishedKeys() {
        gitHubPublishes(GitHubSampleRequest.keyList());

        assertThat(verifier.verify(SAMPLE.body(), SAMPLE.keyIdentifier(), SAMPLE.signature())).isEqualTo(new Verified());
    }

    @Test
    void theSampleWithOneBodyByteChangedIsInvalid() {
        gitHubPublishes(GitHubSampleRequest.keyList());
        byte[] changed = SAMPLE.body().clone();
        changed[changed.length / 2] ^= 1;

        assertThat(verifier.verify(changed, SAMPLE.keyIdentifier(), SAMPLE.signature())).isEqualTo(new Invalid(Reason.SIGNATURE_MISMATCH));
    }

    @Test
    void theSampleUnderTheOtherListedKeysIdentifierIsInvalid() {
        gitHubPublishes(GitHubSampleRequest.keyList());

        assertThat(verifier.verify(SAMPLE.body(), GitHubSampleRequest.OTHER_KEY_IDENTIFIER, SAMPLE.signature()))
            .isEqualTo(new Invalid(Reason.SIGNATURE_MISMATCH));
    }

    @Test
    void theSampleWithATruncatedSignatureIsInvalid() {
        gitHubPublishes(GitHubSampleRequest.keyList());
        String truncated = SAMPLE.signature().substring(0, SAMPLE.signature().length() - 8);

        assertThat(verifier.verify(SAMPLE.body(), SAMPLE.keyIdentifier(), truncated)).isEqualTo(new Invalid(Reason.MALFORMED_SIGNATURE));
    }

    @Test
    void aBodySignedWithExtraWhitespaceVerifiesOnlyWhenTheExactBytesArePassed() {
        GitHubTestSigner signer = new GitHubTestSigner();
        gitHubPublishes(GitHubTestSigner.keyList(signer));
        byte[] spaced = "[ { \"token\" : \"some_token\" } ]\n".getBytes(StandardCharsets.UTF_8);
        byte[] compact = "[{\"token\":\"some_token\"}]".getBytes(StandardCharsets.UTF_8);
        String signature = signer.sign(spaced);

        assertThat(verifier.verify(spaced, signer.keyIdentifier(), signature)).isEqualTo(new Verified());
        assertThat(verifier.verify(compact, signer.keyIdentifier(), signature)).isEqualTo(new Invalid(Reason.SIGNATURE_MISMATCH));
    }

    static Stream<Arguments> headersThatNeedNoKey() {
        return Stream.of(
            arguments(null, SAMPLE.signature(), Reason.MISSING_HEADER), arguments(" ", SAMPLE.signature(), Reason.MISSING_HEADER),
            arguments(SAMPLE.keyIdentifier(), null, Reason.MISSING_HEADER), arguments(SAMPLE.keyIdentifier(), "", Reason.MISSING_HEADER),
            arguments(SAMPLE.keyIdentifier(), "not base64!", Reason.MALFORMED_SIGNATURE)
        );
    }

    @ParameterizedTest
    @MethodSource("headersThatNeedNoKey")
    void aBlankHeaderOrASignatureThatIsNotBase64IsInvalidWithoutAskingGitHub(String keyIdentifier, String signature, Reason reason) {
        assertThat(verifier.verify(SAMPLE.body(), keyIdentifier, signature)).isEqualTo(new Invalid(reason));

        github.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void anIdentifierGitHubDoesNotListIsInvalid() {
        gitHubPublishes(GitHubSampleRequest.keyList());

        assertThat(verifier.verify(SAMPLE.body(), "0000", SAMPLE.signature())).isEqualTo(new Invalid(Reason.UNKNOWN_KEY));
    }

    @Test
    void withNoKeyListTheAnswerIsKeysUnavailable() {
        github.stubFor(get(urlEqualTo(KEYS_PATH)).willReturn(aResponse().withStatus(503)));

        assertThat(verifier.verify(SAMPLE.body(), SAMPLE.keyIdentifier(), SAMPLE.signature())).isEqualTo(new KeysUnavailable());
    }
}
