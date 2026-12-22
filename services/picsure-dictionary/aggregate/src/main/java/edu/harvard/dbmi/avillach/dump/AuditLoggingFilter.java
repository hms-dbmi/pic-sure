package edu.harvard.dbmi.avillach.dump;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;

/**
 * Audit filter for the dictionary dump service. Leaves actuator endpoints out of the audit log and reports a handler with no
 * {@code @AuditEvent} annotation under the lowercase HTTP method as its action, and forwards the caller's token as unverified. Everything
 * else comes from {@link AbstractAuditLoggingFilter}.
 */
public class AuditLoggingFilter extends AbstractAuditLoggingFilter {

    /**
     * Creates the filter.
     *
     * @param loggingClient the client audit events are sent through; when null or disabled, no request is audited
     * @param destIp the value reported as {@code dest_ip}; when null or blank, the request's local address is reported
     * @param destPort the value reported as {@code dest_port}; when null, the request's local port is reported
     */
    public AuditLoggingFilter(LoggingClient loggingClient, String destIp, Integer destPort) {
        super(loggingClient, destIp, destPort);
    }

    /**
     * Returns the lowercase HTTP method.
     *
     * @param request the request being served
     * @return the request's method in lowercase, such as {@code get}
     */
    @Override
    protected String fallbackAction(HttpServletRequest request) {
        return request.getMethod().toLowerCase(Locale.ROOT);
    }

    /**
     * Forwards the token without a verdict: the dump service does not authenticate its callers, so nothing here has checked it.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#UNVERIFIED}
     */
    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.UNVERIFIED;
    }
}
