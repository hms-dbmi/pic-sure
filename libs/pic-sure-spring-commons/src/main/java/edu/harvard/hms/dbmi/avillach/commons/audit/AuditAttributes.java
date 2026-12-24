package edu.harvard.hms.dbmi.avillach.commons.audit;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Request attributes that carry an audit event's type, action and domain metadata from a controller to an
 * {@link AbstractAuditLoggingFilter}. {@link AuditInterceptor} sets the type and action from a handler's {@code @AuditEvent} annotation,
 * and controllers call {@link #putMetadata(HttpServletRequest, String, Object)} to attach context such as a query id.
 */
public final class AuditAttributes {

    /** Name of the request attribute holding the audit event type. */
    public static final String EVENT_TYPE = "audit.event_type";

    /** Name of the request attribute holding the audit action. */
    public static final String ACTION = "audit.action";

    private static final String METADATA = "audit.metadata";

    private AuditAttributes() {}

    /**
     * Adds one metadata entry to the request's audit metadata. Does nothing when the request, key or value is null.
     *
     * @param request the request being served
     * @param key the metadata key
     * @param value the metadata value
     */
    public static void putMetadata(HttpServletRequest request, String key, Object value) {
        if (request != null && key != null && value != null) {
            getMetadata(request).put(key, value);
        }
    }

    /**
     * Returns the request's audit metadata, creating and storing an empty map on first use.
     *
     * @param request the request being served
     * @return the live, mutable metadata map in insertion order
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getMetadata(HttpServletRequest request) {
        Map<String, Object> metadata = (Map<String, Object>) request.getAttribute(METADATA);
        if (metadata == null) {
            metadata = new LinkedHashMap<>();
            request.setAttribute(METADATA, metadata);
        }
        return metadata;
    }
}
