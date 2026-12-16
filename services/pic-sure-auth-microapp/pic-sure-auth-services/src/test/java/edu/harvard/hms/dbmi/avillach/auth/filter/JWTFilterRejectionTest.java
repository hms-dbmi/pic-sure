package edu.harvard.hms.dbmi.avillach.auth.filter;

import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomApplicationDetails;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomUserDetails;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.CustomUserDetailService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.TOSService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import jakarta.servlet.FilterChain;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every path where JWTFilter decides a request is unauthorized must actually stop it. The filter used to call response.sendError(...) and
 * then carry on into filterChain.doFilter(...) — in the application-token branches it even installed an authenticated security context
 * first, so a request it had just rejected reached the handler.
 */
class JWTFilterRejectionTest {

    private static final String PRESENTED_APP_TOKEN = "app-token-value";
    private static final String SECRET_SCANNING = "SECRET_SCANNING";

    private TOSService tosService;
    private JWTUtil jwtUtil;
    private CustomUserDetailService userDetailsService;
    private SessionService sessionService;
    private JWTFilter filter;
    private FilterChain filterChain;
    private MockHttpServletRequest lastRequest;

    @BeforeEach
    void setUp() {
        tosService = mock(TOSService.class);
        jwtUtil = mock(JWTUtil.class);
        userDetailsService = mock(CustomUserDetailService.class);
        sessionService = mock(SessionService.class);
        filter = new JWTFilter(tosService, "sub", jwtUtil, userDetailsService, sessionService);
        filterChain = mock(FilterChain.class);
    }

    @BeforeEach
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * An application token is only ever meant to reach the introspection endpoints. Anywhere else, the filter treats it as possibly
     * compromised — and must not then hand the request to the endpoint it was aimed at.
     */
    @Test
    void applicationTokenOnTheWrongEndpointIsStopped() throws Exception {
        String subject = AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|app-uuid";
        stubToken(PRESENTED_APP_TOKEN, subject, subject);
        MockHttpServletResponse response = callWithAppToken("/auth/user");

        assertEquals(401, response.getStatus());
        assertNull(
            response.getHeader(JWTFilter.APPLICATION_TOKEN_REJECTED_HEADER),
            "an application token on the wrong endpoint is a misuse, not the gateway's credential failing"
        );
        assertEquals("compromised_token", auditFailureReason());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
        assertFalse(
            response.getErrorMessage().contains("token/inspect") || response.getErrorMessage().contains("open/validate"),
            "the response must not tell a caller probing with an application token which endpoints it does work on"
        );
    }

