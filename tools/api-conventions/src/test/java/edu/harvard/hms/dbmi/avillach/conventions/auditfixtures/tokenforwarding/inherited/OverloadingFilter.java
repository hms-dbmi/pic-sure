package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.inherited;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;

/** A filter whose method shares the hook's name but not its parameter, so the base default still applies. */
public class OverloadingFilter extends AbstractAuditLoggingFilter {

    /**
     * Looks like the hook, but the base class never calls it.
     *
     * @param header an {@code Authorization} value
     * @return {@link AuditIdentity#WITHHELD}
     */
    protected AuditIdentity auditIdentity(String header) {
        return AuditIdentity.WITHHELD;
    }
}
