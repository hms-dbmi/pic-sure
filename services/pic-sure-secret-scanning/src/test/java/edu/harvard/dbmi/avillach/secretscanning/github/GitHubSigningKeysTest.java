package edu.harvard.dbmi.avillach.secretscanning.github;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSigningKeys.KeyLookup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class GitHubSigningKeysTest {

    private static final String KEYS_PATH = "/meta/public_keys/secret_scanning";
    private static final Duration KEY_CACHE_TTL = Duration.ofHours(1);

    /** Plain HTTP/2 is off because the JDK's HTTP client and WireMock disagree about the h2c upgrade. */
    @RegisterExtension
    static WireMockExtension github =
        WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true)).build();

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-15T12:00:00Z"));
    private final GitHubTestSigner signer = new GitHubTestSigner();
    private final GitHubSigningKeys signingKeys = signingKeys(github.url(KEYS_PATH), "github_pat_test", clock);

    static GitHubSigningKeys signingKeys(String keysUrl, String token, Clock clock) {
        var gitHub = new SecretScanningProperties.GitHub(URI.create(keysUrl), token, KEY_CACHE_TTL);
        var properties = new SecretScanningProperties(gitHub, null, null, Map.of(), null, List.of(), null, false, null);
        return new GitHubSigningKeys(properties, RestClient.builder(), clock);
    }

    private static void gitHubAnswers(ResponseDefinitionBuilder response) {
        github.stubFor(get(urlEqualTo(KEYS_PATH)).willReturn(response));
    }

    private static void assertFetches(int count) {
        github.verify(count, getRequestedFor(urlEqualTo(KEYS_PATH)));
    }

    @Test
    void sendsTheTokenAndTheHeldETagAndKeepsTheListOnA304() {
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)).withHeader("ETag", "W/\"v1\""));
        github.stubFor(get(urlEqualTo(KEYS_PATH)).withHeader("If-None-Match", equalTo("W/\"v1\"")).willReturn(aResponse().withStatus(304)));

        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        github.verify(
            getRequestedFor(urlEqualTo(KEYS_PATH)).withHeader("Accept", equalTo("application/vnd.github+json"))
                .withHeader("Authorization", equalTo("Bearer github_pat_test")).withHeader("If-None-Match", absent())
        );

        clock.advance(KEY_CACHE_TTL);
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        github.verify(1, getRequestedFor(urlEqualTo(KEYS_PATH)).withHeader("If-None-Match", equalTo("W/\"v1\"")));

        // The 304 counts as a refresh, so the list is current again.
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertFetches(2);
    }

    @Test
    void sendsNoAuthorizationWhenNoTokenIsConfigured() {
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));

        assertThat(signingKeys(github.url(KEYS_PATH), "", clock).find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);

        github.verify(getRequestedFor(urlEqualTo(KEYS_PATH)).withHeader("Authorization", absent()));
    }

    @Test
    void aKeyGitHubStopsListingIsDroppedAtTheNextRefresh() {
        GitHubTestSigner retired = new GitHubTestSigner();
        gitHubAnswers(okJson(GitHubTestSigner.keyList(retired, signer)));
        assertThat(signingKeys.find(retired.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);

        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));
        clock.advance(KEY_CACHE_TTL);

        assertThat(signingKeys.find(retired.keyIdentifier())).isInstanceOf(KeyLookup.Unknown.class);
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
    }

    @Test
    void unknownIdentifiersCauseOneFetchAMinuteNotOneEach() {
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);

        IntStream.range(0, 5).forEach(i -> assertThat(signingKeys.find("unknown-" + i)).isInstanceOf(KeyLookup.Unknown.class));
        clock.advance(GitHubSigningKeys.FETCH_INTERVAL.minusSeconds(1));
        assertThat(signingKeys.find("unknown-5")).isInstanceOf(KeyLookup.Unknown.class);
        assertFetches(1);

        clock.advance(Duration.ofSeconds(1));
        IntStream.range(6, 11).forEach(i -> assertThat(signingKeys.find("unknown-" + i)).isInstanceOf(KeyLookup.Unknown.class));
        assertFetches(2);
    }

    @Test
    void aKeyGitHubStartsListingIsFoundByTheRefetchItsIdentifierTriggers() {
        GitHubTestSigner rotatedIn = new GitHubTestSigner();
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);

        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer, rotatedIn)));
        clock.advance(GitHubSigningKeys.FETCH_INTERVAL);

        assertThat(signingKeys.find(rotatedIn.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
    }

    static Stream<ResponseDefinitionBuilder> failedFetches() {
        return Stream.of(serverError(), aResponse().withStatus(403), okJson("{\"public_keys\":"), okJson("{\"public_keys\":[]}"));
    }

    @ParameterizedTest
    @MethodSource("failedFetches")
    void aFailedRefreshKeepsTheHeldListAndIsRetriedAfterTenSeconds(ResponseDefinitionBuilder failure, CapturedOutput output) {
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);

        gitHubAnswers(failure);
        clock.advance(KEY_CACHE_TTL);
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertFetches(2);
        assertThat(output).contains("the held list stays in use");

        clock.advance(GitHubSigningKeys.FETCH_INTERVAL_AFTER_FAILURE);
        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertFetches(3);
    }

    @Test
    void gitHubDownWithNoListHeldIsUnavailableAndAskedAgainOnlyAfterTenSeconds() {
        gitHubAnswers(aResponse().withStatus(503));
        IntStream.range(0, 3).forEach(i -> assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Unavailable.class));
        assertFetches(1);

        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)));
        clock.advance(GitHubSigningKeys.FETCH_INTERVAL_AFTER_FAILURE);

        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertFetches(2);
    }

    @Test
    void keysThatDoNotParseOrAreNotP256AreSkippedAndTheOthersStillWork(CapturedOutput output) {
        Map<String, String> published = new LinkedHashMap<>();
        published.put("not-pem", "not a PEM block");
        published.put("not-a-key", "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n");
        published.put("p-384", GitHubTestSigner.publicKeyPemOnCurve("secp384r1"));
        published.put(signer.keyIdentifier(), signer.publicKeyPem());
        gitHubAnswers(okJson(GitHubTestSigner.keyList(published)));

        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Found.class);
        assertThat(List.of("not-pem", "not-a-key", "p-384")).allSatisfy(identifier -> {
            assertThat(signingKeys.find(identifier)).isInstanceOf(KeyLookup.Unknown.class);
            assertThat(output).contains("is not a P-256 public key in PEM: " + identifier);
        });
    }

    @Test
    void concurrentFirstCallsMakeOneRequest() throws Exception {
        // The answer is held back so every caller arrives while the first one's fetch is still running.
        gitHubAnswers(okJson(GitHubTestSigner.keyList(signer)).withFixedDelay(300));
        int callers = 8;
        CountDownLatch start = new CountDownLatch(1);
        Callable<KeyLookup> lookup = () -> {
            start.await();
            return signingKeys.find(signer.keyIdentifier());
        };

        try (ExecutorService executor = Executors.newFixedThreadPool(callers)) {
            List<Future<KeyLookup>> results = IntStream.range(0, callers).mapToObj(i -> executor.submit(lookup)).toList();
            start.countDown();
            for (Future<KeyLookup> result : results) {
                assertThat(result.get()).isInstanceOf(KeyLookup.Found.class);
            }
        }
        assertFetches(1);
    }
}
