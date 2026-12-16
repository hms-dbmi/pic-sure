package edu.harvard.dbmi.avillach.secretscanning.process;

import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSignatureVerifier;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Verified;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaClient;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Revoked;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaUnavailableException;
import edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A verified delivery through the endpoint and the real processing, with PSAMA's client stubbed, and SMTP off and the auto-revoke default
 * on whatever the environment says. The response deadline is an hour so that no answer here depends on how fast the test runs; the test
 * about the deadline moves the clock past it instead.
 */
@SpringBootTest(
    properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "secret-scanning.response-deadline=1h",
        "secret-scanning.notifiers.smtp.host=", "secret-scanning.auto-revoke.default=true"}
)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class DeliveryProcessingTest {

    private static final Instant ARRIVAL = Instant.parse("2026-12-16T12:00:00Z");
    private static final Duration DEADLINE = Duration.ofHours(1);
    private static final String LONG_TERM = SyntheticTokens.jwt("picsure_l_");
    private static final Revoked REVOKED = new Revoked(
        "synthetic-key-id", "3tr27SAb", new Owner(Optional.of("Synthetic Owner"), Optional.of("owner@example.org"), Optional.empty())
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GitHubSignatureVerifier verifier;

    @MockitoBean
    private PsamaClient psama;

    @MockitoBean
    private Clock clock;

    @BeforeEach
    void theSignatureVerifiesAndNoTimePasses() {
        when(verifier.verify(any(), any(), any())).thenReturn(new Verified());
        when(clock.instant()).thenReturn(ARRIVAL);
    }

    private ResultActions deliver(String... tokens) throws Exception {
        StringBuilder body = new StringBuilder();
        for (String token : tokens) {
            body.append(body.isEmpty() ? "[" : ",").append("""
                {"token": "%s", "url": "https://github.com/example/repo/blob/main/leak.txt", "source": "gist_comment",
                 "type": "example_secret_type"}""".formatted(token));
        }
        return mockMvc
            .perform(post("/").contentType("application/json").content(body.append("]").toString().getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void outcomeAndFailureLinesCarryTheSafeFormsAndNothingGitHubSent(CapturedOutput output) throws Exception {
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenReturn(REVOKED);
        when(psama.revoke("long-term-token", LONG_TERM))
            .thenThrow(new PsamaUnavailableException("PSAMA does not register the token type long-term-token"));

        deliver(SyntheticTokens.USER_KEY, LONG_TERM, "not-one-of-our-tokens").andExpect(status().isServiceUnavailable());

        assertThat(output.getOut()).contains("outcome REVOKED: type api-key-user, token picsure_u_3tr27SAb, sha256 ")
            .contains("outcome FAILED: type long-term, token picsure_l_").contains("outcome NOT_OURS: type none, token not-one-of, sha256 ")
            .contains("PSAMA does not register the token type long-term-token").contains("answered 503, handled: 3 matches, 0 skipped")
            .doesNotContain(SyntheticTokens.USER_KEY).doesNotContain(LONG_TERM).doesNotContain("not-one-of-our-tokens")
            .doesNotContain("github.com/example").doesNotContain("gist_comment").doesNotContain("example_secret_type")
            .doesNotContain("owner@example.org").doesNotContain("Synthetic Owner");
    }

    @Test
    void theDeadlineRunsFromTheDeliverysArrivalAndProcessingCarriesOnAfterTheAnswer(CapturedOutput output) throws Exception {
        CountDownLatch psamaMayAnswer = new CountDownLatch(1);
        when(verifier.verify(any(), any(), any())).thenAnswer(invocation -> {
            when(clock.instant()).thenReturn(ARRIVAL.plus(DEADLINE));
            return new Verified();
        });
        when(psama.revoke("api-key", SyntheticTokens.USER_KEY)).thenAnswer(invocation -> {
            psamaMayAnswer.await(1, TimeUnit.MINUTES);
            return REVOKED;
        });

        try {
            deliver(SyntheticTokens.USER_KEY).andExpect(status().isOk());

            assertThat(output.getOut()).contains("still being processed at the response deadline").doesNotContain("outcome REVOKED");
        } finally {
            psamaMayAnswer.countDown();
        }
        await().atMost(1, TimeUnit.MINUTES).untilAsserted(() -> assertThat(output.getOut()).contains("outcome REVOKED"));
    }
}
