package edu.harvard.hms.dbmi.avillach.gateway.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.request.AccessLogFilter;
import edu.harvard.hms.dbmi.avillach.commons.request.RequestFilterRegistrations;
import edu.harvard.hms.dbmi.avillach.commons.request.RequestIdFilter;
import edu.harvard.hms.dbmi.avillach.gateway.request.InboundIdentityHeaderSanitizingFilter;
import edu.harvard.hms.dbmi.avillach.gateway.request.InternalEndpointGuardFilter;

@Configuration
public class ObservabilityConfig {

    /**
     * The {@code X-Client-Type} values clients may present, from {@code picsure.gateway.allowed-client-types}. Both the audit filter and
     * the header sanitizer read it, so an unlisted value is neither audited as a caller nor forwarded downstream.
     *
     * @param allowed the configured client types
     * @return the allowlist
     * @throws IllegalStateException if no client type is configured, which would reject every adapter and frontend request
     */
    @Bean
    public ClientTypeAllowlist clientTypeAllowlist(@Value("${picsure.gateway.allowed-client-types}") List<String> allowed) {
        if (allowed.stream().allMatch(value -> value == null || value.isBlank())) {
            throw new IllegalStateException(
                "picsure.gateway.allowed-client-types (GATEWAY_ALLOWED_CLIENT_TYPES) lists no client types. Every request naming a client type would be rejected. Unset the variable to use the default, or list at least one type."
            );
        }
        return new ClientTypeAllowlist(allowed);
    }

    @Bean
    public FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
        return RequestFilterRegistrations.requestId();
    }

    @Bean
    public FilterRegistrationBean<AccessLogFilter> accessLogFilter() {
        return RequestFilterRegistrations.accessLog("gateway.access", true);
    }

    /**
     * Registered UNCONDITIONALLY, as an independent trust boundary alongside the always-on DB-free auth chain in {@code SecurityConfig}: a
     * client must never be able to inject the gateway-owned {@code X-User-*} identity headers. An {@code Authorization} header carrying a
     * PSAMA API key is removed from every request. It runs after {@code OpenAccessFilter} so that filter can consume the key for PSAMA
     * before it is removed from the downstream-facing request. See {@link InboundIdentityHeaderSanitizingFilter}'s Javadoc for the
     * trust-boundary rationale.
     */
    @Bean
    public FilterRegistrationBean<InboundIdentityHeaderSanitizingFilter> inboundIdentityHeaderSanitizingFilter(
        ClientTypeAllowlist clientTypes
    ) {
        FilterRegistrationBean<InboundIdentityHeaderSanitizingFilter> registration =
            new FilterRegistrationBean<>(new InboundIdentityHeaderSanitizingFilter(clientTypes));
        registration.setOrder(25);
        return registration;
    }

    /**
     * Registered UNCONDITIONALLY ahead of every authentication filter: {@code /internal/**} and {@code /<route>/internal/**} for every
     * route, such as {@code /operations/internal/**} and {@code /dictionary/internal/**}, are service-to-service only and must never be
     * reachable through the public gateway or reach PSAMA. See {@link InternalEndpointGuardFilter}'s Javadoc.
     */
    @Bean
    public FilterRegistrationBean<InternalEndpointGuardFilter> internalEndpointGuardFilter() {
        FilterRegistrationBean<InternalEndpointGuardFilter> registration = new FilterRegistrationBean<>(new InternalEndpointGuardFilter());
        registration.setOrder(15);
        return registration;
    }
}
