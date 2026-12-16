package edu.harvard.dbmi.avillach.secretscanning.github;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSigningKeys.KeyLookup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/** The key cache as the application context builds it, so that the shipped HTTP client settings apply. */
@SpringBootTest(properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "secret-scanning.github.token="})
class GitHubSigningKeysRedirectTest {

    private static final String ELSEWHERE = "/elsewhere";

    @RegisterExtension
    static WireMockExtension github = GitHubKeyServer.wireMock();

    @DynamicPropertySource
    static void keysUrl(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.github.keys-url", () -> github.url(GitHubKeyServer.KEYS_PATH));
    }

    @Autowired
    private GitHubSigningKeys signingKeys;

    @Test
    void aRedirectFromTheKeyEndpointIsAFailedFetchAndItsTargetIsNeverCalled() {
        GitHubTestSigner signer = new GitHubTestSigner();
        github.stubFor(
            get(urlEqualTo(GitHubKeyServer.KEYS_PATH)).willReturn(aResponse().withStatus(307).withHeader("Location", github.url(ELSEWHERE)))
        );
        github.stubFor(get(urlEqualTo(ELSEWHERE)).willReturn(okJson(GitHubTestSigner.keyList(signer))));

        assertThat(signingKeys.find(signer.keyIdentifier())).isInstanceOf(KeyLookup.Unavailable.class);
        github.verify(0, getRequestedFor(urlEqualTo(ELSEWHERE)));
    }
}
