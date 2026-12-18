package edu.harvard.dbmi.avillach.logging;

import java.util.Locale;

/** The sender's verdict on the credential accompanying an audit event, sent as {@code X-Audit-Identity}. */
public enum AuditIdentity {
    /** The sender authenticated the request, session included. */
    VERIFIED,
    /** PSAMA confirmed the token's signature but did not admit the request, for example because it expired or an access rule denied it. */
    SIGNED,
    /** The token's signature failed. */
    REJECTED,
    /** Nobody checked the token. */
    UNVERIFIED,
    /** The request carried a credential the sender deliberately did not forward. */
    WITHHELD;

    /** The {@code X-Audit-Identity} value, such as {@code verified}. */
    public String headerValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
