package edu.harvard.hms.dbmi.avillach.ai.workbench;

/** How one cell ended, as the kernel saw it. Not whether the workbench itself worked: that is a {@link WorkbenchException}. */
public enum CellOutcome {
    /** The cell ran to the end. */
    SUCCEEDED,
    /** The cell raised an error; the error text is in the {@link ModelView}. */
    ERRORED,
    /** The cell hit the timeout it was given and was stopped. */
    TIMED_OUT
}
