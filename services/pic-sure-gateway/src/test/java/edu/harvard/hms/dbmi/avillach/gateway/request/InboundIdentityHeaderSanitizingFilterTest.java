package edu.harvard.hms.dbmi.avillach.gateway.request;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import edu.harvard.hms.dbmi.avillach.commons.audit.VerifiedCaller;
import edu.harvard.hms.dbmi.avillach.commons.identity.GatewayUserResolver;
import edu.harvard.hms.dbmi.avillach.gateway.filter.McpCallerFilter;
import jakarta.servlet.http.HttpServletRequest;

/**
 * FIX 1 (critical, defense-in-depth): {@link InboundIdentityHeaderSanitizingFilter} is registered UNCONDITIONALLY in
 * {@code ObservabilityConfig} as an independent trust boundary, separate from {@code IdentityPropagationFilter} in the always-on DB-free
 * auth chain. These tests exercise the filter standalone: even if the auth chain were bypassed or misconfigured, this filter must still
 * strip client-supplied identity headers.
 */
class InboundIdentityHeaderSanitizingFilterTest {

    private final InboundIdentityHeaderSanitizingFilter filter = new InboundIdentityHeaderSanitizingFilter();

    @Test
    void stripsAllFiveClientSuppliedIdentityHeadersUnconditionally() throws Exception {
        // The dangerous case: a client tries to spoof an elevated identity directly, with no other filter in front of
        // this one to stop it.
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
        request.addHeader(GatewayUserResolver.HEADER_USER_ID, "spoofed-id");
        request.addHeader(GatewayUserResolver.HEADER_USER_SUBJECT, "spoofed-subject");
        request.addHeader(GatewayUserResolver.HEADER_USER_EMAIL, "spoofed@example.com");
        request.addHeader(GatewayUserResolver.HEADER_USER_ROLES, "ADMIN");
        request.addHeader(GatewayUserResolver.HEADER_USER_PRIVILEGES, "SYSTEM,ADMIN");
        request.addHeader("X-Other-Header", "kept");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_ID)).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_SUBJECT)).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_EMAIL)).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_ROLES)).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_PRIVILEGES)).isNull();
        assertThat(wrapped.getHeader("X-Other-Header")).isEqualTo("kept");

        assertThat(wrapped.getHeaders(GatewayUserResolver.HEADER_USER_PRIVILEGES).hasMoreElements()).isFalse();
        assertThat(wrapped.getHeaders(GatewayUserResolver.HEADER_USER_ID).hasMoreElements()).isFalse();

        List<String> names = Collections.list(wrapped.getHeaderNames());
        assertThat(names).doesNotContain(
            GatewayUserResolver.HEADER_USER_ID, GatewayUserResolver.HEADER_USER_SUBJECT, GatewayUserResolver.HEADER_USER_EMAIL,
            GatewayUserResolver.HEADER_USER_ROLES, GatewayUserResolver.HEADER_USER_PRIVILEGES
        );
        assertThat(names).contains("X-Other-Header");
    }

    @Test
    void stripsSpoofableForwardingHeadersAndInternalTokenButKeepsXForwardedForAndTelemetry() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
        request.addHeader("X-Real-IP", "6.6.6.6");
        request.addHeader("Forwarded", "for=6.6.6.6");
        request.addHeader("X-PIC-SURE-INTERNAL-TOKEN", "stolen-internal-token");
        // X-Forwarded-For stays: the trusted front proxy appends to it, and consumers take the
        // rightmost (trusted) entry. Session/client-type/request-source are intentional client telemetry.
        request.addHeader("X-Forwarded-For", "6.6.6.6, 10.0.0.1");
        request.addHeader("X-Session-Id", "session-123");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        request.addHeader("request-source", "portal");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped.getHeader("X-Real-IP")).isNull();
        assertThat(wrapped.getHeader("Forwarded")).isNull();
        assertThat(wrapped.getHeader("X-PIC-SURE-INTERNAL-TOKEN")).isNull();
        assertThat(wrapped.getHeader("X-Forwarded-For")).isEqualTo("6.6.6.6, 10.0.0.1");
        assertThat(wrapped.getHeader("X-Session-Id")).isEqualTo("session-123");
        assertThat(wrapped.getHeader("X-Client-Type")).isEqualTo("PYTHON_ADAPTER");
        assertThat(wrapped.getHeader("request-source")).isEqualTo("portal");

        List<String> names = Collections.list(wrapped.getHeaderNames());
        assertThat(names).doesNotContain("X-Real-IP", "Forwarded", "X-PIC-SURE-INTERNAL-TOKEN");
        assertThat(names).contains("X-Forwarded-For", "X-Session-Id", "X-Client-Type", "request-source");
    }

    @Test
    void rejectsEveryClientTypeThatIsNotOnTheAllowlistWith400() throws Exception {
        List<String> unexpected = List.of(
            "curl-script", "SERVICE", "mcp", "MCP", "PYTHON_ADAPTER, curl-script", "PYTHON_ADAPTER,service", " Service ,R_ADAPTER",
            "PYTHON_ADAPTER, FRONTEND", "PYTHON_ADAPTER,", ",PYTHON_ADAPTER"
        );
        for (String value : unexpected) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hpds/auth/query/sync");
            request.addHeader("X-Client-Type", value);
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicReference<HttpServletRequest> captured = new AtomicReference<>();

            filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

            assertThat(response.getStatus()).as(value).isEqualTo(400);
            assertThat(response.getContentAsString()).as(value).contains("unexpected_caller_type");
            assertThat(captured.get()).as(value).isNull();
        }
    }

    @Test
    void rejectsARepeatedHeaderEvenWhenEveryLineIsAllowed() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hpds/auth/query/sync");
        request.addHeader("X-Client-Type", "PYTHON_ADAPTER");
        request.addHeader("X-Client-Type", "FRONTEND");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, resp) -> {
        });

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("unexpected_caller_type");
    }

    @Test
    void passesARequestWithAnAbsentOrBlankClientType() throws Exception {
        MockHttpServletRequest absent = new MockHttpServletRequest("POST", "/hpds/auth/query/sync");
        MockHttpServletRequest blank = new MockHttpServletRequest("POST", "/hpds/auth/query/sync");
        blank.addHeader("X-Client-Type", "  ");

        assertThat(sanitize(absent)).isNotNull();
        assertThat(sanitize(blank)).isNotNull();
    }

    @Test
    void aVerifiedMcpCallerMayPresentMcpButItIsHiddenFromTheWrappedRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hpds/auth/query/sync");
        request.addHeader("X-Client-Type", "mcp");
        VerifiedCaller.set(request, VerifiedCaller.MCP);

        HttpServletRequest downstream = sanitize(request);

        assertThat(downstream).isNotNull();
        assertThat(downstream.getHeader("X-Client-Type")).isNull();
    }

    @Test
    void keepsEveryClientTypeOnTheAllowlist() throws Exception {
        for (String value : new String[] {"PYTHON_ADAPTER", "r_adapter", "FRONTEND"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
            request.addHeader("X-Client-Type", value);
            AtomicReference<HttpServletRequest> captured = new AtomicReference<>();

            filter.doFilter(request, new MockHttpServletResponse(), (req, resp) -> captured.set((HttpServletRequest) req));

            assertThat(captured.get().getHeader("X-Client-Type")).isEqualToIgnoringCase(value);
        }
    }

    @Test
    void rewritesAnAcceptedClientTypeToItsListedSpelling() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
        request.addHeader("X-Client-Type", "r_adapter");

        assertThat(sanitize(request).getHeader("X-Client-Type")).isEqualTo("R_ADAPTER");
    }

    @Test
    void headerStrippingIsCaseInsensitive() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
        request.addHeader("x-user-privileges", "SYSTEM,ADMIN");
        request.addHeader("X-USER-ID", "spoofed-id");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_PRIVILEGES)).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_USER_ID)).isNull();
        assertThat(Collections.list(wrapped.getHeaderNames())).doesNotContain("x-user-privileges", "X-USER-ID");
    }

    @Test
    void stripsClientSuppliedAccessTypeHeaderRegardlessOfCase() throws Exception {
        // The gateway owns X-Picsure-Access-Type, so it gets the same unconditional strip as the X-User-* set.
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/visualization/auth/distributions");
        request.addHeader("x-picsure-access-type", "authorized");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped.getHeader("x-picsure-access-type")).isNull();
        assertThat(wrapped.getHeader(GatewayUserResolver.HEADER_ACCESS_TYPE)).isNull();
        assertThat(wrapped.getHeaders(GatewayUserResolver.HEADER_ACCESS_TYPE).hasMoreElements()).isFalse();
        assertThat(Collections.list(wrapped.getHeaderNames()))
            .doesNotContain("x-picsure-access-type", GatewayUserResolver.HEADER_ACCESS_TYPE);
    }

    @Test
    void stripsAuthorizationCarryingAnApiKeyBeforeDownstream() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("authorization", "bearer picsure_u_secretKey");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        HttpServletRequest downstream = captured.get();
        assertThat(downstream.getHeader("Authorization")).isNull();
        assertThat(downstream.getHeaders("Authorization").hasMoreElements()).isFalse();
        assertThat(Collections.list(downstream.getHeaderNames())).doesNotContain("authorization", "Authorization");
    }

    @Test
    void stripsAuthorizationWhenAnyValueCarriesAnApiKey() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", "Bearer eyJlogin.token");
        request.addHeader("Authorization", "Bearer picsure_u_secretKey");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        assertThat(captured.get().getHeaders("Authorization").hasMoreElements()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer picsure_x_login.token", "Bearer picsure_login.token"})
    void keepsAuthorizationCarryingAPicsureTokenThatIsNotAnApiKey(String authorization) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/query/sync");
        request.addHeader("Authorization", authorization);
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        assertThat(captured.get().getHeader("Authorization")).isEqualTo(authorization);
    }

    @Test
    void nonIdentityHeadersPassThroughUnchangedWhenNoSpoofAttempted() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/query/sync");
        request.addHeader("Authorization", "Bearer abc");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

        assertThat(captured.get().getHeader("Authorization")).isEqualTo("Bearer abc");
    }

    private HttpServletRequest sanitize(MockHttpServletRequest request) throws Exception {
        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(request, new MockHttpServletResponse(), (req, resp) -> captured.set((HttpServletRequest) req));
        return captured.get();
    }

    @Test
    void mcpTokenNeverReachesDownstreamOnAnyRoute() throws Exception {
        for (String path : List.of(McpCallerFilter.MCP_PATH, "/hpds/auth/query/sync", "/auth/user/me")) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
            request.addHeader("x-pic-sure-mcp-token", "mcp-secret");

            HttpServletRequest downstream = sanitize(request);

            assertThat(downstream.getHeader(McpCallerFilter.TOKEN_HEADER)).isNull();
            assertThat(downstream.getHeaders(McpCallerFilter.TOKEN_HEADER).hasMoreElements()).isFalse();
            assertThat(Collections.list(downstream.getHeaderNames())).doesNotContain("x-pic-sure-mcp-token", McpCallerFilter.TOKEN_HEADER);
        }
    }

    @Test
    void aLoginTokenStillReachesTheMcpRoute() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", McpCallerFilter.MCP_PATH);
        request.addHeader("Authorization", "Bearer eyJlogin.token");
        request.addHeader("X-PICSURE-API-Key", "kept-for-sites");

        HttpServletRequest downstream = sanitize(request);

        assertThat(downstream.getHeader("Authorization")).isEqualTo("Bearer eyJlogin.token");
        assertThat(downstream.getHeader("X-PICSURE-API-Key")).isEqualTo("kept-for-sites");
    }

    @Test
    void apiKeyIsStrippedFromEveryRoute() throws Exception {
        for (
            String path : List.of(
                "/mcp", "/%6Dcp", "/mcp/", "/mcp/tools", "/mcpx", "/%6Dcp/x", "/%256Dcp", "/%6Dcpx", "/hpds/auth/query/sync",
                "/auth/user/me"
            )
        ) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
            request.addHeader("Authorization", "Bearer picsure_u_site-api-key");

            HttpServletRequest downstream = sanitize(request);

            assertThat(downstream.getHeader("Authorization")).as(path).isNull();
            assertThat(downstream.getHeaders("Authorization").hasMoreElements()).as(path).isFalse();
            assertThat(Collections.list(downstream.getHeaderNames())).as(path).doesNotContain("Authorization");
        }
    }

    @Test
    void rejectsAClientSuppliedAiServiceClientTypeInAnyCaseOrPosition() throws Exception {
        for (String value : List.of("ai-service", "AI-Service", "PYTHON_ADAPTER, ai-service", " ai-service ,R_ADAPTER")) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
            request.addHeader("X-Client-Type", value);
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicReference<HttpServletRequest> captured = new AtomicReference<>();

            filter.doFilter(request, response, (req, resp) -> captured.set((HttpServletRequest) req));

            assertThat(response.getStatus()).as(value).isEqualTo(400);
            assertThat(response.getContentAsString()).as(value).contains("unexpected_caller_type");
            assertThat(captured.get()).as(value).isNull();
        }
    }

    @Test
    void aVerifiedAiServiceCallerMayPresentAiServiceButItIsHiddenFromTheWrappedRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("X-Client-Type", "ai-service");
        VerifiedCaller.set(request, VerifiedCaller.AI_SERVICE);

        HttpServletRequest downstream = sanitize(request);

        assertThat(downstream).isNotNull();
        assertThat(downstream.getHeader("X-Client-Type")).isNull();
    }

    @Test
    void neverPassesTheAiServiceTokenDownstream() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("X-PIC-SURE-AI-TOKEN", "the-ai-secret");

        HttpServletRequest downstream = sanitize(request);

        assertThat(downstream.getHeader("x-pic-sure-ai-token")).isNull();
        assertThat(downstream.getHeaders("X-PIC-SURE-AI-TOKEN").hasMoreElements()).isFalse();
        assertThat(Collections.list(downstream.getHeaderNames())).noneMatch("X-PIC-SURE-AI-TOKEN"::equalsIgnoreCase);
    }
}
