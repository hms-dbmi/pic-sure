package edu.harvard.hms.dbmi.avillach.commons.audit;

import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIpResolver;
import edu.harvard.hms.dbmi.avillach.commons.request.RoutedRequestPath;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Gateway audit filter that maps each non-skipped request to an {@link AuditRoute} and emits an audit event through the
 * {@link LoggingClient}, building the event as {@link AbstractAuditLoggingFilter} does. Both the event-skip check and route matching use
 * {@link RoutedRequestPath}, the decoded path a path-pattern router matches, so an encoded spelling of a path is skipped or gets the same
 * event type and action exactly as its plain spelling does; the event's {@code url} stays the raw request URI. Requests {@link #skipsEvent}
 * matches still run inside the filter and emit nothing, unless the chain marks them with {@link #AUDIT_REQUIRED_ATTRIBUTE}; subclasses
 * widen that skip set by overriding {@code skipsEvent}. Overriding the protected, non-final {@code shouldNotFilter} bypasses the filter
 * outright, so such requests are never audited, marked or not. <p> A request that matches no route is reported with event type
 * {@code OTHER} and the HTTP method as its action. A chain that throws is reported with status 500 unless the response already carried an
 * error status. <p> Each event reports {@code dest_ip} and {@code dest_port}, the configured values when present and otherwise the
 * request's local address and port. <p> {@code bytes} is the number of response body bytes written to the response's output stream while
 * the rest of the chain ran, before compression or chunk framing, counted by a {@link ByteCountingResponseWrapper}. It is left unset when
 * that count is not what the client received: after {@code sendError}, where the container renders the body later, when the response's
 * writer was used, since characters written to it are not counted, when the chain exits by throwing, and when asynchronous processing has
 * started and the body may still be being written. It is 0 for a {@code HEAD} request, for a status that cannot carry a body (1xx, 204 and
 * 304) and after a redirect, where the client receives no body whatever was written, and 0 for a response with no body.
 */
public class AuditLoggingFilter extends AbstractAuditLoggingFilter {

    /** Request attribute that, when {@link Boolean#TRUE}, forces an event for a path or method this filter otherwise skips. */
    public static final String AUDIT_REQUIRED_ATTRIBUTE = AuditLoggingFilter.class.getName() + ".required";

    private final AuditRouteTable routes;
    private final AuditContext audit;
    private final List<String> skipContains;
    private final ClientTypeAllowlist clientTypes;
    private final Predicate<String> forwardAuthorization;
    private final Function<HttpServletRequest, String> sourceIp;

    /**
     * Creates a filter that records the client-supplied {@code X-Client-Type} header as the audit event's {@code caller}.
     *
     * @param client the client audit events are sent through
     * @param routes the table mapping request paths to event types and actions
     * @param audit the per-request metadata merged into each event
     * @param skipContains path fragments whose requests are not audited
     */
    public AuditLoggingFilter(LoggingClient client, AuditRouteTable routes, AuditContext audit, List<String> skipContains) {
        this(client, routes, audit, skipContains, null);
    }

    /**
     * Creates a filter that accepts only listed client types from the header. The first four arguments are as for
     * {@link #AuditLoggingFilter(LoggingClient, AuditRouteTable, AuditContext, List)}.
     *
     * @param client see the four-argument constructor
     * @param routes see the four-argument constructor
     * @param audit see the four-argument constructor
     * @param skipContains see the four-argument constructor
     * @param clientTypes when non-null, {@code caller} is the {@link VerifiedCaller} request attribute when one is set, and otherwise the
     *        {@code X-Client-Type} header if it is on this list; an absent, unlisted or reserved header value gives {@code UNKNOWN}. The
     *        raw header is also recorded as metadata {@code client_type_claimed}. When null, the header is the {@code caller}
     */
    public AuditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, List<String> skipContains, ClientTypeAllowlist clientTypes
    ) {
        this(client, routes, audit, skipContains, clientTypes, null, null);
    }

    /**
     * Creates a filter that reports a configured destination address and port in place of the request's local ones. The first five
     * arguments are as for {@link #AuditLoggingFilter(LoggingClient, AuditRouteTable, AuditContext, List, ClientTypeAllowlist)}.
     *
     * @param client see the four-argument constructor
     * @param routes see the four-argument constructor
     * @param audit see the four-argument constructor
     * @param skipContains see the four-argument constructor
     * @param clientTypes see the five-argument constructor
     * @param destIp the value reported as {@code dest_ip}; when null or blank, the request's local address is reported
     * @param destPort the value reported as {@code dest_port}; when null, the request's local port is reported
     */
    public AuditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, List<String> skipContains, ClientTypeAllowlist clientTypes,
        String destIp, Integer destPort
    ) {
        this(client, routes, audit, skipContains, clientTypes, destIp, destPort, authorization -> true);
    }

    /**
     * @param client see the four-argument constructor
     * @param routes see the four-argument constructor
     * @param audit see the four-argument constructor
     * @param skipContains see the four-argument constructor
     * @param clientTypes see the five-argument constructor
     * @param destIp as for the seven-argument constructor
     * @param destPort as for the seven-argument constructor
     * @param forwardAuthorization whether a request's {@code Authorization} value is passed on to the logging service, which reads user
     *        claims from it; a rejected value is dropped and the event is sent without one
     */
    public AuditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, List<String> skipContains, ClientTypeAllowlist clientTypes,
        String destIp, Integer destPort, Predicate<String> forwardAuthorization
    ) {
        this(client, routes, audit, skipContains, clientTypes, destIp, destPort, forwardAuthorization, AuditLoggingFilter::resolveSourceIp);
    }

    /**
     * @param client see the four-argument constructor
     * @param routes see the four-argument constructor
     * @param audit see the four-argument constructor
     * @param skipContains see the four-argument constructor
     * @param clientTypes see the five-argument constructor
     * @param destIp as for the seven-argument constructor
     * @param destPort as for the seven-argument constructor
     * @param forwardAuthorization as for the eight-argument constructor
     * @param sourceIp the client address recorded as the event's {@code srcIp}, which also seeds the fallback session id
     */
    public AuditLoggingFilter(
        LoggingClient client, AuditRouteTable routes, AuditContext audit, List<String> skipContains, ClientTypeAllowlist clientTypes,
        String destIp, Integer destPort, Predicate<String> forwardAuthorization, Function<HttpServletRequest, String> sourceIp
    ) {
        super(client, destIp, destPort);
        this.routes = routes;
        this.audit = audit;
        this.skipContains = skipContains != null ? List.copyOf(skipContains) : List.of();
        this.clientTypes = clientTypes;
        this.forwardAuthorization = Objects.requireNonNull(forwardAuthorization, "forwardAuthorization");
        this.sourceIp = Objects.requireNonNull(sourceIp, "sourceIp");
    }

    /**
     * Runs every request through the filter while the client is enabled. Which requests get an event is decided after the chain, by
     * {@link #emitsEvent(HttpServletRequest)}.
     *
     * @param request the incoming request
     * @return false
     */
    @Override
    protected boolean skip(HttpServletRequest request) {
        return false;
    }

    /**
     * Emits an event for a request {@link #skipsEvent(HttpServletRequest)} does not match, and for one the chain marked with
     * {@link #AUDIT_REQUIRED_ATTRIBUTE}.
     *
     * @param request the request that was served
     * @return true when the request gets an event
     */
    @Override
    protected boolean emitsEvent(HttpServletRequest request) {
        return !skipsEvent(request) || Boolean.TRUE.equals(request.getAttribute(AUDIT_REQUIRED_ATTRIBUTE));
    }

    /**
     * Tells whether the request's event is dropped unless {@link #AUDIT_REQUIRED_ATTRIBUTE} is set: {@code OPTIONS} requests, paths ending
     * in {@code /system/status} or {@code /openapi.json}, and paths containing any {@code skipContains} fragment, all matched on the
     * {@link RoutedRequestPath}.
     *
     * @param request the incoming request
     * @return true when the request's event is dropped unless the chain requires it
     */
    protected boolean skipsEvent(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String path = RoutedRequestPath.of(request);
        if (path == null) {
            return false;
        }
        if (path.endsWith("/system/status") || path.endsWith("/openapi.json")) {
            return true;
        }
        for (String skip : skipContains) {
            if (skip != null && path.contains(skip)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the event type of the matching route.
     *
     * @param request the request being served
     * @return the matched route's event type, or {@code OTHER} when no route matches
     */
    @Override
    protected String eventType(HttpServletRequest request) {
        AuditRoute route = matchingRoute(request);
        return route != null ? route.getEventType() : "OTHER";
    }

    /**
     * Returns the action of the matching route.
     *
     * @param request the request being served
     * @return the matched route's action, or the HTTP method when no route matches
     */
    @Override
    protected String action(HttpServletRequest request) {
        AuditRoute route = matchingRoute(request);
        return route != null ? route.getAction() : request.getMethod();
    }

    /**
     * Adds the {@link AuditContext} metadata without replacing keys already present.
     *
     * @param request the request being served
     * @param metadata the event's metadata
     */
    @Override
    protected void addMetadata(HttpServletRequest request, Map<String, Object> metadata) {
        if (audit != null) {
            audit.getMetadata().forEach(metadata::putIfAbsent);
        }
    }

    /**
     * Returns the caller. Without a {@link ClientTypeAllowlist} this is the {@code X-Client-Type} header. With one, it is the
     * {@link VerifiedCaller} request attribute when set, else the header if it is on the list, else {@code UNKNOWN}, and a non-empty header
     * is also recorded as metadata {@code client_type_claimed}.
     *
     * @param request the request being served
     * @param metadata the event's metadata, which receives {@code client_type_claimed}
     * @return the caller, or null when no allowlist is configured and the header is absent or empty
     */
    @Override
    protected String caller(HttpServletRequest request, Map<String, Object> metadata) {
        if (clientTypes == null) {
            return super.caller(request, metadata);
        }
        String claimedClientType = request.getHeader("X-Client-Type");
        if (claimedClientType != null && !claimedClientType.isEmpty()) {
            metadata.put("client_type_claimed", claimedClientType);
        }
        return VerifiedCaller.get(request).orElseGet(() -> clientTypes.resolve(claimedClientType).orElse(ClientTypeAllowlist.UNKNOWN));
    }

    /**
     * Returns the {@code Authorization} header when the {@code forwardAuthorization} predicate accepts it.
     *
     * @param request the request being served
     * @return the header, or null when it is absent or rejected
     */
    @Override
    protected String authorization(HttpServletRequest request) {
        String authorization = super.authorization(request);
        return authorization != null && forwardAuthorization.test(authorization) ? authorization : null;
    }

    /**
     * Returns the address the configured {@code sourceIp} function gives, {@link #resolveSourceIp(HttpServletRequest)} by default.
     *
     * @param request the request being served
     * @return the source address to report
     */
    @Override
    protected String sourceIp(HttpServletRequest request) {
        return sourceIp.apply(request);
    }

    /**
     * Takes the RIGHTMOST X-Forwarded-For entry, not the leftmost: clients can send an arbitrary XFF header of their own, and the trusted
     * front proxy (AIO httpd) APPENDS the address it saw, so the rightmost entry is the nearest trusted hop and cannot be client-forged,
     * while the leftmost is whatever the client chose to send. A repeated header is read from its last line, which holds that entry. A
     * blank rightmost entry, or a header of only commas, falls back to the connection peer, so a malformed header never drops the event.
     * The default {@code srcIp} source.
     *
     * @param request the request being served
     * @return the rightmost forwarded address, else the remote address
     */
    public static String resolveSourceIp(HttpServletRequest request) {
        String forwardedFor = null;
        Enumeration<String> lines = request.getHeaders(ClientIpResolver.HEADER_X_FORWARDED_FOR);
        while (lines != null && lines.hasMoreElements()) {
            forwardedFor = lines.nextElement();
        }
        if (forwardedFor != null) {
            String[] hops = forwardedFor.split(",", -1);
            if (hops.length > 0 && !hops[hops.length - 1].isBlank()) {
                return hops[hops.length - 1].trim();
            }
        }
        return request.getRemoteAddr();
    }

    private AuditRoute matchingRoute(HttpServletRequest request) {
        return routes != null ? routes.match(RoutedRequestPath.of(request), request.getMethod()).orElse(null) : null;
    }
}
