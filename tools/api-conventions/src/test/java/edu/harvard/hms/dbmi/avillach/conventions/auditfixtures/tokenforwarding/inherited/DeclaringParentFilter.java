package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.inherited;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;

/** A filter that declares its choice, so only its subclass is reported. */
public class DeclaringParentFilter extends AbstractAuditLoggingFilter {

    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.WITHHELD;
    }
}
