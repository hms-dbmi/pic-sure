package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;

/**
 * One {@code run_code} cell of a workbench turn, as the browser lists it. {@code code} is the text the model sent, never an output; the
 * output reaches the browser only by {@code viewRef}.
 *
 * @param cellId the workbench's id for the cell
 * @param language always {@code python}
 * @param code the cell's source exactly as the model wrote it
 * @param outcome how the cell ended
 * @param viewRef the browser's reference for the cell's view, or null when the cell produced nothing to show
 * @param change how a later cell or a drop changed this one ({@code replaced} by a cell, or {@code dropped}); null for a cell nothing
 *        changed, which includes a failed cell nothing replaced
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(
    description = "A cell of code the turn ran: the model's own code and how it ended. Output is fetched by viewRef, never carried here."
)
public record CellEntry(
    @Schema(description = "The cell's id.", example = "cell-1") String cellId,
    @Schema(description = "The cell's language.", example = "python") String language,
    @Schema(description = "The cell's source, as the model wrote it.", example = "df.age.mean()") String code,
    @Schema(description = "How the cell ended.", example = "SUCCEEDED") CellOutcome outcome,
    @Schema(
        description = "Reference for the browser to fetch the cell's view. Absent when the cell produced nothing to show.",
        example = "view-1"
    ) String viewRef,
    @Schema(
        description = "Present when a later cell replaced this one ({kind: replaced, by: the replacing cell's id}) or the model dropped it "
            + "({kind: dropped}). Absent for a cell nothing changed."
    ) CellChange change
) {

    /** A cell nothing has changed. */
    public CellEntry(String cellId, String language, String code, CellOutcome outcome, String viewRef) {
        this(cellId, language, code, outcome, viewRef, null);
    }
}
