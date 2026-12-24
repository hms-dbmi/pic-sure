package edu.harvard.dbmi.avillach.visualization.logging;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * Audits the visualization routes {@code /auth/distributions}, {@code /open/distributions} and {@code /bin/continuous}. Every request
 * through those routes carries a request id: the incoming {@code X-Request-Id} header when present, else a new UUID. The id is stored as
 * the {@link AuditLoggingContext#REQUEST_ID_ATTR} request attribute, echoed in the {@code X-Request-Id} response header and put in the
 * {@code requestId} MDC entry while the request runs.
 */
@Component
public class AuditLoggingFilter extends AbstractAuditLoggingFilter {

    private static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final String REQUEST_ID_MDC_KEY = "requestId";

    /**
     * Creates the filter. No destination is configured, so the request's local address and port are reported.
     *
     * @param loggingClient the client audit events are sent through
     */
    public AuditLoggingFilter(LoggingClient loggingClient) {
        super(loggingClient, null, null);
    }

    /**
     * Skips every route except the three visualization routes.
     *
     * @param request the incoming request
     * @return false for {@code /auth/distributions}, {@code /open/distributions} and {@code /bin/continuous}, true otherwise
     */
    @Override
    protected boolean skip(HttpServletRequest request) {
        return switch (request.getRequestURI()) {
            case "/auth/distributions", "/open/distributions", "/bin/continuous" -> false;
            default -> true;
        };
    }

    /**
     * Derives the action from the request path when the handler carries no {@code @AuditEvent}.
     *
     * @param request the request being served
     * @return {@code visualization.distributions}, {@code visualization.bin_continuous}, or {@code visualization.request} for any other
     *         path
     */
    @Override
    protected String fallbackAction(HttpServletRequest request) {
        return switch (request.getRequestURI()) {
            case "/auth/distributions", "/open/distributions" -> "visualization.distributions";
            case "/bin/continuous" -> "visualization.bin_continuous";
            default -> "visualization.request";
        };
    }

    /**
     * Resolves the request id and publishes it on the request attribute, the response header and the MDC.
     *
     * @param request the request being served
     * @param response the response being built
     */
    @Override
    protected void beforeChain(HttpServletRequest request, HttpServletResponse response) {
        String requestId = resolveRequestId(request);
        request.setAttribute(AuditLoggingContext.REQUEST_ID_ATTR, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);
        MDC.put(REQUEST_ID_MDC_KEY, requestId);
    }

    /**
     * Removes the request id from the MDC.
     *
     * @param request the request being served
     * @param response the response being built
     */
    @Override
    protected void afterChain(HttpServletRequest request, HttpServletResponse response) {
        MDC.remove(REQUEST_ID_MDC_KEY);
    }

    /**
     * Returns the request id resolved in {@link #beforeChain(HttpServletRequest, HttpServletResponse)}.
     *
     * @param request the request being served
     * @return the {@link AuditLoggingContext#REQUEST_ID_ATTR} attribute
     */
    @Override
    protected String requestId(HttpServletRequest request) {
        return AuditLoggingContext.requestId(request);
    }

    /**
     * Adds the thrown exception's simple class name as {@code exception} and its message, when present, as {@code message}.
     *
     * @param error the error map
     * @param failure the exception the chain threw, or null
     */
    @Override
    protected void addErrorDetails(Map<String, Object> error, Exception failure) {
        if (failure == null) {
            return;
        }
        error.put("exception", failure.getClass().getSimpleName());
        if (failure.getMessage() != null) {
            error.put("message", failure.getMessage());
        }
    }

    private static String resolveRequestId(HttpServletRequest request) {
        String headerValue = request.getHeader(REQUEST_ID_HEADER);
        if (headerValue != null && !headerValue.isBlank()) {
            return headerValue;
        }
        return UUID.randomUUID().toString();
    }

    /**
     * Trusts the token when the gateway validated it, which it reports as an {@code authorized} access type.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#VERIFIED} for an {@code authorized} access type, else {@link AuditIdentity#UNVERIFIED}
     */
    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return GatewayUserResolver.ACCESS_TYPE_AUTHORIZED.equals(request.getHeader(GatewayUserResolver.HEADER_ACCESS_TYPE))
            ? AuditIdentity.VERIFIED
            : AuditIdentity.UNVERIFIED;
    }
}
