package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.declared;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;

/** A filter that declares it withholds every token. */
public class WithholdingFilter extends AbstractAuditLoggingFilter {

    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.WITHHELD;
    }
}
