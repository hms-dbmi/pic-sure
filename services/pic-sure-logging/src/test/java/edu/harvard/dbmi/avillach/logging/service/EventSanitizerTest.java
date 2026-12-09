package edu.harvard.dbmi.avillach.logging.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class EventSanitizerTest {

    private final EventSanitizer sanitizer = new EventSanitizer();

    private Map<String, Object> findings() {
        Map<String, Object> fields = new HashMap<>();
        sanitizer.putFindings(fields);
        return fields;
    }

    private void assertAccepted(Pattern pattern, String value) {
        assertThat(sanitizer.matching("f", value, pattern)).isEqualTo(value);
        assertThat(findings()).isEmpty();
    }

    private void assertRejected(Pattern pattern, String value) {
        assertThat(sanitizer.matching("f", value, pattern)).isNull();
        assertThat(findings()).containsEntry("invalid_fields", List.of("f"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUERY", "AUTH", "A", "DATA_ACCESS", "X1234567890123456789012345678901"})
    void eventTypeAccepts(String value) {
        assertThat(sanitizer.eventType(value)).isEqualTo(value);
        assertThat(findings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"query", "1QUERY", "QUE RY", "QUERY;", "X12345678901234567890123456789012", "<script>"})
    void eventTypeReplacesInvalidValues(String value) {
        assertThat(sanitizer.eventType(value)).isEqualTo("INVALID");
        assertThat(findings()).containsEntry("invalid_fields", List.of("event_type"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"execute", "auth.login", "filter.add", "search_v2.run-now", "Query.Execute"})
    void actionAccepts(String value) {
        assertAccepted(EventSanitizer.ACTION, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", ".login", "auth..login", "auth.", "1auth", "auth.login;rm"})
    void actionRejects(String value) {
        assertRejected(EventSanitizer.ACTION, value);
    }

    @Test
    void actionIsCappedAt64Characters() {
        assertAccepted(EventSanitizer.ACTION, "a".repeat(64));
        assertRejected(EventSanitizer.ACTION, "a".repeat(65));
    }

    @ParameterizedTest
    @ValueSource(strings = {"frontend", "api", "hpds-genomic", "pic-sure-auth-microapp"})
    void clientTypeAccepts(String value) {
        assertAccepted(EventSanitizer.CLIENT_TYPE, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"API", "-api", "api_v2", "a b", "a12345678901234567890123456789012"})
    void clientTypeRejects(String value) {
        assertRejected(EventSanitizer.CLIENT_TYPE, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FRONTEND", "PYTHON_ADAPTER", "R_ADAPTER", "UNKNOWN", "mcp", "svc:dictionary.v1-2"})
    void callerAccepts(String value) {
        assertAccepted(EventSanitizer.CALLER, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil;caller", "_leading", "a b", "caller\n"})
    void callerRejects(String value) {
        assertRejected(EventSanitizer.CALLER, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"b93bbc83-19f6-478b-9e97-1b6dbe165a00", "sess_1.2:3", "x"})
    void sessionIdAccepts(String value) {
        assertAccepted(EventSanitizer.SESSION_ID, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad session", "sid;drop", "sid/../x"})
    void sessionIdRejects(String value) {
        assertRejected(EventSanitizer.SESSION_ID, value);
    }

    @Test
    void sessionIdIsCappedAt128Characters() {
        assertAccepted(EventSanitizer.SESSION_ID, "s".repeat(128));
        assertRejected(EventSanitizer.SESSION_ID, "s".repeat(129));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "OPTIONS", "PROPPATCH"})
    void methodAccepts(String value) {
        assertAccepted(EventSanitizer.METHOD, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"get", "GE", "GETGETGETGE", "GET POST"})
    void methodRejects(String value) {
        assertRejected(EventSanitizer.METHOD, value);
    }

    @Test
    void blankOptionalValuesAreAbsentNotInvalid() {
        assertThat(sanitizer.matching("f", null, EventSanitizer.ACTION)).isNull();
        assertThat(sanitizer.matching("f", "  ", EventSanitizer.ACTION)).isNull();
        assertThat(sanitizer.ipLiteral("f", "")).isNull();
        assertThat(sanitizer.freeText("f", "")).isNull();
        assertThat(findings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.168.1.1", "0.0.0.0", "255.255.255.255", "::1", "2001:db8::8a2e:370:7334", "::ffff:10.0.0.1", "fe80::1"})
    void ipLiteralAccepts(String value) {
        assertThat(sanitizer.ipLiteral("src_ip", value)).isEqualTo(value);
        assertThat(findings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"not-an-ip", "256.1.1.1", "1.2.3", "1.2.3.4.", "01.2.3.4", "1", "localhost", "example.com", "[::1]", "fe80::1%eth0",
            ":::", "1.2.3.4, 5.6.7.8"}
    )
    void ipLiteralRejects(String value) {
        assertThat(sanitizer.ipLiteral("src_ip", value)).isNull();
        assertThat(findings()).containsEntry("invalid_fields", List.of("src_ip"));
    }

    @Test
    void rangesAreInclusive() {
        assertThat(sanitizer.inRange("status", 100, 100, 599)).isEqualTo(100);
        assertThat(sanitizer.inRange("status", 599, 100, 599)).isEqualTo(599);
        assertThat(sanitizer.inRange("dest_port", 0, 0, 65_535)).isEqualTo(0);
        assertThat(sanitizer.inRange("dest_port", 65_535, 0, 65_535)).isEqualTo(65_535);
        assertThat(sanitizer.inRange("bytes", 0L, 0, Long.MAX_VALUE)).isEqualTo(0L);
        assertThat(findings()).isEmpty();

        assertThat(sanitizer.inRange("status", 600, 100, 599)).isNull();
        assertThat(sanitizer.inRange("dest_port", -1, 0, 65_535)).isNull();
        assertThat(sanitizer.inRange("duration", -1L, 0, Long.MAX_VALUE)).isNull();
        assertThat(findings()).containsEntry("invalid_fields", List.of("status", "dest_port", "duration"))
            .containsEntry("invalid_values", Map.of("status", "600", "dest_port", "-1", "duration", "-1"));
    }

    @Test
    void freeTextOnlyTruncatesCleanValues() {
        assertThat(sanitizer.freeText("url", "https://example.com/a?b=c d")).isEqualTo("https://example.com/a?b=c d");
        assertThat(sanitizer.freeText("url", "y".repeat(2500))).hasSize(2000);
        assertThat(findings()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "\t", "\u001B", "\u007F", "\u0085", " ", " ", "؜", "‎", "‏", "‮", "⁦"})
    void freeTextStripsControlAndBidiCharacters(String unsafe) {
        assertThat(sanitizer.freeText("http_user_agent", "a" + unsafe + "b")).isEqualTo("ab");
        assertThat(findings()).containsEntry("invalid_fields", List.of("http_user_agent"));
    }

    @Test
    void nestedKeepsSmallMapsAsTheyAre() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("k", "v");
        map.put("n", 1);
        map.put("list", List.of("a", Map.of("deep", "x".repeat(10_240))));

        assertThat(sanitizer.nested("metadata", map, 50)).isEqualTo(map);
        assertThat(findings()).isEmpty();
    }

    @Test
    void invalidValuesEscapeStrippableCharacters() {
        sanitizer.flag("caller", "a\u202Eb\u2028c\nd");

        assertThat(findings()).containsEntry("invalid_values", Map.of("caller", "a\\u202Eb\\u2028c\\u000Ad"));
    }

    @Test
    void eachFieldIsRecordedOnceWithItsFirstOriginal() {
        sanitizer.flag("caller", "first");
        sanitizer.flag("caller", "second");

        assertThat(findings()).containsEntry("invalid_fields", List.of("caller"))
            .containsEntry("invalid_values", Map.of("caller", "first"));
    }
}
