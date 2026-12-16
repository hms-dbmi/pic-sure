package edu.harvard.dbmi.avillach.secretscanning.psama;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** The service's own client bean, to show its PSAMA calls carry the HTTP client read timeout the service is configured with. */
@SpringBootTest(properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "spring.http.client.read-timeout=200ms"})
class PsamaClientTimeoutTest {

    @RegisterExtension
    static WireMockExtension psama = PsamaClientTest.stubPsama();

    @DynamicPropertySource
    static void psamaUrl(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.psama.base-url", () -> psama.baseUrl() + "/auth");
    }

    @Autowired
    private PsamaClient client;

    @Test
    void aPsamaSlowerThanTheReadTimeoutThrowsPsamaUnavailable() {
        psama.stubFor(
            post(urlEqualTo("/auth/leaked-tokens/api-key/lookup")).willReturn(okJson("{\"status\":\"unknown\"}").withFixedDelay(3000))
        );

        assertThatExceptionOfType(PsamaUnavailableException.class).isThrownBy(() -> client.lookup("api-key", "leaked-token-under-test"));
    }
}
