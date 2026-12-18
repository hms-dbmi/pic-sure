package edu.harvard.dbmi.avillach.visualization.logging;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuditLoggingFilterTest {

    @Mock
    private LoggingClient loggingClient;

    private AuditLoggingFilter filter;

    @BeforeEach
    void setUp() {
        filter = new AuditLoggingFilter(loggingClient);
        when(loggingClient.isEnabled()).thenReturn(true);
    }

    @Test
    void doFilter_recordsXClientTypeHeaderAsCaller() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/distributions");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), any(), any(), any());
        assertEquals("PYTHON_ADAPTER", eventCaptor.getValue().getCaller());
    }

    @Test
    void doFilter_leavesCallerUnsetWithoutTheXClientTypeHeader() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/distributions");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), any(), any(), any());
        assertNull(eventCaptor.getValue().getCaller());
    }

    @Test
    void doFilter_leavesCallerUnsetWhenTheXClientTypeHeaderIsEmpty() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/distributions");
        request.addHeader("X-Client-Type", "");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), any(), any(), any());
        assertNull(eventCaptor.getValue().getCaller());
    }

    @Test
    void doFilter_generatesRequestIdAndLogsDistributions() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/distributions");
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertNotNull(response.getHeader("X-Request-Id"));
        assertNull(MDC.get("requestId"));

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), eq("Bearer token"), eq(response.getHeader("X-Request-Id")), any());

        LoggingEvent event = eventCaptor.getValue();
        assertEquals("UNLABELED", event.getEventType());
        assertEquals("visualization.distributions", event.getAction());
        assertEquals(response.getHeader("X-Request-Id"), event.getRequest().getRequestId());
        assertEquals("POST", event.getRequest().getMethod());
        assertEquals("/auth/distributions", event.getRequest().getUrl());
    }

    @Test
    void doFilter_preservesIncomingRequestIdAndSessionId() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/bin/continuous");
        request.addHeader("X-Request-Id", "incoming-request");
        request.addHeader("X-Session-Id", "session-1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals("incoming-request", response.getHeader("X-Request-Id"));
        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), isNull(), eq("incoming-request"), any());
        assertEquals("visualization.bin_continuous", eventCaptor.getValue().getAction());
        assertEquals("session-1", eventCaptor.getValue().getSessionId());
    }

    @Test
    void doFilter_includesContextMetadata() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/bin/continuous");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, resp) -> {
            AuditLoggingContext.addMetadata((MockHttpServletRequest) req, "route", "bin_continuous");
            AuditLoggingContext.addMetadata((MockHttpServletRequest) req, "output_point_count", 2);
        };

        filter.doFilter(request, response, chain);

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), isNull(), anyString(), any());
        assertEquals("bin_continuous", eventCaptor.getValue().getMetadata().get("route"));
        assertEquals(2, eventCaptor.getValue().getMetadata().get("output_point_count"));
    }

    @Test
    void doFilter_usesTheHandlerLabelOverTheRouteDefault() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/bin/continuous");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, resp) -> {
            req.setAttribute(AuditAttributes.EVENT_TYPE, "DATA_ACCESS");
            req.setAttribute(AuditAttributes.ACTION, "handler.label");
        };

        filter.doFilter(request, response, chain);

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient, times(1)).send(eventCaptor.capture(), isNull(), anyString(), any());
        assertEquals("DATA_ACCESS", eventCaptor.getValue().getEventType());
        assertEquals("handler.label", eventCaptor.getValue().getAction());
    }

    @Test
    void doFilter_skipsHealthAndCompatibilityRoutes() throws ServletException, IOException {
        filter.doFilter(new MockHttpServletRequest("POST", "/query/format"), new MockHttpServletResponse(), new MockFilterChain());
        filter.doFilter(new MockHttpServletRequest("GET", "/actuator/health"), new MockHttpServletResponse(), new MockFilterChain());

        verify(loggingClient, never()).send(any(), any(), any(), any());
        verify(loggingClient, never()).send(any());
    }

    @Test
    void doFilter_statusFailureAddsErrorMetadata() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/open/distributions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, resp) -> ((HttpServletResponse) resp).setStatus(400);

        filter.doFilter(request, response, chain);

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), isNull(), anyString(), any());
        Map<String, Object> error = eventCaptor.getValue().getError();
        assertEquals(400, error.get("status"));
        assertEquals("client_error", error.get("error_type"));
    }

    @Test
    void doFilter_thrownChainReportsExceptionClassAndMessage() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/bin/continuous");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, resp) -> {
            throw new IllegalStateException("binning failed");
        };

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> filter.doFilter(request, response, chain));

        assertEquals("binning failed", thrown.getMessage());
        assertNull(MDC.get("requestId"));
        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient).send(eventCaptor.capture(), isNull(), anyString(), any());
        Map<String, Object> error = eventCaptor.getValue().getError();
        assertEquals(500, error.get("status"));
        assertEquals("server_error", error.get("error_type"));
        assertEquals("IllegalStateException", error.get("exception"));
        assertEquals("binning failed", error.get("message"));
    }

    @Test
    void doFilter_loggingClientThrowsDoesNotPropagate() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/distributions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        doThrow(new RuntimeException("logging down")).when(loggingClient).send(any(), any(), any(), any());

        assertDoesNotThrow(() -> filter.doFilter(request, response, new MockFilterChain()));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"authorized", "open", "unknown", "AUTHORIZED"})
    void onlyAuthorizedAccessVerifiesTheToken(String accessType) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/auth/distributions");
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
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/auth/distributions");
        request.addHeader("Authorization", "Bearer " + key);
        request.addHeader("X-Request-Id", "request-identity");
        request.addHeader("X-Picsure-Access-Type", "authorized");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(loggingClient).send(any(LoggingEvent.class), isNull(), eq("request-identity"), eq(AuditIdentity.WITHHELD));
    }

}
