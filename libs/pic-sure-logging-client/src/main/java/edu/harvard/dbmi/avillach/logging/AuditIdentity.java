package edu.harvard.dbmi.avillach.logging;

/** The sender's authentication verdict for the token accompanying an audit event. */
public enum AuditIdentity {
    VERIFIED, UNVERIFIED, WITHHELD
}
