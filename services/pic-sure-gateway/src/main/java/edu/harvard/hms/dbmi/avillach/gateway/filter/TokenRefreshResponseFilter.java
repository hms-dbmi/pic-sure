package edu.harvard.hms.dbmi.avillach.gateway.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Sends the token PSAMA refreshed during introspection back to the client as {@code Authorization: Bearer <token>}. The header is set
 * before the chain runs, because a proxied response is already committed when the chain returns and a header set afterwards is dropped.
 */
public class TokenRefreshResponseFilter extends OncePerRequestFilter {

    /**
     * Sets the refreshed token header when {@link PsamaIntrospectionFilter#ATTR_REFRESHED_TOKEN} is present, then continues the chain.
     *
     * @throws ServletException if the downstream filter chain fails
     * @throws IOException if the downstream filter chain fails
     */
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
        throws ServletException, IOException {
        Object refreshed = req.getAttribute(PsamaIntrospectionFilter.ATTR_REFRESHED_TOKEN);
        if (refreshed != null) {
            resp.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + refreshed);
        }
        chain.doFilter(req, resp);
    }
}
