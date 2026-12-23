package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One finished chat turn, as kept for the rest of its conversation. Only the final reply is kept, never one the service had the model
 * rewrite or a correction it sent as a user message: replaying those would put invented paths, or words the researcher never wrote, back in
 * front of the model.
 *
 * @param message the researcher's message as sent, without the screen state appended to it: the next request carries the screen as it is
 *        then, and that is what counts
 * @param reply the reply the researcher was sent
 * @param toolResults every successful dictionary lookup this turn, in order, and every {@code run_code} cell that ran, with how it ended.
 *        They rebuild what the guards have seen; only the {@code run_code} and {@code load_cohort} ones are shown to the model again (see
 *        {@link EarlierTurns})
 * @param sentQuery the query the response sent the researcher, or null if it sent none. What the service proposed, not what is on their
 *        screen, which every request still carries: it is kept only to tell the model what the researcher has since removed by hand
 * @param paperId the paper the message was sent with, or null. The paper's text is not kept here: {@link PaperStore} holds it once
 * @param unfinished whether the turn was cut off and the reply asks the researcher to say "continue", so the next one needs its lookups
 */
public record ConversationTurn(
    String message, String reply, List<ToolOutput> toolResults, JsonNode sentQuery, String paperId, boolean unfinished
) {

    public ConversationTurn {
        toolResults = List.copyOf(toolResults);
    }

    /** A turn with no paper. */
    public ConversationTurn(String message, String reply, List<ToolOutput> toolResults, JsonNode sentQuery) {
        this(message, reply, toolResults, sentQuery, null);
    }

    /** A finished turn. */
    public ConversationTurn(String message, String reply, List<ToolOutput> toolResults, JsonNode sentQuery, String paperId) {
        this(message, reply, toolResults, sentQuery, paperId, false);
    }

    /**
     * @param toolName the tool that ran
     * @param argumentsJson the arguments it was called with
     * @param content its result, after the service's own additions (such as the empty {@code list_facets} note). For {@code run_code} only
     *        {@code succeeded}, {@code errored} or {@code timed_out}, as the workbench reported, and the cell's id: the cell is kept, not
     *        what it printed
     * @param callId the id the model gave the call, or null if the service made the call itself
     */
    public record ToolOutput(String toolName, String argumentsJson, String content, String callId) {

        /** A call the model did not make. */
        public ToolOutput(String toolName, String argumentsJson, String content) {
            this(toolName, argumentsJson, content, null);
        }
    }

    /** @return roughly how much memory the turn holds, in characters */
    int size() {
        int size = length(message) + length(reply) + length(paperId) + (sentQuery == null ? 0 : sentQuery.toString().length());
        for (ToolOutput output : toolResults) {
            size += length(output.toolName()) + length(output.argumentsJson()) + length(output.content()) + length(output.callId());
        }
        return size;
    }

    private static int length(String text) {
        return Objects.requireNonNullElse(text, "").length();
    }
}
