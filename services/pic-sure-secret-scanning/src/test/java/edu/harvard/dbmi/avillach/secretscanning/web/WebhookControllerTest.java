package edu.harvard.dbmi.avillach.secretscanning.web;

import edu.harvard.dbmi.avillach.secretscanning.github.GitHubSignatureVerifier;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Invalid;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.KeysUnavailable;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.github.SignatureVerification.Verified;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The endpoint's statuses and parsing, with the signature check stubbed. */
@SpringBootTest(properties = "PSAMA_APPLICATION_TOKEN=test-application-token")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class WebhookControllerTest {

    private static final String ONE_MATCH =
        "[{\"token\":\"leaked-token-one\",\"type\":\"example_type\",\"url\":\"https://github.com/example/repo/blob/main/a.txt\",\"source\":\"content\"}]";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GitHubSignatureVerifier verifier;

    @MockitoBean
    private MatchHandler matchHandler;

    @BeforeEach
    void handlerAccepts() {
        when(matchHandler.handle(anyString(), any(), any())).thenReturn(HttpStatus.OK);
    }

    private void signatureIs(SignatureVerification verification) {
        when(verifier.verify(any(), any(), any())).thenReturn(verification);
    }

    private static MockHttpServletRequestBuilder delivery(String body) {
        return post("/").content(body.getBytes(StandardCharsets.UTF_8)).header("Github-Public-Key-Identifier", "test-key-identifier")
            .header("Github-Public-Key-Signature", "test-signature");
    }

    private ResultActions deliver(String body) throws Exception {
        return mockMvc.perform(delivery(body).contentType("application/json"));
    }

    @Test
    void anInvalidSignatureIs401AndTheBodyGoesNoFurther() throws Exception {
        signatureIs(new Invalid(Reason.SIGNATURE_MISMATCH));

        deliver(ONE_MATCH).andExpect(status().isUnauthorized());

        verifyNoInteractions(matchHandler);
    }

    @Test
    void unavailableSigningKeysAre503AndTheBodyGoesNoFurther() throws Exception {
        signatureIs(new KeysUnavailable());

        deliver(ONE_MATCH).andExpect(status().isServiceUnavailable());

        verifyNoInteractions(matchHandler);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"", "not json", "{\"token\":\"leaked-token-one\"}", "[\"leaked-token-one\"]", "[{\"token\":\"leaked-token-one\"}, 1]",
            "[{\"token\":\"leaked-token-one\"}] trailing", "null"}
    )
    void aVerifiedBodyThatIsNotAJsonArrayOfObjectsIs400(String body) throws Exception {
        signatureIs(new Verified());

        deliver(body).andExpect(status().isBadRequest());

        verifyNoInteractions(matchHandler);
    }

    @Test
    void aVerifiedDeliveryIs200WithAnEmptyBodyAndReachesTheHandler() throws Exception {
        signatureIs(new Verified());

        deliver(ONE_MATCH).andExpect(status().isOk()).andExpect(content().bytes(new byte[0]));

        verify(matchHandler).handle(
            anyString(), any(),
            eq(List.of(new Match("leaked-token-one", "https://github.com/example/repo/blob/main/a.txt", "content", "example_type")))
        );
    }

    @Test
    void theHandlersStatusIsTheAnswer() throws Exception {
        signatureIs(new Verified());
        when(matchHandler.handle(anyString(), any(), any())).thenReturn(HttpStatus.SERVICE_UNAVAILABLE);

        deliver(ONE_MATCH).andExpect(status().isServiceUnavailable());
    }

    @Test
    void aHandlerThatThrowsIs503AndTheDeliveryIsStillLogged(CapturedOutput output) throws Exception {
        signatureIs(new Verified());
        when(matchHandler.handle(anyString(), any(), any())).thenThrow(new IllegalStateException("message quoting leaked-token-one"));

        deliver(ONE_MATCH).andExpect(status().isServiceUnavailable());

        assertThat(output.getOut()).contains("could not be handled: java.lang.IllegalStateException")
            .contains("answered 503, handled: 1 matches, 0 skipped").doesNotContain("leaked-token-one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json; charset=utf-8", "text/plain", ""})
    void anyContentTypeOrNoneIsAccepted(String contentType) throws Exception {
        signatureIs(new Verified());
        MockHttpServletRequestBuilder request = delivery(ONE_MATCH);

        mockMvc.perform(contentType.isEmpty() ? request : request.contentType(contentType)).andExpect(status().isOk());
    }

    @Test
    void matchesAreReadLeniently() throws Exception {
        signatureIs(new Verified());
        String body = """
            [
              {"token": "no-url"},
              {"token": "empty-url", "url": "", "source": "content"},
              {"token": "new-source", "source": "a_source_github_adds_later", "type": "example_type"},
              {"token": "extra-field", "url": "https://github.com/example/repo/blob/main/b.txt", "extra": {"nested": true}},
              {"token": "repeated", "url": "https://github.com/example/repo/blob/main/first.txt", "source": "commit"},
              {"token": "repeated", "url": "https://github.com/example/repo/blob/main/second.txt", "source": "issue_comment"},
              {"token": "odd-types", "url": 7, "source": null, "type": ["x"]},
              {"url": "https://github.com/example/repo/blob/main/no-token.txt"},
              {"token": "  "},
              {"token": 42}
            ]
            """;

        deliver(body).andExpect(status().isOk());

        verify(matchHandler).handle(
            anyString(), any(),
            eq(
                List.of(
                    new Match("no-url", null, null, null), new Match("empty-url", "", "content", null),
                    new Match("new-source", null, "a_source_github_adds_later", "example_type"),
                    new Match("extra-field", "https://github.com/example/repo/blob/main/b.txt", null, null),
                    new Match("repeated", "https://github.com/example/repo/blob/main/first.txt", "commit", null),
                    new Match("odd-types", null, null, null)
                )
            )
        );
    }

    @Test
    void otherMethodsAre405() throws Exception {
        mockMvc.perform(get("/")).andExpect(status().isMethodNotAllowed());

        verifyNoInteractions(verifier, matchHandler);
    }
}
