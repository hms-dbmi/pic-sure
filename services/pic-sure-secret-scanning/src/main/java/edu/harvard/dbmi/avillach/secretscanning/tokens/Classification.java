package edu.harvard.dbmi.avillach.secretscanning.tokens;

import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;

/** What a reported token is, decided from the token alone by {@link TokenTypeRegistry#classify(String)}. */
public sealed interface Classification {

    /**
     * A token of one of the configured types, with a shape that could be real.
     *
     * @param name the type's key in {@code secret-scanning.types}
     * @param prefix the start of every token of this type
     * @param format the shape the token has after its prefix
     * @param psamaType the type PSAMA's leaked-token endpoints know it by
     * @param autoRevoke whether to revoke it: the type's own setting, or the default when it has none
     * @param notifyOwner whether the token's owner may be emailed
     */
    record Recognised(String name, String prefix, Format format, String psamaType, boolean autoRevoke, boolean notifyOwner)
        implements Classification {
    }

    /** @param reason why the token is not one of ours */
    record NotOurs(Reason reason) implements Classification {
    }

    /** Why a token is {@link NotOurs}. */
    enum Reason {
        /** No configured type's prefix starts the token. */
        UNKNOWN_PREFIX,
        /** The prefix matches a type, but the rest of the token doesn't have that type's format. */
        BAD_FORMAT
    }
}
