package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.List;

import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;

/** The {@link ImageDescriber} beside {@link ConverseSdkModelClient}: the same Bedrock model, through Spring AI. */
@Component
@ConditionalOnProperty(prefix = "picsure.ai.model", name = "provider", havingValue = "aws-sdk", matchIfMissing = true)
class SdkImageDescriber implements ImageDescriber {

    private final ChatModel chatModel;

    SdkImageDescriber(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    @Override
    public String describe(List<byte[]> pngs, String question) {
        List<Media> images = pngs.stream().map(png -> Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(png).build()).toList();
        UserMessage message = UserMessage.builder().text(ImageDescription.request(question)).media(images).build();
        long start = System.nanoTime();
        ModelTurnResult answer;
        try {
            answer = ConverseSdkModelClient.textOf(chatModel.call(new Prompt(new SystemMessage(ImageDescription.SYSTEM_PROMPT), message)));
        } catch (RuntimeException e) {
            throw new ModelUnavailableException("Bedrock image call failed", e);
        }
        return ImageDescription.finish(answer, pngs.size(), start);
    }
}
