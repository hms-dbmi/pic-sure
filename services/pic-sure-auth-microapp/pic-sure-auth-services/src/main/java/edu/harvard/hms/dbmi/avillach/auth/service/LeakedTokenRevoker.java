package edu.harvard.hms.dbmi.avillach.auth.service;

import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenResponse;

/**
 * Looks up and revokes one kind of PSAMA-issued token for the leaked-token endpoints. Each kind of token is one bean, and
 * {@code LeakedTokenController} picks the bean whose {@link #type()} matches the request path.
 */
public interface LeakedTokenRevoker {

    /**
     * Names the kind of token this revoker handles, as it appears in the path {@code /leaked-tokens/{type}}.
     *
     * @return the type name, unique among the revokers
     */
    String type();

    /**
     * Reports whether PSAMA issued the token and whether it still works, without changing it.
     *
     * @param token the leaked token in plaintext
     * @return {@code found}, {@code inactive} or {@code unknown}, with the token's identity and owner unless it is unknown
     */
    LeakedTokenResponse lookup(String token);

    /**
     * Revokes the token if it still works. Revoking a token twice is safe: the second call answers {@code inactive}.
     *
     * @param token the leaked token in plaintext
     * @return {@code revoked}, {@code inactive} or {@code unknown}, with the token's identity and owner unless it is unknown
     */
    LeakedTokenResponse revoke(String token);
}
