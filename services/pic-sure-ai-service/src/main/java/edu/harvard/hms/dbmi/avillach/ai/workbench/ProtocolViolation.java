package edu.harvard.hms.dbmi.avillach.ai.workbench;

/**
 * A line from the sandbox broke the protocol. The message is fixed text and never holds any of the line: it can carry data from a session.
 */
public class ProtocolViolation extends Exception {

    public ProtocolViolation(String message) {
        super(message);
    }
}
