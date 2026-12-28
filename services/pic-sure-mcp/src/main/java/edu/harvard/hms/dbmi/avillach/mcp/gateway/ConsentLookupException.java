package edu.harvard.hms.dbmi.avillach.mcp.gateway;

/** The caller's consents could not be read, so a search that must be limited to them cannot be sent. */
public class ConsentLookupException extends RuntimeException {

    /**
     * Creates the failure.
     *
     * @param message what went wrong, with no credential and no downstream text
     */
    public ConsentLookupException(String message) {
        super(message);
    }
}
