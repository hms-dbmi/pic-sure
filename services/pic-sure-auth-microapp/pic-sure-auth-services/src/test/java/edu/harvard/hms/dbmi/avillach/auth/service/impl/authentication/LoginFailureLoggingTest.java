package edu.harvard.hms.dbmi.avillach.auth.service.impl.authentication;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.hms.dbmi.avillach.auth.exceptions.NotAuthorizedException;
import edu.harvard.hms.dbmi.avillach.auth.repository.ConnectionRepository;
import edu.harvard.hms.dbmi.avillach.auth.repository.UserRepository;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.BasicMailService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.CacheEvictionService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.ConnectionWebService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.OauthUserMatchingService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.RoleService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.UserService;
import edu.harvard.hms.dbmi.avillach.auth.utils.FenceMappingUtility;
import edu.harvard.hms.dbmi.avillach.auth.utils.RestClientUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Feeds every failure branch of the Okta, AIM-AHEAD, Gen3 FENCE and Auth0 login flows a response full of marker credentials and checks that
 * none of them reaches a log line at any level. The no-credentials-in-logs extension catches the token shapes; these tests also catch the
 * opaque values, the authorization code and the refresh token, that no pattern can recognise.
 */
@ExtendWith(MockitoExtension.class)
class LoginFailureLoggingTest {

    private static final String ACCESS_TOKEN = fakeJwt("access-marker");
    private static final String ID_TOKEN = fakeJwt("id-marker");
    private static final String REFRESH_TOKEN = "refreshMarkerOpaqueValue0123456789";
    private static final String CODE = "codeMarker0123456789";
    private static final List<String> MARKERS = List.of(ACCESS_TOKEN, ID_TOKEN, REFRESH_TOKEN, CODE);

    private static final String TOKEN_RESPONSE_WITHOUT_ACCESS_TOKEN =
        "{\"id_token\":\"" + ID_TOKEN + "\",\"refresh_token\":\"" + REFRESH_TOKEN + "\",\"token_type\":\"Bearer\"}";
    private static final String ERROR_BODY_FULL_OF_MARKERS = "{\"error\":\"invalid_grant\",\"error_description\":\"code " + CODE
        + " already used\",\"id_token\":\"" + ID_TOKEN + "\",\"refresh_token\":\"" + REFRESH_TOKEN + "\"}";

