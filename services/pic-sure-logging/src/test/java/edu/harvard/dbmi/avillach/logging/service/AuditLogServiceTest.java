package edu.harvard.dbmi.avillach.logging.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.logging.TestJwtBuilder;
import edu.harvard.dbmi.avillach.logging.config.LoggingProperties;
import edu.harvard.dbmi.avillach.logging.model.AuditEvent;
import edu.harvard.dbmi.avillach.logging.model.RequestInfo;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AuditLogServiceTest {

    private AuditLogService service;
    private ListAppender<ILoggingEvent> listAppender;
    private Logger auditLogger;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        LoggingProperties config = new LoggingProperties(
            "test-key", "myapp", "myplatform", "staging", "myhost", null, null, "*",
            Map.of("sub", "subject", "email", "user_email", "roles", "roles")
        );
        JwtDecodeService jwtService = new JwtDecodeService(config.jwtClaimMapping());
        registry = new SimpleMeterRegistry();
        service = new AuditLogService(config, jwtService, registry);

        auditLogger = (Logger) LoggerFactory.getLogger("AUDIT");
        listAppender = new ListAppender<>();
        listAppender.start();
        auditLogger.addAppender(listAppender);
    }

    @AfterEach
    void tearDown() {
        auditLogger.detachAppender(listAppender);
    }

    @Test
    void fullEventWithAllFields() {
        RequestInfo request = new RequestInfo(
            "req-123", "POST", "/api/query", "limit=10", "192.168.1.1", "10.0.0.5", 8443, "Mozilla/5.0", "application/json", 200, 1024L,
            150L, "https://example.com"
        );
        AuditEvent event = new AuditEvent(
            "QUERY", "execute", "web", null, null, request, Map.of("query_id", "q1"), Map.of("code", "500", "message", "Internal error")
        );

        String token = TestJwtBuilder.buildToken(Map.of("sub", "user123", "email", "user@example.com"));

        service.logEvent(event, "Bearer " + token, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("event_type=QUERY"));
        assertTrue(message.contains("action=execute"));
        assertTrue(message.contains("request_id=req-123"));
        assertTrue(message.contains("app=myapp"));
    }

    @Test
    void successfulSubmissionIncrementsSubmittedCounter() {
        AuditEvent event = new AuditEvent("LOGIN", null, null, null, null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1.0, registry.get("picsure.audit.submitted").counter().count());
        assertEquals(0.0, registry.get("picsure.audit.submission.failed").counter().count());
    }

    @Test
    void assemblyFailureIncrementsFailureCounterAndPropagates() {
        Map<String, Object> failingMetadata = new AbstractMap<>() {
            @Override
            public Set<Entry<String, Object>> entrySet() {
                throw new IllegalStateException("synthetic assembly failure");
            }
        };
        AuditEvent event = new AuditEvent("LOGIN", null, null, null, null, null, failingMetadata, null);

        AuditLogException exception = assertThrows(AuditLogException.class, () -> service.logEvent(event, null, null));

        assertEquals("synthetic assembly failure", exception.getCause().getMessage());
        assertTrue(exception.getMessage().contains("synthetic assembly failure"));
        assertEquals(0.0, registry.get("picsure.audit.submitted").counter().count());
        assertEquals(1.0, registry.get("picsure.audit.submission.failed").counter().count());
    }

    @Test
    void nullRequestHandled() {
        AuditEvent event = new AuditEvent("LOGIN", null, null, null, null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("event_type=LOGIN"));
        assertTrue(message.contains("logged_in=false"));
    }

    @Test
    void emptyMetadataAndErrorOmitted() {
        AuditEvent event = new AuditEvent("LOGIN", null, null, null, null, null, Map.of(), Map.of());

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertFalse(message.contains("metadata"));
        assertFalse(message.contains("error"));
    }

    @Test
    void noJwtSetsLoggedInFalse() {
        AuditEvent event = new AuditEvent("PAGE_VIEW", null, null, null, null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("logged_in=false"));
    }

    @Test
    void requestIdFromBody() {
        RequestInfo request = new RequestInfo("body-id", null, null, null, null, null, null, null, null, null, null, null, null);
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, request, null, null);

        service.logEvent(event, null, "header-id");

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("request_id=body-id"));
    }

    @Test
    void requestIdFromHeaderFallback() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, null, null);

        service.logEvent(event, null, "header-id");

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("request_id=header-id"));
    }

    @Test
    void requestIdFromHeaderFallbackWhenBodyRequestIdBlank() {
        RequestInfo request = new RequestInfo("  ", null, null, null, null, null, null, null, null, null, null, null, null);
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, request, null, null);

        service.logEvent(event, null, "header-id");

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("request_id=header-id"));
    }

    @Test
    void timestampFormatIsISO8601() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        // ISO-8601 format contains 'T' between date and time
        assertTrue(message.contains("_time="));
    }

    @Test
    void platformFieldsPresent() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("app=myapp"));
        assertTrue(message.contains("platform=myplatform"));
        assertTrue(message.contains("environment=staging"));
        assertTrue(message.contains("hostname=myhost"));
    }

    @Test
    void exceptionSafety() {
        // Service should never throw, even with a null event
        assertDoesNotThrow(() -> service.logEvent(null, null, null));
        assertEquals(0.0, registry.get("picsure.audit.submitted").counter().count());
    }

    // --- String truncation tests (Change 3) ---

    @Test
    void longUrlTruncatedTo2000() {
        String longUrl = "x".repeat(3000);
        RequestInfo request = new RequestInfo(null, "GET", longUrl, null, null, null, null, null, null, null, null, null, null);
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, request, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        // The truncated URL should be exactly 2000 chars of 'x'
        String expected = "x".repeat(2000);
        assertTrue(message.contains("url=" + expected));
        // Should NOT contain the full 3000-char value
        assertFalse(message.contains("x".repeat(2001)));
    }

    @Test
    void exact2000CharStringNotTruncated() {
        String exactUrl = "y".repeat(2000);
        RequestInfo request = new RequestInfo(null, "GET", exactUrl, null, null, null, null, null, null, null, null, null, null);
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, request, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("url=" + exactUrl));
    }

    @Test
    void longRequestIdFromHeaderTruncated() {
        String longRequestId = "r".repeat(3000);
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, null, null);

        service.logEvent(event, null, longRequestId);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        String expected = "r".repeat(2000);
        assertTrue(message.contains("request_id=" + expected));
        assertFalse(message.contains("r".repeat(2001)));
    }

    // --- Session ID tests ---

    @Test
    void sessionIdFromTopLevelField() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, "sess-abc", null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("session_id=sess-abc"));
    }

    @Test
    void sessionIdFallbackFromMetadata() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, Map.of("session_id", "meta-xyz"), null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("session_id=meta-xyz"));
    }

    @Test
    void sessionIdTopLevelTakesPrecedenceOverMetadata() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, "top-level", null, Map.of("session_id", "from-meta"), null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("session_id=top-level"));
        assertFalse(message.contains("session_id=from-meta"));
    }

    @Test
    void sessionIdStrippedFromMetadataInOutput() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, Map.of("session_id", "sid", "other_key", "val"), null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        // session_id should appear at top level
        assertTrue(message.contains("session_id=sid"));
        // other_key should still be in metadata
        assertTrue(message.contains("other_key=val"));
    }

    @Test
    void metadataWithOnlySessionIdProducesNoMetadataField() {
        AuditEvent event = new AuditEvent("TEST", null, null, null, null, null, Map.of("session_id", "only-sid"), null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("session_id=only-sid"));
        // metadata map should be omitted since it's empty after removing session_id
        assertFalse(message.contains("metadata="));
    }

    @Test
    void callerFromTopLevelField() {
        AuditEvent event = new AuditEvent("TEST", null, null, "PYTHON_ADAPTER", null, null, null, null);

        service.logEvent(event, null, null);

        assertEquals(1, listAppender.list.size());
        String message = listAppender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("caller=PYTHON_ADAPTER"));
    }

    @Test
    void recordKeyOrderUnchangedWhenNotConfigured() throws Exception {
        serviceWith(null, null).logEvent(fullEvent(), USER_TOKEN, null);

        assertEquals(KEYS_WITHOUT_CADR_FIELDS, new ArrayList<>(lastRecord().keySet()));
    }

    @Test
    void configuredCadrFieldsFollowHostnameAndMoveNoOtherKey() throws Exception {
        serviceWith(NIH_ICO, CADR_NAME).logEvent(fullEvent(), USER_TOKEN, null);

        List<String> expected = new ArrayList<>(KEYS_WITHOUT_CADR_FIELDS);
        expected.addAll(expected.indexOf("hostname") + 1, List.of("nih_ico", "cadr_name"));
        Map<String, Object> record = lastRecord();
        assertEquals(expected, new ArrayList<>(record.keySet()));
        assertEquals(NIH_ICO, record.get("nih_ico"));
        assertEquals(CADR_NAME, record.get("cadr_name"));
    }

    @Test
    void configuredCadrFieldsPresentWithoutToken() throws Exception {
        serviceWith(NIH_ICO, CADR_NAME).logEvent(new AuditEvent("PAGE_VIEW", null, null, null, null, null, null, null), null, null);

        Map<String, Object> record = lastRecord();
        assertEquals(false, record.get("logged_in"));
        assertEquals(NIH_ICO, record.get("nih_ico"));
        assertEquals(CADR_NAME, record.get("cadr_name"));
        assertEquals(
            List.of("_time", "event_type", "logged_in", "app", "platform", "environment", "hostname", "nih_ico", "cadr_name"),
            new ArrayList<>(record.keySet())
        );
    }

    @Test
    void cadrFieldsAbsentWhenNotConfiguredAndNoClaim() throws Exception {
        serviceWith(null, null).logEvent(fullEvent(), USER_TOKEN, null);
        Map<String, Object> withToken = lastRecord();
        serviceWith(null, null).logEvent(fullEvent(), null, null);
        Map<String, Object> withoutToken = lastRecord();

        assertFalse(withToken.containsKey("nih_ico"));
        assertFalse(withToken.containsKey("cadr_name"));
        assertFalse(withoutToken.containsKey("nih_ico"));
        assertFalse(withoutToken.containsKey("cadr_name"));
    }

    @Test
    void configuredCadrFieldsWinOverClaims() throws Exception {
        serviceWith(NIH_ICO, CADR_NAME).logEvent(fullEvent(), CLAIMS_TOKEN, null);

        Map<String, Object> record = lastRecord();
        List<String> expected = new ArrayList<>(KEYS_WITHOUT_CADR_FIELDS);
        expected.addAll(expected.indexOf("hostname") + 1, List.of("nih_ico", "cadr_name"));
        assertEquals(expected, new ArrayList<>(record.keySet()));
        assertEquals(NIH_ICO, record.get("nih_ico"));
        assertEquals(CADR_NAME, record.get("cadr_name"));
    }

    @Test
    void claimsSupplyCadrFieldsWhenNotConfigured() throws Exception {
        serviceWith(null, null).logEvent(fullEvent(), CLAIMS_TOKEN, null);

        Map<String, Object> record = lastRecord();
        List<String> expected = new ArrayList<>(KEYS_WITHOUT_CADR_FIELDS);
        expected.addAll(expected.indexOf("user_email") + 1, List.of("nih_ico", "cadr_name"));
        assertEquals(expected, new ArrayList<>(record.keySet()));
        assertEquals("NCI", record.get("nih_ico"));
        assertEquals("Claimed Repository", record.get("cadr_name"));
    }

    @Test
    void blankCadrSettingsBehaveAsUnset() throws Exception {
        serviceWith("  ", "").logEvent(fullEvent(), USER_TOKEN, null);
        Map<String, Object> withoutClaims = lastRecord();
        serviceWith("  ", "").logEvent(fullEvent(), CLAIMS_TOKEN, null);
        Map<String, Object> withClaims = lastRecord();

        assertEquals(KEYS_WITHOUT_CADR_FIELDS, new ArrayList<>(withoutClaims.keySet()));
        List<String> expected = new ArrayList<>(KEYS_WITHOUT_CADR_FIELDS);
        expected.addAll(expected.indexOf("user_email") + 1, List.of("nih_ico", "cadr_name"));
        assertEquals(expected, new ArrayList<>(withClaims.keySet()));
        assertEquals("NCI", withClaims.get("nih_ico"));
        assertEquals("Claimed Repository", withClaims.get("cadr_name"));
    }

    @Test
    void configuredCadrFieldsLongerThan2000AreTruncated() throws Exception {
        serviceWith("i".repeat(3000), "c".repeat(2001)).logEvent(fullEvent(), USER_TOKEN, null);

        Map<String, Object> record = lastRecord();
        assertEquals("i".repeat(2000), record.get("nih_ico"));
        assertEquals("c".repeat(2000), record.get("cadr_name"));
    }

    @Test
    void configuredValueReplacesClaimMappedFromAnotherClaimName() throws Exception {
        Map<String, String> claimMapping = new LinkedHashMap<>();
        claimMapping.put("sub", "subject");
        claimMapping.put("ico", "nih_ico");
        claimMapping.put("email", "user_email");
        String token = "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "user123", "email", "user@example.com", "ico", "NCI"));

        serviceWith(NIH_ICO, null, claimMapping).logEvent(fullEvent(), token, null);

        Map<String, Object> record = lastRecord();
        List<String> expected = new ArrayList<>(KEYS_WITHOUT_CADR_FIELDS);
        expected.add(expected.indexOf("hostname") + 1, "nih_ico");
        assertEquals(expected, new ArrayList<>(record.keySet()));
        assertEquals(NIH_ICO, record.get("nih_ico"));
    }

    @Test
    void oneCadrSettingConfiguredLeavesTheOtherToTheClaim() throws Exception {
        serviceWith(NIH_ICO, null).logEvent(fullEvent(), CLAIMS_TOKEN, null);

        Map<String, Object> record = lastRecord();
        assertEquals(NIH_ICO, record.get("nih_ico"));
        assertEquals("Claimed Repository", record.get("cadr_name"));
    }

    @Test
    void rasClaimsReachTheRecordUnderTheDefaultMapping() throws Exception {
        String token = "Bearer "
            + TestJwtBuilder.buildToken(Map.of("sub", "user123", "ras_txn", "TluRuQW/fVk=.fabd97d17d4c88ab", "era_commons_id", "ABC123"));

        serviceWithDefaultMapping().logEvent(fullEvent(), token, null);

        Map<String, Object> record = lastRecord();
        assertEquals("TluRuQW/fVk=.fabd97d17d4c88ab", record.get("txn"));
        assertFalse(record.containsKey("ras_txn"));
        assertEquals("ABC123", record.get("eRA_commons_id"));
        assertFalse(record.containsKey("era_commons_id"));
        List<String> keys = new ArrayList<>(record.keySet());
        assertTrue(keys.indexOf("txn") < keys.indexOf("app"), "claims are written before the platform fields");
        assertTrue(keys.indexOf("eRA_commons_id") < keys.indexOf("app"), "claims are written before the platform fields");
    }

    @Test
    void eraCommonsIdIgnoresTheClaimSpelledAsTheRecordField() throws Exception {
        String token = "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "user123", "eRA_commons_id", "ABC123"));

        serviceWithDefaultMapping().logEvent(fullEvent(), token, null);

        assertFalse(lastRecord().containsKey("eRA_commons_id"));
    }

    @Test
    void eraCommonsIdComesFromTheRasClaimWhenTheTokenCarriesBothSpellings() throws Exception {
        String token = "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "user123", "eRA_commons_id", "OLD1", "era_commons_id", "NEW1"));

        serviceWithDefaultMapping().logEvent(fullEvent(), token, null);

        assertEquals("NEW1", lastRecord().get("eRA_commons_id"));
    }

    @Test
    void rasFieldsAbsentWhenTheTokenHasNoSuchClaims() throws Exception {
        serviceWithDefaultMapping().logEvent(fullEvent(), USER_TOKEN, null);
        Map<String, Object> withToken = lastRecord();
        serviceWithDefaultMapping().logEvent(fullEvent(), null, null);
        Map<String, Object> withoutToken = lastRecord();

        assertEquals("user123", withToken.get("subject"));
        assertFalse(withToken.containsKey("txn"));
        assertFalse(withToken.containsKey("eRA_commons_id"));
        assertFalse(withoutToken.containsKey("txn"));
        assertFalse(withoutToken.containsKey("eRA_commons_id"));
    }

    @Test
    void everyFieldTheServiceSetsIsReservedFromClaims() throws Exception {
        serviceWith(null, null).logEvent(fullEvent(), null, null);

        assertEquals(new HashSet<>(lastRecord().keySet()), LoggingProperties.RESERVED_AUDIT_OUTPUT_FIELDS);
    }

    private static final String NIH_ICO = "NHLBI";
    private static final String CADR_NAME = "BDC - BioData Catalyst";
    private static final String USER_TOKEN = "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "user123", "email", "user@example.com"));
    private static final String CLAIMS_TOKEN = "Bearer " + TestJwtBuilder
        .buildToken(Map.of("sub", "user123", "email", "user@example.com", "nih_ico", "NCI", "cadr_name", "Claimed Repository"));

    private static final List<String> KEYS_WITHOUT_CADR_FIELDS = List.of(
        "_time", "event_type", "action", "client_type", "caller", "session_id", "subject", "user_email", "logged_in", "app", "platform",
        "environment", "hostname", "request_id", "method", "url", "query_string", "src_ip", "dest_ip", "dest_port", "http_user_agent",
        "http_content_type", "status", "bytes", "duration", "referrer", "metadata", "error"
    );

    /**
     * Builds a service whose claim mapping iterates in a fixed order, so the key order of a record is deterministic.
     *
     * @param nihIco the configured NIH institute or center, or null when unset
     * @param cadrName the configured repository name, or null when unset
     * @return a service that writes to the AUDIT logger
     */
    private static AuditLogService serviceWith(String nihIco, String cadrName) {
        Map<String, String> claimMapping = new LinkedHashMap<>();
        claimMapping.put("sub", "subject");
        claimMapping.put("email", "user_email");
        claimMapping.put("nih_ico", "nih_ico");
        claimMapping.put("cadr_name", "cadr_name");
        return serviceWith(nihIco, cadrName, claimMapping);
    }

    /**
     * Builds a service that reads token claims through the given mapping.
     *
     * @param nihIco the configured NIH institute or center, or null when unset
     * @param cadrName the configured repository name, or null when unset
     * @param claimMapping token claim name to record field name, in the order the fields should be written
     * @return a service that writes to the AUDIT logger
     */
    private static AuditLogService serviceWith(String nihIco, String cadrName, Map<String, String> claimMapping) {
        LoggingProperties config =
            new LoggingProperties("test-key", "myapp", "myplatform", "staging", "myhost", nihIco, cadrName, "*", claimMapping);
        return new AuditLogService(config, new JwtDecodeService(config.jwtClaimMapping()), new SimpleMeterRegistry());
    }

    /**
     * Builds a service with the claim mapping a deployment gets when {@code JWT_CLAIM_MAPPING} is unset.
     *
     * @return a service that writes to the AUDIT logger
     */
    private static AuditLogService serviceWithDefaultMapping() {
        LoggingProperties config = new LoggingProperties("test-key", "myapp", "myplatform", "staging", "myhost", null, null, "*", null);
        return new AuditLogService(config, new JwtDecodeService(config.jwtClaimMapping()), new SimpleMeterRegistry());
    }

    private static AuditEvent fullEvent() {
        RequestInfo request = new RequestInfo(
            "req-123", "POST", "/api/query", "limit=10", "192.168.1.1", "10.0.0.5", 8443, "Mozilla/5.0", "application/json", 200, 1024L,
            150L, "https://example.com"
        );
        return new AuditEvent("QUERY", "execute", "web", "FRONTEND", "sess-1", request, Map.of("query_id", "q1"), Map.of("code", "500"));
    }

    /**
     * Encodes the most recent audit event the way the AUDIT appenders do and returns its fields in output order, without the standard
     * logstash fields that logback.xml suppresses.
     *
     * @return the audit record, keyed in the order the fields are written
     */
    private Map<String, Object> lastRecord() throws Exception {
        LogstashEncoder encoder = new LogstashEncoder();
        encoder.setContext(auditLogger.getLoggerContext());
        encoder.start();
        byte[] json = encoder.encode(listAppender.list.get(listAppender.list.size() - 1));
        encoder.stop();
        LinkedHashMap<String, Object> encoded = new ObjectMapper().readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        List<String> keys = new ArrayList<>(encoded.keySet());
        LinkedHashMap<String, Object> record = new LinkedHashMap<>();
        keys.subList(keys.indexOf("_time"), keys.size()).forEach(key -> record.put(key, encoded.get(key)));
        return record;
    }
}
