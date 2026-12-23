package edu.harvard.hms.dbmi.avillach.ai.workbench;

/** The paper was refused: something about the file itself, which the researcher is told. The workbench is fine and its session is kept. */
public class PaperException extends RuntimeException {

    public enum Reason {
        NOT_PDF, DAMAGED, LOCKED, NO_TEXT, TOO_MANY_PAGES, TOO_MUCH_TEXT, TIMEOUT
    }

    private final Reason reason;

    public PaperException(Reason reason) {
        super("The paper was refused: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
