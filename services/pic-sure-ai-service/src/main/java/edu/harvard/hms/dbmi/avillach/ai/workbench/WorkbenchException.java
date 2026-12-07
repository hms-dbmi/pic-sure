package edu.harvard.hms.dbmi.avillach.ai.workbench;

/**
 * The workbench itself failed or is unreachable, as opposed to the researcher's code failing (that is a {@link CellResult}). The message is
 * shown to the model and the researcher, so it is plain words with no stack trace and nothing from the sandbox.
 */
public class WorkbenchException extends RuntimeException {

    public WorkbenchException(String message) {
        super(message);
    }

    public WorkbenchException(String message, Throwable cause) {
        super(message, cause);
    }
}
