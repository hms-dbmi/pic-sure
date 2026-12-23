package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** How a paper is put in front of the model: its rules in the system prompt, and its text ahead of one of the researcher's messages. */
final class PaperPrompt {

    private static final String RULES = ToolUseLoopService.loadPrompt("/prompts/paper-prompt.txt");
    private static final String TEXT_ONLY = ToolUseLoopService.loadPrompt("/prompts/paper-text-only-prompt.txt");
    private static final String IMAGES = ToolUseLoopService.loadPrompt("/prompts/paper-images-prompt.txt");

    private static final ObjectMapper JSON = new ObjectMapper();

    private PaperPrompt() {}

    /**
     * @param images whether the model may ask what a page shows
     * @return what is added to the system prompt of a turn with a paper
     */
    static String rules(boolean images) {
        return RULES + " " + (images ? IMAGES : TEXT_ONLY);
    }

    /**
     * Not a message of its own, because Converse may refuse two user messages in a row. The envelope is JSON on one line, so nothing in the
     * text can close it.
     *
     * @return the paper's text in its {@code untrusted_paper} envelope, then the message
     */
    static String before(Paper paper, String message) {
        ObjectNode envelope = JSON.createObjectNode();
        ArrayNode pages = envelope.putObject("untrusted_paper").putArray("pages");
        int number = 0;
        for (String text : paper.text().pages()) {
            pages.addObject().put("page", ++number).put("text", text);
        }
        return envelope + "\n\n" + message;
    }
}
