package edu.harvard.dbmi.avillach.dictionary;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;

class AuditLoggingFilterTest {

    private AuditLoggingFilter filter;
    private LoggingClient loggingClient;

    @BeforeEach
    void setup() {
        loggingClient = mock(LoggingClient.class);
        when(loggingClient.isEnabled()).thenReturn(true);
        filter = new AuditLoggingFilter(loggingClient, null, null);
    }

    private MockHttpServletRequest mockRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/concepts");
        request.setRemoteAddr("192.168.1.1");
        request.setLocalAddr("10.0.0.1");
        request.setLocalPort(8080);
        return request;
    }

    @Test
    void xClientTypeHeaderLandsAsCaller() throws Exception {
        MockHttpServletRequest request = mockRequest();
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> captor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(captor.capture());
        assertEquals("PYTHON_ADAPTER", captor.getValue().getCaller());
    }

    @Test
    void callerIsUnsetWithoutTheXClientTypeHeader() throws Exception {
        MockHttpServletRequest request = mockRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> captor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(captor.capture());
        assertNull(captor.getValue().getCaller());
    }

    @Test
    void callerIsUnsetWhenTheXClientTypeHeaderIsEmpty() throws Exception {
        MockHttpServletRequest request = mockRequest();
        request.addHeader("X-Client-Type", "");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> captor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(captor.capture());
        assertNull(captor.getValue().getCaller());
    }

    @Test
    void unlabeledRequestFallsBackToUnlabeledEventType() throws Exception {
        MockHttpServletRequest request = mockRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> captor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(captor.capture());
        assertEquals("UNLABELED", captor.getValue().getEventType());
        assertEquals("get", captor.getValue().getAction());
    }

    @Test
    void handlerFailurePropagatesWhenAuditLoggingIsOff() {
        when(loggingClient.isEnabled()).thenReturn(false);
        FilterChain failing = (request, response) -> {
            throw new ServletException("handler failed");
        };

        assertThrows(ServletException.class, () -> filter.doFilter(mockRequest(), new MockHttpServletResponse(), failing));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"authorized", "open", "unknown", "AUTHORIZED"})
    void onlyAuthorizedAccessVerifiesTheToken(String accessType) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/concepts");
        request.addHeader("Authorization", "Bearer user-token");
        request.addHeader("X-Request-Id", "request-identity");
        request.addHeader("X-User-Id", "OPEN_ACCESS:host");
        request.addHeader("X-Audit-Identity", "verified");
        if (accessType != null) request.addHeader("X-Picsure-Access-Type", accessType);
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(403);

        filter.doFilter(request, response, new MockFilterChain());

        verify(loggingClient).send(
            any(LoggingEvent.class), eq("Bearer user-token"), eq("request-identity"),
            eq("authorized".equals(accessType) ? AuditIdentity.VERIFIED : AuditIdentity.UNVERIFIED)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"picsure_u_user-key", "picsure_p_platform-key", "picsure_s_session-token"})
    void picsureKeysAreWithheldEvenFromAnAuthorizedRequest(String key) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/concepts");
        request.addHeader("Authorization", "Bearer " + key);
        request.addHeader("X-Request-Id", "request-identity");
        request.addHeader("X-Picsure-Access-Type", "authorized");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(loggingClient).send(any(LoggingEvent.class), isNull(), eq("request-identity"), eq(AuditIdentity.WITHHELD));
    }

}
