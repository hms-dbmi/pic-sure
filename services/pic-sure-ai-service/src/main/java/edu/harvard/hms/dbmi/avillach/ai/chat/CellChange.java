package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How a later step changed a cell, for the browser to mark it.
 *
 * @param kind {@code replaced} or {@code dropped}
 * @param by for {@code replaced}, the id of the cell that replaced it; null otherwise
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CellChange(String kind, String by) {
}
