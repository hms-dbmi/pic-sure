package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;

/**
 * One entry of a conversation's cell log: the model's code and how it ended, never output.
 *
 * @param cellId the workbench's id for the cell
 * @param code the cell's source as the model wrote it
 * @param outcome how the cell ended
 * @param replaces the ids of the cells this one supersedes
 * @param dropped whether the model dropped it
 * @param hashes hashes of the cell's output from its original run, for the replay to compare; may be null
 * @param viewRef names what the browser is shown of the run, for view_chart to find its charts; may be null
 */
public record LoggedCell(
    String cellId, String code, CellOutcome outcome, List<String> replaces, boolean dropped, OutputHashes hashes, String viewRef
) {

    public LoggedCell {
        replaces = replaces == null ? List.of() : List.copyOf(replaces);
    }

    LoggedCell asDropped() {
        return new LoggedCell(cellId, code, outcome, replaces, true, hashes, viewRef);
    }
}
