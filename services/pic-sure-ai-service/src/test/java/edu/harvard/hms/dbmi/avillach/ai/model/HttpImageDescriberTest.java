package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** One separate Converse request over HTTP per description: the images, a question, and no tools. */
class HttpImageDescriberTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String URL = "/model/test-model/converse";
    private static final byte[] ONE = {1, 2, 3};
    private static final byte[] TWO = {4, 5, 6};

    private WireMockServer server;
    private HttpImageDescriber describer;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        describer = new HttpImageDescriber(server.baseUrl(), "test-token", "test-model", JSON);
        answers("Three clusters.");
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private void answers(String text) {
        var body = JSON.createObjectNode();
        body.putObject("output").putObject("message").put("role", "assistant").putArray("content").addObject().put("text", text);
        body.putObject("usage").put("inputTokens", 10).put("outputTokens", 5);
        server.stubFor(
            post(urlEqualTo(URL)).willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body.toString()))
        );
    }

    private JsonNode sent() throws Exception {
        var requests = server.findAll(postRequestedFor(urlEqualTo(URL)));
        return JSON.readTree(requests.getLast().getBodyAsString());
    }

    @Test
    void aQuestionIsSentWithTheImage() throws Exception {
        assertThat(describer.describe(List.of(ONE), "How many clusters?")).isEqualTo("Three clusters.");

        JsonNode content = sent().path("messages").path(0).path("content");
        assertThat(content.path(0).path("image").path("format").asText()).isEqualTo("png");
        assertThat(content.path(0).path("image").path("source").path("bytes").asText()).isEqualTo(Base64.getEncoder().encodeToString(ONE));
        assertThat(content.path(1).path("text").asText()).isEqualTo("How many clusters?");
    }

    @Test
    void withNoQuestionAGeneralDescriptionIsAskedFor() throws Exception {
        for (String none : new String[] {null, "", "  "}) {
            describer.describe(List.of(ONE), none);
            assertThat(sent().path("messages").path(0).path("content").path(1).path("text").asText())
                .isEqualTo(ImageDescription.GENERAL_REQUEST);
        }
    }

    @Test
    void theRequestIsOneUserMessageWithTheImagesAndNoTools() throws Exception {
        describer.describe(List.of(ONE, TWO), "Compare them");

        JsonNode body = sent();
        assertThat(body.path("messages")).hasSize(1);
        assertThat(body.path("messages").path(0).path("role").asText()).isEqualTo("user");
        assertThat(body.path("messages").path(0).path("content")).hasSize(3);
        assertThat(body.path("system").path(0).path("text").asText()).isEqualTo(ImageDescription.SYSTEM_PROMPT);
        assertThat(body.has("toolConfig")).isFalse();
    }

    @Test
    void theMainModelIsUsed() {
        describer.describe(List.of(ONE), null);

        server.verify(postRequestedFor(urlEqualTo(URL)).withHeader("Authorization", equalTo("Bearer test-token")));
    }

    @Test
    void aLongAnswerIsCutAndSaysSo() {
        answers("x".repeat(ImageDescription.MAX_CHARS + 1));

        assertThat(describer.describe(List.of(ONE), null)).isEqualTo("x".repeat(ImageDescription.MAX_CHARS) + ImageDescription.CUT_NOTE);
    }

    @Test
    void anEmptyAnswerIsAnError() {
        answers("  ");

        assertThatThrownBy(() -> describer.describe(List.of(ONE), null)).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void aRefusedRequestIsAnError() {
        server.stubFor(post(urlEqualTo(URL)).willReturn(aResponse().withStatus(400)));

        assertThatThrownBy(() -> describer.describe(List.of(ONE), null)).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void noLogLineHoldsTheImageOrTheAnswer() {
        List<String> lines = CapturedLog.during(() -> describer.describe(List.of(ONE), "QUESTION-CANARY"));

        assertThat(lines).anyMatch(line -> line.contains("Image call"));
        assertThat(lines).noneMatch(
            line -> line.contains("clusters") || line.contains("CANARY") || line.contains(Base64.getEncoder().encodeToString(ONE))
        );
    }
}
