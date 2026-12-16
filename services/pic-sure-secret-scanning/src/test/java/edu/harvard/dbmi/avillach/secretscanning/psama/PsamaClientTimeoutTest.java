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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The service's own client bean, to show its PSAMA calls carry the HTTP client read timeout the service is configured with. */
@SpringBootTest(properties = {"PSAMA_APPLICATION_TOKEN=" + PsamaClientTest.APPLICATION_TOKEN, "spring.http.client.read-timeout=200ms"})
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

        PsamaUnavailableException failure =
            catchThrowableOfType(PsamaUnavailableException.class, () -> client.lookup("api-key", PsamaClientTest.TOKEN));

        assertThat(failure).hasMessageContaining("could not be reached");
        assertThat(PsamaClientTest.stackTrace(failure)).doesNotContain(PsamaClientTest.TOKEN, PsamaClientTest.APPLICATION_TOKEN);
    }
}
