package edu.harvard.hms.dbmi.avillach.ai.error;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ErrorSummaryTest {

    private static final String CANARY = "CANARY-patient-value";

    @Test
    void aLibrarysMessageIsLeftOutBecauseItCanQuoteARequestOrReply() {
        String summary = ErrorSummary.of(new ResourceAccessException("failed on " + CANARY, new SocketTimeoutException(CANARY)));

        assertFalse(summary.contains(CANARY), summary);
        assertTrue(summary.startsWith("ResourceAccessException <- SocketTimeoutException @ ErrorSummaryTest."), summary);
    }

    @Test
    void anHttpErrorIsNamedByItsTypeWithoutItsBody() {
        HttpClientErrorException error = HttpClientErrorException
            .create(CANARY, HttpStatus.BAD_REQUEST, CANARY, null, CANARY.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        String summary = ErrorSummary.of(error);

        assertFalse(summary.contains(CANARY), summary);
        assertTrue(summary.startsWith("BadRequest @ "), summary);
    }

    @Test
    void thisServicesOwnMessageIsKept() {
        String summary = ErrorSummary.of(new WorkbenchException("The sandbox did not start in time.", new IllegalStateException(CANARY)));

        assertTrue(summary.startsWith("WorkbenchException: The sandbox did not start in time. <- IllegalStateException"), summary);
        assertFalse(summary.contains(CANARY), summary);
    }
}
