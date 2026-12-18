package edu.harvard.dbmi.avillach.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.logging.config.JwtClaimMappingConverter;
import edu.harvard.dbmi.avillach.logging.config.LoggingProperties;
import edu.harvard.dbmi.avillach.logging.model.AuditEvent;
import edu.harvard.dbmi.avillach.logging.model.RequestInfo;
import edu.harvard.dbmi.avillach.logging.service.AuditLogService;
import edu.harvard.dbmi.avillach.logging.service.JwtDecodeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.logstash.logback.encoder.LogstashEncoder;
import net.logstash.logback.fieldnames.LogstashFieldNames;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the exact audit JSON emitted to stdout. Splunk field extractions depend on it. This test must survive the Javalin -> Spring Boot
 * rewrite unchanged apart from the config type it constructs.
 */
class GoldenAuditOutputTest {

    private static final String IGNORE = "[ignore]";

    private AuditLogService service;
    private ListAppender<ILoggingEvent> listAppender;
    private Logger auditLogger;
    private LogstashEncoder encoder;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        LoggingProperties config = new LoggingProperties(
            "test-key", "myapp", "myplatform", "staging", "myhost", null, null, "*",
            Map.of("sub", "subject", "email", "user_email", "roles", "roles")
        );
        service = new AuditLogService(config, new JwtDecodeService(config.jwtClaimMapping()), new SimpleMeterRegistry());

        auditLogger = (Logger) LoggerFactory.getLogger("AUDIT");
        listAppender = new ListAppender<>();
        listAppender.start();
        auditLogger.addAppender(listAppender);

        // Mirror the AUDIT_JSON appender in logback config exactly.
        LogstashFieldNames names = new LogstashFieldNames();
        names.setVersion(IGNORE);
        names.setLevelValue(IGNORE);
        names.setThread(IGNORE);
        names.setLevel(IGNORE);
        names.setLogger(IGNORE);
        names.setMessage(IGNORE);
        names.setTimestamp(IGNORE);

