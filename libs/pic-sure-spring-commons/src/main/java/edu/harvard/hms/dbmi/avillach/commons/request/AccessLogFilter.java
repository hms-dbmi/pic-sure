package edu.harvard.hms.dbmi.avillach.commons.request;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * One INFO line per request -- method, path, status, duration -- in the same format on every service, so one parse rule covers all their
 * logs. A service that sits at the network edge can also log the connection peer as {@code peer=<address>}, the address of the socket and
 * never a header value. Registered inside {@link RequestIdFilter}, so the line carries {@code MDC[requestId]}. Actuator endpoints are
 * skipped: health probes and Prometheus scrapes would otherwise dominate the stream.
 */
public class AccessLogFilter extends OncePerRequestFilter {

    private final Logger log;
    private final boolean logPeer;

    /** @param loggerName the logger the access lines go to, e.g. {@code gateway.access}, so a service's lines can be told apart */
    public AccessLogFilter(String loggerName) {
        this(loggerName, false);
    }

    /**
     * @param loggerName the logger the access lines go to, e.g. {@code gateway.access}, so a service's lines can be told apart
     * @param logPeer true to end each line with {@code peer=<remote address of the connection>}
     */
    public AccessLogFilter(String loggerName, boolean logPeer) {
        this.log = LoggerFactory.getLogger(loggerName);
        this.logPeer = logPeer;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {
        long start = System.nanoTime();
        boolean failed = true;
        try {
            filterChain.doFilter(request, response);
            failed = false;
        } finally {
            long durationMs = (System.nanoTime() - start) / 1_000_000;
            // An exception escaping the chain has not set the status yet; the container answers it with a 500.
            int status = failed && response.getStatus() < 400 ? 500 : response.getStatus();
            String line = LogSanitizer.clean(request.getMethod()) + " " + LogSanitizer.clean(request.getRequestURI()) + " " + status + " "
                + durationMs + "ms";
            if (logPeer) {
                line += " peer=" + LogSanitizer.clean(request.getRemoteAddr());
            }
            log.info("{}", line);
        }
    }
}
