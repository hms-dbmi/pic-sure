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
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import jakarta.servlet.FilterChain;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JWTFilterTest {

    @BeforeEach
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void longTermTokenCanReachConsentsEndpoint() throws Exception {
        TOSService tosService = mock(TOSService.class);
        JWTUtil jwtUtil = mock(JWTUtil.class);
        CustomUserDetailService userDetailsService = mock(CustomUserDetailService.class);
        SessionService sessionService = mock(SessionService.class);
        JWTFilter filter = new JWTFilter(tosService, "sub", jwtUtil, userDetailsService, sessionService);
        FilterChain filterChain = mock(FilterChain.class);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/auth/user/me/consents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader("Authorization", "Bearer long-term-token");

        Claims claims = mock(Claims.class);
        @SuppressWarnings("unchecked")
        Jws<Claims> jws = mock(Jws.class);
        when(jwtUtil.parseToken("long-term-token")).thenReturn(jws);
        when(jws.getPayload()).thenReturn(claims);
        when(claims.get("sub", String.class)).thenReturn(AuthNaming.LONG_TERM_TOKEN_PREFIX + "|researcher-subject");
        when(claims.getSubject()).thenReturn(AuthNaming.LONG_TERM_TOKEN_PREFIX + "|researcher-subject");

        Privilege privilege = new Privilege();
        privilege.setName("QUERY");
        Role role = new Role();
        role.setPrivileges(Set.of(privilege));
        User user = new User();
        user.setSubject("researcher-subject");
        user.setRoles(Set.of(role));
        user.setEmail("researcher@example.org");
        when(userDetailsService.loadUserByUsername("researcher-subject")).thenReturn(new CustomUserDetails(user));
        when(tosService.hasUserAcceptedLatest("researcher-subject")).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertEquals(200, response.getStatus());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    /**
     * The gateway introspects every authenticated request against these two endpoints with the PSAMA application
     * token, so this is the branch all data access in the system depends on. Pin it: a current application token on
     * a permitted endpoint must reach the chain authenticated as the application.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/auth/token/inspect", "/auth/open/validate"})
    void currentApplicationTokenReachesThePermittedEndpoints(String uri) throws Exception {
        TOSService tosService = mock(TOSService.class);
        JWTUtil jwtUtil = mock(JWTUtil.class);
        CustomUserDetailService userDetailsService = mock(CustomUserDetailService.class);
        SessionService sessionService = mock(SessionService.class);
        JWTFilter filter = new JWTFilter(tosService, "sub", jwtUtil, userDetailsService, sessionService);
        FilterChain filterChain = mock(FilterChain.class);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader("Authorization", "Bearer app-token");

        Claims claims = mock(Claims.class);
        @SuppressWarnings("unchecked")
        Jws<Claims> jws = mock(Jws.class);
        when(jwtUtil.parseToken("app-token")).thenReturn(jws);
        when(jws.getPayload()).thenReturn(claims);
        when(claims.get("sub", String.class)).thenReturn(AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|app-uuid");

        Application application = new Application();
        application.setName("PIC-SURE");
        application.setToken("app-token");
        when(userDetailsService.loadUserByUsername("application:app-uuid")).thenReturn(new CustomApplicationDetails(application));

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertEquals(200, response.getStatus());
        assertInstanceOf(
            CustomApplicationDetails.class, SecurityContextHolder.getContext().getAuthentication().getPrincipal()
        );
        assertEquals(List.of(), SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream().toList());
    }

    /**
     * The secret scanning service calls the leaked-token endpoints with its own application token. That token must reach the chain holding
     * {@code LEAKED_TOKEN_REVOKER}, the authority the endpoints require.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/auth/leaked-tokens/api-key/lookup", "/auth/leaked-tokens/api-key/revoke"})
    void secretScanningApplicationTokenReachesTheLeakedTokenEndpoints(String uri) throws Exception {
        JWTUtil jwtUtil = mock(JWTUtil.class);
        CustomUserDetailService userDetailsService = mock(CustomUserDetailService.class);
        JWTFilter filter = new JWTFilter(mock(TOSService.class), "sub", jwtUtil, userDetailsService, mock(SessionService.class));
        FilterChain filterChain = mock(FilterChain.class);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContextPath("/auth");
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader("Authorization", "Bearer app-token");

        Claims claims = mock(Claims.class);
        @SuppressWarnings("unchecked")
        Jws<Claims> jws = mock(Jws.class);
        when(jwtUtil.parseToken("app-token")).thenReturn(jws);
        when(jws.getPayload()).thenReturn(claims);
        when(claims.get("sub", String.class)).thenReturn(AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|app-uuid");

        Application application = new Application();
        application.setName("SECRET_SCANNING");
        application.setToken("app-token");
        when(userDetailsService.loadUserByUsername("application:app-uuid"))
            .thenReturn(new CustomApplicationDetails(application, "SECRET_SCANNING"));

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertEquals(200, response.getStatus());
        assertEquals(
            List.of("LEAKED_TOKEN_REVOKER"),
            SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream().map(GrantedAuthority::getAuthority).toList()
        );
    }
}
