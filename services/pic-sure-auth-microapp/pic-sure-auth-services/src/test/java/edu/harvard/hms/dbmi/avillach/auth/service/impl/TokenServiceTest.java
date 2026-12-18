package edu.harvard.hms.dbmi.avillach.auth.service.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;

import edu.harvard.hms.dbmi.avillach.auth.model.*;
import edu.harvard.hms.dbmi.avillach.auth.repository.UserRepository;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.authorization.AuthorizationService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenInspectionResponse.TokenStatus;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class TokenServiceTest {

    @Mock
    private AuthorizationService authorizationService;

    @Mock
    private UserRepository userRepository;

    @Mock
    private SessionService sessionService;

    @Mock
    private UserService userService;

    private JWTUtil jwtUtil;
    private String secret;

    @Mock
    private SecurityContext securityContext;

    private TokenService tokenService;

    private static final long testTokenExpiration = 1000L * 60 * 60;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @BeforeEach
    public void setUp() {
        SecurityContextHolder.setContext(securityContext);
        secret = generate256Base64Secret();
        jwtUtil = new JWTUtil(secret, true);
        tokenService = new TokenService(authorizationService, userRepository, 1000L * 60 * 60, jwtUtil, sessionService, userService);
    }

    @Test
    public void testInspectToken_withValidToken() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);
        System.out.println(token);
        inputMap.put("token", token);

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(any(String.class), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertNull(response.get("message"));
        assertTrue((Boolean) response.get("active"));
        assertEquals(user.getSubject(), response.get("sub"));
        assertEquals(user.getPrivilegeNameSet(), response.get("privileges"));
    }

    /**
     * ALS-12756: the gateway authorizes every resource request through this endpoint, so a token from a session the user has already logged
     * out of must be reported inactive here too — not just on PSAMA's own endpoints.
     */
    @Test
    public void testInspectToken_rejectsTokenIssuedBeforeTheCurrentSession() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());
        String token = jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, user.getSubject(), testTokenExpiration);
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", token);

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(eq(user.getSubject()), any())).thenReturn(false);

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertFalse((Boolean) response.get("active"));
        assertEquals("Your session has expired. Please log in again.", response.get("message"));
    }

    @Test
    public void testInspectToken_includesAuthorizationDenialReason() {
        Application application = createTestApplication();
        User user = createTestUser();
        application.setPrivileges(user.getTotalPrivilege());
        configureApplicationSecurityContext(application);

        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());
        String token = jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, user.getSubject(), testTokenExpiration);
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", token);
        inputMap.put("request", Map.of("Target Service", "/hpds/auth/query/sync"));

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(any(String.class), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(false, Set.of(), null, Optional.of("User has no consents on file.")));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertFalse((Boolean) response.get("active"));
        assertEquals("User has no consents on file.", response.get("message"));
    }

    @Test
    public void testInspectToken_neverReturnsQuery() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());
        String token = jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, user.getSubject(), testTokenExpiration);
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", token);
        inputMap.put("request", Map.of("Target Service", "/hpds/auth/query/sync", "Query", Map.of("secret", "value")));

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(any(String.class), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertFalse(response.containsKey("query"));
    }

    @Test
    public void testInspectToken_applicationWithoutPrivilegesStillRequiresAccessRuleEvaluation() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);
        User user = createTestUser();
        Map<String, Object> claims = Map.of("sub", user.getSubject());
        String token = jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, user.getSubject(), testTokenExpiration);
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", token);
        inputMap.put("request", Map.of("Target Service", "/hpds/auth/query/sync"));
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(any(String.class), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(false, Set.of(), null, Optional.of("No access rule grants this request.")));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertFalse((Boolean) response.get("active"));
        assertEquals("No access rule grants this request.", response.get("message"));
        verify(authorizationService).isAuthorized(application, Map.of("Target Service", "/hpds/auth/query/sync"), user, false);
    }

    @Test
    public void testInspectToken_withNullToken() {
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", null);

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("Token not found", response.get("message"));
    }

    // an open-access session token sent as a bearer by mistake is refused, and neither form of it reaches a log line
    @Test
    public void testInspectToken_sessionTokenIsRejectedAndNeverLogged() {
        String sessionToken = OpenSessionFixtures.enabledService(Clock.systemUTC()).issue().token();
        String jwt = sessionToken.substring(ApiKeyService.OPEN_SESSION_KEY_PREFIX.length());
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level previousLevel = root.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.ALL);
        try {
            for (String presented : List.of(sessionToken, jwt)) {
                Map<String, Object> inputMap = new HashMap<>();
                inputMap.put("token", presented);
                assertFalse((Boolean) tokenService.inspectToken(inputMap).get("active"));
            }
        } finally {
            root.detachAppender(appender);
            root.setLevel(previousLevel);
        }

        assertFalse(appender.list.isEmpty());
        String signature = jwt.substring(jwt.lastIndexOf('.') + 1);
        for (ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage().contains(signature), event.getFormattedMessage());
        }
    }

    @Test
    public void testInspectToken_withEmptyToken() {
        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("token", "");

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("Token not found", response.get("message"));
    }

    @Test
    public void testInspectToken_withUserPrincipal() {
        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);
        inputMap.put("token", token);

        configureUserSecurityContext(user);

        assertThrows(RuntimeException.class, () -> {
            Map<String, Object> tokenInspection = tokenService.inspectToken(inputMap);
            assertNotNull(tokenInspection.get("message"));
        });
    }


    @Test
    public void testInspectToken_withValidToken_withNoAssociatedUser() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);
        System.out.println(token);
        inputMap.put("token", token);

        when(userRepository.findBySubject(user.getSubject())).thenReturn(null);

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("user doesn't exist", response.get("message"));
        assertEquals(TokenStatus.SIGNED, response.get("tokenStatus"));
    }

    @Test
    public void testInspectToken_reportsAnExpiredTokenApartFromAForgedOne() {
        String expired = Jwts.builder().subject("expired-subject").issuedAt(new Date(System.currentTimeMillis() - 120_000))
            .expiration(new Date(System.currentTimeMillis() - 60_000))
            .signWith(Keys.hmacShaKeyFor(new String(Base64.getDecoder().decode(secret)).getBytes(StandardCharsets.UTF_8))).compact();
        String forged = new JWTUtil(generate256Base64Secret(), true)
            .createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", new HashMap<>(), "forged-subject", testTokenExpiration);

        Map<String, Object> expiredInput = new HashMap<>(Map.of("token", expired));
        Map<String, Object> forgedInput = new HashMap<>(Map.of("token", forged));
        Map<String, Object> expiredResponse = tokenService.inspectToken(expiredInput);
        Map<String, Object> forgedResponse = tokenService.inspectToken(forgedInput);

        assertEquals(false, expiredResponse.get("active"));
        assertEquals(TokenStatus.EXPIRED, expiredResponse.get("tokenStatus"));
        assertNull(expiredResponse.get("sub"));
        assertEquals(false, forgedResponse.get("active"));
        assertEquals(TokenStatus.INVALID, forgedResponse.get("tokenStatus"));
    }

    @Test
    public void testInspectToken_withNoApplicationInSecurityContext() {
        configureApplicationSecurityContext(null);

        User user = createTestUser();
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);
        System.out.println(token);
        inputMap.put("token", token);

        assertThrows(NullPointerException.class, () -> {
            tokenService.inspectToken(inputMap);
        });
    }

    /*
     * TODO: Investigate if this is a scenario we should be stopping. This test is successful, but the user has no token associated with it.
     * The code should at least verify hat the user has the token associated with it that is being sent
     */
    @Test
    public void testLongTermInspectToken() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", claims, AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(),
            testTokenExpiration
        );
        user.setToken(token);

        inputMap.put("token", token);
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertNull(response.get("message"));
        assertTrue((Boolean) response.get("active"));
        assertEquals(AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(), response.get("sub"));
        assertEquals(user.getPrivilegeNameSet(), response.get("privileges"));
    }

    @Test
    public void testLongTermInspectToken_withUserTokenCompromised() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        // Application Long term token
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", claims, AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(),
            testTokenExpiration
        );

        String userToken = jwtUtil.createJwtToken(
            "whatever1", // Different id
            "edu.harvard.hms.dbmi.psama", claims, AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(),
            testTokenExpiration
        );
        user.setToken(userToken);

        // User privileges should be a subset of the application's privileges
        application.setPrivileges(user.getTotalPrivilege());
        inputMap.put("token", token);
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("Cannot find matched long term token, your token might have been refreshed.", response.get("message"));
    }

    @Test
    public void testLongTermInspectToken_withUserRolesNull() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        // Application Long term token
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", claims, AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(),
            testTokenExpiration
        );
        user.setToken(token);

        // User privileges should be a subset of the application's privileges
        application.setPrivileges(user.getTotalPrivilege());
        user.setRoles(null);
        inputMap.put("token", token);
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("User doesn't have enough privileges.", response.get("message"));
    }

    @Test
    public void testLongTermInspectToken_withUserTokenCompromised_() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        Map<String, Object> inputMap = new HashMap<>();
        // Application Long term token
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", claims, AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + claims.get("sub").toString(),
            testTokenExpiration
        );

        user.setToken(token);

        // User privileges should be a subset of the application's privileges
        application.setPrivileges(user.getTotalPrivilege());
        user.setRoles(null);
        inputMap.put("token", token);
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);

        Map<String, Object> response = tokenService.inspectToken(inputMap);
        assertEquals("User doesn't have enough privileges.", response.get("message"));
    }

    @Test
    public void testRefreshToken_isExpired() throws InterruptedException {
        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        // Application Long term token
        String token = jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), 1);

        // Ensure the token expires so the unit test never fails.
        Thread.sleep(1);

        String authorizationHeader = "Bearer " + token;
        RefreshToken response = tokenService.refreshToken(authorizationHeader);
        assertTrue(response instanceof InvalidRefreshToken);
        assertEquals("Cannot parse original token.", ((InvalidRefreshToken) response).error());
    }

    @Test
    public void testRefreshToken() throws InterruptedException {
        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        // Application Long term token
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);

        // User privileges should be a subset of the application's privileges
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(any(String.class), any())).thenReturn(true);

        String authorizationHeader = "Bearer " + token;
        RefreshToken response = tokenService.refreshToken(authorizationHeader);
        assertTrue(response instanceof ValidRefreshToken);
        assertNotNull(((ValidRefreshToken) response).token());
        assertNotNull(((ValidRefreshToken) response).expirationDate());
    }

    @Test
    public void testRefreshToken_whereUserNotExists() {
        User user = createTestUser();
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        // Application Long term token
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);

        when(userRepository.findBySubject(user.getSubject())).thenReturn(null);

        String authorizationHeader = "Bearer " + token;
        RefreshToken refreshToken = tokenService.refreshToken(authorizationHeader);
        assertTrue(refreshToken instanceof InvalidRefreshToken);
        assertEquals("User doesn't exist anymore.", ((InvalidRefreshToken) refreshToken).error());
    }

    @Test
    public void testRefreshToken_whereUserNotActive() {
        User user = createTestUser();
        user.setActive(false);
        user.setSubject(user.getSubject());
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", user.getSubject());

        // Application Long term token
        String token =
            jwtUtil.createJwtToken("whatever", "edu.harvard.hms.dbmi.psama", claims, claims.get("sub").toString(), testTokenExpiration);

        // User privileges should be a subset of the application's privileges
        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);

        String authorizationHeader = "Bearer " + token;
        RefreshToken refreshToken = tokenService.refreshToken(authorizationHeader);
        assertTrue(refreshToken instanceof InvalidRefreshToken);
        assertEquals("User has been deactivated.", ((InvalidRefreshToken) refreshToken).error());
    }

    /**
     * Pins today's behavior, not an endorsed one: a deactivated user's session token still passes introspection while it is younger than
     * half its lifetime, because {@code inspectToken} never reads {@code User.isActive()}. The gateway calls introspection on every
     * request, so deactivation does not cut gateway access in this window. Whether introspection should honor {@code active=false} is
     * pending a decision; changing the behavior means changing this test on purpose.
     */
    @Test
    public void deactivatedUserIntrospectionIsPinned_sessionTokenBeforeHalfLifeStaysActive() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setActive(false);
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", new HashMap<>(Map.of("sub", user.getSubject())), user.getSubject(),
            testTokenExpiration
        );
        Map<String, Object> inputMap = new HashMap<>(Map.of("token", token));

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(eq(user.getSubject()), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertTrue((Boolean) response.get("active"));
        assertEquals(false, response.get("tokenRefreshed"));
        assertNull(response.get("message"));
    }

    /**
     * Pins today's behavior: once a deactivated user's session token passes half its lifetime, introspection tries to refresh it, and the
     * refresh is the only path that reads {@code User.isActive()}, so the token is reported inactive. This is the one place introspection
     * cuts off a deactivated user, and it happens by way of the refresh rather than a direct check.
     */
    @Test
    public void deactivatedUserIntrospectionIsPinned_sessionTokenPastHalfLifeIsRejectedByRefresh() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setActive(false);
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", new HashMap<>(Map.of("sub", user.getSubject())), user.getSubject(),
            testTokenExpiration / 4
        );
        Map<String, Object> inputMap = new HashMap<>(Map.of("token", token));

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(sessionService.isTokenValidForCurrentSession(eq(user.getSubject()), any())).thenReturn(true);
        when(authorizationService.isAuthorized(any(), any(), any(), anyBoolean()))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertFalse((Boolean) response.get("active"));
        assertEquals("User has been deactivated.", response.get("message"));
        assertNull(response.get("tokenRefreshed"));
    }

    /**
     * Pins today's behavior, not an endorsed one: a deactivated user's long-term token passes introspection until it expires or is
     * replaced, because long-term tokens skip the refresh branch and {@code inspectToken} never reads {@code User.isActive()}. Whether
     * introspection should honor {@code active=false} is pending a decision; changing the behavior means changing this test on purpose.
     */
    @Test
    public void deactivatedUserIntrospectionIsPinned_longTermTokenStaysActive() {
        Application application = createTestApplication();
        configureApplicationSecurityContext(application);

        User user = createTestUser();
        user.setActive(false);
        String longTermSubject = AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + user.getSubject();
        String token = jwtUtil.createJwtToken(
            "whatever", "edu.harvard.hms.dbmi.psama", new HashMap<>(Map.of("sub", longTermSubject)), longTermSubject,
            testTokenExpiration / 4
        );
        user.setToken(token);
        Map<String, Object> inputMap = new HashMap<>(Map.of("token", token));

        when(userRepository.findBySubject(user.getSubject())).thenReturn(user);
        when(authorizationService.isAuthorized(any(), any(), any(), eq(true)))
            .thenReturn(new EvaluateAccessRuleResult(true, Set.of(), "test-rule"));

        Map<String, Object> response = tokenService.inspectToken(inputMap);

        assertTrue((Boolean) response.get("active"));
        assertNull(response.get("message"));
    }

    private User createTestUser() {
        User user = new User();
        user.setUuid(UUID.randomUUID());
        user.setRoles(Collections.singleton(createTestRole()));
        user.setSubject("TEST_SUBJECT");
        user.setEmail("test@email.com");
        user.setAcceptedTOS(new Date());
        user.setActive(true);

        return user;
    }

    private Role createTestRole() {
        Role role = new Role();
        role.setName(AuthNaming.AuthRoleNaming.ADMIN);
        role.setUuid(UUID.randomUUID());
        role.setPrivileges(Collections.singleton(createTestPrivilege()));
        return role;
    }

    private Privilege createTestPrivilege() {
        Privilege privilege = new Privilege();
        privilege.setName("TEST_PRIVILEGE");
        privilege.setUuid(UUID.randomUUID());
        return privilege;
    }

    private Application createTestApplication() {
        Application application = new Application();
        application.setUuid(UUID.randomUUID());
        application.setName("TEST_APPLICATION");
        application.setToken(createValidApplicationTestToken(application));
        application.setPrivileges(new HashSet<>());
        return application;
    }

    private void configureUserSecurityContext(User user) {
        CustomUserDetails customUserDetails = new CustomUserDetails(user);
        // configure security context
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(customUserDetails, null, customUserDetails.getAuthorities());
        when(securityContext.getAuthentication()).thenReturn(authentication);
    }

    private void configureApplicationSecurityContext(Application application) {
        CustomApplicationDetails customApplicationDetails = new CustomApplicationDetails(application);
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(customApplicationDetails, null, customApplicationDetails.getAuthorities());
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(mock(jakarta.servlet.http.HttpServletRequest.class)));
        when(securityContext.getAuthentication()).thenReturn(authentication);
    }

    private String createValidApplicationTestToken(Application application) {
        return this.jwtUtil.createJwtToken(
            null, null, new HashMap<>(Map.of("user_id", AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|" + application.getName())),
            AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX + "|" + application.getUuid().toString(), 365L * 1000 * 60 * 60 * 24
        );
    }

    /**
     * Do not use this method in production code. This is only for testing purposes.
     *
     * @return a 256-bit base64 encoded secret
     */
    private String generate256Base64Secret() {
        SecureRandom random = new SecureRandom();
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        return Base64.getEncoder().encodeToString(secret);
    }
}
