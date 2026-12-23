package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.bedrock.converse.BedrockChatOptions;
import org.springframework.ai.bedrock.converse.BedrockProxyChatModel;

import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ImageFormat;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One separate Bedrock request per description. Runs the real Spring AI model over a fake AWS client, because what matters is that the
 * image is in the request Bedrock gets.
 */
class SdkImageDescriberTest {

    private static final byte[] ONE = {1, 2, 3};
    private static final byte[] TWO = {4, 5, 6};

    private final BedrockRuntimeClient bedrock = mock(BedrockRuntimeClient.class);
    private final SdkImageDescriber describer = new SdkImageDescriber(
        BedrockProxyChatModel.builder().bedrockRuntimeClient(bedrock).bedrockRuntimeAsyncClient(mock(BedrockRuntimeAsyncClient.class))
            .defaultOptions(BedrockChatOptions.builder().model("main-model").build()).build()
    );

    @BeforeEach
    void setUp() {
        answers("Three clusters.");
    }

    private void answers(String text) {
        when(bedrock.converse(any(ConverseRequest.class))).thenReturn(
            ConverseResponse.builder().output(o -> o.message(m -> m.role(ConversationRole.ASSISTANT).content(ContentBlock.fromText(text))))
                .stopReason(StopReason.END_TURN).usage(u -> u.inputTokens(10).outputTokens(5).totalTokens(15)).metrics(m -> m.latencyMs(1L))
                .build()
        );
    }

    private ConverseRequest sent() {
        ArgumentCaptor<ConverseRequest> captor = ArgumentCaptor.forClass(ConverseRequest.class);
        org.mockito.Mockito.verify(bedrock, org.mockito.Mockito.atLeastOnce()).converse(captor.capture());
        return captor.getValue();
    }

    private static List<String> texts(ConverseRequest request) {
        return request.messages().getFirst().content().stream().map(ContentBlock::text).filter(java.util.Objects::nonNull).toList();
    }

    @Test
    void aQuestionIsSentWithTheImage() {
        assertThat(describer.describe(List.of(ONE), "How many clusters?")).isEqualTo("Three clusters.");

        var image = sent().messages().getFirst().content().stream().map(ContentBlock::image).filter(java.util.Objects::nonNull).toList();
        assertThat(image).hasSize(1);
        assertThat(image.getFirst().format()).isEqualTo(ImageFormat.PNG);
        assertThat(image.getFirst().source().bytes().asByteArray()).isEqualTo(ONE);
        assertThat(texts(sent())).containsExactly("How many clusters?");
    }

    @Test
    void withNoQuestionAGeneralDescriptionIsAskedFor() {
        for (String none : new String[] {null, "", "  "}) {
            describer.describe(List.of(ONE), none);
            assertThat(texts(sent())).containsExactly(ImageDescription.GENERAL_REQUEST);
        }
    }

    @Test
    void theRequestIsOneUserMessageWithTheImagesAndNoTools() {
        describer.describe(List.of(ONE, TWO), "Compare them");

        ConverseRequest request = sent();
        assertThat(request.messages()).hasSize(1);
        assertThat(request.messages().getFirst().role()).isEqualTo(ConversationRole.USER);
        assertThat(request.messages().getFirst().content()).filteredOn(block -> block.image() != null).hasSize(2);
        assertThat(request.system().getFirst().text()).isEqualTo(ImageDescription.SYSTEM_PROMPT);
        assertThat(request.toolConfig()).isNull();
    }

    @Test
    void theMainModelIsUsed() {
        describer.describe(List.of(ONE), null);

        assertThat(sent().modelId()).isEqualTo("main-model");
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
        when(bedrock.converse(any(ConverseRequest.class))).thenThrow(new IllegalStateException("this model takes no images"));

        assertThatThrownBy(() -> describer.describe(List.of(ONE), null)).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void noLogLineHoldsTheImageOrTheAnswer() {
        List<String> lines = CapturedLog.during(() -> describer.describe(List.of(ONE), "QUESTION-CANARY"));

        assertThat(lines).anyMatch(line -> line.contains("Image call"));
        assertThat(lines).noneMatch(line -> line.contains("clusters") || line.contains("CANARY"));
    }
}
