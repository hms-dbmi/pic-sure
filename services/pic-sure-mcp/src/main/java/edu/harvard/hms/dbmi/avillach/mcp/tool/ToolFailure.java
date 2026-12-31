package edu.harvard.hms.dbmi.avillach.mcp.tool;

import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClientResponseException;

/**
 * A tool call that failed with a message the model can act on. Spring AI reports the innermost cause's message as the {@code isError} text,
 * so this exception has a message-only constructor and never a cause: a cause would carry the downstream body, headers, or a stack trace to
 * the model.
 */
public class ToolFailure extends RuntimeException {

    /** The message of {@link #unexpected()}. */
    public static final String UNEXPECTED_MESSAGE = "The tool failed unexpectedly. Try again shortly.";

    /**
     * Creates a failure.
     *
     * @param message the short, model-facing message
     */
    public ToolFailure(String message) {
        super(message, null, false, false);
    }

    /**
     * Maps a failed dictionary response to a short message. The message depends only on the status code; the body and headers are never
     * read.
     *
     * @param e the downstream failure
     * @return a failure whose message names what went wrong
     */
    public static ToolFailure fromDownstream(RestClientResponseException e) {
        HttpStatusCode status = e.getStatusCode();
        if (status.value() == 404) {
            return new ToolFailure("The dictionary endpoint was not found.");
        }
        if (status.value() == 401 || status.value() == 403) {
            return new ToolFailure("The caller is not authorized for the dictionary.");
        }
        if (status.is5xxServerError()) {
            return new ToolFailure("The dictionary is unavailable. Try again shortly.");
        }
        return new ToolFailure("The dictionary rejected the request.");
    }

    /**
     * The failure for a concept lookup that found no concept. Only {@code get_concept} uses it, since it is the one tool that can name a
     * concept path the model can correct.
     *
     * @return a failure pointing the model to {@code search_concepts}
     */
    public static ToolFailure conceptNotFound() {
        return new ToolFailure("Concept path not found. Call search_concepts to find valid paths.");
    }

    /**
     * The failure for a downstream call that never produced a response, such as a refused connection or a timeout.
     *
     * @return a failure saying the dictionary is unavailable
     */
    public static ToolFailure unavailable() {
        return new ToolFailure("The dictionary is unavailable. Try again shortly.");
    }

    /**
     * The failure for a search limited to the caller's studies when those could not be looked up. The search was not sent, since without
     * the limit it would show every study.
     *
     * @return a failure saying the user's study access could not be checked
     */
    public static ToolFailure consentsUnavailable() {
        return new ToolFailure(
            "Could not check which studies the user can access, so nothing was searched. Try again once; if it fails again, tell the user."
        );
    }

    /**
     * The failure for a tool call that ended in an exception the tool did not map itself, such as a null pointer from a malformed
     * downstream response. Its message is fixed and names nothing about the exception.
     *
     * @return a failure saying the tool failed unexpectedly
     */
    public static ToolFailure unexpected() {
        return new ToolFailure(UNEXPECTED_MESSAGE);
    }

    /**
     * Maps a failed open query response to a short message. The message depends only on the status code; the body and headers are never
     * read.
     *
     * @param e the downstream failure
     * @return a failure whose message names what went wrong
     */
    public static ToolFailure fromQueryDownstream(RestClientResponseException e) {
        HttpStatusCode status = e.getStatusCode();
        if (status.value() == 400) {
            return new ToolFailure("The query service rejected the query. Check the concept paths and values with search_concepts.");
        }
        if (status.value() == 404) {
            return new ToolFailure("The open query endpoint was not found.");
        }
        if (status.value() == 401 || status.value() == 403) {
            return new ToolFailure("The caller is not authorized for open-access counts.");
        }
        if (status.is5xxServerError()) {
            return queryUnavailable();
        }
        return new ToolFailure("The query service rejected the request.");
    }

    /**
     * Maps a failed authorized count response to a short message. The message depends only on the status code; the body and headers are
     * never read. A 502 gets its own message because the query service returns it both for a failed HPDS call and when it cannot verify the
     * caller's consents, which includes a caller with no consents at all, so repeated retries may never help.
     *
     * @param e the downstream failure
     * @return a failure whose message names what went wrong
     */
    public static ToolFailure fromAuthorizedQueryDownstream(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        if (status == 400) {
            return new ToolFailure("The query service rejected the query. Check the concept paths and values with search_concepts.");
        }
        if (status == 401) {
            return new ToolFailure(
                "The gateway did not accept this request's credentials. Ask the user to sign in to PIC-SURE again; if that does not help, "
                    + "this server's gateway credential needs attention."
            );
        }
        if (status == 403) {
            return new ToolFailure(
                "The user's PIC-SURE access does not permit this authorized count. They may need access to authorized queries or to the "
                    + "studies in the query."
            );
        }
        if (status == 502) {
            return new ToolFailure(
                "The query service could not complete the authorized count: it could not verify the user's consents, or the data "
                    + "service failed. A user with no study access also gets this answer. Retry once at most; if it fails again, tell the "
                    + "user, and mention that it can mean they have no authorized study access."
            );
        }
        if (status == 503) {
            // The query service answers 503 backend_not_configured when this deployment has no authorized data backend.
            return new ToolFailure("Authorized counts are not available on this PIC-SURE deployment. Do not retry; tell the user.");
        }
        if (e.getStatusCode().is5xxServerError()) {
            return authorizedQueryUnavailable();
        }
        return new ToolFailure("The query service rejected the request.");
    }

    /**
     * The failure for an authorized count that failed with no clear cause, or never produced a response, such as a timeout. Unlike
     * {@link #queryUnavailable()}, it caps retries, since a timed-out count would do the same work again.
     *
     * @return a failure saying the authorized count is unavailable
     */
    public static ToolFailure authorizedQueryUnavailable() {
        return new ToolFailure(
            "The authorized count failed or took too long. Retry once at most; if it fails again, tell the user authorized counts are "
                + "unavailable right now, or try a smaller query."
        );
    }

    /**
     * The failure for an open query call that never produced a response, such as a refused connection or a timeout.
     *
     * @return a failure saying the query service is unavailable
     */
    public static ToolFailure queryUnavailable() {
        return new ToolFailure("The query service is unavailable. Try again shortly.");
    }
}
