package edu.harvard.hms.dbmi.avillach.auth.service.impl.captcha;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that siteverify error codes reach the log only as documented Turnstile codes or {@code unknown}.
 */
public class TurnstileErrorCodeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(
        strings = {"missing-input-secret", "invalid-input-secret", "missing-input-response", "invalid-input-response", "bad-request",
            "timeout-or-duplicate", "internal-error", "invalid-widget-id", "invalid-parsed-secret"}
    )
    public void testMapsDocumentedCodesToThemselves(String code) {
        assertEquals(code, TurnstileErrorCode.fromWireValue(code).wireValue());
    }

    @Test
    public void testMapsUndocumentedAndNullCodesToUnknown() {
        assertEquals(TurnstileErrorCode.UNKNOWN, TurnstileErrorCode.fromWireValue("XXXX.DUMMY.TOKEN"));
        assertEquals(TurnstileErrorCode.UNKNOWN, TurnstileErrorCode.fromWireValue("unknown"));
        assertEquals(TurnstileErrorCode.UNKNOWN, TurnstileErrorCode.fromWireValue(null));
    }

    @Test
    public void testLoggableValuesKeepsOrderAndReplacesUndocumentedEntries() throws Exception {
        List<String> values = TurnstileErrorCode
            .loggableValues(objectMapper.readTree("[\"timeout-or-duplicate\", \"secret-looking-value\", 42, \"bad-request\"]"));

        assertEquals(List.of("timeout-or-duplicate", "unknown", "unknown", "bad-request"), values);
    }

    @Test
    public void testStatusClassNamesOnlyFixedValues() {
        assertEquals("1xx", TurnstileCaptchaVerifier.statusClass(101));
        assertEquals("3xx", TurnstileCaptchaVerifier.statusClass(302));
        assertEquals("4xx", TurnstileCaptchaVerifier.statusClass(429));
        assertEquals("5xx", TurnstileCaptchaVerifier.statusClass(503));
        assertEquals("other", TurnstileCaptchaVerifier.statusClass(99));
        assertEquals("other", TurnstileCaptchaVerifier.statusClass(600));
    }

    @Test
    public void testLoggableValuesIsEmptyWhenErrorCodesAreMissingOrNotAnArray() throws Exception {
        assertEquals(List.of(), TurnstileErrorCode.loggableValues(MissingNode.getInstance()));
        assertEquals(List.of(), TurnstileErrorCode.loggableValues(objectMapper.readTree("\"invalid-input-response\"")));
        assertEquals(List.of(), TurnstileErrorCode.loggableValues(null));
    }
}
