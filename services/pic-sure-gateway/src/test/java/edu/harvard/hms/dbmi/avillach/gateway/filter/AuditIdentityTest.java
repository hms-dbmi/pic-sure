package edu.harvard.hms.dbmi.avillach.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.dbmi.avillach.logging.AuditIdentity;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditContext;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditLoggingFilter;
import edu.harvard.hms.dbmi.avillach.commons.audit.ClientTypeAllowlist;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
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
        AuditFilterConfig config = new AuditFilterConfig();
        return config.auditLoggingFilter(client, config.auditRouteTable(), audit, ClientTypeAllowlist.DEFAULT, rateLimit,
            new ClientIpResolver(List.of())).getFilter();
    }

    @ParameterizedTest
    @CsvSource({"true,false,200,VERIFIED", "false,false,401,UNVERIFIED", "false,false,403,UNVERIFIED", "true,true,200,UNVERIFIED"})
    void verdictFollowsIntrospectionRatherThanInboundHeaders(boolean active, boolean publicRoute, int status, AuditIdentity identity)
        throws Exception {
        PsamaClient psama = mock(PsamaClient.class);
        when(psama.introspect(anyString(), anyMap())).thenReturn(
            new IntrospectionResponse(
                active, "user-id", "subject", null, null, List.of(), false, null, status == 403 ? "Access denied" : null
            )
        );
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
        verify(client).send(any(LoggingEvent.class), eq("Bearer presented-token"), eq("request-identity"), eq(identity));
        if (publicRoute) verifyNoInteractions(psama);
    }

    @ParameterizedTest
    @ValueSource(strings = {"picsure_u_user-key", "picsure_p_platform-key", "picsure_s_session-token"})
    void openAccessCredentialsAreWithheldEvenWithAuthorizedAttribute(String credential) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer " + credential);
        request.addHeader("X-Request-Id", "request-identity");

        filter().doFilter(
            request, new MockHttpServletResponse(),
            (req, res) -> req.setAttribute(GatewayUserResolver.HEADER_ACCESS_TYPE, GatewayUserResolver.ACCESS_TYPE_AUTHORIZED)
        );

        verify(client).send(any(LoggingEvent.class), isNull(), eq("request-identity"), eq(AuditIdentity.WITHHELD));
    }
}
