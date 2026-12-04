package edu.harvard.hms.dbmi.avillach.gateway.config;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.annotation.RequestScope;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIpResolver;
import edu.harvard.hms.dbmi.avillach.gateway.auth.OpenAccessRequests;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PsamaClient;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PublicEndpointPolicy;
import edu.harvard.hms.dbmi.avillach.gateway.filter.AiServiceCallerFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.BufferingFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.IdentityPropagationFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.McpCallerFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.OpenAccessFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.PsamaIntrospectionFilter;
import edu.harvard.hms.dbmi.avillach.gateway.filter.TokenRefreshResponseFilter;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.PerKeyRateLimitFilter;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.PrevalidationThrottleFilter;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.RateLimitProperties;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.RateLimitStore;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Wires the DB-free auth filter chain: {@code BufferingFilter}(10) -&gt; {@code McpCallerFilter}(17) -&gt;
 * {@code PrevalidationThrottleFilter}(18) -&gt; {@code OpenAccessFilter}(20) -&gt; {@code PerKeyRateLimitFilter}(22) -&gt;
 * {@code PsamaIntrospectionFilter}(30) -&gt; {@code TokenRefreshResponseFilter}(40) -&gt; {@code IdentityPropagationFilter}(50). The audit
 * filter is wired in {@code AuditFilterConfig}, ahead of all of them. No datasource or JPA is used. {@link PsamaClient} talks to PSAMA over
 * HTTP. <p> Spring Security itself stays permit-all because the introspection filter above enforces the authentication boundary.
 *
 * <p><b>Always registered:</b> all eight filters are installed unconditionally; both rate-limit filters pass everything through when rate
 * limiting is disabled. The shared {@link PublicEndpointPolicy} defines the intentional public-route bypasses used by both authentication
 * filters; all other routes traverse the normal auth chain.
 */
@Configuration
@EnableConfigurationProperties({GatewaySecurityProperties.class, McpProperties.class, AiServiceProperties.class})
public class SecurityConfig {

    // PSAMA introspection runs synchronously inside the request path, so bounded connect and read timeouts prevent a hung upstream from
    // tying up a Tomcat worker indefinitely.
    static final Duration AUTH_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    static final Duration AUTH_READ_TIMEOUT = Duration.ofSeconds(10);

    /** Order of {@link McpCallerFilter}: after the internal-endpoint guard (15), before the throttle (18) and open access (20). */
    static final int MCP_CALLER_FILTER_ORDER = 17;

    /** Order of {@link AiServiceCallerFilter}: right after {@link McpCallerFilter}, whose {@code /mcp} mark it replaces. */
    static final int AI_SERVICE_CALLER_FILTER_ORDER = 18;

    static final ClientHttpRequestFactorySettings AUTH_REQUEST_FACTORY_SETTINGS =
        ClientHttpRequestFactorySettings.defaults().withConnectTimeout(AUTH_CONNECT_TIMEOUT).withReadTimeout(AUTH_READ_TIMEOUT);

    private static RestClient.Builder timeoutBoundedRestClientBuilder() {
        return RestClient.builder().requestFactory(ClientHttpRequestFactoryBuilder.detect().build(AUTH_REQUEST_FACTORY_SETTINGS));
    }

    @Bean
    @Order(10) // Yields /actuator/** to ActuatorSecurityConfig's @Order(0) chain.
    SecurityFilterChain http(HttpSecurity http) throws Exception {
        // Gateway permits all at the Security layer; the introspection filter is the real auth boundary.
        return http.csrf(csrf -> csrf.disable()).authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
    }

    @Bean
    ObjectMapper objectMapper() {
        return new ObjectMapper();
    }

    /**
     * Per-request audit metadata holder. Request-scoped (rather than a shared singleton) so concurrent requests never leak metadata into
     * each other; singleton filters hold a TARGET_CLASS scoped proxy that resolves to the current request's instance.
     */
    @Bean
    @RequestScope
    AuditContext auditContext() {
        return new AuditContext();
    }

    @Bean
    PsamaClient psamaClient(GatewaySecurityProperties props) {
        return new PsamaClient(
            timeoutBoundedRestClientBuilder().build(), props.introspectionUrl(), props.openAccessValidateUrl(), props.serviceToken()
        );
    }

    @Bean
    PublicEndpointPolicy publicEndpointPolicy(GatewaySecurityProperties props) {
        return new PublicEndpointPolicy(props.publicRoutes());
    }

