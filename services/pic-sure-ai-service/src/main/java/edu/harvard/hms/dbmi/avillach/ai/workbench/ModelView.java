package edu.harvard.hms.dbmi.avillach.ai.workbench;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What the model may see of one run: the gated, length-limited view the workbench built from the sandbox's typed messages (schema,
 * aggregates, charts, errors; see {@code gate-model-view}). It is the only thing the chat loop receives about a run, and it is untrusted:
 * the loop wraps it in an {@code untrusted_sandbox_output} envelope before the model sees it.
 *
 * @param content the gated view
 */
public record ModelView(JsonNode content) {
}
