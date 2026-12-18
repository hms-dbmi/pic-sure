package edu.harvard.hms.dbmi.avillach.hpds.processing.audit;

import java.util.Map;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditInterceptor;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Audit filter shared by the HPDS service and the genomic processor. It builds and sends events through {@link AbstractAuditLoggingFilter}
 * and adds only what is particular to HPDS: a request whose path contains {@code /v3/} carries {@code api_version=v3} in its metadata. The
 * event type and action come from {@link AuditInterceptor}, and controllers add domain metadata such as {@code query_id} through
 * {@link AuditAttributes#putMetadata}. <p> Not annotated {@code @Component}: each application registers it through its own
 * {@code LoggingConfig}, so the two separately scanned Spring Boot applications can share it.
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
     * Puts {@code api_version=v3} first when the request URI contains {@code /v3/}, then merges the controller metadata, which cannot
     * replace it.
     *
     * @param request the request being served
     * @param metadata the event's metadata, in insertion order
     */
    @Override
    protected void addMetadata(HttpServletRequest request, Map<String, Object> metadata) {
        if (request.getRequestURI().contains("/v3/")) {
            metadata.put("api_version", "v3");
        }
        super.addMetadata(request, metadata);
    }

    /**
     * Withholds the token: callers reach HPDS with service credentials, not the user's token.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#WITHHELD}
     */
    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.WITHHELD;
    }
}
