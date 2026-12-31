package edu.harvard.hms.dbmi.avillach.mcp.gateway;

/** Consent clients for tests of callers that never ask for their studies. */
public final class ConsentClients {

    private ConsentClients() {}

    /**
     * A consent client with no HTTP client, for a test whose searches are all open.
     *
     * @return a client that fails the test if it is asked for anything
     */
    public static ConsentClient neverAsked() {
        return new ConsentClient(null);
    }
}
