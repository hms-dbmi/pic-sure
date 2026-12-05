package edu.harvard.hms.dbmi.avillach.commons.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import jakarta.servlet.FilterChain;

class AuditLoggingFilterTest {

    private final AuditRouteTable routes =
        new AuditRouteTable(List.of(new AuditRoute(Pattern.compile("^/query/sync/?$"), "POST", "QUERY", "query.sync")));

    @Test
    void shouldNotFilterIsTrueWhenClientIsDisabled() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(false);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        assertThat(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/query/sync"))).isTrue();
    }

    @Test
    void optionsRequestsSkipTheEvent() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        assertThat(filter.skipsEvent(new MockHttpServletRequest("OPTIONS", "/query/sync"))).isTrue();
    }

    @Test
    void systemStatusAndOpenapiPathsSkipTheEvent() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        assertThat(filter.skipsEvent(new MockHttpServletRequest("GET", "/system/status"))).isTrue();
        assertThat(filter.skipsEvent(new MockHttpServletRequest("GET", "/openapi.json"))).isTrue();
    }

    @Test
    void aPathContainingASkipContainsEntrySkipsTheEvent() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of("/proxy/pic-sure-logging/"));

        assertThat(filter.skipsEvent(new MockHttpServletRequest("GET", "/proxy/pic-sure-logging/audit"))).isTrue();
    }

    @Test
    void skipsEventMatchesTheDecodedPathSoEncodedSpellingsOfSkippedPathsSkipTheEvent() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of("/logging"));

        assertThat(filter.skipsEvent(new MockHttpServletRequest("GET", "/system/%73tatus"))).isTrue();
        assertThat(filter.skipsEvent(new MockHttpServletRequest("GET", "/x/openapi%2Ejson"))).isTrue();
        assertThat(filter.skipsEvent(new MockHttpServletRequest("POST", "/%6Cogging/audit"))).isTrue();
        assertThat(filter.skipsEvent(new MockHttpServletRequest("POST", "/%256Cogging/audit"))).isFalse();
    }

    @Test
    void shouldNotFilterIsFalseForAnOrdinaryRequest() {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        assertThat(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/query/sync"))).isFalse();
        assertThat(filter.skipsEvent(new MockHttpServletRequest("POST", "/query/sync"))).isFalse();
    }

    @Test
    void aSkippedPathEmitsNothingUnlessTheChainMarksTheRequestAuditRequired() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of("/bin/continuous"));

        filter.doFilter(new MockHttpServletRequest("POST", "/bin/continuous"), new MockHttpServletResponse(), new MockFilterChain());
        verify(client, never()).send(any(LoggingEvent.class));

        MockFilterChain marking = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
                request.setAttribute(AuditLoggingFilter.AUDIT_REQUIRED_ATTRIBUTE, Boolean.TRUE);
                ((jakarta.servlet.http.HttpServletResponse) response).setStatus(429);
            }
        };
        filter.doFilter(new MockHttpServletRequest("POST", "/bin/continuous"), new MockHttpServletResponse(), marking);

        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture());
        assertThat(event.getValue().getRequest().getStatus()).isEqualTo(429);
    }

    /**
     * Runs the same request through the unsubclassed filter first and checks it emits, so the later silence can only come from the subclass
     * override and not from the base skip rules.
     */
    @Test
    void subclassOverrideOfShouldNotFilterSuppressesTheAuditEvent() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        new AuditLoggingFilter(client, routes, new AuditContext(), List.of()).doFilter(request, response, new MockFilterChain());
        verify(client, times(1)).send(any(LoggingEvent.class));
        clearInvocations(client);

        AuditLoggingFilter subclass = new AuditLoggingFilter(client, routes, new AuditContext(), List.of()) {
            @Override
            protected boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
                return true;
            }
        };

        subclass.doFilter(request, response, new MockFilterChain());

        verify(client, never()).send(any(LoggingEvent.class));
        verify(client, never()).send(any(LoggingEvent.class), any(), any(), any());
    }

    @Test
    void emitsAnAuditEventForAMatchedRouteOnANonSkippedRequest() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Session-Id", "session-123");
        request.addHeader("Referer", "https://picsure.example.org/explore");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());

        LoggingEvent event = eventCaptor.getValue();
        assertThat(event.getEventType()).isEqualTo("QUERY");
        assertThat(event.getAction()).isEqualTo("query.sync");
        assertThat(event.getSessionId()).isEqualTo("session-123");
        assertThat(event.getRequest().getReferrer()).isEqualTo("https://picsure.example.org/explore");
    }

    @Test
    void xClientTypeHeaderLandsAsCallerOnTheEmittedEvent() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("PYTHON_ADAPTER");
    }

    @Test
    void callerIsUnsetWhenTheXClientTypeHeaderIsAbsent() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isNull();
    }

    @Test
    void callerIsUnsetWhenTheXClientTypeHeaderIsEmpty() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isNull();
    }

    @Test
    void withNoClientTypeAllowlistTheRawXClientTypeHeaderIsStillTheCaller() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), null);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "mcp");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("mcp");
        assertThat(eventCaptor.getValue().getMetadata()).isNull();
    }

    @Test
    void withClientTypeAllowlistOnAndNoVerifiedCallerAClaimedMcpIsOnlyRecordedAsAClaim() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "mcp");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("UNKNOWN");
        assertThat(eventCaptor.getValue().getMetadata()).containsEntry("client_type_claimed", "mcp");
    }

    @Test
    void withClientTypeAllowlistOnAnUnreservedHeaderIsTheCallerAndTheClaim() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "R_ADAPTER");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("R_ADAPTER");
        assertThat(eventCaptor.getValue().getMetadata()).containsEntry("client_type_claimed", "R_ADAPTER");
    }

    @Test
    void withClientTypeAllowlistOnAnUnlistedHeaderIsOnlyRecordedAsAClaim() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "curl-script");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("UNKNOWN");
        assertThat(eventCaptor.getValue().getMetadata()).containsEntry("client_type_claimed", "curl-script");
    }

    @Test
    void withClientTypeAllowlistOnAnAbsentHeaderTheCallerIsUnknown() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("UNKNOWN");
        assertThat(eventCaptor.getValue().getMetadata()).isNull();
    }

    @Test
    void withClientTypeAllowlistOnAClaimedServiceCallerIsNotRecordedAsTheCaller() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "Service");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("UNKNOWN");
        assertThat(eventCaptor.getValue().getMetadata()).containsEntry("client_type_claimed", "Service");
    }

    @Test
    void withClientTypeAllowlistOnACallerSetByALaterFilterWinsOverTheHeader() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);
        FilterChain chainThatVerifiesTheCaller = (req, res) -> VerifiedCaller.set(req, "mcp");

        filter.doFilter(request, response, chainThatVerifiesTheCaller);

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCaller()).isEqualTo("mcp");
        assertThat(eventCaptor.getValue().getMetadata()).containsEntry("client_type_claimed", "PYTHON_ADAPTER");
    }

    @Test
    void srcIpIsTheRightmostXffEntrySoAClientSuppliedLeadingEntryIsNeverUsed() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        // A client can send its own X-Forwarded-For; the trusted front proxy APPENDS the address it
        // actually saw, so only the rightmost entry is trustworthy.
        request.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("203.0.113.9");
    }

    @Test
    void srcIpFallsBackToRemoteAddrWithoutAnXffHeader() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.setRemoteAddr("192.0.2.44");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("192.0.2.44");
    }

    @Test
    void anXffOfOnlyCommasFallsBackToRemoteAddrInsteadOfDroppingTheEvent() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.setRemoteAddr("192.0.2.44");
        request.addHeader("X-Forwarded-For", ",");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(429);

        filter.doFilter(request, response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("192.0.2.44");
    }

    @Test
    void anXffWithATrailingCommaFallsBackToRemoteAddr() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.setRemoteAddr("192.0.2.44");
        request.addHeader("X-Forwarded-For", "203.0.113.7,");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("192.0.2.44");
    }

    @Test
    void aRepeatedXffHeaderIsReadFromItsLastLineWhereTheProxyAppended() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Forwarded-For", "6.6.6.6");
        request.addHeader("X-Forwarded-For", "203.0.113.9");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("203.0.113.9");
    }

    @Test
    void aSuppliedSourceIpFunctionReplacesTheXffRuleForSrcIp() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(
            client, routes, new AuditContext(), List.of(), null, null, null, request -> AuditIdentity.UNVERIFIED, request -> "198.51.100.1"
        );

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getRequest().getSrcIp()).isEqualTo("198.51.100.1");
    }

    @Test
    void doesNotEmitWhenTheRequestIsSkipped() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/system/status");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        verify(client, never()).send(any(LoggingEvent.class));
        verify(client, never()).send(any(LoggingEvent.class), any(), any(), any());
    }

    private final AuditRouteTable routedPaths = new AuditRouteTable(
        List.of(
            new AuditRoute(Pattern.compile("^(?:/[a-z0-9-]+)+?/query/?$"), "POST", "QUERY", "query.submitted"),
            new AuditRoute(Pattern.compile("^/mcp$"), "POST", "OTHER", "mcp.request")
        )
    );

    private LoggingEvent emittedFor(String rawPath) throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routedPaths, new AuditContext(), List.of(), ClientTypeAllowlist.DEFAULT);
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(new MockHttpServletRequest("POST", rawPath), response, new MockFilterChain());

        ArgumentCaptor<LoggingEvent> eventCaptor = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client, times(1)).send(eventCaptor.capture());
        return eventCaptor.getValue();
    }

    @Test
    void anEncodedMcpSpellingMatchesTheRouteItsDecodedPathMatches() throws Exception {
        LoggingEvent event = emittedFor("/%6Dcp");

        assertThat(event.getAction()).isEqualTo("mcp.request");
        assertThat(event.getRequest().getUrl()).isEqualTo("/%6Dcp");
    }

    @Test
    void anEncodedHpdsSpellingMatchesTheQueryRouteItsDecodedPathMatches() throws Exception {
        LoggingEvent event = emittedFor("/%68pds/auth/%71uery");

        assertThat(event.getEventType()).isEqualTo("QUERY");
        assertThat(event.getAction()).isEqualTo("query.submitted");
        assertThat(event.getRequest().getUrl()).isEqualTo("/%68pds/auth/%71uery");
    }

    @Test
    void anEncodedPercentIsDecodedOnceAndNeverAgain() throws Exception {
        LoggingEvent event = emittedFor("/%256Dcp");

        assertThat(event.getEventType()).isEqualTo("OTHER");
        assertThat(event.getAction()).isEqualTo("POST");
    }

    @Test
    void forwardsTheAuthorizationHeaderByDefault() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(client, routes, new AuditContext(), List.of());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer some.jwt.token");
        request.addHeader("X-Request-Id", "req-1");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), eq("Bearer some.jwt.token"), eq("req-1"), eq(AuditIdentity.UNVERIFIED));
    }

    @Test
    void withheldAuthorizationIsNotSentButTheRequestIdStillIs() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter =
            new AuditLoggingFilter(client, routes, new AuditContext(), List.of(), null, null, null, request -> AuditIdentity.WITHHELD);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer secret-key");
        request.addHeader("X-Request-Id", "req-1");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(client).send(any(LoggingEvent.class), isNull(), eq("req-1"), eq(AuditIdentity.WITHHELD));
    }

    @Test
    void identityIsResolvedAfterTheRequestCompletes() throws Exception {
        LoggingClient client = mock(LoggingClient.class);
        when(client.isEnabled()).thenReturn(true);
        AuditLoggingFilter filter = new AuditLoggingFilter(
            client, routes, new AuditContext(), List.of(), null, null, null,
            request -> Boolean.TRUE.equals(request.getAttribute("authenticated")) ? AuditIdentity.VERIFIED : AuditIdentity.UNVERIFIED
        );
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer user-token");

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> req.setAttribute("authenticated", true));

        verify(client).send(any(LoggingEvent.class), eq("Bearer user-token"), isNull(), eq(AuditIdentity.VERIFIED));
    }

}
