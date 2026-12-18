package edu.harvard.hms.dbmi.avillach.commons.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** The event the base filter builds when a subclass overrides none of its hooks. */
@ExtendWith(MockitoExtension.class)
class AbstractAuditLoggingFilterTest {

    @Mock
    private LoggingClient client;

    /** A subclass that overrides nothing but records when the chain hooks run. */
    private static class PlainFilter extends AbstractAuditLoggingFilter {

        private final List<String> calls = new ArrayList<>();

        PlainFilter(LoggingClient client) {
            super(client, null, null);
        }

        @Override
        protected void beforeChain(HttpServletRequest request, HttpServletResponse response) {
            calls.add("before");
        }

        @Override
        protected void afterChain(HttpServletRequest request, HttpServletResponse response) {
            calls.add("after");
        }
    }

    @AfterEach
    void clearMdc() {
        MDC.remove("requestId");
    }

    private LoggingEvent sentFor(MockHttpServletRequest request, FilterChain chain) throws Exception {
        when(client.isEnabled()).thenReturn(true);
        new PlainFilter(client).doFilter(request, new MockHttpServletResponse(), chain);
        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture());
        return event.getValue();
    }

    private LoggingEvent sentWithRequestIdFor(MockHttpServletRequest request) throws Exception {
        when(client.isEnabled()).thenReturn(true);
        new PlainFilter(client).doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture(), isNull(), any(), any());
        return event.getValue();
    }

    @Test
    void srcIpIsTheLeftmostXffEntryByDefault() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Forwarded-For", "6.6.6.6, 198.51.100.1, 203.0.113.9");

        assertThat(sentFor(request, new MockFilterChain()).getRequest().getSrcIp()).isEqualTo("6.6.6.6");
    }

    @Test
    void srcIpIsTheRemoteAddressWithoutAnXffHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.setRemoteAddr("192.0.2.44");

        assertThat(sentFor(request, new MockFilterChain()).getRequest().getSrcIp()).isEqualTo("192.0.2.44");
    }

    @Test
    void aThrowingChainIsReportedAs500WithAnErrorMapAndTheExceptionIsRethrownUnchanged() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        PlainFilter filter = new PlainFilter(client);
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);
        IllegalStateException failure = new IllegalStateException("handler failed");

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("GET", "/thing"), response, (req, res) -> {
            throw failure;
        })).isSameAs(failure);

        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture());
        assertThat(event.getValue().getRequest().getStatus()).isEqualTo(500);
        assertThat(event.getValue().getError()).containsEntry("status", 500).containsEntry("error_type", "server_error");
    }

    @Test
    void aThrowingChainKeepsAnErrorStatusAlreadySet() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        PlainFilter filter = new PlainFilter(client);
        IllegalStateException failure = new IllegalStateException("handler failed");

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), (req, res) -> {
            ((HttpServletResponse) res).setStatus(404);
            throw failure;
        })).isSameAs(failure);

        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture());
        assertThat(event.getValue().getRequest().getStatus()).isEqualTo(404);
        assertThat(event.getValue().getError()).containsEntry("status", 404).containsEntry("error_type", "client_error");
    }

    @Test
    void actuatorRequestsAreNotAuditedByDefault() throws Exception {
        new PlainFilter(client)
            .doFilter(new MockHttpServletRequest("GET", "/actuator/health"), new MockHttpServletResponse(), new MockFilterChain());

        verify(client, never()).send(any(LoggingEvent.class));
        verify(client, never()).send(any(LoggingEvent.class), any(), any(), any());
    }

    @Test
    void aThrowingChainIsRethrownAndNothingIsSentWhenTheClientIsDisabled() {
        when(client.isEnabled()).thenReturn(false);
        PlainFilter filter = new PlainFilter(client);
        IllegalStateException failure = new IllegalStateException("handler failed");

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), (req, res) -> {
            throw failure;
        })).isSameAs(failure);

        verify(client, never()).send(any(LoggingEvent.class));
        verify(client, never()).send(any(LoggingEvent.class), any(), any(), any());
        assertThat(filter.calls).isEmpty();
    }

    @Test
    void aThrowingChainIsRethrownWhenTheClientIsNull() {
        PlainFilter filter = new PlainFilter(null);
        IllegalStateException failure = new IllegalStateException("handler failed");

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), (req, res) -> {
            throw failure;
        })).isSameAs(failure);
    }

    @Test
    void aFailureToSendIsSwallowedAndTheResponseCompletes() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        doThrow(new IllegalStateException("collector down")).when(client).send(any(LoggingEvent.class));
        PlainFilter filter = new PlainFilter(client);

        filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), new MockFilterChain());

        assertThat(filter.calls).containsExactly("before", "after");
    }

    @Test
    void metadataIsNullWhenNothingWasPut() throws Exception {
        assertThat(sentFor(new MockHttpServletRequest("GET", "/thing"), new MockFilterChain()).getMetadata()).isNull();
    }

    @Test
    void metadataPutThroughAuditAttributesIsMergedInOrder() throws Exception {
        LoggingEvent event = sentFor(new MockHttpServletRequest("GET", "/thing"), (req, res) -> {
            AuditAttributes.putMetadata((HttpServletRequest) req, "query_id", "q-1");
            AuditAttributes.putMetadata((HttpServletRequest) req, "result_type", "COUNT");
        });

        assertThat(event.getMetadata()).containsExactly(Map.entry("query_id", "q-1"), Map.entry("result_type", "COUNT"));
    }

    @Test
    void eventTypeIsUnlabeledAndActionIsTheMethodByDefault() throws Exception {
        LoggingEvent event = sentFor(new MockHttpServletRequest("DELETE", "/thing"), new MockFilterChain());

        assertThat(event.getEventType()).isEqualTo(AbstractAuditLoggingFilter.UNLABELED);
        assertThat(event.getAction()).isEqualTo("DELETE");
    }

    @Test
    void eventTypeAndActionComeFromAuditAttributesWhenSet() throws Exception {
        LoggingEvent event = sentFor(new MockHttpServletRequest("POST", "/thing"), (req, res) -> {
            req.setAttribute(AuditAttributes.EVENT_TYPE, "QUERY");
            req.setAttribute(AuditAttributes.ACTION, "query.submitted");
        });

        assertThat(event.getEventType()).isEqualTo("QUERY");
        assertThat(event.getAction()).isEqualTo("query.submitted");
    }

    @Test
    void callerIsTheXClientTypeHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");

        assertThat(sentFor(request, new MockFilterChain()).getCaller()).isEqualTo("PYTHON_ADAPTER");
    }

    @Test
    void callerIsUnsetWhenTheXClientTypeHeaderIsEmpty() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Client-Type", "");

        assertThat(sentFor(request, new MockFilterChain()).getCaller()).isNull();
    }

    @Test
    void requestIdIsTheHeaderWhenPresent() throws Exception {
        MDC.put("requestId", "from-mdc");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Request-Id", "from-header");

        LoggingEvent event = sentWithRequestIdFor(request);

        assertThat(event.getRequest().getRequestId()).isEqualTo("from-header");
        verify(client).send(any(LoggingEvent.class), isNull(), eq("from-header"), eq(AuditIdentity.UNVERIFIED));
    }

    @Test
    void requestIdFallsBackToTheMdcWhenTheHeaderIsBlank() throws Exception {
        MDC.put("requestId", "from-mdc");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Request-Id", " ");

        LoggingEvent event = sentWithRequestIdFor(request);

        assertThat(event.getRequest().getRequestId()).isEqualTo("from-mdc");
        verify(client).send(any(LoggingEvent.class), isNull(), eq("from-mdc"), eq(AuditIdentity.UNVERIFIED));
    }

    @Test
    void theAuthorizationHeaderIsPassedToTheClient() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("Authorization", "Bearer token");

        new PlainFilter(client).doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), eq("Bearer token"), isNull(), eq(AuditIdentity.UNVERIFIED));
    }

    @Test
    void aWithheldVerdictSendsTheEventWithoutTheAuthorizationHeader() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("Authorization", "Bearer service-token");
        request.addHeader("X-Request-Id", "req-1");
        PlainFilter filter = new PlainFilter(client) {
            @Override
            protected AuditIdentity auditIdentity(HttpServletRequest request) {
                return AuditIdentity.WITHHELD;
            }
        };

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), isNull(), eq("req-1"), eq(AuditIdentity.WITHHELD));
    }

    @Test
    void aWithheldVerdictWithoutAnAuthorizationHeaderIsNotReportedAsWithheld() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("X-Request-Id", "req-1");
        PlainFilter filter = new PlainFilter(client) {
            @Override
            protected AuditIdentity auditIdentity(HttpServletRequest request) {
                return AuditIdentity.WITHHELD;
            }
        };

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), isNull(), eq("req-1"), eq(AuditIdentity.UNVERIFIED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer picsure_u_key", "bearer picsure_p_key", "Bearer   picsure_s_token"})
    void aPicsureKeyIsWithheldWhateverTheServiceVerdict(String authorization) throws Exception {
        when(client.isEnabled()).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thing");
        request.addHeader("Authorization", authorization);
        PlainFilter filter = new PlainFilter(client) {
            @Override
            protected AuditIdentity auditIdentity(HttpServletRequest request) {
                return AuditIdentity.VERIFIED;
            }
        };

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), isNull(), isNull(), eq(AuditIdentity.WITHHELD));
    }

    @Test
    void beforeChainAndAfterChainRunAroundTheChain() throws Exception {
        when(client.isEnabled()).thenReturn(true);
        PlainFilter filter = new PlainFilter(client);

        filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), (req, res) -> filter.calls.add("chain"));

        assertThat(filter.calls).containsExactly("before", "chain", "after");
    }

    @Test
    void afterChainRunsWhenTheChainThrows() {
        when(client.isEnabled()).thenReturn(true);
        PlainFilter filter = new PlainFilter(client);

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("GET", "/thing"), new MockHttpServletResponse(), (req, res) -> {
            throw new IllegalStateException("handler failed");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(filter.calls).containsExactly("before", "after");
    }
}
