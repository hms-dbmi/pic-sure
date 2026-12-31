package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.Objects;

/**
 * The outcome of one {@link AnalysisWorkbench#run} call. A cell that raised an error or timed out is still a result: the error or timeout
 * is in the {@link ModelView}, so the model can fix its code. Only a failure of the workbench itself is a {@link WorkbenchException}.
 *
 * @param cellId an id for this run, assigned by the workbench
 * @param model what the model may see
 * @param viewRef an opaque reference the browser uses to fetch the full view ({@code ui-view-delivery}); never the view itself. Null when
 *        the run produced nothing to show
 * @param outcome how the cell ended; the chat keeps this, and not the output, with the cell's code
 * @param hashes hashes of the cell's output, for a replay to compare against; never shown to the model or the browser. Null when the
 *        workbench does not compute them
 */
public record CellResult(String cellId, ModelView model, String viewRef, CellOutcome outcome, OutputHashes hashes) {

    /** A result without output hashes. */
    public CellResult(String cellId, ModelView model, String viewRef, CellOutcome outcome) {
        this(cellId, model, viewRef, outcome, null);
    }

    public CellResult {
        Objects.requireNonNull(outcome, "A workbench must say how each cell ended");
    }
}
