package edu.harvard.hms.dbmi.avillach.ai.model;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What both {@link ImageDescriber}s ask for and how they treat the answer. */
final class ImageDescription {

    private static final Logger log = LoggerFactory.getLogger(ImageDescriber.class);

    static final String SYSTEM_PROMPT = loadPrompt();
    static final String GENERAL_REQUEST = "Describe what this shows.";
    /** The most characters of an answer kept: it stays in the conversation, so each later model call pays for it. */
    static final int MAX_CHARS = 4_000;
    static final String CUT_NOTE = " [The description was cut here. Ask a more specific question to see the rest.]";

    private ImageDescription() {}

    static String request(String question) {
        return question == null || question.isBlank() ? GENERAL_REQUEST : question;
    }

    /**
     * Checks and cuts the answer, and logs the call's size and cost, never its content.
     *
     * @param startNanos {@link System#nanoTime()} from before the call
     */
    static String finish(ModelTurnResult answer, int images, long startNanos) {
        String text = answer.text() == null ? "" : answer.text().strip();
        log.info(
            "Image call: images={} durationMs={} textChars={} inputTokens={} outputTokens={}", images,
            (System.nanoTime() - startNanos) / 1_000_000, text.length(), answer.inputTokens(), answer.outputTokens()
        );
        if (text.isEmpty()) {
            throw new ModelUnavailableException("The image call returned no text", null);
        }
        if (text.length() <= MAX_CHARS) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(MAX_CHARS - 1)) ? MAX_CHARS - 1 : MAX_CHARS;
        return text.substring(0, end) + CUT_NOTE;
    }

    private static String loadPrompt() {
        try (InputStream in = ImageDescription.class.getResourceAsStream("/prompts/image-prompt.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
