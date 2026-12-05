package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.net.InetAddress;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingClientFactory;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditLoggingFilter;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditRoute;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditRouteTable;
import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIp;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIpResolver;
import edu.harvard.hms.dbmi.avillach.commons.net.UnresolvablePeerException;
import edu.harvard.hms.dbmi.avillach.gateway.auth.ApiKeyBearer;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.RateLimitProperties;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Wires the audit-emission filter: {@link LoggingClient} (env-driven, no-op when unconfigured), the verified route table, and the
 * {@link AuditLoggingFilter} registration itself at {@link #AUDIT_FILTER_ORDER}, ahead of every filter that can short-circuit the chain.
 * The filter records an event's {@code caller} from the {@code VerifiedCaller} attribute a credential-checking filter sets, such as
 * {@code McpCallerFilter}, and otherwise from the client-sent {@code X-Client-Type} (for example {@code PYTHON_ADAPTER}) when that value is
 * on the {@link ClientTypeAllowlist}. The raw header is also kept as metadata {@code client_type_claimed}. Events report {@code DEST_IP}
 * and {@code DEST_PORT} as the destination when those are set, the same settings the other services read, and otherwise the address and
 * port the request arrived on. A blank {@code DEST_IP} or {@code DEST_PORT} counts as unset. A {@code DEST_PORT} that is not a number stops
 * the gateway from starting, as it does in the other services.
 */
@Configuration
public class AuditFilterConfig {

    /**
     * Bounded on both sides, so not a roundable number. Below {@code OrderedRequestContextFilter} (-105), {@code emit()}'s read of the
     * {@code @RequestScope} {@link AuditContext} -- which happens after the chain unwinds, once {@code RequestContextFilter} has cleared
     * the holder -- throws {@code IllegalStateException: No thread-bound request found} into {@code AuditLoggingFilter}'s catch-and-warn,
     * silently ending all audit emission. Above {@code SecurityProperties.DEFAULT_FILTER_ORDER} (-100), Spring Security rejections are not
     * wrapped. A rate limiter registered at -100 or above has its 429s audited.
     */
    static final int AUDIT_FILTER_ORDER = -101;

    // Leading service prefix(es), e.g. "/query", "/hpds/auth/query".
    private static final String PFX = "^(?:/[a-z0-9-]+)+?";

    @Value("${DEST_IP:#{null}}")
    private String destIp;

    @Value("${DEST_PORT:#{null}}")
    private Integer destPort;

    @Bean
    public LoggingClient loggingClient() {
        return LoggingClientFactory.create("api");
    }

    @Bean
    public AuditRouteTable auditRouteTable() {
        // First match wins, so query/sync must precede query.
        return new AuditRouteTable(
            List.of(
                new AuditRoute(Pattern.compile(PFX + "/query/sync/?$"), "POST", "QUERY", "query.sync"),
                new AuditRoute(Pattern.compile(PFX + "/query/?$"), "POST", "QUERY", "query.submitted"),
                new AuditRoute(Pattern.compile(PFX + "/query/[^/]+/status/?$"), null, "QUERY", "query.status"),
                new AuditRoute(Pattern.compile(PFX + "/query/[^/]+/result/?$"), null, "DATA_ACCESS", "query.result"),
                new AuditRoute(Pattern.compile(PFX + "/query/[^/]+/signed-url/?$"), null, "DATA_ACCESS", "query.signed_url"),
                new AuditRoute(Pattern.compile(PFX + "/query/[^/]+/metadata/?$"), null, "QUERY", "query.metadata"),
                new AuditRoute(Pattern.compile(PFX + "/search/[^/]+/?$"), "POST", "SEARCH", "search.execute"),
                new AuditRoute(Pattern.compile(PFX + "/search/[^/]+/values/"), null, "SEARCH", "search.values", true),
                new AuditRoute(Pattern.compile("^" + Pattern.quote(McpCallerFilter.MCP_PATH) + "$"), "POST", "OTHER", "mcp.request")
            )
        );
    }

    @Bean
    public FilterRegistrationBean<AuditLoggingFilter> auditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, ClientTypeAllowlist clientTypes, RateLimitProperties rateLimit,
        ClientIpResolver clientIps
    ) {
        // The base filter skips paths ending in /system/status or /openapi.json and paths containing /info/,
        // /bin/continuous, or /logging. Gateway-local actuator and API-documentation paths are also skipped.
        List<String> skipContains = List.of("/info/", "/bin/continuous", "/logging", "/actuator", "/openapi", "/swagger-ui");
        Function<HttpServletRequest, AuditIdentity> auditIdentity = request -> {
            if (ApiKeyBearer.extract(request.getHeader("Authorization")) != null) {
                return AuditIdentity.WITHHELD;
            }
            return GatewayUserResolver.ACCESS_TYPE_AUTHORIZED.equals(request.getAttribute(GatewayUserResolver.HEADER_ACCESS_TYPE))
                ? AuditIdentity.VERIFIED
                : AuditIdentity.UNVERIFIED;
        };
        AuditLoggingFilter filter = rateLimit.trustedProxies().isEmpty()
            ? new AuditLoggingFilter(client, routes, audit, skipContains, clientTypes, destIp, destPort, auditIdentity)
            : new AuditLoggingFilter(client, routes, audit, skipContains, clientTypes, destIp, destPort, auditIdentity, request -> {
                ClientIp ip;
                try {
                    ip = clientIps.resolve(request);
                } catch (UnresolvablePeerException e) {
                    return request.getRemoteAddr();
                }
                if (!ip.resolutionFailed()) {
                    return ip.address().getHostAddress();
                }
                return clientIps.bestEffortClient(request).map(InetAddress::getHostAddress)
                    .orElseGet(() -> AuditLoggingFilter.resolveSourceIp(request));
            });
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(AUDIT_FILTER_ORDER);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
