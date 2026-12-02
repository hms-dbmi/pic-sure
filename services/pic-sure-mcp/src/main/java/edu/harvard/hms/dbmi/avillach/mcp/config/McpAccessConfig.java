package edu.harvard.hms.dbmi.avillach.mcp.config;

import edu.harvard.hms.dbmi.avillach.mcp.caller.McpAccessFilter;
import edu.harvard.hms.dbmi.avillach.mcp.caller.McpDisabledFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Puts {@link McpAccessFilter} in front of the MCP endpoint only, so the actuator health probes stay open. */
@Configuration(proxyBeanMethods = false)
public class McpAccessConfig {

    /** Runs after the request-ID filter, so a refusal is logged under the caller's request ID. */
    static final int ORDER = 100;

    /** Runs before {@link McpAccessFilter}, so a switched-off service answers 404 whatever the caller's privileges. */
    static final int DISABLED_ORDER = ORDER - 1;

    /**
     * Registers the access filter on {@code /mcp} and anything under it.
     *
     * @return the registration, so the guard covers the endpoint however the transport matches paths
     */
    @Bean
    public FilterRegistrationBean<McpAccessFilter> mcpAccessFilter() {
        FilterRegistrationBean<McpAccessFilter> registration = new FilterRegistrationBean<>(new McpAccessFilter());
        registration.addUrlPatterns("/mcp", "/mcp/*");
        registration.setOrder(ORDER);
        return registration;
    }

    /**
     * Registers the switch on {@code /mcp}: it answers 404 unless {@code picsure.mcp.enabled} is true, and a missing value leaves the
     * endpoint off.
     *
     * @param properties the bound {@code picsure.mcp.*} settings
     * @return the registration, running before the access filter
     */
    @Bean
    public FilterRegistrationBean<McpDisabledFilter> mcpDisabledFilter(McpProperties properties) {
        FilterRegistrationBean<McpDisabledFilter> registration = new FilterRegistrationBean<>(new McpDisabledFilter(properties.enabled()));
        registration.addUrlPatterns("/mcp", "/mcp/*");
        registration.setOrder(DISABLED_ORDER);
        return registration;
    }
}
