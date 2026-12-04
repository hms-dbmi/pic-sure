package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.audit.VerifiedCaller;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.commons.request.RequestIdFilter;
import edu.harvard.hms.dbmi.avillach.gateway.request.HeaderNames;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * SCG MVC forwards via a {@code HandlerFunction}; request attributes don't become outbound headers automatically. This filter wraps the
 * request and adds the {@code X-User-*} headers from the attributes the introspection/open-access filters set — including
 * {@code X-User-Privileges} — plus {@code X-Request-Id} (propagate the incoming one, reuse the commons {@link RequestIdFilter}'s MDC value,
 * or generate). Downstream maps {@code X-User-Privileges} to {@code GrantedAuthority}s for {@code @PreAuthorize} checks. <p> The five
 * {@code X-User-*} headers ({@link GatewayUserResolver#HEADER_USER_ID}, {@code _SUBJECT}, {@code _EMAIL}, {@code _ROLES},
 * {@code _PRIVILEGES}) plus {@link GatewayUserResolver#HEADER_ACCESS_TYPE} are gateway-owned: the wrapper NEVER falls through to the raw
 * client request for them. Whatever the gateway resolved (possibly nothing) is authoritative -- a client cannot spoof these by sending its
 * own values, even where the gateway resolved an empty/null value (e.g. open-access requests, users with no privileges).
 * {@code X-Picsure-Access-Type} records which gateway authentication flow admitted the request. Downstream backend routing uses explicit
 * path segments instead. <p> {@value #HEADER_CLIENT_TYPE} is also gateway-owned, so every backend service gets a caller. It is
 * {@value VerifiedCaller#MCP} or {@value VerifiedCaller#AI_SERVICE} when the request's {@link VerifiedCaller} is one of them, so a backend
 * sees either value only on a call the gateway verified. Otherwise it is the client's value as sanitized upstream, or
 * {@value ClientTypeAllowlist#UNKNOWN} when the client sent none.
 */
public class IdentityPropagationFilter extends OncePerRequestFilter {

    static final String HEADER_REQUEST_ID = "X-Request-Id"; // commons RequestIdFilter owns generation
    static final String HEADER_CLIENT_TYPE = "X-Client-Type";

    private static final Logger log = LoggerFactory.getLogger(IdentityPropagationFilter.class);

    private final ClientTypeAllowlist clientTypes;

    /** Creates a filter that forwards the {@link ClientTypeAllowlist#DEFAULT} client types. */
    public IdentityPropagationFilter() {
        this(ClientTypeAllowlist.DEFAULT);
    }

    /**
     * Creates a filter that forwards a client type only in the spelling this allowlist lists, and {@value ClientTypeAllowlist#UNKNOWN} for
     * anything it does not list.
     *
     * @param clientTypes the client types the gateway accepts
     */
    public IdentityPropagationFilter(ClientTypeAllowlist clientTypes) {
        this.clientTypes = clientTypes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
        throws ServletException, IOException {
        IdentityHeadersRequest wrapped = new IdentityHeadersRequest(req, clientTypes);
        logForwardedIdentity(wrapped);
        chain.doFilter(wrapped, resp);
    }

    private static void logForwardedIdentity(IdentityHeadersRequest wrapped) {
        if (!log.isInfoEnabled()) {
            return;
        }
        String userId = wrapped.overrides.get(GatewayUserResolver.HEADER_USER_ID);
        String roles = wrapped.overrides.getOrDefault(GatewayUserResolver.HEADER_USER_ROLES, "");
        String privileges = wrapped.overrides.getOrDefault(GatewayUserResolver.HEADER_USER_PRIVILEGES, "");
        int roleCount = roles.isEmpty() ? 0 : roles.split(",").length;
        int privilegeCount = privileges.isEmpty() ? 0 : privileges.split(",").length;
        log.info(
            "Forwarding identity headers: user={}, roles: count={}, headerBytes={}, names=[{}], privileges: count={}, headerBytes={}, names=[{}]",
            userId, roleCount, roles.length(), roles, privilegeCount, privileges.length(), privileges
        );
    }

    static class IdentityHeadersRequest extends HttpServletRequestWrapper {

        /** Gateway-owned identity headers: never sourced from the raw client request, regardless of name casing. */
        private static final Set<String> GATEWAY_OWNED_HEADERS = Set.of(
            GatewayUserResolver.HEADER_USER_ID, GatewayUserResolver.HEADER_USER_SUBJECT, GatewayUserResolver.HEADER_USER_EMAIL,
            GatewayUserResolver.HEADER_USER_ROLES, GatewayUserResolver.HEADER_USER_PRIVILEGES, GatewayUserResolver.HEADER_ACCESS_TYPE
        );

        private final Map<String, String> overrides = new LinkedHashMap<>();
        private final Set<String> ownedHeaders;

        IdentityHeadersRequest(HttpServletRequest req, ClientTypeAllowlist clientTypes) {
            super(req);
            Optional<String> verifiedClient =
                VerifiedCaller.get(req).filter(caller -> VerifiedCaller.MCP.equals(caller) || VerifiedCaller.AI_SERVICE.equals(caller));
            ownedHeaders = withClientType(GATEWAY_OWNED_HEADERS);
            put(GatewayUserResolver.HEADER_USER_ID, attr(req, GatewayUserResolver.HEADER_USER_ID));
            put(GatewayUserResolver.HEADER_USER_SUBJECT, attr(req, GatewayUserResolver.HEADER_USER_SUBJECT));
            put(GatewayUserResolver.HEADER_USER_EMAIL, attr(req, GatewayUserResolver.HEADER_USER_EMAIL));
            put(GatewayUserResolver.HEADER_USER_ROLES, attr(req, GatewayUserResolver.HEADER_USER_ROLES));
            put(GatewayUserResolver.HEADER_USER_PRIVILEGES, attr(req, GatewayUserResolver.HEADER_USER_PRIVILEGES));
            put(GatewayUserResolver.HEADER_ACCESS_TYPE, attr(req, GatewayUserResolver.HEADER_ACCESS_TYPE));
            put(HEADER_REQUEST_ID, resolveRequestId(req));
            put(HEADER_CLIENT_TYPE, verifiedClient.orElseGet(() -> clientTypeOrUnknown(req, clientTypes)));
        }

        private static String clientTypeOrUnknown(HttpServletRequest req, ClientTypeAllowlist clientTypes) {
            return clientTypes.resolve(req.getHeader(HEADER_CLIENT_TYPE)).orElse(ClientTypeAllowlist.UNKNOWN);
        }

        private static Set<String> withClientType(Set<String> owned) {
            Set<String> names = new LinkedHashSet<>(owned);
            names.add(HEADER_CLIENT_TYPE);
            return Set.copyOf(names);
        }

        private static String resolveRequestId(HttpServletRequest req) {
            String requestId = req.getHeader(HEADER_REQUEST_ID);
            if (requestId != null && !requestId.isEmpty()) {
                return requestId;
            }
            // No inbound header: reuse the id the commons RequestIdFilter (runs earlier, highest precedence) already put in
            // MDC so response headers, access logs, downstream headers, and audit records all correlate under one id.
            String mdcRequestId = MDC.get(RequestIdFilter.MDC_KEY);
            if (mdcRequestId != null && !mdcRequestId.isEmpty()) {
                return mdcRequestId;
            }
            return UUID.randomUUID().toString();
        }

        private static String attr(HttpServletRequest r, String key) {
            Object v = r.getAttribute(key);
            return v == null ? null : v.toString();
        }

        private void put(String k, String v) {
            if (v != null && !v.isEmpty()) overrides.put(k, v);
        }

        /** Returns the canonical gateway-owned header name matching {@code name} case-insensitively, or {@code null} if not owned. */
        private String ownedCanonicalName(String name) {
            for (String owned : ownedHeaders) {
                if (owned.equalsIgnoreCase(name)) return owned;
            }
            return null;
        }

        @Override
        public String getHeader(String name) {
            String owned = ownedCanonicalName(name);
            if (owned != null) {
                // Gateway-owned: authoritative even when unresolved (null) -- never fall through to the client's request.
                return overrides.get(owned);
            }
            String v = overrides.get(name);
            return v != null ? v : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = HeaderNames.retain(super.getHeaderNames(), n -> ownedCanonicalName(n) == null);
            names.addAll(overrides.keySet());
            return Collections.enumeration(names);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String owned = ownedCanonicalName(name);
            if (owned != null) {
                String v = overrides.get(owned);
                return v != null ? Collections.enumeration(List.of(v)) : Collections.emptyEnumeration();
            }
            String v = overrides.get(name);
            if (v != null) return Collections.enumeration(List.of(v));
            return super.getHeaders(name);
        }
    }
}
