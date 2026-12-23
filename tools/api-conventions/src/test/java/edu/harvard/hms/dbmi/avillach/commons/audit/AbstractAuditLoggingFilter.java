package edu.harvard.hms.dbmi.avillach.commons.audit;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Test copy of the shared audit filter under the same fully qualified name, holding only the token forwarding
 * hook, so audit filter fixtures compile without this module depending on an unpublished reactor library.
 */
public abstract class AbstractAuditLoggingFilter {

    /**
     * Returns the verdict sent with the request's token.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#UNVERIFIED}, which forwards the token, as the real base class does
     */
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.UNVERIFIED;
    }
}
