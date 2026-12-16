package edu.harvard.dbmi.avillach.secretscanning.github;

/** What {@link GitHubSignatureVerifier} decided about one request. */
public sealed interface SignatureVerification {

    /** GitHub signed exactly these bytes. */
    record Verified() implements SignatureVerification {
    }

    /** The request is not GitHub's, or was changed on the way. */
    record Invalid(Reason reason) implements SignatureVerification {
    }

    /** No list of GitHub's signing keys is held, so nothing can be said about the request. */
    record KeysUnavailable() implements SignatureVerification {
    }

    /** Why a request is {@link Invalid}. */
    enum Reason {
        /** The key identifier or the signature is missing or blank. */
        MISSING_HEADER,
        /** The signature is not base64, or not a DER ECDSA signature. */
        MALFORMED_SIGNATURE,
        /** GitHub's key list has no key with this identifier. */
        UNKNOWN_KEY,
        /** The signature was not made over these bytes by the named key. */
        SIGNATURE_MISMATCH
    }
}