        encoder = new LogstashEncoder();
        encoder.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        encoder.setFieldNames(names);
        encoder.start();
    }

    @AfterEach
    void tearDown() {
        encoder.stop();
        auditLogger.detachAppender(listAppender);
    }

    /** Encodes the single captured audit event exactly as the stdout appender would. */
    private JsonNode encodeSoleEvent() throws Exception {
        assertThat(listAppender.list).hasSize(1);
        byte[] encoded = encoder.encode(listAppender.list.get(0));
        return mapper.readTree(new String(encoded, StandardCharsets.UTF_8));
    }

    @Test
    void noJwtEmitsLoggedInFalseAndNoUserFields() throws Exception {
        service.logEvent(new AuditEvent("LOGIN", null, null, null, null, null, null, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("event_type").asText()).isEqualTo("LOGIN");
        assertThat(json.get("logged_in").isBoolean()).isTrue();
        assertThat(json.get("logged_in").asBoolean()).isFalse();
        assertThat(json.has("subject")).isFalse();
        assertThat(json.has("user_email")).isFalse();
        assertThat(json.has("request_id")).isFalse();
        assertThat(json.has("metadata")).isFalse();
        assertThat(json.has("error")).isFalse();
        // Platform fields always present.
        assertThat(json.get("app").asText()).isEqualTo("myapp");
        assertThat(json.get("platform").asText()).isEqualTo("myplatform");
        assertThat(json.get("environment").asText()).isEqualTo("staging");
        assertThat(json.get("hostname").asText()).isEqualTo("myhost");
        // Suppressed logback fields must never appear.
        assertThat(json.has("level")).isFalse();
        assertThat(json.has("logger_name")).isFalse();
        assertThat(json.has("message")).isFalse();
        assertThat(json.has("@timestamp")).isFalse();
        assertThat(json.has("@version")).isFalse();
    }

    @Test
    void rolesStaysJsonArrayAndLoggedInStaysBoolean() throws Exception {
        String token = TestJwtBuilder
            .buildToken(Map.of("sub", "user123", "email", "user@example.com", "roles", List.of("ADMIN", "USER"), "logged_in", true));

        service.logEvent(new AuditEvent("QUERY", null, null, null, null, null, null, null), "Bearer " + token, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("subject").asText()).isEqualTo("user123");
        assertThat(json.get("user_email").asText()).isEqualTo("user@example.com");
        assertThat(json.get("roles").isArray()).isTrue();
        assertThat(json.get("roles")).hasSize(2);
        assertThat(json.get("roles").get(0).asText()).isEqualTo("ADMIN");
        assertThat(json.get("logged_in").isBoolean()).isTrue();
        assertThat(json.get("logged_in").asBoolean()).isTrue();
    }

    @Test
    void customJwtClaimsFollowConfiguredOrderInEncodedAuditJson() throws Exception {
        Map<String, String> claimMapping = new JwtClaimMappingConverter()
            .convert("{\"claim_c\":\"custom_c\",\"claim_a\":\"custom_a\",\"claim_d\":\"custom_d\",\"claim_b\":\"custom_b\"}");
        LoggingProperties config =
            new LoggingProperties("test-key", "myapp", "myplatform", "staging", "myhost", null, null, "*", claimMapping);
        service = new AuditLogService(config, new JwtDecodeService(config.jwtClaimMapping()), new SimpleMeterRegistry());
        String token = TestJwtBuilder.buildToken(Map.of("claim_a", "a", "claim_b", "b", "claim_c", "c", "claim_d", "d"));

        service.logEvent(new AuditEvent("QUERY", null, null, null, null, null, null, null), "Bearer " + token, null, null);

        JsonNode json = encodeSoleEvent();
        List<String> fieldNames = new ArrayList<>();
        json.fieldNames().forEachRemaining(fieldNames::add);
        assertThat(fieldNames).containsSubsequence("custom_c", "custom_a", "custom_d", "custom_b");
    }

    @Test
    void malformedJwtDegradesToLoggedInFalse() throws Exception {
        service.logEvent(new AuditEvent("QUERY", null, null, null, null, null, null, null), "Bearer not-a-jwt", null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("logged_in").asBoolean()).isFalse();
        assertThat(json.has("subject")).isFalse();
    }

    @Test
    void requestFieldsAreFlattenedToTopLevelAndTypesPreserved() throws Exception {
        RequestInfo request = new RequestInfo(
            "req-123", "POST", "/api/query", "limit=10", "192.168.1.1", "10.0.0.5", 8443, "Mozilla/5.0", "application/json", 200, 1024L,
            150L, "https://example.com"
        );
        service.logEvent(new AuditEvent("QUERY", "execute", "web", null, null, request, null, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.has("request")).isFalse(); // flattened, never nested
        assertThat(json.get("request_id").asText()).isEqualTo("req-123");
        assertThat(json.get("method").asText()).isEqualTo("POST");
        assertThat(json.get("url").asText()).isEqualTo("/api/query");
        assertThat(json.get("query_string").asText()).isEqualTo("limit=10");
        assertThat(json.get("src_ip").asText()).isEqualTo("192.168.1.1");
        assertThat(json.get("dest_ip").asText()).isEqualTo("10.0.0.5");
        assertThat(json.get("dest_port").isNumber()).isTrue();
        assertThat(json.get("dest_port").asInt()).isEqualTo(8443);
        assertThat(json.get("http_user_agent").asText()).isEqualTo("Mozilla/5.0");
        assertThat(json.get("http_content_type").asText()).isEqualTo("application/json");
        assertThat(json.get("status").isNumber()).isTrue();
        assertThat(json.get("status").asInt()).isEqualTo(200);
        assertThat(json.get("bytes").asLong()).isEqualTo(1024L);
        assertThat(json.get("duration").asLong()).isEqualTo(150L);
        assertThat(json.get("referrer").asText()).isEqualTo("https://example.com");
        assertThat(json.get("client_type").asText()).isEqualTo("web");
        assertThat(json.has("invalid_fields")).isFalse();
        assertThat(json.has("invalid_values")).isFalse();
    }

    @Test
    void requestIdFallsBackToHeaderThenIsOmitted() throws Exception {
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, null, null), null, "hdr-1", null);
        assertThat(encodeSoleEvent().get("request_id").asText()).isEqualTo("hdr-1");

        listAppender.list.clear();
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, null, null), null, null, null);
        assertThat(encodeSoleEvent().has("request_id")).isFalse();
    }

    @Test
    void stringsTruncatedAtExactly2000Chars() throws Exception {
        RequestInfo request = new RequestInfo(null, null, "x".repeat(3000), null, null, null, null, null, null, null, null, null, null);
        service.logEvent(new AuditEvent("TEST", null, null, null, null, request, null, null), null, null, null);

        JsonNode json = encodeSoleEvent();
        assertThat(json.get("url").asText()).hasSize(2000);
        assertThat(json.has("invalid_fields")).as("truncation alone is not flagged").isFalse();
    }

    @Test
    void timeIsIso8601AndFirstKeyInInsertionOrder() throws Exception {
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, null, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("_time").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
        assertThat(json.fieldNames().next()).isEqualTo("_time");
    }

    @Test
    void callerAndErrorMapArePreserved() throws Exception {
        service.logEvent(
            new AuditEvent("TEST", null, null, "PYTHON_ADAPTER", null, null, null, Map.of("origin", "psama", "message", "Internal error")),
            null, null, null
        );

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("caller").asText()).isEqualTo("PYTHON_ADAPTER");
        assertThat(json.get("error").get("origin").asText()).isEqualTo("psama");
        assertThat(json.get("error").get("message").asText()).isEqualTo("Internal error");
    }

    @Test
    void metadataSessionIdIsNotPromotedToTopLevel() throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("session_id", "sid-1");
        metadata.put("dataset", "phs000001");
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, metadata, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.has("session_id")).isFalse();
        assertThat(json.get("metadata").get("session_id").asText()).isEqualTo("sid-1");
        assertThat(json.get("metadata").get("dataset").asText()).isEqualTo("phs000001");
    }

    @Test
    void invalidValuesAreDroppedRecordedAndTheEventIsStillWritten() throws Exception {
        RequestInfo request =
            new RequestInfo("req-1", "get", "/ok", null, "not-an-ip", "1.2.3.4.5", 70_000, null, null, 99, -1L, -5L, null);
        service.logEvent(
            new AuditEvent("drop table", "has space", "API", "evil;caller", "bad session!", request, null, null), null, null, null
        );

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("event_type").asText()).isEqualTo("INVALID");
        for (
            String dropped : List.of(
                "action", "client_type", "caller", "session_id", "method", "src_ip", "dest_ip", "dest_port", "status", "bytes", "duration"
            )
        ) {
            assertThat(json.has(dropped)).as(dropped).isFalse();
        }
        assertThat(json.get("url").asText()).isEqualTo("/ok");
        assertThat(json.get("request_id").asText()).isEqualTo("req-1");
        assertThat(fieldList(json.get("invalid_fields"))).containsExactly(
            "event_type", "action", "client_type", "caller", "session_id", "method", "src_ip", "dest_ip", "dest_port", "status", "bytes",
            "duration"
        );
        JsonNode originals = json.get("invalid_values");
        assertThat(originals.get("event_type").asText()).isEqualTo("drop table");
        assertThat(originals.get("caller").asText()).isEqualTo("evil;caller");
        assertThat(originals.get("src_ip").asText()).isEqualTo("not-an-ip");
        assertThat(originals.get("dest_port").asText()).isEqualTo("70000");
        assertThat(originals.get("status").asText()).isEqualTo("99");
    }

    @Test
    void missingOrBlankEventTypeIsWrittenAsUnknownAndFlagged() throws Exception {
        service.logEvent(new AuditEvent(null, null, null, null, null, null, null, null), null, null, null);
        JsonNode json = encodeSoleEvent();
        assertThat(json.get("event_type").asText()).isEqualTo("UNKNOWN");
        assertThat(fieldList(json.get("invalid_fields"))).containsExactly("event_type");

        listAppender.list.clear();
        service.logEvent(new AuditEvent("  ", null, null, null, null, null, null, null), null, null, null);
        assertThat(encodeSoleEvent().get("event_type").asText()).isEqualTo("UNKNOWN");
    }

    @Test
    void invalidValuesAreTruncatedTo256Characters() throws Exception {
        service.logEvent(new AuditEvent("TEST", null, null, "x;".repeat(500), null, null, null, null), null, null, null);

        assertThat(encodeSoleEvent().get("invalid_values").get("caller").asText()).hasSize(256);
    }

    @Test
    void freeTextHasControlAndBidiCharactersStrippedAndIsFlagged() throws Exception {
        RequestInfo request = new RequestInfo(
            "id\r\n1", null, "/a\u0000b", "q=‮evil", null, null, null, "Agent X", "text/plain\u0085", null, null, null,
            "https://e.com/\u0007"
        );
        service.logEvent(new AuditEvent("TEST", null, null, null, null, request, null, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("request_id").asText()).isEqualTo("id1");
        assertThat(json.get("url").asText()).isEqualTo("/ab");
        assertThat(json.get("query_string").asText()).isEqualTo("q=evil");
        assertThat(json.get("http_user_agent").asText()).isEqualTo("AgentX");
        assertThat(json.get("http_content_type").asText()).isEqualTo("text/plain");
        assertThat(json.get("referrer").asText()).isEqualTo("https://e.com/");
        assertThat(fieldList(json.get("invalid_fields")))
            .containsExactly("request_id", "url", "query_string", "http_user_agent", "http_content_type", "referrer");
        assertThat(json.get("invalid_values").get("url").asText()).as("stripped characters are escaped, not echoed")
            .isEqualTo("/a\\u0000b");
        assertThat(json.get("invalid_values").get("query_string").asText()).isEqualTo("q=\\u202Eevil");
    }

    @Test
    void oversizedMetadataAndErrorAreTruncatedAndFlagged() throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (int i = 1; i <= 60; i++) {
            metadata.put("key" + i, "v" + i);
        }
        Map<String, Object> error = new LinkedHashMap<>();
        for (int i = 1; i <= 25; i++) {
            error.put("e" + i, "v" + i);
        }
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, metadata, error), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("metadata")).hasSize(50);
        assertThat(json.get("metadata").has("key50")).isTrue();
        assertThat(json.get("metadata").has("key51")).isFalse();
        assertThat(json.get("error")).hasSize(20);
        assertThat(fieldList(json.get("invalid_fields"))).containsExactly("metadata", "error");
        assertThat(json.has("invalid_values")).isFalse();
    }

    @Test
    void longNestedMetadataStringsAreTruncatedAndFlagged() throws Exception {
        Map<String, Object> metadata = Map.of("outer", Map.of("list", List.of("x".repeat(11_000))));
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, metadata, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("metadata").get("outer").get("list").get(0).asText()).hasSize(10_240);
        assertThat(fieldList(json.get("invalid_fields"))).containsExactly("metadata");
    }

    @Test
    void claimedClientTypeInMetadataIsCleanedAsFreeText() throws Exception {
        service.logEvent(
            new AuditEvent("TEST", null, null, "UNKNOWN", null, null, Map.of("client_type_claimed", "python\nadapter"), null), null, null,
            null
        );

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("metadata").get("client_type_claimed").asText()).isEqualTo("pythonadapter");
        assertThat(fieldList(json.get("invalid_fields"))).containsExactly("metadata.client_type_claimed");
    }

    @Test
    void blankClaimedClientTypeIsDroppedFromMetadata() throws Exception {
        Map<String, Object> metadata = Map.of("client_type_claimed", "\t", "other", "kept");
        service.logEvent(new AuditEvent("TEST", null, null, null, null, null, metadata, null), null, null, null);

        JsonNode json = encodeSoleEvent();

        assertThat(json.get("metadata").has("client_type_claimed")).isFalse();
        assertThat(json.get("metadata").get("other").asText()).isEqualTo("kept");
    }

    enum Token {
        NONE, VALID, EXPIRED, NO_MAPPED_CLAIMS
    }

    enum Expect {
        USER_FIELDS, CLAIMED_IDENTITY, NO_IDENTITY
    }

    /** Header x token x client_type. A null status column means the event must carry no identity_status. */
    @ParameterizedTest(name = "header={0} token={1} client_type={2}")
    @CsvSource(
        nullValues = "-",
        value = {"verified,   VALID,            -,        verified,   true,  USER_FIELDS",
            "signed,     VALID,            frontend, signed,     true,  USER_FIELDS",
            "signed,     EXPIRED,          frontend, signed,     true,  USER_FIELDS",
            "verified,   NONE,             -,        verified,   false, NO_IDENTITY",
            "rejected,   VALID,            frontend, rejected,   false, CLAIMED_IDENTITY",
            "rejected,   NONE,             frontend, rejected,   false, NO_IDENTITY",
            "withheld,   VALID,            api,      withheld,   false, NO_IDENTITY",
            "withheld,   NONE,             api,      withheld,   false, NO_IDENTITY",
            "anonymous,  VALID,            frontend, anonymous,  false, NO_IDENTITY",
            "anonymous,  NONE,             frontend, anonymous,  false, NO_IDENTITY",
            "unverified, VALID,            api,      unverified, false, CLAIMED_IDENTITY",
            "unverified, NONE,             api,      unverified, false, NO_IDENTITY",
            "unverified, NO_MAPPED_CLAIMS, api,      unverified, false, NO_IDENTITY",
            "-,          VALID,            frontend, unverified, false, CLAIMED_IDENTITY",
            "-,          NONE,             frontend, unverified, false, NO_IDENTITY",
            "-,          VALID,            api,      -,          true,  USER_FIELDS",
            "-,          VALID,            -,        -,          true,  USER_FIELDS",
            "-,          NONE,             api,      -,          false, NO_IDENTITY",
            "VERIFIED,   VALID,            -,        unverified, false, CLAIMED_IDENTITY",
            "trusted,    VALID,            frontend, unverified, false, CLAIMED_IDENTITY"}
    )
    void identityIsGatedOnTheSendersVerdict(
        String header, Token token, String clientType, String expectedStatus, boolean expectedLoggedIn, Expect expect
    ) throws Exception {
        Map<String, Object> claims = Map.of("sub", "user123", "email", "user@example.com", "roles", List.of("ADMIN"));
        String authorization = switch (token) {
            case NONE -> null;
            case VALID -> "Bearer " + TestJwtBuilder.buildToken(claims);
            case EXPIRED -> "Bearer " + TestJwtBuilder.buildExpiredToken(claims);
            case NO_MAPPED_CLAIMS -> "Bearer " + TestJwtBuilder.buildToken(Map.of("unmapped", "x"));
        };

        service.logEvent(new AuditEvent("TEST", null, clientType, null, null, null, null, null), authorization, null, header);

        JsonNode json = encodeSoleEvent();
        assertThat(json.get("logged_in").asBoolean()).isEqualTo(expectedLoggedIn);
        if (expectedStatus == null) {
            assertThat(json.has("identity_status")).isFalse();
        } else {
            assertThat(json.get("identity_status").asText()).isEqualTo(expectedStatus);
        }
        assertThat(json.has("subject")).isEqualTo(expect == Expect.USER_FIELDS);
        assertThat(json.has("user_email")).isEqualTo(expect == Expect.USER_FIELDS);
        assertThat(json.has("roles")).isEqualTo(expect == Expect.USER_FIELDS);
        assertThat(json.has("claimed_identity")).isEqualTo(expect == Expect.CLAIMED_IDENTITY);
        if (expect == Expect.CLAIMED_IDENTITY) {
            JsonNode claimed = json.get("claimed_identity");
            assertThat(claimed.get("subject").asText()).isEqualTo("user123");
            assertThat(claimed.get("user_email").asText()).isEqualTo("user@example.com");
            assertThat(claimed.get("roles").get(0).asText()).isEqualTo("ADMIN");
            assertThat(claimed.has("logged_in")).isFalse();
        }
        boolean unknownHeader = header != null && !List.of("verified", "signed", "rejected", "unverified", "anonymous", "withheld").contains(header);
        if (unknownHeader) {
            assertThat(fieldList(json.get("invalid_fields"))).containsExactly("identity_status");
            assertThat(json.get("invalid_values").get("identity_status").asText()).isEqualTo(header);
        } else {
            assertThat(json.has("invalid_fields")).isFalse();
        }
    }

    @Test
    void claimsMappedOntoLoggedInNeverOverrideTheComputedValue() throws Exception {
        JwtDecodeService unvalidated = new JwtDecodeService(Map.of("logged_in", "logged_in", "sub", "subject"));
        LoggingProperties config = new LoggingProperties("test-key", "myapp", "myplatform", "staging", "myhost", null, null, "*", null);
        service = new AuditLogService(config, unvalidated, new SimpleMeterRegistry());

        service.logEvent(
            new AuditEvent("TEST", null, null, null, null, null, null, null),
            "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "u", "logged_in", false)), null, null
        );
        assertThat(encodeSoleEvent().get("logged_in").asBoolean()).isTrue();

        listAppender.list.clear();
        service.logEvent(
            new AuditEvent("TEST", null, null, null, null, null, null, null),
            "Bearer " + TestJwtBuilder.buildToken(Map.of("sub", "u", "logged_in", true)), null, "unverified"
        );
        JsonNode json = encodeSoleEvent();
        assertThat(json.get("logged_in").asBoolean()).isFalse();
        assertThat(json.get("claimed_identity").get("logged_in").asBoolean()).isTrue();
    }

    private static List<String> fieldList(JsonNode array) {
        List<String> names = new ArrayList<>();
        array.forEach(n -> names.add(n.asText()));
        return names;
    }
}
