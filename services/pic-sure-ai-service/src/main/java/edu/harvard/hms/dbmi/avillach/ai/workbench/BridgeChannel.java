package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;

/** The long-lived stdin and stdout of one sandbox container. Lines only; what they mean is {@link BridgeProtocol}'s. */
public interface BridgeChannel {

    /** Writes one line (a newline is added) and flushes. */
    void send(String line) throws IOException;

    /**
     * @return the next line without its newline, or null at the end of the stream
     * @throws LineTooLongException when a line passes the cap given at start; the rest of it is not read into memory
     */
    String readLine() throws IOException;

    /** Closes the sandbox's stdin. */
    void closeInput();

    /** Kills the process now. Never throws. */
    void destroy();

    boolean isAlive();
}
