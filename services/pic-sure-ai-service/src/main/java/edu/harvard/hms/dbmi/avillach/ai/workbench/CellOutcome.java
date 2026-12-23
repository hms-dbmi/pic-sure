package edu.harvard.hms.dbmi.avillach.ai.workbench;

import io.swagger.v3.oas.annotations.media.Schema;

/** How one cell ended, as the kernel saw it. Not whether the workbench itself worked: that is a {@link WorkbenchException}. */
@Schema(description = "How a cell ended.")
public enum CellOutcome {
    /** The cell ran to the end. */
    @Schema(description = "The cell ran to the end.")
    SUCCEEDED,
    /** The cell raised an error; the error text is in the {@link ModelView}. */
    @Schema(description = "The cell raised an error.")
    ERRORED,
    /** The cell hit the timeout it was given and was stopped. */
    @Schema(description = "The cell reached its time limit and was stopped.")
    TIMED_OUT
}
