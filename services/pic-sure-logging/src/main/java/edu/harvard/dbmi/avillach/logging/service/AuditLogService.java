package edu.harvard.dbmi.avillach.logging.service;

import edu.harvard.dbmi.avillach.logging.config.LoggingProperties;
import edu.harvard.dbmi.avillach.logging.model.AuditEvent;
import edu.harvard.dbmi.avillach.logging.model.RequestInfo;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static net.logstash.logback.argument.StructuredArguments.entries;

public class AuditLogService {

    private static final Logger auditLog = LoggerFactory.getLogger("AUDIT");
    private static final Logger appLog = LoggerFactory.getLogger(AuditLogService.class);
    private static final int MAX_METADATA_KEYS = 50;
    private static final int MAX_ERROR_KEYS = 20;
    private static final String FRONTEND_CLIENT_TYPE = "frontend";
    private static final String CLIENT_TYPE_CLAIMED = "client_type_claimed";
    private static final String VERIFIED = "verified";
    private static final String SIGNED = "signed";
    private static final String REJECTED = "rejected";
    private static final String UNVERIFIED = "unverified";
    private static final Set<String> IDENTITY_STATUSES = Set.of(VERIFIED, SIGNED, REJECTED, UNVERIFIED, "anonymous", "withheld");

    private final LoggingProperties config;
    private final JwtDecodeService jwtDecodeService;
    private final Counter submittedCounter;
    private final Counter submissionFailedCounter;

    public AuditLogService(LoggingProperties config, JwtDecodeService jwtDecodeService, MeterRegistry meterRegistry) {
        this.config = config;
        this.jwtDecodeService = jwtDecodeService;
        this.submittedCounter = meterRegistry.counter("picsure.audit.submitted");
        this.submissionFailedCounter = meterRegistry.counter("picsure.audit.submission.failed");
    }

    /**
     * Assembles and writes one audit line.
     *
     * @param auditIdentityHeader the sender's verdict on the token ({@code X-Audit-Identity}), which decides where its claims are written
     */
    public void logEvent(AuditEvent event, String authorizationHeader, String requestIdHeader, String auditIdentityHeader) {
        if (event == null) {
            appLog.warn("logEvent called with null event, ignoring");
            return;
        }
        try {
            EventSanitizer sanitizer = new EventSanitizer();
            LinkedHashMap<String, Object> fields = new LinkedHashMap<>();

            fields.put("_time", Instant.now().toString());

            fields.put("event_type", sanitizer.eventType(event.eventType()));
            putIfNotNull(fields, "action", sanitizer.matching("action", event.action(), EventSanitizer.ACTION));
            putIfNotNull(fields, "client_type", sanitizer.matching("client_type", event.clientType(), EventSanitizer.CLIENT_TYPE));
            putIfNotNull(fields, "caller", sanitizer.matching("caller", event.caller(), EventSanitizer.CALLER));
            putIfNotNull(fields, "session_id", sanitizer.matching("session_id", event.sessionId(), EventSanitizer.SESSION_ID));

            putIdentity(fields, sanitizer, authorizationHeader, auditIdentityHeader, event.clientType());

            putIfNotNull(fields, "app", config.app());
            putIfNotNull(fields, "platform", config.platform());
            putIfNotNull(fields, "environment", config.environment());
            putIfNotNull(fields, "hostname", config.hostname());
            putConfigured(fields, "nih_ico", config.nihIco());
            putConfigured(fields, "cadr_name", config.cadrName());

            putRequest(fields, sanitizer, event.request(), requestIdHeader);

            putIfNotNull(fields, "metadata", metadata(sanitizer, event.metadata()));
            putIfNotNull(fields, "error", sanitizer.nested("error", event.error(), MAX_ERROR_KEYS));

            sanitizer.putFindings(fields);

            auditLog.info("{}", entries(fields));
            submittedCounter.increment();
        } catch (Exception e) {
            submissionFailedCounter.increment();
            appLog.error("Failed to assemble or submit audit log event", e);
            throw new AuditLogException("Failed to assemble or submit audit log event: " + e.getMessage(), e);
        }
    }

