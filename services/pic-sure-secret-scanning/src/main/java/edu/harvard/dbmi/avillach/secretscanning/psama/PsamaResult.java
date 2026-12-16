package edu.harvard.dbmi.avillach.secretscanning.psama;

import java.util.Optional;

/**
 * What PSAMA answered about a leaked token. A lookup can only answer {@link Found}, {@link Inactive} or {@link Unknown}, and a revoke only
 * {@link Revoked}, {@link Inactive} or {@link Unknown}, so each call returns its own sealed subset.
 */
public sealed interface PsamaResult {

    /** The answer to {@link PsamaClient#lookup(String, String)}. */
    sealed interface LookupResult extends PsamaResult permits Found, Inactive, Unknown {
    }

    /** The answer to {@link PsamaClient#revoke(String, String)}. */
    sealed interface RevokeResult extends PsamaResult permits Revoked, Inactive, Unknown {
    }

    /**
     * PSAMA issued the token and it still works.
     *
     * @param tokenId PSAMA's identifier for the token
     * @param displayPrefix the characters PSAMA stores for recognising the token
     * @param owner who the token belongs to
     */
    record Found(String tokenId, String displayPrefix, Owner owner) implements LookupResult {
    }

    /**
     * PSAMA issued the token and the call revoked it.
     *
     * @param tokenId PSAMA's identifier for the token
     * @param displayPrefix the characters PSAMA stores for recognising the token
     * @param owner who the token belongs to
     */
    record Revoked(String tokenId, String displayPrefix, Owner owner) implements RevokeResult {
    }

    /**
     * PSAMA issued the token, and it was already revoked or has expired.
     *
     * @param tokenId PSAMA's identifier for the token
     * @param displayPrefix the characters PSAMA stores for recognising the token
     * @param owner who the token belongs to
     */
    record Inactive(String tokenId, String displayPrefix, Owner owner) implements LookupResult, RevokeResult {
    }

    /** PSAMA never issued the token, or it is malformed. */
    record Unknown() implements LookupResult, RevokeResult {
    }

    /**
     * Who a token belongs to. PSAMA sends every field, but any may be null or blank, and both arrive here as empty.
     *
     * @param name the owner's name
     * @param email the owner's email, often missing for API keys, where it is optional
     * @param connectionId the owner's PSAMA connection, missing for API keys
     */
    record Owner(Optional<String> name, Optional<String> email, Optional<String> connectionId) {
    }
}
