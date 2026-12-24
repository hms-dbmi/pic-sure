package edu.harvard.hms.dbmi.avillach.commons.audit;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.dbmi.avillach.logging.RequestInfo;
import edu.harvard.dbmi.avillach.logging.SessionIdResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Audit filter that sends one {@link LoggingEvent} per request through a {@link LoggingClient}. Every service builds its event the same way
 * here and overrides only the protected hooks that are its own: which requests to skip, the event type and action, metadata, caller,
 * request id, source address, error details, and work before and after the chain. <p> The filter does nothing when the client is null or
 * disabled. Otherwise it wraps the response in a {@link ByteCountingResponseWrapper}, runs the chain, and sends the event once the chain
 * has returned or thrown. An exception from the chain is rethrown unchanged, and a failure to build or send the event is logged and never
 * reaches the caller. <p> The event reports: <ul> <li>{@code src_ip}: what {@link #sourceIp(HttpServletRequest)} returns</li>
 * <li>{@code dest_ip} and {@code dest_port}: the configured values when present, else the request's local address and port</li>
 * <li>{@code status}: the response status, but 500 when the chain threw and the status was below 400</li> <li>{@code bytes}: what
 * {@link #bytesTheClientReceived(HttpServletRequest, ByteCountingResponseWrapper, boolean)} returns</li> <li>an error map with
 * {@code status} and {@code error_type} when the status is 400 or above</li> <li>{@code metadata}: what
 * {@link #addMetadata(HttpServletRequest, Map)} and {@link #caller(HttpServletRequest, Map)} put, or null when nothing was put</li> </ul>
 */
public abstract class AbstractAuditLoggingFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(AbstractAuditLoggingFilter.class);

    private static final List<String> PICSURE_KEY_PREFIXES = List.of("picsure_u_", "picsure_p_", "picsure_s_");

    /** Event type reported when no {@link AuditAttributes#EVENT_TYPE} attribute is set. */
    public static final String UNLABELED = "UNLABELED";

    private final LoggingClient client;
    private final String destIp;
    private final Integer destPort;

    /**
     * Creates the filter.
     *
     * @param client the client audit events are sent through; when null or disabled, no request is audited
     * @param destIp the value reported as {@code dest_ip}; when null or blank, the request's local address is reported
     * @param destPort the value reported as {@code dest_port}; when null, the request's local port is reported
     */
    protected AbstractAuditLoggingFilter(LoggingClient client, String destIp, Integer destPort) {
        this.client = client;
        this.destIp = destIp == null || destIp.isBlank() ? null : destIp;
        this.destPort = destPort;
    }

    /**
     * Skips every request when the client is null or disabled, and otherwise defers to {@link #skip(HttpServletRequest)}. Subclasses should
     * override {@code skip} rather than this method.
     *
     * @param request the incoming request
     * @return true when the request is not audited
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (client == null || !client.isEnabled()) {
            return true;
        }
        return skip(request);
    }

    /**
     * Runs the chain with a byte-counting response and sends the audit event afterwards, whether the chain returned or threw.
     *
     * @param request the request being served
     * @param response the response being built
     * @param filterChain the rest of the chain
     * @throws ServletException when the chain throws one, unchanged
     * @throws IOException when the chain throws one, unchanged
     */
    @Override
    protected final void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {
        long startTime = System.currentTimeMillis();
        beforeChain(request, response);
        ByteCountingResponseWrapper countedResponse = new ByteCountingResponseWrapper(response);
        boolean chainReturned = false;
        Exception failure = null;
        try {
            filterChain.doFilter(request, countedResponse);
            chainReturned = true;
        } catch (ServletException | IOException | RuntimeException e) {
            failure = e;
            throw e;
        } finally {
            if (emitsEvent(request)) {
                try {
                    send(request, countedResponse, System.currentTimeMillis() - startTime, chainReturned, failure);
                } catch (Exception e) {
                    logger.warn("{} failed to log request", getClass().getSimpleName(), e);
                }
            }
            afterChain(request, response);
        }
    }

    /**
     * Tells whether a request is left out of the audit log. Called only when the client is enabled.
     *
     * @param request the incoming request
     * @return true when the request URI starts with {@code /actuator}, so health and metrics probes are not audited
     */
    protected boolean skip(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/actuator");
    }

    /**
     * Tells whether a request that ran through the filter gets an event. Called after the chain, so a decision the chain recorded on the
     * request can be read. Unlike {@link #skip(HttpServletRequest)}, a request this rejects still runs inside the filter.
     *
     * @param request the request that was served
     * @return true by default
     */
    protected boolean emitsEvent(HttpServletRequest request) {
        return true;
    }

    /**
     * Returns the event type for the request.
     *
     * @param request the request being served
     * @return the {@link AuditAttributes#EVENT_TYPE} attribute when set, else {@link #UNLABELED}
     */
    protected String eventType(HttpServletRequest request) {
        Object eventType = request.getAttribute(AuditAttributes.EVENT_TYPE);
        return eventType instanceof String value ? value : UNLABELED;
    }

    /**
     * Returns the action for the request.
     *
     * @param request the request being served
     * @return the {@link AuditAttributes#ACTION} attribute when set, else {@link #fallbackAction(HttpServletRequest)}
     */
    protected String action(HttpServletRequest request) {
        Object action = request.getAttribute(AuditAttributes.ACTION);
        return action instanceof String value ? value : fallbackAction(request);
    }

    /**
     * Returns the action for a request whose handler set no {@link AuditAttributes#ACTION} attribute.
     *
     * @param request the request being served
     * @return the HTTP method by default
     */
    protected String fallbackAction(HttpServletRequest request) {
        return request.getMethod();
    }

    /**
     * Adds the request's metadata to the event's metadata map. The default merges {@link AuditAttributes#getMetadata(HttpServletRequest)}
     * without replacing keys already present, so an override that puts its own entries first and then calls this method keeps them.
     *
     * @param request the request being served
     * @param metadata the event's metadata, in insertion order
     */
    protected void addMetadata(HttpServletRequest request, Map<String, Object> metadata) {
        AuditAttributes.getMetadata(request).forEach(metadata::putIfAbsent);
    }

    /**
     * Returns the event's {@code caller}. Called after {@link #addMetadata(HttpServletRequest, Map)}, so an override may also record what
     * it saw in the metadata.
     *
     * @param request the request being served
     * @param metadata the event's metadata, which an override may add to
     * @return the {@code X-Client-Type} header when present and not empty, else null, which leaves {@code caller} unset
     */
    protected String caller(HttpServletRequest request, Map<String, Object> metadata) {
        String clientType = request.getHeader("X-Client-Type");
        return clientType != null && !clientType.isEmpty() ? clientType : null;
    }

    /**
     * Returns the request id reported on the event and passed to the client.
     *
     * @param request the request being served
     * @return the {@code X-Request-Id} header when not blank, else the {@code requestId} MDC entry, which may be null
     */
    protected String requestId(HttpServletRequest request) {
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank()) {
            return MDC.get("requestId");
        }
        return requestId;
    }

    /**
     * Returns this service's verdict on the request's {@code Authorization} value, which is sent with the event so the logging service
     * knows whether to trust the claims it reads from the token. Called after the chain, so authentication the chain performed can be read,
     * and only for a request that carries an {@code Authorization} header other than a PIC-SURE key, which is always withheld.
     *
     * @param request the request being served
     * @return {@link AuditIdentity#UNVERIFIED} by default; {@link AuditIdentity#WITHHELD} sends the event without the token
     */
    protected AuditIdentity auditIdentity(HttpServletRequest request) {
        return AuditIdentity.UNVERIFIED;
    }

    /**
     * Adds details to the error map of an event whose status is 400 or above. Does nothing by default.
     *
     * @param error the error map, already holding {@code status} and {@code error_type}
     * @param failure the exception the chain threw, or null when it returned or threw an {@link Error}
     */
    protected void addErrorDetails(Map<String, Object> error, Exception failure) {}

    /**
     * Runs before the chain, outside the event's error handling: an exception here propagates and no event is sent. Does nothing by
     * default.
     *
     * @param request the request being served
     * @param response the unwrapped response
     */
    protected void beforeChain(HttpServletRequest request, HttpServletResponse response) {}

    /**
     * Runs after the event has been sent or has failed to send, whether the chain returned or threw. Does nothing by default.
     *
     * @param request the request being served
     * @param response the unwrapped response
     */
    protected void afterChain(HttpServletRequest request, HttpServletResponse response) {}

    private void send(
        HttpServletRequest request, ByteCountingResponseWrapper response, long duration, boolean chainReturned, Exception failure
    ) {
        String method = request.getMethod();
        String requestId = requestId(request);
        String srcIp = sourceIp(request);
        String userAgent = request.getHeader("User-Agent");
        String sessionId = SessionIdResolver.resolve(request.getHeader("X-Session-Id"), srcIp, userAgent);
        int status = !chainReturned && response.getStatus() < 400 ? 500 : response.getStatus();

        RequestInfo requestInfo = RequestInfo.builder().requestId(requestId).method(method).url(request.getRequestURI())
            .queryString(request.getQueryString()).srcIp(srcIp).destIp(destIp != null ? destIp : request.getLocalAddr())
            .destPort(destPort != null ? destPort : request.getLocalPort()).status(status).duration(duration).httpUserAgent(userAgent)
            .httpContentType(response.getContentType()).bytes(bytesTheClientReceived(request, response, chainReturned))
            .referrer(request.getHeader("Referer")).build();

        Map<String, Object> metadata = new LinkedHashMap<>();
        addMetadata(request, metadata);
        String caller = caller(request, metadata);

        LoggingEvent.Builder eventBuilder = LoggingEvent.builder(eventType(request)).action(action(request)).sessionId(sessionId)
            .request(requestInfo).metadata(metadata.isEmpty() ? null : metadata);
        if (caller != null) {
            eventBuilder.caller(caller);
        }
        if (status >= 400) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("status", status);
            error.put("error_type", status >= 500 ? "server_error" : "client_error");
            addErrorDetails(error, failure);
            eventBuilder.error(error);
        }
        LoggingEvent event = eventBuilder.build();

        String authHeader = request.getHeader("Authorization");
        AuditIdentity identity;
        if (authHeader == null) {
            identity = AuditIdentity.UNVERIFIED;
        } else if (isPicsureKey(authHeader)) {
            identity = AuditIdentity.WITHHELD;
        } else {
            identity = auditIdentity(request);
        }
        if (identity == AuditIdentity.WITHHELD) {
            authHeader = null;
        }
        if (authHeader != null || requestId != null || identity == AuditIdentity.WITHHELD) {
            client.send(event, authHeader, requestId, identity);
        } else {
            client.send(event);
        }
    }

    /**
     * PSAMA's API keys and open-access session tokens arrive as bearer values, but they are live credentials with no claims to read, so no
     * service forwards one. These are the prefixes PSAMA's {@code ApiKeyService} issues.
     */
    private static boolean isPicsureKey(String authorization) {
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        String token = authorization.substring(7).trim();
        return PICSURE_KEY_PREFIXES.stream().anyMatch(token::startsWith);
    }

    /**
     * Returns the body size to report, or null when the counted bytes are not what the client received. {@code bytes} is the number of body
     * bytes written to the response's output stream while the chain ran, before compression or chunk framing.
     *
     * @param request the audited request
     * @param response the wrapper that counted the body
     * @param chainReturned false when the rest of the chain exited by throwing
     * @return null after {@code sendError}, use of the response's writer, a thrown chain or the start of asynchronous processing; 0 for a
     *         {@code HEAD} request or a status that cannot carry a body; otherwise the counted bytes
     */
    public static Long bytesTheClientReceived(HttpServletRequest request, ByteCountingResponseWrapper response, boolean chainReturned) {
        if (!chainReturned || response.isByteCountUnknown() || request.isAsyncStarted()) {
            return null;
        }
        if ("HEAD".equalsIgnoreCase(request.getMethod()) || cannotCarryBody(response.getStatus())) {
            return 0L;
        }
        return response.getByteCount();
    }

    /**
     * Tells whether a response with this status is sent without a body, so anything the application wrote never reaches the client.
     *
     * @param status the response status code
     * @return true for an informational status (1xx), 204 and 304
     */
    private static boolean cannotCarryBody(int status) {
        return (status >= 100 && status < 200) || status == 204 || status == 304;
    }

    /**
     * Returns the address reported as {@code src_ip}: the leftmost {@code X-Forwarded-For} entry, else the remote address. The leftmost
     * entry is the address the first proxy saw, which a client can also set by sending its own header.
     *
     * @param request the request being served
     * @return the source address to report
     */
    protected String sourceIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor == null || forwardedFor.isBlank()) {
            return request.getRemoteAddr();
        }
        return forwardedFor.split(",")[0].trim();
    }
}