    /**
     * Decides how much of the token to trust from the sender's verdict. {@code verified} and {@code signed} write the claims as user
     * fields; {@code unverified} and {@code rejected} nest them under {@code claimed_identity} so they never look like a real identity;
     * {@code anonymous} and {@code withheld} skip decoding. With no verdict, frontend events count as {@code unverified} and other senders, which hold the
     * logging key, keep the claims as user fields with no {@code identity_status}. An unrecognised verdict counts as {@code unverified} and
     * is flagged.
     */
    private void putIdentity(
        Map<String, Object> fields, EventSanitizer sanitizer, String authorizationHeader, String auditIdentityHeader, String clientType
    ) {
        String status;
        if (auditIdentityHeader == null || auditIdentityHeader.isBlank()) {
            status = FRONTEND_CLIENT_TYPE.equals(clientType) ? UNVERIFIED : null;
        } else if (IDENTITY_STATUSES.contains(auditIdentityHeader)) {
            status = auditIdentityHeader;
        } else {
            sanitizer.flag("identity_status", auditIdentityHeader);
            status = UNVERIFIED;
        }

        boolean userFields = status == null || status.equals(VERIFIED) || status.equals(SIGNED);
        boolean claimedOnly = UNVERIFIED.equals(status) || REJECTED.equals(status);
        boolean decode = userFields || claimedOnly;
        Optional<Map<String, Object>> claims = decode ? jwtDecodeService.decodeClaims(authorizationHeader) : Optional.empty();

        if (userFields) {
            claims.ifPresent(fields::putAll);
        }
        fields.put("logged_in", userFields && claims.isPresent());
        if (status != null) {
            fields.put("identity_status", status);
        }
        if (claimedOnly) {
            claims.filter(c -> !c.isEmpty()).ifPresent(c -> fields.put("claimed_identity", c));
        }
    }

    private void putRequest(Map<String, Object> fields, EventSanitizer sanitizer, RequestInfo request, String requestIdHeader) {
        String requestId =
            request != null && request.requestId() != null && !request.requestId().isBlank() ? request.requestId() : requestIdHeader;
        putIfNotNull(fields, "request_id", sanitizer.freeText("request_id", requestId));
        if (request == null) {
            return;
        }
        putIfNotNull(fields, "method", sanitizer.matching("method", request.method(), EventSanitizer.METHOD));
        putIfNotNull(fields, "url", sanitizer.freeText("url", request.url()));
        putIfNotNull(fields, "query_string", sanitizer.freeText("query_string", request.queryString()));
        putIfNotNull(fields, "src_ip", sanitizer.ipLiteral("src_ip", request.srcIp()));
        putIfNotNull(fields, "dest_ip", sanitizer.ipLiteral("dest_ip", request.destIp()));
        putIfNotNull(fields, "dest_port", sanitizer.inRange("dest_port", request.destPort(), 0, 65_535));
        putIfNotNull(fields, "http_user_agent", sanitizer.freeText("http_user_agent", request.httpUserAgent()));
        putIfNotNull(fields, "http_content_type", sanitizer.freeText("http_content_type", request.httpContentType()));
        putIfNotNull(fields, "status", sanitizer.inRange("status", request.status(), 100, 599));
        putIfNotNull(fields, "bytes", sanitizer.inRange("bytes", request.bytes(), 0, Long.MAX_VALUE));
        putIfNotNull(fields, "duration", sanitizer.inRange("duration", request.duration(), 0, Long.MAX_VALUE));
        putIfNotNull(fields, "referrer", sanitizer.freeText("referrer", request.referrer()));
    }

    /** Backends copy the raw {@code X-Client-Type} header into {@code client_type_claimed}, so it gets the free-text cleaning. */
    private static Map<String, Object> metadata(EventSanitizer sanitizer, Map<String, Object> metadata) {
        Map<String, Object> result = sanitizer.nested("metadata", metadata, MAX_METADATA_KEYS);
        if (result != null && result.get(CLIENT_TYPE_CLAIMED) instanceof String claimed) {
            String cleaned = sanitizer.freeText("metadata." + CLIENT_TYPE_CLAIMED, claimed);
            if (cleaned == null) {
                result.remove(CLIENT_TYPE_CLAIMED);
            } else {
                result.put(CLIENT_TYPE_CLAIMED, cleaned);
            }
        }
        return result;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    /**
     * Writes a deployment setting to the record at the current position, replacing a value a token claim supplied under the same key. Does
     * nothing when the setting is null or blank, so a claim-supplied value stays where it is.
     *
     * @param fields the record being assembled
     * @param key the record field name
     * @param configured the configured value, or null when unset
     */
    private static void putConfigured(Map<String, Object> fields, String key, String configured) {
        if (configured == null || configured.isBlank()) {
            return;
        }
        fields.remove(key);
        fields.put(key, EventSanitizer.truncate(configured, EventSanitizer.MAX_STRING_LENGTH));
    }
}
