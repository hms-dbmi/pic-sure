package edu.harvard.dbmi.avillach.secretscanning.psama;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Found;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Inactive;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Revoked;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Unknown;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The service's own client bean, built from Boot's configured builder with the shipped timeouts, against a stubbed PSAMA.
 * {@link PsamaClientTimeoutTest} covers a slow PSAMA.
 */
@SpringBootTest(properties = "PSAMA_APPLICATION_TOKEN=" + PsamaClientTest.APPLICATION_TOKEN)
@ExtendWith(OutputCaptureExtension.class)
class PsamaClientTest {

    static final String APPLICATION_TOKEN = "test-application-token";
    static final String TOKEN = "leaked-token-under-test";
    private static final String TOKEN_ID = "synthetic-key-id";
    private static final String BODY_MARKER = "bodyMarker";

    @RegisterExtension
    static WireMockExtension psama = stubPsama();

    /** Plain HTTP/2 is off because the JDK's HTTP client and WireMock disagree about the h2c upgrade. */
    static WireMockExtension stubPsama() {
        return WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true))
            .build();
    }

    @DynamicPropertySource
    static void psamaUrl(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.psama.base-url", () -> psama.baseUrl() + "/auth");
    }

    @Autowired
    private PsamaClient client;

    private static void psamaAnswers(String action, ResponseDefinitionBuilder response) {
        psama.stubFor(post(urlEqualTo("/auth/leaked-tokens/api-key/" + action)).willReturn(response));
    }

    private static Named<Function<PsamaClient, PsamaResult>> lookup() {
        return Named.of("lookup", client -> client.lookup("api-key", TOKEN));
    }

    private static Named<Function<PsamaClient, PsamaResult>> revoke() {
        return Named.of("revoke", client -> client.revoke("api-key", TOKEN));
    }

    static Stream<Arguments> actions() {
        return Stream.of(Arguments.of(lookup(), "lookup"), Arguments.of(revoke(), "revoke"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("actions")
    void postsTheTokenToTheTypesPathWithTheApplicationToken(Function<PsamaClient, PsamaResult> call, String action) {
        psamaAnswers(action, okJson("{\"status\":\"unknown\"}"));

        call.apply(client);

        psama.verify(
            postRequestedFor(urlEqualTo("/auth/leaked-tokens/api-key/" + action))
                .withHeader("Authorization", equalTo("Bearer " + APPLICATION_TOKEN)).withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(equalToJson("{\"token\":\"" + TOKEN + "\"}"))
        );
    }

    static Stream<Arguments> answers() {
        String owner = "\"owner\":{\"name\":\"Synthetic Owner\",\"email\":\"owner@example.org\",\"connectionId\":\"fence\"}";
        Owner fullOwner = new Owner(Optional.of("Synthetic Owner"), Optional.of("owner@example.org"), Optional.of("fence"));
        String identity = "\"tokenId\":\"" + TOKEN_ID + "\",\"displayPrefix\":\"abcd1234\",";
        return Stream.of(
            Arguments.of(
                lookup(), "{\"status\":\"found\"," + identity + owner + ",\"addedLater\":true}", new Found(TOKEN_ID, "abcd1234", fullOwner)
            ), Arguments.of(lookup(), "{\"status\":\"inactive\"," + identity + owner + "}", new Inactive(TOKEN_ID, "abcd1234", fullOwner)),
            Arguments.of(lookup(), "{\"status\":\"unknown\"}", new Unknown()),
            Arguments.of(
                revoke(),
                "{\"status\":\"revoked\"," + identity + "\"owner\":{\"name\":\"Key Owner\",\"email\":\" \",\"connectionId\":null}}",
                new Revoked(TOKEN_ID, "abcd1234", new Owner(Optional.of("Key Owner"), Optional.empty(), Optional.empty()))
            ),
            Arguments.of(
                revoke(), "{\"status\":\"inactive\"," + identity + "\"owner\":{\"name\":\"\",\"email\":null,\"connectionId\":null}}",
                new Inactive(TOKEN_ID, "abcd1234", new Owner(Optional.empty(), Optional.empty(), Optional.empty()))
            ), Arguments.of(revoke(), "{\"status\":\"unknown\"}", new Unknown())
        );
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("answers")
    void eachStatusMapsToItsResult(Function<PsamaClient, PsamaResult> call, String body, PsamaResult expected) {
        psamaAnswers("lookup", okJson(body));
        psamaAnswers("revoke", okJson(body));

        assertThat(call.apply(client)).isEqualTo(expected);
    }

    static Stream<Arguments> failures() {
        return Stream.of(
            Arguments.of("500", lookup(), serverError().withBody(BODY_MARKER)), Arguments.of("401", revoke(), aResponse().withStatus(401)),
            Arguments.of("403", lookup(), aResponse().withStatus(403)), Arguments.of("400", revoke(), aResponse().withStatus(400)),
            Arguments.of("unparseable JSON", revoke(), okJson("{\"status\":" + BODY_MARKER + "}")),
            Arguments.of("empty body", lookup(), aResponse().withStatus(200).withHeader("Content-Type", "application/json")),
            Arguments.of("no status", revoke(), okJson("{}")),
            Arguments.of(
                "revoked from a lookup", lookup(), okJson("{\"status\":\"revoked\",\"tokenId\":\"t\",\"displayPrefix\":\"d\",\"owner\":{}}")
            ),
            Arguments.of(
                "found from a revoke", revoke(), okJson("{\"status\":\"found\",\"tokenId\":\"t\",\"displayPrefix\":\"d\",\"owner\":{}}")
            ), Arguments.of("found without a token id", lookup(), okJson("{\"status\":\"found\",\"displayPrefix\":\"d\",\"owner\":{}}"))
        );
    }

    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("failures")
    void anAnswerThatIsNotAResultThrowsPsamaUnavailable(
        String description, Function<PsamaClient, PsamaResult> call, ResponseDefinitionBuilder response
    ) {
        psamaAnswers("lookup", response);
        psamaAnswers("revoke", response);

        PsamaUnavailableException failure = catchThrowableOfType(PsamaUnavailableException.class, () -> call.apply(client));

        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure)).doesNotContain(TOKEN, APPLICATION_TOKEN, BODY_MARKER);
    }

    @Test
    void aTypePsamaDoesNotRegisterIsNamedInTheFailure() {
        psama.stubFor(
            post(urlEqualTo("/auth/leaked-tokens/long-term-token/lookup")).willReturn(
                aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                    .withBody("{\"message\":\"Unknown token type.\",\"content\":null}")
            )
        );

        PsamaUnavailableException failure =
            catchThrowableOfType(PsamaUnavailableException.class, () -> client.lookup("long-term-token", TOKEN));

        assertThat(failure).hasMessageContaining("does not register the token type long-term-token")
            .hasMessageNotContaining("Unknown token type.");
    }

    @Test
    void aRejectedApplicationTokenIsNamedInTheFailure() {
        psamaAnswers("revoke", aResponse().withStatus(401));

        PsamaUnavailableException failure = catchThrowableOfType(PsamaUnavailableException.class, () -> client.revoke("api-key", TOKEN));

        assertThat(failure).hasMessageContaining("rejected the application token");
    }

    @Test
    void aRedirectFromPsamaIsAFailureAndItsTargetIsNeverCalled() {
        psamaAnswers("revoke", aResponse().withStatus(307).withHeader("Location", psama.url("/elsewhere")));
        psama.stubFor(post(urlEqualTo("/elsewhere")).willReturn(okJson("{\"status\":\"unknown\"}")));

        assertThat(catchThrowableOfType(PsamaUnavailableException.class, () -> client.revoke("api-key", TOKEN))).isNotNull();
        psama.verify(0, postRequestedFor(urlEqualTo("/elsewhere")));
    }

    @Test
    void springsDebugLoggingOfTheRequestDoesNotPrintTheToken(CapturedOutput output) {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        psamaAnswers("lookup", okJson("{\"status\":\"unknown\"}"));
        logging.setLogLevel("org.springframework.web.client", LogLevel.DEBUG);
        try {
            client.lookup("api-key", TOKEN);
        } finally {
            logging.setLogLevel("org.springframework.web.client", null);
        }

        assertThat(output).contains("Writing [").doesNotContain(TOKEN, APPLICATION_TOKEN);
    }

    /** Settings the JDK client rejects while building the request, which it reports with the offending value quoted. */
    static Stream<Arguments> unusableSettings() {
        return Stream.of(
            Arguments.of("an application token with a newline", "http://127.0.0.1:1/auth", APPLICATION_TOKEN + "\n"),
            Arguments.of("a base URL without a scheme", "psama:8090/auth", APPLICATION_TOKEN)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusableSettings")
    void settingsThatCannotMakeARequestThrowPsamaUnavailableWithoutQuotingThem(
        String description, String baseUrl, String applicationToken
    ) {
        var psamaSettings = new SecretScanningProperties.Psama(URI.create(baseUrl), applicationToken);
        var properties = new SecretScanningProperties(null, psamaSettings, null, Map.of(), null, List.of(), null, false, null, "", "", "");
        PsamaClient unusable = new PsamaClient(properties, RestClient.builder());

        PsamaUnavailableException failure = catchThrowableOfType(PsamaUnavailableException.class, () -> unusable.lookup("api-key", TOKEN));

        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure)).doesNotContain(TOKEN, APPLICATION_TOKEN);
    }

    static String stackTrace(Throwable throwable) {
        StringWriter out = new StringWriter();
        throwable.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
