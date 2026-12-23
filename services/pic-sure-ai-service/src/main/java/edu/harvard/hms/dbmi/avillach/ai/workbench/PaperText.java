package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/** A paper's text, one entry per page. It comes from a file, so it is untrusted wherever it goes, and it is never logged. */
public record PaperText(List<String> pages) {

    private static final ObjectReader JSON = new ObjectMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public PaperText {
        pages = List.copyOf(pages);
    }

    /**
     * Reads what the parse script printed. The sandbox is hostile, so the shape and the limits are checked again here, and nothing it said
     * is repeated in an exception.
     *
     * @throws PaperException when the script refused the file
     * @throws WorkbenchException when the output is not what the script prints
     */
    static PaperText fromScript(String output, PaperLimits limits) {
        JsonNode result;
        try {
            result = JSON.readTree(output);
        } catch (JsonProcessingException e) {
            throw broken(); // without the cause: its message quotes the output
        }
        JsonNode ok = result == null ? null : result.get("ok");
        if (ok == null || !ok.isBoolean()) {
            throw broken();
        }
        if (!ok.booleanValue()) {
            throw refusal(result.path("error").asText());
        }
        JsonNode pages = result.path("pages");
        if (!pages.isArray() || pages.isEmpty() || pages.size() > limits.maxPages()) {
            throw broken();
        }
        List<String> texts = new ArrayList<>();
        long characters = 0;
        for (JsonNode page : pages) {
            if (!page.isTextual()) {
                throw broken();
            }
            String text = page.textValue();
            characters += text.codePointCount(0, text.length());
            if (characters > limits.maxTextChars()) {
                throw broken();
            }
            texts.add(text);
        }
        return new PaperText(texts);
    }

    private static RuntimeException refusal(String code) {
        return switch (code) {
            case "not_pdf" -> new PaperException(PaperException.Reason.NOT_PDF);
            case "damaged" -> new PaperException(PaperException.Reason.DAMAGED);
            case "locked" -> new PaperException(PaperException.Reason.LOCKED);
            case "no_text" -> new PaperException(PaperException.Reason.NO_TEXT);
            case "too_many_pages" -> new PaperException(PaperException.Reason.TOO_MANY_PAGES);
            case "too_much_text" -> new PaperException(PaperException.Reason.TOO_MUCH_TEXT);
            case "timeout" -> new PaperException(PaperException.Reason.TIMEOUT);
            default -> broken();
        };
    }

    private static WorkbenchException broken() {
        return new WorkbenchException("The paper could not be read: the sandbox gave an unusable answer.");
    }

    /** Without the text, so a log line that prints this cannot leak it. */
    @Override
    public String toString() {
        return "PaperText[" + pages.size() + " pages]";
    }
}