    /**
     * The secret scanning application's token opens the leaked-token endpoints and nothing else. Everywhere else it is turned away on the
     * path alone, before any application is loaded, exactly as every application token was before those endpoints existed.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {"/auth/user", "/auth/user/me", "/auth/apiKey", "/auth/application", "/auth/leaked-tokens",
            "/auth/user/leaked-tokens/api-key/revoke"}
    )
    void secretScanningTokenOutsideTheLeakedTokenEndpointsIsStopped(String uri) throws Exception {
        stubApplicationToken(SECRET_SCANNING, PRESENTED_APP_TOKEN);
        MockHttpServletResponse response = callWithAppToken(uri);

        assertMisplacedApplicationToken(response);
        verify(userDetailsService, never()).loadUserByUsername(any());
    }

    /**
     * The leaked-token endpoints revoke credentials, so a token that is good enough for introspection is not good enough here: only the
     * secret scanning application gets through. Any other application is answered as on any wrong endpoint, whether its token is current or
     * stale, so the response does not confirm that these endpoints take an application token at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {PRESENTED_APP_TOKEN, "the-rotated-in-replacement"})
    void anotherApplicationsTokenOnALeakedTokenEndpointIsStopped(String tokenOnRecord) throws Exception {
        stubApplicationToken("PIC-SURE", tokenOnRecord);

        assertMisplacedApplicationToken(callWithAppToken("/auth/leaked-tokens/api-key/revoke"));
    }

    @Test
    void applicationTokenNamingNoApplicationOnALeakedTokenEndpointIsStopped() throws Exception {
        stubUnknownApplicationToken();

        assertMisplacedApplicationToken(callWithAppToken("/auth/leaked-tokens/api-key/lookup"));
    }

    /**
     * A replaced secret scanning token is told why, the way the gateway's is, so the service's operator can see that it needs the new one.
     */
    @Test
    void rotatedSecretScanningTokenOnALeakedTokenEndpointIsStopped() throws Exception {
        stubApplicationToken(SECRET_SCANNING, "the-rotated-in-replacement");
        MockHttpServletResponse response = callWithAppToken("/auth/leaked-tokens/api-key/revoke");

        assertEquals(401, response.getStatus());
        assertEquals("token_mismatch", response.getHeader(JWTFilter.APPLICATION_TOKEN_REJECTED_HEADER));
        assertEquals("token_mismatch", auditFailureReason());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    /**
     * Application tokens are rotated by refreshing them; the old one must stop working the moment the record changes.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/auth/token/inspect", "/auth/open/validate"})
    void rotatedApplicationTokenIsStopped(String uri) throws Exception {
        stubApplicationToken("PIC-SURE", "the-rotated-in-replacement");
        MockHttpServletResponse response = callWithAppToken(uri);

        assertEquals(401, response.getStatus());
        assertEquals("token_mismatch", response.getHeader(JWTFilter.APPLICATION_TOKEN_REJECTED_HEADER));
        assertEquals("token_mismatch", auditFailureReason());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    /**
     * The gateway reads this reason to tell an administrator that its token names an application that is no longer registered.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/auth/token/inspect", "/auth/open/validate"})
    void applicationTokenNamingNoApplicationIsStopped(String uri) throws Exception {
        stubUnknownApplicationToken();
        MockHttpServletResponse response = callWithAppToken(uri);

        assertEquals(401, response.getStatus());
        assertEquals("application_not_found", response.getHeader(JWTFilter.APPLICATION_TOKEN_REJECTED_HEADER));
        assertEquals("application_not_found", auditFailureReason());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void longTermTokenOutsideTheProfileEndpointsIsStopped() throws Exception {
        String subject = AuthNaming.LONG_TERM_TOKEN_PREFIX + "|researcher-subject";
        stubToken("long-term-token", subject, subject);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/auth/user");
        request.addHeader("Authorization", "Bearer long-term-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, filterChain);

        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void userWhoHasNotAcceptedTermsOfServiceIsStopped() throws Exception {
        stubToken("user-token", "researcher-subject", "researcher-subject");
        stubCurrentSession("researcher-subject");
        stubUser("researcher-subject", "QUERY");
        when(tosService.hasUserAcceptedLatest("researcher-subject")).thenReturn(false);

        MockHttpServletResponse response = callWithUserToken("/auth/user/me");

        assertEquals(403, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void userWithoutRolesOrPrivilegesIsStopped() throws Exception {
        stubToken("user-token", "researcher-subject", "researcher-subject");
        stubCurrentSession("researcher-subject");
        User user = new User();
        user.setSubject("researcher-subject");
        user.setEmail("researcher@example.org");
        user.setRoles(Set.of());
        when(userDetailsService.loadUserByUsername("researcher-subject")).thenReturn(new CustomUserDetails(user));
        when(tosService.hasUserAcceptedLatest("researcher-subject")).thenReturn(true);

        MockHttpServletResponse response = callWithUserToken("/auth/user/me");

        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    private MockHttpServletResponse callWithAppToken(String uri) throws Exception {
        lastRequest = new MockHttpServletRequest("POST", uri);
        lastRequest.setContextPath("/auth");
        lastRequest.addHeader("Authorization", "Bearer " + PRESENTED_APP_TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(lastRequest, response, filterChain);
        return response;
    }

    private Object auditFailureReason() {
        return AuditAttributes.getMetadata(lastRequest).get("auth_failure_reason");
    }

    /**
     * The generic refusal of an application token used where it does not belong: no reason header, nothing authenticated, nothing run.
     */
    private void assertMisplacedApplicationToken(MockHttpServletResponse response) throws Exception {
        assertEquals(401, response.getStatus());
        assertEquals("Unauthorized", response.getErrorMessage());
        assertNull(response.getHeader(JWTFilter.APPLICATION_TOKEN_REJECTED_HEADER));
        assertEquals("compromised_token", auditFailureReason());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, never()).doFilter(any(), any());
    }

    private MockHttpServletResponse callWithUserToken(String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.addHeader("Authorization", "Bearer user-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, filterChain);
        return response;
    }

    /**
     * @param applicationName the application's name; {@link #SECRET_SCANNING} is the one the leaked-token endpoints admit
     * @param tokenOnRecord the application's token in the database; equal to {@link #PRESENTED_APP_TOKEN} for a current token, different
     *        for one that has since been rotated.
     */
    private void stubApplicationToken(String applicationName, String tokenOnRecord) {
        String subject = AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|app-uuid";
        stubToken(PRESENTED_APP_TOKEN, subject, subject);
        Application application = new Application();
        application.setName(applicationName);
        application.setToken(tokenOnRecord);
        when(userDetailsService.loadUserByUsername("application:app-uuid"))
            .thenReturn(new CustomApplicationDetails(application, SECRET_SCANNING));
    }

    private void stubUnknownApplicationToken() {
        String subject = AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|app-uuid";
        stubToken(PRESENTED_APP_TOKEN, subject, subject);
        when(userDetailsService.loadUserByUsername("application:app-uuid")).thenReturn(new CustomApplicationDetails(null, SECRET_SCANNING));
    }

    private void stubToken(String token, String userIdClaim, String subject) {
        Claims claims = mock(Claims.class);
        @SuppressWarnings("unchecked")
        Jws<Claims> jws = mock(Jws.class);
        when(jwtUtil.parseToken(token)).thenReturn(jws);
        when(jws.getPayload()).thenReturn(claims);
        when(claims.get("sub", String.class)).thenReturn(userIdClaim);
        when(claims.getSubject()).thenReturn(subject);
    }

    /**
     * User tokens are checked against the subject's current session before anything else, so the user-token tests
     * need one in place to reach the check they are about.
     */
    private void stubCurrentSession(String subject) {
        when(sessionService.isTokenValidForCurrentSession(eq(subject), any())).thenReturn(true);
    }

    private void stubUser(String subject, String privilegeName) {
        Privilege privilege = new Privilege();
        privilege.setName(privilegeName);
        Role role = new Role();
        role.setPrivileges(Set.of(privilege));
        User user = new User();
        user.setSubject(subject);
        user.setEmail(subject + "@example.org");
        user.setRoles(Set.of(role));
        when(userDetailsService.loadUserByUsername(subject)).thenReturn(new CustomUserDetails(user));
    }
}
