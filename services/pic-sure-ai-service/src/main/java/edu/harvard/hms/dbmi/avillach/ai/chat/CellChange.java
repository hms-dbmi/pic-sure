package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * How a later step changed a cell, for the browser to mark it.
 *
 * @param kind {@code replaced} or {@code dropped}
 * @param by for {@code replaced}, the id of the cell that replaced it; null otherwise
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "How a later step changed a cell.")
public record CellChange(
    @Schema(
        description = "replaced when a later cell took its place, dropped when the model dropped it.", example = "replaced"
    ) String kind,
    @Schema(description = "For replaced, the id of the cell that replaced it. Absent for dropped.", example = "cell-2") String by
) {
}
