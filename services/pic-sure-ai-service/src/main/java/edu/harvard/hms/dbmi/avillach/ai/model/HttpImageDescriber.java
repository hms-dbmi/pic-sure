package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.Base64;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** The {@link ImageDescriber} beside {@link ConverseHttpModelClient}: the same model, over the same bearer-token HTTP. */
@Component
@ConditionalOnProperty(prefix = "picsure.ai.model", name = "provider", havingValue = "http")
class HttpImageDescriber implements ImageDescriber {

    private final ConverseHttp http;
    private final ObjectMapper objectMapper;

    HttpImageDescriber(
        @Value("${picsure.ai.model.http.base-url:}") String baseUrl, @Value("${picsure.ai.model.http.api-token:}") String apiToken,
        @Value("${picsure.ai.model.http.model-id:}") String modelId, ObjectMapper objectMapper
    ) {
        this.http = new ConverseHttp(baseUrl, apiToken, modelId);
        this.objectMapper = objectMapper;
    }

    @Override
    public String describe(List<byte[]> pngs, String question) {
        ObjectNode body = objectMapper.createObjectNode();
        body.putArray("system").addObject().put("text", ImageDescription.SYSTEM_PROMPT);
        ArrayNode content = body.putArray("messages").addObject().put("role", "user").putArray("content");
        for (byte[] png : pngs) {
            ObjectNode image = content.addObject().putObject("image").put("format", "png");
            image.putObject("source").put("bytes", Base64.getEncoder().encodeToString(png));
        }
        content.addObject().put("text", ImageDescription.request(question));
        long start = System.nanoTime();
        return ImageDescription.finish(ConverseHttpModelClient.toModelTurnResult(http.converse(body)), pngs.size(), start);
    }
}
