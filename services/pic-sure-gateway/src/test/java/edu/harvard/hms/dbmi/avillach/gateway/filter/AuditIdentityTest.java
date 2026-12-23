package edu.harvard.hms.dbmi.avillach.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditLoggingFilter;
import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.net.ClientIpResolver;
import edu.harvard.hms.dbmi.avillach.gateway.auth.IntrospectionResponse;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PsamaClient;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PublicEndpointPolicy;
import edu.harvard.hms.dbmi.avillach.gateway.auth.PublicRoute;
import edu.harvard.hms.dbmi.avillach.gateway.ratelimit.RateLimitProperties;

class AuditIdentityTest {
    private final LoggingClient client = mock(LoggingClient.class);
    private final AuditContext audit = new AuditContext();

    private AuditLoggingFilter filter() {
        when(client.isEnabled()).thenReturn(true);
        RateLimitProperties rateLimit = mock(RateLimitProperties.class);
        when(rateLimit.trustedProxies()).thenReturn(List.of());
        AuditFilterConfig config = ShippedAuditProperties.config();
        return config.auditLoggingFilter(client, config.auditRouteTable(), audit, ClientTypeAllowlist.DEFAULT, rateLimit,
            new ClientIpResolver(List.of())).getFilter();
    }

    /** PSAMA's answer x public route. A null sub or message is PSAMA leaving it out; a null token status is a PSAMA that predates it. */
    @ParameterizedTest(name = "active={0} sub={1} message={2} tokenStatus={3} public={4}")
    @CsvSource(
        nullValues = "-",
        value = {"true,  subject, -,                  signed,  false, 200, VERIFIED,   -",
            "false, subject, Access denied,      signed,  false, 403, SIGNED,     authorization_denied",
            "false, subject, Access denied,      -,       false, 403, SIGNED,     authorization_denied",
            "false, -,       ExpiredJwtException, expired, false, 401, SIGNED,     token_expired",
            "false, -,       user not found,     signed,  false, 401, SIGNED,     invalid_token",
            "false, -,       SignatureException, invalid, false, 401, REJECTED,   invalid_token",
            "false, -,       -,                  -,       false, 401, UNVERIFIED, invalid_token",
            "true,  subject, -,                  signed,  true,  200, UNVERIFIED, -"}
    )
    void verdictFollowsIntrospectionRatherThanInboundHeaders(
        boolean active, String sub, String message, String tokenStatus, boolean publicRoute, int status, AuditIdentity identity,
        String failureReason
    ) throws Exception {
        PsamaClient psama = mock(PsamaClient.class);
        when(psama.introspect(anyString(), anyMap()))
            .thenReturn(new IntrospectionResponse(active, "user-id", sub, null, null, List.of(), false, null, message, tokenStatus));
        PsamaIntrospectionFilter introspection = new PsamaIntrospectionFilter(
            psama, audit,
            new PublicEndpointPolicy(
                publicRoute ? List.of(new PublicRoute("/public", PublicRoute.MatchKind.PREFIX, null, null, null)) : List.of()
            )
        );
        MockHttpServletRequest request = new MockHttpServletRequest("GET", publicRoute ? "/public/data" : "/dictionary/concepts");
        request.addHeader("Authorization", "Bearer presented-token");
        request.addHeader("X-Request-Id", "request-identity");
        request.addHeader("X-Picsure-Access-Type", "authorized");
        request.addHeader("X-Audit-Identity", "verified");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, (req, res) -> introspection.doFilter(req, res, (r, s) -> {
        }));

        assertEquals(status, response.getStatus());
        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(client).send(event.capture(), eq("Bearer presented-token"), eq("request-identity"), eq(identity));
        if (failureReason != null) {
            assertEquals(failureReason, event.getValue().getMetadata().get("auth_failure_reason"));
        }
        if (publicRoute) verifyNoInteractions(psama);
    }

    @ParameterizedTest
    @ValueSource(strings = {"picsure_u_user-key", "picsure_p_platform-key", "picsure_s_session-token"})
    void openAccessCredentialsAreWithheldEvenAfterIntrospectionVerifiedThem(String credential) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer " + credential);
        request.addHeader("X-Request-Id", "request-identity");

        filter().doFilter(
            request, new MockHttpServletResponse(),
            (req, res) -> req.setAttribute(PsamaIntrospectionFilter.ATTR_AUDIT_IDENTITY, AuditIdentity.VERIFIED)
        );

        verify(client).send(any(LoggingEvent.class), isNull(), eq("request-identity"), eq(AuditIdentity.WITHHELD));
    }
}
