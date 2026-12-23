package edu.harvard.hms.dbmi.avillach.ai.workbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/** Reads what the page-drawing script printed. */
final class PaperPage {

    private static final ObjectReader JSON = new ObjectMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private PaperPage() {}

    /**
     * The sandbox is hostile, so the image is checked here, and nothing it said is repeated in an exception.
     *
     * @param maxBytes the largest PNG
     * @return the page as a PNG
     * @throws WorkbenchException when the page was not drawn; the message is safe to show the model
     */
    static byte[] fromScript(String output, int maxBytes) {
        JsonNode result;
        try {
            result = JSON.readTree(output);
        } catch (JsonProcessingException e) {
            throw notDrawn(); // without the cause: its message quotes the output
        }
        JsonNode ok = result == null ? null : result.get("ok");
        if (ok != null && ok.isBoolean() && !ok.booleanValue() && "timeout".equals(result.path("error").textValue())) {
            throw new WorkbenchException("This page of the paper took too long to draw.");
        }
        byte[] png = ok != null && ok.isBoolean() && ok.booleanValue() ? ChartImages.decode(result.get("png"), maxBytes) : null;
        if (png == null) {
            throw notDrawn();
        }
        return png;
    }

    static WorkbenchException notDrawn() {
        return new WorkbenchException("This page of the paper could not be drawn.");
    }
}
