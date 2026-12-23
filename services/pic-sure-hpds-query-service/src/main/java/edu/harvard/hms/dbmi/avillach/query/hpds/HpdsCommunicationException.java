package edu.harvard.hms.dbmi.avillach.query.hpds;

/**
 * Thrown when the HPDS backend is unreachable, returns a non-2xx status, answers a submit without accepting it, or returns a response
 * missing required data. Mapped to 502.
 *
 * <p>The message is returned to the caller, so it is a fixed sentence that names neither the address of the backend nor the text of the
 * underlying exception. The address of the failed call is kept apart in {@link #getUpstreamUrl()} for the server log.
 */
public class HpdsCommunicationException extends RuntimeException {

    private final String upstreamUrl;

    public HpdsCommunicationException(String message) {
        this(message, null, null);
    }

    public HpdsCommunicationException(String message, Throwable cause) {
        this(message, null, cause);
    }

    /**
     * Builds the exception for a failed call to a known address.
     *
     * @param message the fixed sentence returned to the caller
     * @param upstreamUrl the address that was called, for the server log only
     * @param cause the underlying failure
     */
    public HpdsCommunicationException(String message, String upstreamUrl, Throwable cause) {
        super(message, cause);
        this.upstreamUrl = upstreamUrl;
    }

    /**
     * Returns the address of the failed call. Never put it in a response body.
     *
     * @return the address, or null when the failure did not come from one call
     */
    public String getUpstreamUrl() {
        return upstreamUrl;
    }
}