    @Mock
    private RestClientUtil restClientUtil;
    @Mock
    private UserService userService;
    @Mock
    private RoleService roleService;
    @Mock
    private ConnectionWebService connectionWebService;
    @Mock
    private FenceMappingUtility fenceMappingUtility;
    @Mock
    private CacheEvictionService cacheEvictionService;
    @Mock
    private OauthUserMatchingService matchingService;
    @Mock
    private UserRepository userRepository;
    @Mock
    private BasicMailService basicMailService;
    @Mock
    private ConnectionRepository connectionRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SessionService sessionService = new SessionService(60_000, new ConcurrentMapCacheManager("sessions"), null);
    private Logger root;
    private Level rootLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void captureEveryLevel() {
        root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        rootLevel = root.getLevel();
        appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.ALL);
    }

    @AfterEach
    void restoreLogging() {
        root.detachAppender(appender);
        root.setLevel(rootLevel);
    }

    @Test
    void oktaTokenResponseWithoutAnAccessTokenLogsOnlyItsFieldNames() throws Exception {
        OktaAuthenticationService okta = new OktaAuthenticationService("okta.example.org", "client", "secret", restClientUtil);

        assertNull(okta.introspectToken(objectMapper.readTree(TOKEN_RESPONSE_WITHOUT_ACCESS_TOKEN)));

        assertTrue(logged("USER TOKEN DOES NOT HAVE ACCESS TOKEN ___ RESPONSE FIELDS [id_token, refresh_token, token_type]"));
        assertNoMarkerLogged();
    }

    @Test
    void oktaSuccessfulTokenExchangeDoesNotLogTheTokensAtDebug() {
        OktaAuthenticationService okta = new OktaAuthenticationService("okta.example.org", "client", "secret", restClientUtil);
        when(restClientUtil.retrievePostResponse(anyString(), any(HttpHeaders.class), anyString()))
            .thenReturn(ResponseEntity.ok(fullTokenResponse()));

        JsonNode response = okta.handleCodeTokenExchange("picsure.example.org", CODE);

        assertEquals(ACCESS_TOKEN, response.get("access_token").asText());
        assertNoMarkerLogged();
    }

    @Test
    void aimAheadLoginWithoutAnAccessTokenLogsNeitherTheCodeNorTheTokens() {
        AimAheadAuthenticationService aimAhead = new AimAheadAuthenticationService(
            userService, roleService, restClientUtil, true, "okta.example.org", "aim-ahead", "client", "secret", cacheEvictionService,
            sessionService
        );
        when(restClientUtil.retrievePostResponse(anyString(), any(HttpHeaders.class), anyString()))
            .thenReturn(ResponseEntity.ok(TOKEN_RESPONSE_WITHOUT_ACCESS_TOKEN));

        assertNull(aimAhead.authenticate(Map.of("code", CODE), "picsure.example.org"));

        assertTrue(logged("OKTA LOGIN ATTEMPT"));
        assertNoMarkerLogged();
    }

    @Test
    void fenceTokenResponseWithoutAnAccessTokenLogsOnlyItsFieldNames() {
        when(restClientUtil.retrievePostResponse(anyString(), anyFenceRequest())).thenReturn(ResponseEntity.ok(TOKEN_RESPONSE_WITHOUT_ACCESS_TOKEN));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertTrue(logged("access_token missing in token response, response fields: [id_token, refresh_token, token_type]"));
        assertNoMarkerLogged();
    }

    @Test
    void fenceTokenResponseWithABlankAccessTokenLogsOnlyItsFieldNames() {
        String blankAccessToken = "{\"access_token\":\" \",\"id_token\":\"" + ID_TOKEN + "\",\"refresh_token\":\"" + REFRESH_TOKEN + "\"}";
        when(restClientUtil.retrievePostResponse(anyString(), anyFenceRequest())).thenReturn(ResponseEntity.ok(blankAccessToken));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertNoMarkerLogged();
    }

    @Test
    void fenceTokenEndpointErrorStatusLogsOnlyTheOauthErrorCode() {
        when(restClientUtil.retrievePostResponse(anyString(), anyFenceRequest()))
            .thenReturn(ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ERROR_BODY_FULL_OF_MARKERS));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertTrue(logged("non-2xx from FENCE: status=400 BAD_REQUEST, error=invalid_grant"));
        assertNoMarkerLogged();
    }

    @Test
    void fenceTokenEndpointClientErrorLogsOnlyTheOauthErrorCode() {
        when(restClientUtil.retrievePostResponse(anyString(), anyFenceRequest())).thenThrow(clientError(ERROR_BODY_FULL_OF_MARKERS));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertTrue(logged("HttpClientErrorException: status=400 BAD_REQUEST, error=invalid_grant"));
        assertNoMarkerLogged();
    }

    @Test
    void fenceUserProfileErrorStatusLogsOnlyTheOauthErrorCode() {
        stubFenceTokenSuccess();
        when(restClientUtil.retrieveGetResponseWithRequestConfiguration(anyString(), any(HttpHeaders.class), anyInt()))
            .thenReturn(ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ERROR_BODY_FULL_OF_MARKERS));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertNoMarkerLogged();
    }

    @Test
    void fenceUserProfileClientErrorLogsOnlyTheOauthErrorCode() {
        stubFenceTokenSuccess();
        when(restClientUtil.retrieveGetResponseWithRequestConfiguration(anyString(), any(HttpHeaders.class), anyInt()))
            .thenThrow(clientError(ERROR_BODY_FULL_OF_MARKERS));

        assertThrows(NotAuthorizedException.class, () -> fence().authenticate(fenceRequest(), "picsure.example.org"));

        assertNoMarkerLogged();
    }

    @Test
    void auth0UserInfoWithoutAUserIdLogsOnlyItsFieldNames() {
        when(restClientUtil.retrieveGetResponseWithRequestConfiguration(anyString(), any(HttpHeaders.class), anyInt()))
            .thenReturn(ResponseEntity.ok(userInfoFullOfMarkers(false)));

        assertThrows(NotAuthorizedException.class, () -> auth0().authenticate(auth0Request(), "picsure.example.org"));

        assertTrue(logged("cannot find user_id by retrieveUserInfo(), response fields: [email, access_token, id_token]"));
        assertNoMarkerLogged();
    }

    @Test
    void auth0UserInfoWithoutAConnectionLogsOnlyItsFieldNames() {
        when(restClientUtil.retrieveGetResponseWithRequestConfiguration(anyString(), any(HttpHeaders.class), anyInt()))
            .thenReturn(ResponseEntity.ok(userInfoFullOfMarkers(true)));

        assertThrows(NotAuthorizedException.class, () -> auth0().authenticate(auth0Request(), "picsure.example.org"));

        assertTrue(logged("cannot find connection_id by retrieveUserInfo(), response fields: [user_id, email, access_token, id_token]"));
        assertNoMarkerLogged();
    }

    private static String fakeJwt(String subject) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(subject.getBytes(StandardCharsets.UTF_8));
    }

    private FENCEAuthenticationService fence() {
        return new FENCEAuthenticationService(
            userService, connectionWebService, restClientUtil, true, "https://fence.example.org", "client", "secret", fenceMappingUtility,
            cacheEvictionService, sessionService
        );
    }

    private Auth0AuthenticationService auth0() {
        return new Auth0AuthenticationService(
            matchingService, userRepository, basicMailService, userService, connectionRepository, restClientUtil, true, false,
            "https://auth0.example.org", cacheEvictionService, sessionService
        );
    }

    private static Map<String, String> fenceRequest() {
        return new HashMap<>(Map.of("code", CODE));
    }

    private static Map<String, String> auth0Request() {
        return new HashMap<>(Map.of("access_token", ACCESS_TOKEN, "redirectURI", "https://picsure.example.org"));
    }

    private void stubFenceTokenSuccess() {
        when(restClientUtil.retrievePostResponse(anyString(), anyFenceRequest())).thenReturn(ResponseEntity.ok(fullTokenResponse()));
    }

    @SuppressWarnings("unchecked")
    private static HttpEntity<org.springframework.util.MultiValueMap<String, String>> anyFenceRequest() {
        return any(HttpEntity.class);
    }

    private static String fullTokenResponse() {
        return "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"id_token\":\"" + ID_TOKEN + "\",\"refresh_token\":\"" + REFRESH_TOKEN
            + "\",\"token_type\":\"Bearer\"}";
    }

    private static String userInfoFullOfMarkers(boolean withUserId) {
        String userId = withUserId ? "\"user_id\":\"auth0|subject\"," : "";
        return "{" + userId + "\"email\":\"researcher@example.org\",\"access_token\":\"" + ACCESS_TOKEN + "\",\"id_token\":\"" + ID_TOKEN
            + "\"}";
    }

    private static HttpClientErrorException clientError(String body) {
        return HttpClientErrorException.create(
            HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8
        );
    }

    private boolean logged(String fragment) {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).anyMatch(message -> message.contains(fragment));
    }

    private void assertNoMarkerLogged() {
        assertFalse(appender.list.isEmpty(), "the flow under test logged nothing, so the check would pass vacuously");
        for (ILoggingEvent event : appender.list) {
            String text = event.getFormattedMessage() + throwableText(event.getThrowableProxy());
            for (String marker : MARKERS) {
                assertFalse(text.contains(marker), event.getLoggerName() + " logged a marker credential at " + event.getLevel());
            }
        }
    }

    private static String throwableText(IThrowableProxy proxy) {
        StringBuilder text = new StringBuilder();
        for (IThrowableProxy current = proxy; current != null; current = current.getCause()) {
            text.append(' ').append(current.getMessage());
        }
        return text.toString();
    }
}
