package edu.harvard.hms.dbmi.avillach.gateway.routing;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.binaryEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * GitHub's secret scanning alerts reach the service through the public {@code POST /secret-scanning} route without a token, with the body
 * bytes and both signature headers exactly as sent, since the service verifies GitHub's signature over the raw body.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SecretScanningRouteTest {

    private static final String KEY_ID_HEADER = "Github-Public-Key-Identifier";
    private static final String SIGNATURE_HEADER = "Github-Public-Key-Signature";
    private static final String KEY_ID = "synthetic-key-identifier";
    private static final String SIGNATURE = "c3ludGhldGljLXNpZ25hdHVyZQ==";

    // Spacing, tab and newlines a parse-and-reserialise would change, so only an unchanged pass-through matches byte for byte.
    private static final byte[] BODY =
        "[ {\"token\" :  \"example-leaked-value\",\n\t\"type\":\"pic_sure_api_key\" ,\"url\":\"\",  \"source\":\"content\"}  ]\n"
            .getBytes(StandardCharsets.UTF_8);

    static WireMockServer secretScanningStub;

    @DynamicPropertySource
    static void secretScanningUrl(DynamicPropertyRegistry registry) {
        secretScanningStub = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true));
        secretScanningStub.start();
        registry.add("SECRET_SCANNING_URL", secretScanningStub::baseUrl);
    }

    @AfterAll
    static void stopStub() {
        secretScanningStub.stop();
    }

    @BeforeEach
    void resetStub() {
        secretScanningStub.resetAll();
        secretScanningStub.stubFor(post(urlEqualTo("/")).willReturn(aResponse().withStatus(200)));
    }

    @Autowired
    private TestRestTemplate rest;

    @LocalServerPort
    int port;

    /** The loopback address, not {@code localhost}; see {@code LoggingRouteTest#url}. */
    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private ResponseEntity<String> postAlert() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, "application/json");
        headers.set(KEY_ID_HEADER, KEY_ID);
        headers.set(SIGNATURE_HEADER, SIGNATURE);
        return rest.exchange(url("/secret-scanning"), HttpMethod.POST, new HttpEntity<>(BODY, headers), String.class);
    }

    @Test
    void anUnauthenticatedAlertReachesTheServiceRootWithItsBodyAndSignatureHeadersUnchanged() {
        ResponseEntity<String> response = postAlert();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        secretScanningStub.verify(
            postRequestedFor(urlEqualTo("/")).withRequestBody(binaryEqualTo(BODY)).withHeader(KEY_ID_HEADER, equalTo(KEY_ID))
                .withHeader(SIGNATURE_HEADER, equalTo(SIGNATURE))
        );
    }

    @Test
    void aGetIsNotPublic() {
        ResponseEntity<String> response = rest.getForEntity(url("/secret-scanning"), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        secretScanningStub.verify(0, anyRequestedFor(anyUrl()));
    }

    /** A path below the route is not forwarded, even one a gateway-wide public rule such as the {@code /openapi.json} suffix admits. */
    @Test
    void onlyTheExactPathReachesTheService() {
        ResponseEntity<String> response = rest.getForEntity(url("/secret-scanning/openapi.json"), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        secretScanningStub.verify(0, anyRequestedFor(anyUrl()));
    }

    /** The service may hold an alert for its 10-second response deadline; the gateway sets no proxy read timeout that would cut it off. */
    @Test
    void aServiceAnsweringAfterElevenSecondsStillReturnsItsResponse() {
        secretScanningStub.stubFor(post(urlEqualTo("/")).willReturn(aResponse().withStatus(200).withBody("late").withFixedDelay(11_000)));

        ResponseEntity<String> response = postAlert();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo("late");
    }
}
