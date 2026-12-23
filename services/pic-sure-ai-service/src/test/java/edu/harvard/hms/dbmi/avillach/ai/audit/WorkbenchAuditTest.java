package edu.harvard.hms.dbmi.avillach.ai.audit;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class WorkbenchAuditTest {

    private final AuditCapture capture = new AuditCapture();

    private Map<String, Object> cell(String session, String exceptionType, String code) {
        capture.audit.cellRan("user:u1", session, "c1", "errored", exceptionType, code, Duration.ofMillis(12), 34, false);
        return capture.events.getLast().getMetadata();
    }

    @Test
    void aCellHoldsExactlyTheseFields() {
        Map<String, Object> cell = cell("s1", "ValueError", "print(1)");

        assertEquals(
            Set.of(
                "user_id", "workbench_session", "cell_id", "status", "exception_type", "code_hash", "code_length", "duration_ms",
                "output_bytes"
            ), cell.keySet()
        );
        assertEquals("u1", cell.get("user_id"));
        assertEquals(8, cell.get("code_length"));
        assertEquals(12L, cell.get("duration_ms"));
        assertEquals(34L, cell.get("output_bytes"));
        assertEquals("WORKBENCH", capture.events.getLast().getEventType());
    }

    @Test
    void aCellWithNoErrorHasNoExceptionType() {
        assertFalse(cell("s1", null, "print(1)").containsKey("exception_type"));
    }

    @Test
    void anExceptionNameTheCodeMadeUpIsNotRecordedBecauseItCanSpellAValue() {
        assertEquals("other", cell("s1", "Patient_1234_Error", "x").get("exception_type"));
    }

    @Test
    void theSameCodeHashesTheSameWithinASessionAndDifferentlyAcrossSessions() {
        Object first = cell("s1", null, "print(1)").get("code_hash");

        assertEquals(first, cell("s1", null, "print(1)").get("code_hash"));
        assertNotEquals(first, cell("s2", null, "print(1)").get("code_hash"));
    }

    @Test
    void theRequestIdLinksTheEventToTheRequestThatCausedIt() {
        MDC.put("requestId", "req-9");
        try {
            capture.audit.sessionOpened("user:u1", "s1");
        } finally {
            MDC.remove("requestId");
        }
        LoggingEvent event = capture.events.getLast();
        assertEquals("req-9", event.getRequest().getRequestId());
    }

    @Test
    void aFailureToSendNeverReachesTheResearcher() {
        LoggingClient broken = mock(LoggingClient.class);
        doThrow(new IllegalStateException("down")).when(broken).send(any(), any(), any());

        assertDoesNotThrow(() -> new WorkbenchAudit(broken).cohortLoaded("user:u1", "q1", List.of("\\a\\"), 1, 1));
    }
}
