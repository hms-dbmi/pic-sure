package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.declared;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;

/** A filter that keeps the base default but states it, which is all the rule asks for. */
public class ForwardingFilter extends AbstractAuditLoggingFilter {

    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.UNVERIFIED;
    }
}
