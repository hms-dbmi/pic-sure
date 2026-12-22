package edu.harvard.hms.dbmi.avillach.ai.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;

/**
 * One {@code run_code} cell of a turn that is still running. Like {@link CellEntry} it carries the model's code and never an output, error
 * text or view content.
 *
 * @param cellId the workbench's id for the cell; null while it runs, because the workbench gives the id only when the cell ends
 * @param language always {@code python}
 * @param code the cell's source exactly as the model wrote it
 * @param status {@link #RUNNING} or {@link #DONE}
 * @param outcome how the cell ended; null while it runs
 * @param viewRef the browser's reference for the cell's view; null while it runs, or when it produced nothing to show
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "A cell of code a running turn has started: the model's own code, and how it ended once it is done.")
public record ProgressCell(
    @Schema(description = "The cell's id. Absent while the cell runs.", example = "cell-1") String cellId,
    @Schema(description = "The cell's language.", example = "python") String language,
    @Schema(description = "The cell's source, as the model wrote it.", example = "df.age.mean()") String code,
    @Schema(
        description = "Whether the cell is still running.", allowableValues = {
            "running", "done"},
        example = "running"
    ) String status, @Schema(description = "How the cell ended. Absent while the cell runs.", example = "SUCCEEDED") CellOutcome outcome,
    @Schema(
        description = "Reference for the browser to fetch the cell's view. Absent while the cell runs, or when it produced nothing to show.",
        example = "view-1"
    ) String viewRef
){

    static final String RUNNING = "running";
    static final String DONE = "done";

    static ProgressCell running(String code) {
        return new ProgressCell(null, "python", code, RUNNING, null, null);
    }

    static ProgressCell done(CellEntry cell) {
        return new ProgressCell(cell.cellId(), cell.language(), cell.code(), DONE, cell.outcome(), cell.viewRef());
    }
}
