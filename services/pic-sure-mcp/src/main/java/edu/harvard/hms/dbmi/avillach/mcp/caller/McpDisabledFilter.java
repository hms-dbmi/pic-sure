package edu.harvard.hms.dbmi.avillach.mcp.caller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Answers 404 to every {@code /mcp} request while the service is switched off ({@code picsure.mcp.enabled=false}, the default), so an
 * install that never turned it on exposes nothing. It runs before {@link McpAccessFilter}, so a caller learns nothing about its privileges
 * from a switched-off service. That includes {@code pic-sure-ai-service}: the assistant reads the dictionary and counts through
 * {@code /mcp}, so switching this service off switches the assistant's tools off too. The actuator health probes are not covered and stay
 * up.
 */
public class McpDisabledFilter extends OncePerRequestFilter {

    private final boolean enabled;

    /**
     * @param enabled whether the service is switched on; when {@code true} every request passes through
     */
    public McpDisabledFilter(boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        if (enabled) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.NOT_FOUND.value());
    }
}
