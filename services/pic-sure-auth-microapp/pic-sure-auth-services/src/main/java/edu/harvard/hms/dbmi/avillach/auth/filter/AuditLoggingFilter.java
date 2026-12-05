package edu.harvard.hms.dbmi.avillach.auth.filter;

import java.util.Map;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomApplicationDetails;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomUserDetails;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.ApiKeyService;
import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * PSAMA's audit filter. It leaves out actuator and API description requests and the consent lookups other services make on a user's behalf,
 * reports the lowercase HTTP method as the action of a handler without {@code @AuditEvent}, and adds the authenticated user or application
 * to the event's metadata.
 */
@Component
@Order(2)
public class AuditLoggingFilter extends AbstractAuditLoggingFilter {

    /**
     * Creates the filter.
     *
     * @param loggingClient the client audit events are sent through
     * @param destIp the configured {@code DEST_IP}, or null to report the request's local address
     * @param destPort the configured {@code DEST_PORT}, or null to report the request's local port
     */
    public AuditLoggingFilter(
        LoggingClient loggingClient, @Value("${DEST_IP:#{null}}") String destIp, @Value("${DEST_PORT:#{null}}") Integer destPort
    ) {
        super(loggingClient, destIp, destPort);
    }

    /**
     * Skips actuator requests, the swagger and OpenAPI documents, and {@code /user/me/consents} when called with {@code X-Client-Type:
     * service}. Paths are matched without the context path.
     *
     * @param request the incoming request
     * @return true when the request is not audited
     */
    @Override
    protected boolean skip(HttpServletRequest request) {
        String path = pathWithinContext(request);
        if (
            path.startsWith("/actuator/") || path.endsWith("/swagger.yaml") || path.endsWith("/swagger.json")
                || path.endsWith("/openapi.json")
        ) {
            return true;
        }
        return "/user/me/consents".equals(path) && "service".equalsIgnoreCase(request.getHeader("X-Client-Type"));
    }

    /**
     * Returns the lowercase HTTP method.
     *
     * @param request the request being served
     * @return the method in lower case, such as {@code get}
     */
    @Override
    protected String fallbackAction(HttpServletRequest request) {
        return request.getMethod().toLowerCase();
    }

    /**
     * Adds {@code user_id} and {@code user_email} for an authenticated user, or {@code app_id} and {@code app_name} for an authenticated
     * application, then the request's audit metadata. The security context keys win over metadata a controller put under the same name.
     *
     * @param request the request being served
     * @param metadata the event's metadata
     */
    @Override
    protected void addMetadata(HttpServletRequest request, Map<String, Object> metadata) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() != null) {
            Object principal = authentication.getPrincipal();
            if (principal instanceof CustomUserDetails userDetails) {
                metadata.put("user_id", userDetails.getUser().getUuid().toString());
                if (userDetails.getUser().getEmail() != null) {
                    metadata.put("user_email", userDetails.getUser().getEmail());
                }
            } else if (principal instanceof CustomApplicationDetails appDetails && appDetails.getApplication() != null) {
                metadata.put("app_id", appDetails.getApplication().getUuid().toString());
                metadata.put("app_name", appDetails.getApplication().getName());
            }
        }
        super.addMetadata(request, metadata);
    }

    private static String pathWithinContext(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            return path.substring(contextPath.length());
        }
        return path;
    }

    /**
     * Trusts the token when PSAMA authenticated the request as a user or an application. Otherwise an API or open-session key is withheld,
     * since it is a credential rather than a token the logging service can read claims from.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#VERIFIED} for an authenticated user or application, {@link AuditIdentity#WITHHELD} for an
     *         unauthenticated PIC-SURE key, else {@link AuditIdentity#UNVERIFIED}
     */
    @Override
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (
            authentication != null && authentication.isAuthenticated()
                && (authentication.getPrincipal() instanceof CustomUserDetails
                    || authentication.getPrincipal() instanceof CustomApplicationDetails)
        ) {
            return AuditIdentity.VERIFIED;
        }
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authHeader.substring(7).trim();
            if (
                token.startsWith(ApiKeyService.USER_KEY_PREFIX) || token.startsWith(ApiKeyService.PLATFORM_KEY_PREFIX)
                    || token.startsWith(ApiKeyService.OPEN_SESSION_KEY_PREFIX)
            ) {
                return AuditIdentity.WITHHELD;
            }
        }
        return AuditIdentity.UNVERIFIED;
    }
}