    /** The one open-access classifier, shared so the stage-1 throttle counts exactly the requests {@code OpenAccessFilter} validates. */
    @Bean
    OpenAccessRequests openAccessRequests(GatewaySecurityProperties props, PublicEndpointPolicy publicEndpoints) {
        return new OpenAccessRequests(props.openAccessEnabled(), publicEndpoints);
    }

    @Bean
    FilterRegistrationBean<BufferingFilter> bufferingFilter(GatewaySecurityProperties props, MeterRegistry meterRegistry) {
        var r = new FilterRegistrationBean<>(new BufferingFilter(props.maxBodyBytes(), meterRegistry));
        r.setOrder(10);
        r.addUrlPatterns("/*");
        return r;
    }

    /**
     * Registers {@link McpCallerFilter} after {@code InternalEndpointGuardFilter} (15) and before {@code OpenAccessFilter} (20), so an
     * invalid MCP credential is rejected before PSAMA is called and the header is read before {@code InboundIdentityHeaderSanitizingFilter}
     * (25) runs. It also precedes {@code PrevalidationThrottleFilter} (18), so the limiter can exempt a proven loop-back call.
     *
     * @param audit the request-scoped audit metadata holder
     * @param props the configured MCP service secrets
     * @return the registration at {@link #MCP_CALLER_FILTER_ORDER}
     */
    @Bean
    FilterRegistrationBean<McpCallerFilter> mcpCallerFilter(AuditContext audit, McpProperties props) {
        var r = new FilterRegistrationBean<>(new McpCallerFilter(audit, props.serviceToken(), props.previousServiceToken()));
        r.setOrder(MCP_CALLER_FILTER_ORDER);
        r.addUrlPatterns("/*");
        return r;
    }

    /**
     * Registers {@link AiServiceCallerFilter} right after {@link McpCallerFilter}, so a verified AI call replaces the {@code mcp} mark that
     * filter puts on every {@code /mcp} request, and before {@code OpenAccessFilter} (20) and the sanitizer (25).
     *
     * @param audit the request-scoped audit metadata holder
     * @param props the configured AI service secrets
     * @return the registration at {@link #AI_SERVICE_CALLER_FILTER_ORDER}
     */
    @Bean
    FilterRegistrationBean<AiServiceCallerFilter> aiServiceCallerFilter(AuditContext audit, AiServiceProperties props) {
        var r = new FilterRegistrationBean<>(new AiServiceCallerFilter(audit, props.serviceToken(), props.previousServiceToken()));
        r.setOrder(AI_SERVICE_CALLER_FILTER_ORDER);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<PrevalidationThrottleFilter> prevalidationThrottleFilter(
        OpenAccessRequests openAccessRequests, RateLimitProperties rateLimit, ClientIpResolver clientIps, RateLimitStore store,
        AuditContext audit
    ) {
        var r = new FilterRegistrationBean<>(new PrevalidationThrottleFilter(rateLimit, openAccessRequests, clientIps, store, audit));
        r.setOrder(18);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<OpenAccessFilter> openAccessFilter(
        PsamaClient client, AuditContext audit, OpenAccessRequests openAccessRequests
    ) {
        var r = new FilterRegistrationBean<>(new OpenAccessFilter(client, audit, openAccessRequests));
        r.setOrder(20);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<PerKeyRateLimitFilter> perKeyRateLimitFilter(
        RateLimitProperties rateLimit, ClientIpResolver clientIps, RateLimitStore store, AuditContext audit
    ) {
        var r = new FilterRegistrationBean<>(new PerKeyRateLimitFilter(rateLimit, clientIps, store, audit));
        r.setOrder(22);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<PsamaIntrospectionFilter> introspectionFilter(
        PsamaClient client, AuditContext audit, PublicEndpointPolicy publicEndpoints
    ) {
        var r = new FilterRegistrationBean<>(new PsamaIntrospectionFilter(client, audit, publicEndpoints));
        r.setOrder(30);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<TokenRefreshResponseFilter> tokenRefreshFilter() {
        var r = new FilterRegistrationBean<>(new TokenRefreshResponseFilter());
        r.setOrder(40);
        r.addUrlPatterns("/*");
        return r;
    }

    @Bean
    FilterRegistrationBean<IdentityPropagationFilter> identityFilter(ClientTypeAllowlist clientTypes) {
        var r = new FilterRegistrationBean<>(new IdentityPropagationFilter(clientTypes));
        r.setOrder(50);
        r.addUrlPatterns("/*");
        return r;
    }
}
