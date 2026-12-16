package edu.harvard.dbmi.avillach.secretscanning.psama;

/**
 * PSAMA gave no usable answer: the request couldn't be built from the settings, PSAMA couldn't be reached or was too slow, it answered with
 * an error status (including a rejected application token or a token type it doesn't register), or its answer couldn't be read. The message
 * says which. Neither it nor the cause, kept only for a connection failure or timeout, holds a token or PSAMA's response body.
 */
public class PsamaUnavailableException extends RuntimeException {

    public PsamaUnavailableException(String message) {
        super(message);
    }

    public PsamaUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
