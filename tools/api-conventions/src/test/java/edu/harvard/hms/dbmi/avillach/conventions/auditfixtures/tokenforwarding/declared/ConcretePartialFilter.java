package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.declared;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import jakarta.servlet.http.HttpServletRequest;

/** The concrete subclass of an abstract filter, declaring its choice itself. */
public class ConcretePartialFilter extends PartialFilter {

    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.VERIFIED;
    }
}
