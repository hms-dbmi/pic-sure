package edu.harvard.dbmi.avillach.secretscanning;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubKeyServer;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubTestSigner;
import edu.harvard.dbmi.avillach.secretscanning.notify.Audience;
import edu.harvard.dbmi.avillach.secretscanning.notify.Notification;
import edu.harvard.dbmi.avillach.secretscanning.notify.Notifier;
import edu.harvard.dbmi.avillach.secretscanning.process.Outcome.Action;
import edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

/**
 * The whole service on a real port: GitHub's stand-in publishes a key generated for the test, deliveries are signed with it, PSAMA is a
 * WireMock stub and a recording {@link Notifier} sits beside the log notifier. SMTP is off whatever the environment says, and the response
 * deadline is an hour so that no answer depends on how fast the test runs. Notifications are sent on other threads, so each journey waits
 * for the ones it expects; a journey that expects none can check at once, because the policy decides before the answer goes out.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "secret-scanning.github.token=", "secret-scanning.notifiers.smtp.host=",
        "secret-scanning.response-deadline=1h", "secret-scanning.auto-revoke.default=true",
        "ALERT_RECIPIENTS=" + SecretScanningChainTest.ALERT_RECIPIENT}
)
@ExtendWith(OutputCaptureExtension.class)
class SecretScanningChainTest {

    static final String ALERT_RECIPIENT = "security@example.org";
    private static final String OWNER_EMAIL = "owner@example.org";
    private static final String URL = "https://github.com/example/repo/blob/main/leak.txt";
    private static final String REVOKE_PATH = "/auth/leaked-tokens/api-key/revoke";
    private static final String REVOKED = """
        {"status":"revoked","tokenId":"synthetic-key-id","displayPrefix":"3tr27SAb",
         "owner":{"name":"Synthetic Owner","email":"%s","connectionId":null}}""".formatted(OWNER_EMAIL);
    private static final String INACTIVE = REVOKED.replace("\"revoked\"", "\"inactive\"");
    private static final GitHubTestSigner SIGNER = new GitHubTestSigner();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @RegisterExtension
    static WireMockExtension github = GitHubKeyServer.wireMock();

    @RegisterExtension
    static WireMockExtension psama =
        WireMockExtension.newInstance().options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().http2PlainDisabled(true)).build();

    @DynamicPropertySource
    static void stubs(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.github.keys-url", () -> github.url(GitHubKeyServer.KEYS_PATH));
        registry.add("secret-scanning.psama.base-url", () -> psama.baseUrl() + "/auth");
    }

    @TestConfiguration
    static class Recording {

        @Bean
        RecordingNotifier recordingNotifier() {
            return new RecordingNotifier();
        }
    }

    static class RecordingNotifier implements Notifier {

        final Queue<Notification> sent = new ConcurrentLinkedQueue<>();

        @Override
        public void send(Notification notification) {
            sent.add(notification);
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private RecordingNotifier notifier;

    @BeforeEach
    void gitHubPublishesTheSignersKey() {
        github.stubFor(get(urlEqualTo(GitHubKeyServer.KEYS_PATH)).willReturn(okJson(GitHubTestSigner.keyList(SIGNER))));
        notifier.sent.clear();
    }

    @AfterEach
    void theLogsCarryNoTokenAndNothingGitHubSent(CapturedOutput output) {
        assertThat(output.getAll()).contains("Secret scanning request").doesNotContain(SyntheticTokens.USER_KEY)
            .doesNotContain("github.com/example").doesNotContain("gist_comment").doesNotContain("example_secret_type")
            .doesNotContain(OWNER_EMAIL);
    }

    private static byte[] delivery(String token) {
        return """
            [{"token":"%s","url":"%s","source":"gist_comment","type":"example_secret_type"}]""".formatted(token, URL)
            .getBytes(StandardCharsets.UTF_8);
    }

    private HttpResponse<String> send(byte[] body, String contentType, String signature) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).header("Content-Type", contentType)
            .header("Github-Public-Key-Identifier", SIGNER.keyIdentifier()).header("Github-Public-Key-Signature", signature)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> deliver(byte[] body) throws Exception {
        return send(body, "application/json", SIGNER.sign(body));
    }

    private List<Notification> awaitNotifications(int count) {
        await().atMost(1, TimeUnit.MINUTES).until(() -> notifier.sent.size() >= count);
        return List.copyOf(notifier.sent);
    }

    private static void psamaRevokeAnswers(String state, ResponseDefinitionBuilder answer, String nextState) {
        psama.stubFor(
            post(urlEqualTo(REVOKE_PATH)).inScenario("revoke").whenScenarioStateIs(state).willReturn(answer).willSetStateTo(nextState)
        );
    }

    @Test
    void aLeakedActiveKeyIsRevokedAndTheAlertRecipientsAndTheOwnerAreTold() throws Exception {
        psama.stubFor(post(urlEqualTo(REVOKE_PATH)).willReturn(okJson(REVOKED)));

        HttpResponse<String> response = deliver(delivery(SyntheticTokens.USER_KEY));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertThat(awaitNotifications(2)).extracting(Notification::audience, Notification::action, Notification::recipients)
            .containsExactlyInAnyOrder(
                tuple(Audience.ALERT, Action.REVOKED, List.of(ALERT_RECIPIENT)), tuple(Audience.OWNER, Action.REVOKED, List.of(OWNER_EMAIL))
            );
    }

    @Test
    void theSameDeliveryAgainFindsTheKeyInactiveAndTellsNobody(CapturedOutput output) throws Exception {
        psamaRevokeAnswers(STARTED, okJson(REVOKED), "revoked");
        psamaRevokeAnswers("revoked", okJson(INACTIVE), "revoked");
        byte[] body = delivery(SyntheticTokens.USER_KEY);
        assertThat(deliver(body).statusCode()).isEqualTo(200);
        awaitNotifications(2);

        HttpResponse<String> again = deliver(body);

        assertThat(again.statusCode()).isEqualTo(200);
        psama.verify(2, postRequestedFor(urlEqualTo(REVOKE_PATH)));
        assertThat(output.getOut()).contains("outcome INACTIVE");
        assertThat(notifier.sent).hasSize(2);
    }

    @Test
    void whilePsamaIsDownGitHubGets503AndALaterRetryOfTheSameBodySucceeds() throws Exception {
        psamaRevokeAnswers(STARTED, aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER), "back");
        psamaRevokeAnswers("back", okJson(REVOKED), "back");
        byte[] body = delivery(SyntheticTokens.USER_KEY);

        assertThat(deliver(body).statusCode()).isEqualTo(503);
        assertThat(deliver(body).statusCode()).isEqualTo(200);

        assertThat(awaitNotifications(3)).extracting(Notification::audience, Notification::action).containsExactlyInAnyOrder(
            tuple(Audience.ALERT, Action.FAILED), tuple(Audience.ALERT, Action.REVOKED), tuple(Audience.OWNER, Action.REVOKED)
        );
    }

    @Test
    void aTokenThisDeploymentDoesNotKnowSendsTheAlertRecipientsOneUnknownAlert() throws Exception {
        psama.stubFor(post(urlEqualTo(REVOKE_PATH)).willReturn(okJson("{\"status\":\"unknown\"}")));

        assertThat(deliver(delivery(SyntheticTokens.USER_KEY)).statusCode()).isEqualTo(200);

        assertThat(awaitNotifications(1)).singleElement().satisfies(alert -> {
            assertThat(alert.audience()).isEqualTo(Audience.ALERT);
            assertThat(alert.action()).isEqualTo(Action.UNKNOWN);
            assertThat(alert.recipients()).containsExactly(ALERT_RECIPIENT);
        });
    }

    @Test
    void aBadSignatureIs401AndNeitherPsamaNorANotifierIsCalled() throws Exception {
        byte[] body = delivery(SyntheticTokens.USER_KEY);

        HttpResponse<String> response = send(body, "application/json", SIGNER.sign("[]".getBytes(StandardCharsets.UTF_8)));

        assertThat(response.statusCode()).isEqualTo(401);
        psama.verify(0, anyRequestedFor(anyUrl()));
        assertThat(notifier.sent).isEmpty();
    }

    @Test
    void aMultipartContentTypeIsVerifiedAgainstTheBodyAsSent() throws Exception {
        byte[] body = "[{\"token\":\"not-one-of-our-tokens\"}]".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = send(body, "multipart/form-data; boundary=example", SIGNER.sign(body));

        assertThat(response.statusCode()).isEqualTo(200);
    }
}
