package edu.harvard.dbmi.avillach.secretscanning.process;

import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import edu.harvard.dbmi.avillach.secretscanning.tokens.LeakedToken;

import java.util.Optional;

/**
 * What was done about one reported token. Never log one: GitHub's URL and source may appear only in alert emails, and the default
 * {@code toString} prints them and the owner. The {@link LeakedToken} is safe to log.
 *
 * @param token the reported token and what it was classified as
 * @param action what was done about it
 * @param owner who PSAMA says the token belongs to, when PSAMA issued the token
 * @param psamaDisplayPrefix the characters PSAMA stores for recognising the token, when PSAMA issued it
 * @param url where GitHub found the token, when GitHub said
 * @param source the kind of place GitHub found it in, when GitHub said
 */
public record Outcome(
    LeakedToken token, Action action, Optional<Owner> owner, Optional<String> psamaDisplayPrefix, Optional<String> url,
    Optional<String> source
) {

    /** The token's type, by its key in {@code secret-scanning.types}; empty for a token that is not ours. */
    public Optional<String> typeName() {
        return token.classification() instanceof Recognised type ? Optional.of(type.name()) : Optional.empty();
    }

    /**
     * What was done about a token: {@code NOT_OURS}, PSAMA was not asked; {@code REVOKED}, PSAMA revoked it; {@code NOT_REVOKED}, it still
     * works because auto-revoke is off for its type; {@code INACTIVE}, it was already revoked or has expired; {@code UNKNOWN}, this
     * deployment's PSAMA never issued it; {@code FAILED}, it could not be processed, because PSAMA gave no usable answer or the service
     * itself failed.
     */
    public enum Action {
        NOT_OURS, REVOKED, NOT_REVOKED, INACTIVE, UNKNOWN, FAILED
    }
}
