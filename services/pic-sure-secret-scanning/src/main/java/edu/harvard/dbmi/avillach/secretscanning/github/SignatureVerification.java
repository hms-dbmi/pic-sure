package edu.harvard.dbmi.avillach.secretscanning.github;

/**
 * What {@link GitHubSignatureVerifier} decided about one request: {@link Verified} when GitHub signed exactly these bytes, {@link Invalid}
 * when the request is not GitHub's or was changed on the way, and {@link KeysUnavailable} when GitHub's signing keys could not be
 * consulted, which says nothing about the request.
 */
public sealed interface SignatureVerification {

    record Verified() implements SignatureVerification {
    }

    record Invalid(Reason reason) implements SignatureVerification {
    }

    record KeysUnavailable() implements SignatureVerification {
    }

    /**
     * Why a request is {@link Invalid}: a header is missing or blank, the signature is not base64 of a DER ECDSA signature, GitHub lists no
     * key under the identifier, or the named key did not sign these bytes.
     */
    enum Reason {
        MISSING_HEADER, MALFORMED_SIGNATURE, UNKNOWN_KEY, SIGNATURE_MISMATCH
    }
}
