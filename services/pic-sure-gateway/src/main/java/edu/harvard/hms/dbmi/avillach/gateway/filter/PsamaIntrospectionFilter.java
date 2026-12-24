package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.io.IOException;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.util.UrlPathHelper;
import org.springframework.web.filter.OncePerRequestFilter;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.VerifiedCaller;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.gateway.auth.IntrospectionResponse;
import edu.harvard.hms.dbmi.avillach.gateway.auth.IntrospectionTokenRejectedException;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PsamaClient;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PublicEndpointPolicy;
import edu.harvard.hms.dbmi.avillach.gateway.error.GatewayErrors;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Performs per-request PSAMA token introspection. Runs after {@code OpenAccessFilter} (the open-access short-circuit for requests with no
 * bearer or with a PSAMA key as the bearer) and {@code BufferingFilter} (body buffering). The shared {@link PublicEndpointPolicy} exempts
 * intentionally public routes from both authentication filters. Every other request must carry a real {@code Bearer} token (open access is
 * handled entirely upstream by {@code OpenAccessFilter}); the introspection request sends the decoded path that Spring resolved as the
 * root-level {@code "Target Service"}, and for a verified {@code pic-sure-ai-service} call also {@code "Caller"}. It does not send or
 * mutate the request body. On success this filter stashes {@code X-User-*} request attributes, including privileges, for
 * {@code IdentityPropagationFilter} to turn into outbound headers. On token refresh it stashes {@link #ATTR_REFRESHED_TOKEN} for
 * {@code TokenRefreshResponseFilter}. An {@code active:false} response denies access. Once PSAMA has answered,
 * {@link #ATTR_AUDIT_IDENTITY} records what it said about the token for the audit event. Introspection infrastructure failures
 * ({@link PicsureException}, or any transport error) fail closed: the mapped error is written and the request is never forwarded.
 */
public class PsamaIntrospectionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(PsamaIntrospectionFilter.class);

    /** Request field holding the decoded path, which most PSAMA access rules match. */
    static final String TARGET_SERVICE_FIELD = "Target Service";

    /** Request field holding the verified caller, sent only for a call from {@code pic-sure-ai-service}. */
    static final String CALLER_FIELD = "Caller";

    public static final String ATTR_REFRESHED_TOKEN = "refreshedToken";

    /**
     * The {@link AuditIdentity} PSAMA's answer supports: VERIFIED for an admitted token, SIGNED for a refused token whose signature held,
     * REJECTED for one whose signature failed. Unset when PSAMA was not asked or could not say.
     */
    public static final String ATTR_AUDIT_IDENTITY = PsamaIntrospectionFilter.class.getName() + ".auditIdentity";

    private final PsamaClient psama;
    private final AuditContext audit;
    private final PublicEndpointPolicy publicEndpoints;

    public PsamaIntrospectionFilter(PsamaClient psama, AuditContext audit, PublicEndpointPolicy publicEndpoints) {
        this.psama = psama;
        this.audit = audit;
        this.publicEndpoints = publicEndpoints;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
        throws ServletException, IOException {

        String requestUri = req.getRequestURI();
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(req);
        String method = req.getMethod();

        PublicEndpointPolicy.Decision publicEndpoint = publicEndpoints.evaluate(method, requestUri);
        if (publicEndpoint.publicEndpoint()) {
            publicEndpoint.auditUsername().ifPresent(username -> audit.put("username", username));
            chain.doFilter(req, resp);
            return;
        }

        // OpenAccessFilter (order 20) already authenticated this request (no bearer, or a PSAMA key as the bearer) via
        // PSAMA's open-access validate; demanding a login token here would veto that grant. Only its dedicated grant
        // attribute skips introspection -- a user-id attribute alone (any other identity source) must still be introspected.
        if (Boolean.TRUE.equals(req.getAttribute(OpenAccessFilter.ATTR_OPEN_ACCESS_GRANTED))) {
            chain.doFilter(req, resp);
            return;
        }

        String authz = req.getHeader("Authorization");
        if (authz == null || authz.isBlank()) {
            denied(resp, "missing_token", "No authorization header found.");
            return;
        }
        if (!authz.startsWith("Bearer ")) {
            denied(resp, "malformed_token", "Authorization header is not a Bearer token.");
            return;
        }
        String token = authz.substring(7).trim();
        if (token.isEmpty()) {
            denied(resp, "empty_token", "No token found in authorization header.");
            return;
        }

        Map<String, Object> requestMeta = requestMeta(req, path);

        IntrospectionResponse intro;
        try {
            intro = psama.introspect(token, requestMeta);
        } catch (PicsureException e) {
            // Preserve the existing PicsureException mapping (status/errorType from the exception) rather than
            // flattening it into a generic 502 below.
            mapPicsureException(resp, e);
            return;
        } catch (IntrospectionTokenRejectedException e) {
            log.error(e.getMessage());
            introspectionFailed(resp, "introspection_token_rejected");
            return;
        } catch (Exception e) {
            log.error("PSAMA introspection failed", e);
            introspectionFailed(resp, "introspection_unreachable");
            return;
        }

        // PSAMA names the subject only after the signature held, so a refusal that names one is a signed token.
        if (intro != null && !intro.active() && intro.sub() != null && intro.message() != null && !intro.message().isBlank()) {
            req.setAttribute(ATTR_AUDIT_IDENTITY, AuditIdentity.SIGNED);
            forbidden(resp, intro.message());
            return;
        }
        if (intro == null || !intro.active()) {
            String tokenStatus = intro == null ? null : intro.tokenStatus();
            if (IntrospectionResponse.TOKEN_SIGNED.equals(tokenStatus) || IntrospectionResponse.TOKEN_EXPIRED.equals(tokenStatus)) {
                req.setAttribute(ATTR_AUDIT_IDENTITY, AuditIdentity.SIGNED);
            } else if (IntrospectionResponse.TOKEN_INVALID.equals(tokenStatus)) {
                req.setAttribute(ATTR_AUDIT_IDENTITY, AuditIdentity.REJECTED);
            }
            denied(
                resp, IntrospectionResponse.TOKEN_EXPIRED.equals(tokenStatus) ? "token_expired" : "invalid_token", "Token invalid or expired."
            );
            return;
        }
        req.setAttribute(ATTR_AUDIT_IDENTITY, AuditIdentity.VERIFIED);

        req.setAttribute(GatewayUserResolver.HEADER_USER_ID, intro.userId());
        req.setAttribute(GatewayUserResolver.HEADER_USER_SUBJECT, intro.sub());
        req.setAttribute(GatewayUserResolver.HEADER_USER_EMAIL, intro.email());
        req.setAttribute(GatewayUserResolver.HEADER_USER_ROLES, intro.roles() == null ? "" : intro.roles());
        // privileges are the real @PreAuthorize signal — propagate them.
        req.setAttribute(
            GatewayUserResolver.HEADER_USER_PRIVILEGES, intro.privileges() == null ? "" : String.join(",", intro.privileges())
        );
        // Record that token introspection admitted this request. Backend routing remains path-based.
        req.setAttribute(GatewayUserResolver.HEADER_ACCESS_TYPE, GatewayUserResolver.ACCESS_TYPE_AUTHORIZED);
        audit.put("auth_result", "success");

        if (Boolean.TRUE.equals(intro.tokenRefreshed()) && intro.token() != null) {
            req.setAttribute(ATTR_REFRESHED_TOKEN, intro.token());
        }
        chain.doFilter(req, resp);
    }

    /**
     * The request description PSAMA's access rules are evaluated against: the decoded path as {@value #TARGET_SERVICE_FIELD}, plus
     * {@value #CALLER_FIELD} when {@link AiServiceCallerFilter} verified the call came from {@code pic-sure-ai-service}. The user's rule
     * for the assistant ({@code ASSISTED_SEARCH}) matches on that caller, so such a call does not need the {@code /mcp} privilege.
     */
    private static Map<String, Object> requestMeta(HttpServletRequest req, String path) {
        boolean verifiedAiCall = VerifiedCaller.get(req).filter(VerifiedCaller.AI_SERVICE::equals).isPresent();
        return verifiedAiCall ? Map.of(TARGET_SERVICE_FIELD, path, CALLER_FIELD, VerifiedCaller.AI_SERVICE)
            : Map.of(TARGET_SERVICE_FIELD, path);
    }

    private void introspectionFailed(HttpServletResponse resp, String reason) throws IOException {
        audit.put("auth_result", "failure");
        audit.put("auth_failure_reason", reason);
        GatewayErrors.write(resp, HttpStatus.BAD_GATEWAY, "introspection_unreachable", "Token introspection failed.");
    }

    private void denied(HttpServletResponse resp, String reason, String message) throws IOException {
        audit.put("auth_result", "failure");
        audit.put("auth_failure_reason", reason);
        GatewayErrors.write(resp, HttpStatus.UNAUTHORIZED, "unauthorized", message);
    }

    private void forbidden(HttpServletResponse resp, String message) throws IOException {
        audit.put("auth_result", "failure");
        audit.put("auth_failure_reason", "authorization_denied");
        GatewayErrors.write(resp, HttpStatus.FORBIDDEN, "forbidden", message);
    }

    private void mapPicsureException(HttpServletResponse resp, PicsureException e) throws IOException {
        audit.put("auth_result", "failure");
        audit.put("auth_failure_reason", "dispatch_error");
        GatewayErrors.write(resp, e.getStatus(), e.getErrorType(), e.getMessage());
    }

}
