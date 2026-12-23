package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.net.InetAddress;
import java.util.List;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingClientFactory;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditLoggingFilter;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditRouteTable;
import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIp;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIpResolver;
import edu.harvard.hms.dbmi.avillach.commons.net.UnresolvablePeerException;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.RateLimitProperties;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Wires the audit-emission filter: {@link LoggingClient} (env-driven, no-op when unconfigured), the route table and event skip list from
 * {@link AuditProperties}, and the {@link AuditLoggingFilter} registration itself at {@link #AUDIT_FILTER_ORDER}, ahead of every filter
 * that can short-circuit the chain. The filter records an event's {@code caller} from the {@code VerifiedCaller} attribute a
 * credential-checking filter sets, such as {@code McpCallerFilter}, and otherwise from the client-sent {@code X-Client-Type} (for example
 * {@code PYTHON_ADAPTER}) when that value is on the {@link ClientTypeAllowlist}. The raw header is also kept as metadata
 * {@code client_type_claimed}. Events report {@code DEST_IP} and {@code DEST_PORT} as the destination when those are set, the same settings
 * the other services read, and otherwise the address and port the request arrived on. A blank {@code DEST_IP} or {@code DEST_PORT} counts
 * as unset. A {@code DEST_PORT} that is not a number stops the gateway from starting, as it does in the other services.
 */
@Configuration
@EnableConfigurationProperties(AuditProperties.class)
public class AuditFilterConfig {

    /**
     * Bounded on both sides, so not a roundable number. Below {@code OrderedRequestContextFilter} (-105), {@code emit()}'s read of the
     * {@code @RequestScope} {@link AuditContext} -- which happens after the chain unwinds, once {@code RequestContextFilter} has cleared
     * the holder -- throws {@code IllegalStateException: No thread-bound request found} into {@code AuditLoggingFilter}'s catch-and-warn,
     * silently ending all audit emission. Above {@code SecurityProperties.DEFAULT_FILTER_ORDER} (-100), Spring Security rejections are not
     * wrapped. A rate limiter registered at -100 or above has its 429s audited.
     */
    static final int AUDIT_FILTER_ORDER = -101;

    private final AuditProperties properties;

    @Value("${DEST_IP:#{null}}")
    private String destIp;

    @Value("${DEST_PORT:#{null}}")
    private Integer destPort;

    /** @param properties the label table and event skip list bound from {@code picsure.gateway.audit} */
    public AuditFilterConfig(AuditProperties properties) {
        this.properties = properties;
    }

    @Bean
    public LoggingClient loggingClient() {
        return LoggingClientFactory.create("api");
    }

    /** @return the label table bound from {@code picsure.gateway.audit.routes} */
    @Bean
    public AuditRouteTable auditRouteTable() {
        return properties.table();
    }

    @Bean
    public FilterRegistrationBean<AuditLoggingFilter> auditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, ClientTypeAllowlist clientTypes, RateLimitProperties rateLimit,
        ClientIpResolver clientIps
    ) {
        List<String> skipContains = properties.skipContains();
        Function<HttpServletRequest, AuditIdentity> auditIdentity =
            request -> request.getAttribute(PsamaIntrospectionFilter.ATTR_AUDIT_IDENTITY) instanceof AuditIdentity identity ? identity
                : AuditIdentity.UNVERIFIED;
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
