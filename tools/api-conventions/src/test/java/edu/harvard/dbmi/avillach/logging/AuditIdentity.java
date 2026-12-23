package edu.harvard.dbmi.avillach.logging;

/**
 * Test copy of the logging client's verdict enum under the same fully qualified name, so audit filter
 * fixtures compile without this module depending on an unpublished reactor library.
 */
public enum AuditIdentity {
    VERIFIED,
    UNVERIFIED,
    WITHHELD
}
