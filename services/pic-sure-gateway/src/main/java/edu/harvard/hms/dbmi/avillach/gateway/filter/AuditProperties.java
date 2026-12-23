package edu.harvard.hms.dbmi.avillach.gateway.filter;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;

import edu.harvard.hms.dbmi.avillach.commons.audit.AuditRoute;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditRouteTable;

/**
 * The gateway's audit labelling, bound from {@code picsure.gateway.audit}. The query service and the operations service emit no audit
 * events of their own, so the event the gateway writes for their requests is the only record, and its event type and action come from
 * {@code routes}. A request no route matches is recorded as {@code OTHER} with its HTTP method as the action. The table is configuration
 * rather than code so the {@code gateway-audit-table-matches-handler-labels} convention rule can read it and require each handler's
 * {@code @AuditEvent} label to come back for that handler's public path. A malformed entry stops the gateway from starting.
 *
 * @param routes the label table, first match wins, so a specific pattern must come before a general one that also matches it
 * @param skipContains path fragments whose requests get no audit event, on top of the suffixes {@code AuditLoggingFilter} always skips
 * @throws IllegalArgumentException when {@code routes} is empty
 */
@ConfigurationProperties(prefix = "picsure.gateway.audit")
public record AuditProperties(List<Route> routes, List<String> skipContains) {

    public AuditProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        skipContains = skipContains == null ? List.of() : List.copyOf(skipContains);
        if (routes.isEmpty()) {
            throw new IllegalArgumentException("picsure.gateway.audit.routes lists no route, so every request would be audited as OTHER");
        }
    }

    /** @return the routes as the first-match-wins table {@code AuditLoggingFilter} reads */
    public AuditRouteTable table() {
        return new AuditRouteTable(routes.stream().map(Route::toAuditRoute).toList());
    }

    /**
     * One entry of the label table.
     *
     * @param pattern a regular expression the whole decoded request path must match
     * @param method the HTTP method the entry applies to; blank means any method
     * @param eventType the event type recorded for a matching request
     * @param action the action recorded for a matching request
     * @throws IllegalArgumentException on a blank pattern, event type or action, or a pattern that does not compile
     */
    public record Route(String pattern, String method, String eventType, String action) {

        public Route {
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalArgumentException("audit route has a blank pattern");
            }
            Pattern.compile(pattern);
            if (eventType == null || eventType.isBlank()) {
                throw new IllegalArgumentException("audit route " + pattern + " has a blank event-type");
            }
            if (action == null || action.isBlank()) {
                throw new IllegalArgumentException("audit route " + pattern + " has a blank action");
            }
            method = method == null || method.isBlank() ? null : method.trim().toUpperCase(Locale.ROOT);
        }

        private AuditRoute toAuditRoute() {
            return new AuditRoute(Pattern.compile(pattern), method, eventType, action);
        }
    }
}
