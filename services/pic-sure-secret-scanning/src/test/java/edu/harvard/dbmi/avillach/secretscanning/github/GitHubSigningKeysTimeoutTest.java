package edu.harvard.dbmi.avillach.secretscanning.github;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.KeysUnavailable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/** The running service's verifier, to show its key fetches carry the HTTP client timeouts the service is configured with. */
@SpringBootTest(properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "spring.http.client.read-timeout=200ms"})
class GitHubSigningKeysTimeoutTest {

    private static final String KEYS_PATH = "/meta/public_keys/secret_scanning";

    /** Plain HTTP/2 is off because the JDK's HTTP client and WireMock disagree about the h2c upgrade. */
    @RegisterExtension
    static WireMockExtension github =
        WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true)).build();

    @DynamicPropertySource
    static void keysUrl(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.github.keys-url", () -> github.url(KEYS_PATH));
    }

    @Autowired
    private GitHubSignatureVerifier verifier;

    @Test
    void aKeyEndpointSlowerThanTheReadTimeoutLeavesTheKeysUnavailable() {
        GitHubSampleRequest sample = GitHubSampleRequest.load();
        github.stubFor(get(urlEqualTo(KEYS_PATH)).willReturn(okJson(GitHubSampleRequest.keyList()).withFixedDelay(1500)));

        assertThat(verifier.verify(sample.body(), sample.keyIdentifier(), sample.signature())).isEqualTo(new KeysUnavailable());
    }
}
