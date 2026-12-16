package edu.harvard.dbmi.avillach.secretscanning.web;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubKeyServer;
import edu.harvard.dbmi.avillach.secretscanning.github.GitHubTestSigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The endpoint with the real signature check, against a key GitHub's stand-in publishes. */
@SpringBootTest(properties = {"PSAMA_APPLICATION_TOKEN=test-application-token", "secret-scanning.github.token="})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class WebhookSignatureTest {

    private static final GitHubTestSigner SIGNER = new GitHubTestSigner();

    @RegisterExtension
    static WireMockExtension github = GitHubKeyServer.wireMock();

    @DynamicPropertySource
    static void keysUrl(DynamicPropertyRegistry registry) {
        registry.add("secret-scanning.github.keys-url", () -> github.url(GitHubKeyServer.KEYS_PATH));
    }

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void gitHubPublishesTheSignersKey() {
        github.stubFor(get(urlEqualTo(GitHubKeyServer.KEYS_PATH)).willReturn(okJson(GitHubTestSigner.keyList(SIGNER))));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static MockHttpServletRequestBuilder signed(byte[] body, String signedBytesOf) {
        return post("/").contentType("application/json").content(body).header("Github-Public-Key-Identifier", SIGNER.keyIdentifier())
            .header("Github-Public-Key-Signature", SIGNER.sign(utf8(signedBytesOf)));
    }

    @Test
    void theSignatureIsCheckedAgainstTheBodyExactlyAsSent() throws Exception {
        String spaced = "[\n  { \"token\" : \"leaked-token-one\" ,\n    \"source\" : \"content\" }\n]\n";

        mockMvc.perform(signed(utf8(spaced), spaced)).andExpect(status().isOk());
        mockMvc.perform(signed(utf8("[{\"token\":\"leaked-token-one\",\"source\":\"content\"}]"), spaced))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void aFormContentTypeDoesNotChangeTheBytesTheSignatureIsCheckedAgainst() throws Exception {
        String body = "[{\"token\":\"leaked-token-one\",\"url\":\"https://github.com/example/repo/blob/main/a.txt?x=1&y=2\"}]";

        mockMvc.perform(signed(utf8(body), body).contentType("application/x-www-form-urlencoded")).andExpect(status().isOk());
    }

    @ParameterizedTest
    @MethodSource("headerNames")
    void signatureHeaderNamesAreReadInAnyCase(String identifierHeader, String signatureHeader) throws Exception {
        byte[] body = utf8("[{\"token\":\"leaked-token-one\"}]");

        mockMvc.perform(
            post("/").contentType("application/json").content(body).header(identifierHeader, SIGNER.keyIdentifier())
                .header(signatureHeader, SIGNER.sign(body))
        ).andExpect(status().isOk());
    }

    static Stream<Arguments> headerNames() {
        return Stream.of(
            arguments("GITHUB-PUBLIC-KEY-IDENTIFIER", "GITHUB-PUBLIC-KEY-SIGNATURE"),
            arguments("github-public-key-identifier", "github-public-key-signature")
        );
    }

    @ParameterizedTest
    @MethodSource("incompleteHeaders")
    void missingOrBlankSignatureHeadersAre401(String keyIdentifier, String signature) throws Exception {
        MockHttpServletRequestBuilder request =
            post("/").contentType("application/json").content(utf8("[{\"token\":\"leaked-token-one\"}]"));
        if (keyIdentifier != null) {
            request.header("Github-Public-Key-Identifier", keyIdentifier);
        }
        if (signature != null) {
            request.header("Github-Public-Key-Signature", signature);
        }

        mockMvc.perform(request).andExpect(status().isUnauthorized());
    }

    static Stream<Arguments> incompleteHeaders() {
        String signature = SIGNER.sign(utf8("[{\"token\":\"leaked-token-one\"}]"));
        return Stream.of(
            arguments(null, null), arguments(null, signature), arguments(SIGNER.keyIdentifier(), null), arguments(" ", signature),
            arguments(SIGNER.keyIdentifier(), " ")
        );
    }

    @Test
    void theDeliveryLogHasCountsAndOutcomeButNoneOfGitHubsMatchData(CapturedOutput output) throws Exception {
        String body = """
            [{"token": "leaked-token-one", "url": "https://github.com/example/repo/blob/main/leak.txt", "source": "gist_comment",
              "type": "example_secret_type"},
             {"url": "https://github.com/example/repo/blob/main/skipped.txt"}]
            """;

        mockMvc.perform(signed(utf8(body), body)).andExpect(status().isOk());

        assertThat(output.getOut()).contains("answered 200, handled: 1 matches, 1 skipped").doesNotContain("leaked-token-one")
            .doesNotContain("github.com/example").doesNotContain("gist_comment").doesNotContain("example_secret_type");
    }
}
