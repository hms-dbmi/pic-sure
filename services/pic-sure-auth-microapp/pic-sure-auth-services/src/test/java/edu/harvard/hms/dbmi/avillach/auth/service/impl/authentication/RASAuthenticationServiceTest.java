package edu.harvard.hms.dbmi.avillach.auth.service.impl.authentication;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.auth.entity.Connection;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.entity.UserClaims;
import edu.harvard.hms.dbmi.avillach.auth.model.ras.Passport;
import edu.harvard.hms.dbmi.avillach.auth.model.ras.RasDbgapPermission;
import edu.harvard.hms.dbmi.avillach.auth.repository.UserRepository;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.*;
import edu.harvard.hms.dbmi.avillach.auth.utils.RestClientUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ContextConfiguration;

import java.nio.charset.StandardCharsets;
import java.util.*;

import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ContextConfiguration(
    classes = {RASAuthenticationServiceTest.SessionConfiguration.class, RASPassPortService.class, RASAuthenticationService.class,
        ApplicationContext.class}
)
public class RASAuthenticationServiceTest {

    @TestConfiguration
    static class SessionConfiguration {
        @Bean
        SessionService sessionService() {
            return new SessionService(8 * 60 * 60 * 1000, new ConcurrentMapCacheManager("sessions"), null);
        }
    }

    @MockBean
    private UserService userService;
    @MockBean
    private RestClientUtil restClientUtil;
    @MockBean
    private ConnectionWebService connectionService;
    @MockBean
    private CacheEvictionService cacheEvictionService;
    @MockBean
    private UserRepository userRepository;
    @MockBean
    private ApplicationContext applicationContext;
    @MockBean
    private LoggingClient loggingClient;

    private RASPassPortService rasPassPortService;
    private RASAuthenticationService rasAuthenticationService;
    private ch.qos.logback.classic.Logger rasAuthenticationLogger;
    private Level originalLogLevel;
    private ListAppender<ILoggingEvent> logAppender;

    private final String testAccessToken = "someRandomAccessToken";
    private final String code = "123123123";
    private static final String TEST_SUBJECT = "okta-ras|accepted-subject";
    private static final String EXAMPLE_PASSPORT_TXN = "TluRuQW/fVk=.fabd97d17d4c88ab";
    private final String testDomain = "https://testdomain.com";
    private Map<String, String> authRequest;
    private final String exampleRasPassport =
        "eyJ0eXAiOiJKV1QiLCJhbGciOiJSUzI1NiIsImtpZCI6ImRlZmF1bHRfc3NsX2tleSJ9.ew0KInN1YiI6IjJLRWthUC1SeDJGdkJCOExRVjRucjVmZXlySG4yNXEwV3hVd1kxVDIwMnMiLA0KImp0aSI6ImNiZDFjMzkyLTk0YjYtNDc2Yi1iYjA5LTk2MWY4MTM3MmE2NCIsDQoic2NvcGUiOiJvcGVuaWQgZ2E0Z2hfcGFzc3BvcnRfdjEiLA0KInR4biI6IlRsdVJ1UVcvZlZrPS5mYWJkOTdkMTdkNGM4OGFiIiwNCiJpc3MiOiAiaHR0cHM6Ly9zdHNzdGcubmloLmdvdiIsIAoiaWF0IjogMTYyMDIxMDM2MiwKImV4cCI6IDE2MjAyNTM1NjIsCiJnYTRnaF9wYXNzcG9ydF92MSIgOiBbImV3MEtJQ0FpZEhsd0lqb2dJa3BYVkNJc0RRb2dJQ0poYkdjaU9pQWlVbE15TlRZaUxBMEtJQ0FpYTJsa0lqb2dJbVJsWm1GMWJIUmZjM05zWDJ0bGVTSU5DbjAuZXcwS0lDQWlhWE56SWpvZ0ltaDBkSEJ6T2k4dmMzUnpjM1JuTG01cGFDNW5iM1lpTEEwS0lDQWljM1ZpSWpvZ0lqSkxSV3RoVUMxU2VESkdka0pDT0V4UlZqUnVjalZtWlhseVNHNHlOWEV3VjNoVmQxa3hWREl3TW5NaUxDQU5DaUFnSW1saGRDSTZJREUyTWpBeU1UQXpOaklzRFFvZ0lDSmxlSEFpT2lBeE5qSXdNalV6TlRZeUxBMEtJQ0FpYzJOdmNHVWlPaUFpYjNCbGJtbGtJR2RoTkdkb1gzQmhjM053YjNKMFgzWXhJaXdOQ2lBZ0ltcDBhU0k2SUNJNU56UTNPV0UzTXkwMFltSmxMVFJoWVdVdE9HWTFNUzAxTldVNU9UQTBZalJqT1RnaUxBMEtJQ0FpZEhodUlqb2dJbFJzZFZKMVVWY3ZabFpyUFM1bVlXSmtPVGRrTVRka05HTTRPR0ZpSWl3TkNpQWdJbWRoTkdkb1gzWnBjMkZmZGpFaU9pQjdJQTBLSUNBZ0lDQWlkSGx3WlNJNklDSm9kSFJ3Y3pvdkwzSmhjeTV1YVdndVoyOTJMM1pwYzJGekwzWXhMakVpTENBTkNpQWdJQ0FnSW1GemMyVnlkR1ZrSWpvZ01UWXlNREl4TURNMk1pd05DaUFnSUNBZ0luWmhiSFZsSWpvZ0ltaDBkSEJ6T2k4dmMzUnpjM1JuTG01cGFDNW5iM1l2Y0dGemMzQnZjblF2WkdKbllYQXZkakV1TVNJc0RRb2dJQ0FnSUNKemIzVnlZMlVpT2lBaWFIUjBjSE02THk5dVkySnBMbTVzYlM1dWFXZ3VaMjkyTDJkaGNDSXNEUW9nSUNBZ0lDSmllU0k2SUNKa1lXTWlmU3dOQ2lBZ0lDQWdJbkpoYzE5a1ltZGhjRjl3WlhKdGFYTnphVzl1Y3lJNklGc05DaUFnSUNBZ0lDQWdJQTBLZXcwS0ltTnZibk5sYm5SZmJtRnRaU0k2SWtkbGJtVnlZV3dnVW1WelpXRnlZMmdnVlhObElpd0pEUW9pY0doelgybGtJam9pY0doek1EQXdNREEySWl3TkNpSjJaWEp6YVc5dUlqb2lkakVpTEEwS0luQmhjblJwWTJsd1lXNTBYM05sZENJNkluQXhJaXdKQ1EwS0ltTnZibk5sYm5SZlozSnZkWEFpT2lKak1TSXNEUW9pY205c1pTSTZJbkJwSWl3TkNpSmxlSEJwY21GMGFXOXVJam94TmpReE1ERXpNakF3RFFwOUxBMEtldzBLSW1OdmJuTmxiblJmYm1GdFpTSTZJa1Y0WTJoaGJtZGxJRUZ5WldFaUxBa05DaUp3YUhOZmFXUWlPaUp3YUhNd01EQXpNREFpTEEwS0luWmxjbk5wYjI0aU9pSjJNU0lzRFFvaWNHRnlkR2xqYVhCaGJuUmZjMlYwSWpvaWNERWlMQWtKRFFvaVkyOXVjMlZ1ZEY5bmNtOTFjQ0k2SW1NNU9Ua2lMQTBLSW5KdmJHVWlPaUp3YVNJc0RRb2laWGh3YVhKaGRHbHZiaUk2TVRZME1UQXhNekl3TUFrTkNuME5DaUFnSUNBZ1hTQU5DbjAuTnpSOEtzZTJOOUtFOXhvLUo4dXdUaWxzUG9pYXhNWGlGR0prY0JOYTMtOGt1ZEh3MFd6U0xDM3Z3Qk4yZ3Z0RUtMZ2ZBeVpVUDZrc0ktRzlOV0NIU3Z2RG4tbFNhbjVtV1dfWEhrRVdGWGd3RXotWlNNalBvV0Vndlk1bHhSWEhxR1lhWmQ5U2puTjdsTFpUbHNQLU9pbFUxcUNyQ205YzVfcTh1YWJyZ3o0OW5PWFRGZEpKblpPT1ZzUmtkU0NjVnlHczRlbUxNSjdDdVd2ckU2RkR2Ri1QTUpGNlhHYnN3R1pjVFRPM3h0MjR6Tk1wbm5RUEVzNXQ3Tk1LZjhucEJ3czNvd0FKcklTRkExYTNmUWtJZU83dFRUUGVSX1FRVUlxYzFJRW5JdlotMGdsNE5ETEZRSjJTTS1KdUtvSWdnQWt3NVNGWDNhSk9WNC12b2JZbXhBIl0NCn0.sJwAZeR8cYyF-BCluC9fmiQAi14L7hC3DB4MoFQNNdoakUBujPZ-NlpfP2rBgJQ3CGcxsF95Vdczm6Yk4TKa68eXkKjkswjsSSQg0qErgFhN2jis9KMxnMfmfPNUfb0lioHtD-_oghRkd9239oUwLR06KB5Ux3mD4Pc0ZPbJxJcPmyP9DZ8WEHmAFIJpcoayHwJDr1jt-GbqUtaTCs1VQ9Habh8Z8fvwrlvQNj744m5eq6141bD0G15KgvbyYf9L4_PYNgMjTyUx9EGyetrxQ4XmOpDF_ZbFEhZliy80qfO2HGQzSId-dKXCvPI_SUWcCVeJqPwmXTirTt9qJ63ypw";

    @BeforeEach
    public void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        this.rasPassPortService = spy(new RASPassPortService(restClientUtil, userService, "", cacheEvictionService, null));
        doReturn(false).when(rasPassPortService).isExpired(any());

        rasAuthenticationService = new RASAuthenticationService(
            userService, restClientUtil, true, "test.com", "", "", "", "https://stsstg.nih.gov", rasPassPortService, connectionService,
            cacheEvictionService, new SessionService(8 * 60 * 60 * 1000, new ConcurrentMapCacheManager("sessions"), null)
        );

        Connection rasConnection = new Connection();
        rasConnection.setSubPrefix("okta-ras|");
        rasConnection.setUuid(UUID.randomUUID());
        rasConnection.setId("okta-ras");
        rasConnection.setLabel("RAS");
        rasAuthenticationService.setRasConnection(rasConnection);

        authRequest = new HashMap<>();
        authRequest.put("code", code);
        authRequest.put("redirectURI", testDomain);

        rasAuthenticationLogger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RASAuthenticationService.class);
        originalLogLevel = rasAuthenticationLogger.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        rasAuthenticationLogger.addAppender(logAppender);
    }

    @AfterEach
    public void tearDown() {
        rasAuthenticationLogger.detachAppender(logAppender);
        rasAuthenticationLogger.setLevel(originalLogLevel);
    }

    @Test
    public void testAuthorizationCodeFlow_Successful() {
        String data = "{\"access_token\":\"" + testAccessToken + "\", \"active\":true, \"id_token\":\"SomeRandomToken\"}";
        String payload = "token_type_hint=access_token&token=" + testAccessToken;
        String redirectUri = "https://" + testDomain + "/login/loading";
        String queryString = "grant_type=authorization_code" + "&code=" + code + "&redirect_uri=" + redirectUri;
        String introspectionResponse = "{\"active\":true,\"client_id\":\"test_client_id\",\"user_mapping_id\":\"mapping-123\","
            + "\"sub\":\"example_email@test.com\",\"userid\":\"test_userid\",\"preferred_username\":\"testuser\","
            + "\"email\":\"okta_email@test.com\",\"firstName\":\"Test\",\"lastName\":\"User\",\"passport_jwt_v11\":\"" + exampleRasPassport
            + "\"}";

        // token exchange
        when(restClientUtil.retrievePostResponse(anyString(), any(), eq(queryString))).thenReturn(ResponseEntity.ok(data));
        // introspect
        when(restClientUtil.retrievePostResponse(anyString(), any(), eq(payload))).thenReturn(ResponseEntity.ok(introspectionResponse));
        doNothing().when(cacheEvictionService).evictCache(any(User.class));

        User user = createTestUser();
        user.setSubject("okta-ras|adfadfaf");
        when(userService.createRasUser(any(), any())).thenReturn(Optional.of(user));
        when(userService.ensureBaselineRoles(any(User.class))).thenReturn(user);
        when(userService.updateUserConsents(any(), any())).thenReturn(user);

        ArgumentCaptor<UserClaims> claimsCaptor = ArgumentCaptor.forClass(UserClaims.class);
        when(userService.getUserProfileResponse(claimsCaptor.capture())).thenReturn(new HashMap<>());

        HashMap<String, String> authenticate = rasAuthenticationService.authenticate(authRequest, testDomain);
        assertNotNull(authenticate);

        UserClaims capturedClaims = claimsCaptor.getValue();
        assertEquals("test_userid", capturedClaims.getUserid());
        assertEquals("testuser", capturedClaims.getPreferred_username());
        assertEquals("test@email.com", capturedClaims.getEmail());
        assertEquals("RAS", capturedClaims.getIdp());
        assertEquals("https://ncbi.nlm.nih.gov/gap", capturedClaims.getUser_permission_group());
        assertEquals("mapping-123", capturedClaims.getUser_mapping_id());
        assertEquals("mapping-123", capturedClaims.toHashMap().get("user_mapping_id"));

        ArgumentCaptor<JsonNode> userDataCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(userService).createRasUser(userDataCaptor.capture(), any(Connection.class));
        assertTrue(userDataCaptor.getValue().get("active").asBoolean());
        assertEquals("mapping-123", userDataCaptor.getValue().get("user_mapping_id").asText());
        assertEquals("test_userid", userDataCaptor.getValue().get("userid").asText());

        verify(restClientUtil, never()).retrieveGetResponse(anyString(), any(HttpHeaders.class));
    }

    @Test
    public void testAuthorizationCodeFlow_InactiveTokenRejectsBeforeLoadingUser() {
        mockTokenAndIntrospectionResponses("{\"active\":false}");

        HashMap<String, String> authenticate = rasAuthenticationService.authenticate(authRequest, testDomain);

        assertNull(authenticate);
        verifyNoInteractions(userService);
        verify(restClientUtil, never()).retrieveGetResponse(anyString(), any(HttpHeaders.class));
        assertTrue(hasLogMessage("LOGIN FAILED ___ OKTA ACCESS TOKEN IS INACTIVE"));
    }

    @Test
    public void testAuthorizationCodeFlow_MissingActiveClaimRejectsBeforeLoadingUser() {
        mockTokenAndIntrospectionResponses("{\"client_id\":\"test_client_id\"}");

        HashMap<String, String> authenticate = rasAuthenticationService.authenticate(authRequest, testDomain);

        assertNull(authenticate);
        verifyNoInteractions(userService);
        verify(restClientUtil, never()).retrieveGetResponse(anyString(), any(HttpHeaders.class));
        assertTrue(hasLogMessage("LOGIN FAILED ___ OKTA INTROSPECTION RESPONSE IS MISSING ACTIVE CLAIM"));
    }

    @Test
    public void testUpdateUserRoles_withEmptyDBGapPermissions() throws JsonProcessingException {
        String introspectionResponse =
            "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\",\"passport_jwt_v11\":\""
                + exampleRasPassport + "\"}";
        JsonNode introspectionResponseParsed = new ObjectMapper().readTree(introspectionResponse);
        User user = createTestUser();
        Optional<Passport> passport = this.rasPassPortService.extractPassport(introspectionResponseParsed);
        assertTrue(passport.isPresent());

        Set<RasDbgapPermission> dbgapPermissions = new HashSet<>();

        when(rasPassPortService.ga4ghPassportToRasDbgapPermissions(any())).thenReturn(dbgapPermissions);
        when(userService.ensureBaselineRoles(any(User.class))).thenReturn(user);
        when(userService.updateUserConsents(any(), any())).thenReturn(user);

        user = this.rasAuthenticationService.updateRasUserRoles(code, user, passport.get());
        assertNotNull(user);

        // We are verifying that we attempt to update a users roles even if no dbgap roles are present.
        verify(userService, times(1)).ensureBaselineRoles(user);
    }

    /**
     * The OAuth authorization code is a single-use bearer secret and the logged passport carries its subject, token ID and transaction ID.
     * Production runs at INFO, where neither may appear. Development runs at DEBUG, where both are wanted for tracing a login, appended to
     * the same line rather than written as a second one.
     */
    @Test
    public void passportAcceptanceAtInfoLogsNeitherTheAuthorizationCodeNorThePassport() throws JsonProcessingException {
        rasAuthenticationLogger.setLevel(Level.INFO);
        Passport passport = acceptPassport();

        assertEquals(1, countLogMessages("RAS PASSPORT FOUND ___ USER: " + TEST_SUBJECT));
        assertNoLogContains(code);
        assertNoLogContains(passport.getJti());
        assertNoLogContains(passport.getTxn());
        assertNoLogContains("Passport{");
    }

    @Test
    public void passportAcceptanceAtDebugLogsTheAuthorizationCodeAndPassportOnce() throws JsonProcessingException {
        rasAuthenticationLogger.setLevel(Level.DEBUG);
        Passport passport = acceptPassport();

        List<ILoggingEvent> passportFound = logAppender.list.stream()
            .filter(event -> event.getFormattedMessage().contains("RAS PASSPORT FOUND ___ USER: " + TEST_SUBJECT)).toList();
        assertEquals(1, passportFound.size(), "one line, not an INFO and a DEBUG copy");
        String message = passportFound.get(0).getFormattedMessage();
        assertTrue(message.startsWith("RAS PASSPORT FOUND ___ USER: " + TEST_SUBJECT + " ___ PASSPORT: Passport{"), message);
        assertTrue(message.contains(passport.getJti()), message);
        assertTrue(message.endsWith("___ CODE " + code), message);
    }

    @Test
    public void passportIssuerMismatchAtInfoLogsTheSubjectButNotTheAuthorizationCode() {
        rasAuthenticationLogger.setLevel(Level.INFO);
        rejectPassportIssuer();

        assertEquals(1, countLogMessages("PASSPORT ISSUER IS NOT CORRECT ___ USER: okta-ras|mismatch-subject"));
        assertNoLogContains(code);
    }

    @Test
    public void passportIssuerMismatchAtDebugKeepsTheErrorLevelAndAppendsTheCode() {
        rasAuthenticationLogger.setLevel(Level.DEBUG);
        rejectPassportIssuer();

        List<ILoggingEvent> rejections =
            logAppender.list.stream().filter(event -> event.getFormattedMessage().contains("PASSPORT ISSUER IS NOT CORRECT")).toList();
        assertEquals(1, rejections.size(), "one line, not an ERROR and a DEBUG copy");
        assertEquals(Level.ERROR, rejections.get(0).getLevel());
        assertTrue(rejections.get(0).getFormattedMessage().endsWith("___ CODE " + code));
    }

    /**
     * A successful login writes the stored user metadata, which carries the user's email, and the passport. At INFO each event is one line
     * naming the user by subject only.
     */
    @Test
    public void successfulLoginAtInfoLogsOneLinePerEventWithoutTheCodeOrEmail() {
        rasAuthenticationLogger.setLevel(Level.INFO);
        User user = loginSuccessfully();

        assertEquals(1, countLogMessages("RAS OKTA LOGIN ATTEMPT"));
        assertEquals(1, countLogMessages("USER METADATA SUCCESSFULLY ADDED ___ USER okta-ras|success-subject"));
        assertEquals(1, countLogMessages("LOGIN SUCCESS ___ USER okta-ras|success-subject"));
        assertNoLogContains(code);
        assertNoLogContains(user.getEmail());
        assertNoLogContains("Passport{");
    }

    @Test
    public void successfulLoginAtDebugLogsEachEventOnceWithTheCode() {
        rasAuthenticationLogger.setLevel(Level.DEBUG);
        User user = loginSuccessfully();

        assertEquals(
            1,
            logAppender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("RAS OKTA LOGIN ATTEMPT") && !message.contains("INTROSPECTION RESPONSE")).count(),
            "one line, not an INFO and a DEBUG copy"
        );
        assertEquals(1, countLogMessages("USER METADATA SUCCESSFULLY ADDED"), "one line, not an INFO and a DEBUG copy");
        assertEquals(1, countLogMessages("LOGIN SUCCESS ___ USER okta-ras|success-subject"), "one line, not an INFO and a DEBUG copy");
        assertTrue(hasLogMessage("RAS OKTA LOGIN ATTEMPT ___ CODE " + code));
        assertTrue(hasLogMessage(user.getEmail()));
    }

    @Test
    public void inactiveTokenRejectionAtInfoOmitsTheAuthorizationCode() {
        rasAuthenticationLogger.setLevel(Level.INFO);
        mockTokenAndIntrospectionResponses("{\"active\":false}");

        assertNull(rasAuthenticationService.authenticate(authRequest, testDomain));

        assertEquals(1, countLogMessages("LOGIN FAILED ___ OKTA ACCESS TOKEN IS INACTIVE"));
        assertNoLogContains(code);
    }

    @Test
    public void inactiveTokenRejectionAtDebugAppendsTheCodeToTheSameLine() {
        rasAuthenticationLogger.setLevel(Level.DEBUG);
        mockTokenAndIntrospectionResponses("{\"active\":false}");

        assertNull(rasAuthenticationService.authenticate(authRequest, testDomain));

        List<ILoggingEvent> rejections =
            logAppender.list.stream().filter(event -> event.getFormattedMessage().contains("OKTA ACCESS TOKEN IS INACTIVE")).toList();
        assertEquals(1, rejections.size(), "one line, not an INFO and a DEBUG copy");
        assertEquals(Level.INFO, rejections.get(0).getLevel());
        assertTrue(rejections.get(0).getFormattedMessage().endsWith("___ CODE " + code));
    }

    @Test
    public void linkedIal2UserGetsTheEraCommonsIdFromTheMappingIdAndThePassportTransactionId() {
        UserClaims claims =
            claimsOfLogin("\"user_mapping_id\":\"ABC123@era.nih.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);

        assertEquals("ABC123", claims.getEra_commons_id());
        assertEquals("ABC123", claims.toHashMap().get("era_commons_id"));
        assertEquals(EXAMPLE_PASSPORT_TXN, claims.getTxn());
        assertEquals(EXAMPLE_PASSPORT_TXN, claims.toHashMap().get("ras_txn"));
        assertEquals("ABC123@era.nih.gov", claims.getUser_mapping_id());
        assertEquals("uuid@login.gov", claims.getPreferred_username());
    }

    @Test
    public void eraSignInGetsTheEraCommonsIdFromThePreferredUsername() {
        UserClaims claims = claimsOfLogin("\"preferred_username\":\"ABC123@era.nih.gov\"", exampleRasPassport);

        assertEquals("ABC123", claims.getEra_commons_id());
        assertEquals("ABC123", claims.toHashMap().get("era_commons_id"));
        assertEquals(EXAMPLE_PASSPORT_TXN, claims.toHashMap().get("ras_txn"));
    }

    @Test
    public void unlinkedIal2UserGetsNoEraCommonsId() {
        UserClaims claims =
            claimsOfLogin("\"user_mapping_id\":\"uuid@login.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);

        assertNull(claims.getEra_commons_id());
        assertFalse(claims.toHashMap().containsKey("era_commons_id"));
        assertEquals(EXAMPLE_PASSPORT_TXN, claims.toHashMap().get("ras_txn"));
    }

    @Test
    public void eraSuffixIsMatchedWithoutRegardToCase() {
        UserClaims fromMappingId =
            claimsOfLogin("\"user_mapping_id\":\"ABC123@ERA.NIH.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims fromPreferredUsername = claimsOfLogin("\"preferred_username\":\"ABC123@Era.Nih.Gov\"", exampleRasPassport);

        assertEquals("ABC123", fromMappingId.getEra_commons_id());
        assertEquals("ABC123", fromPreferredUsername.getEra_commons_id());
    }

    @Test
    public void eraSuffixSpelledWithANonAsciiLetterGivesNoEraCommonsId() {
        UserClaims dotlessMappingId =
            claimsOfLogin("\"user_mapping_id\":\"ABC123@era.nıh.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims dotlessPreferredUsername = claimsOfLogin("\"preferred_username\":\"ABC123@era.nıh.gov\"", exampleRasPassport);
        UserClaims dottedCapitalMappingId =
            claimsOfLogin("\"user_mapping_id\":\"ABC123@ERA.NİH.GOV\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims dottedCapitalPreferredUsername = claimsOfLogin("\"preferred_username\":\"ABC123@ERA.NİH.GOV\"", exampleRasPassport);

        assertFalse(dotlessMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(dotlessPreferredUsername.toHashMap().containsKey("era_commons_id"));
        assertFalse(dottedCapitalMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(dottedCapitalPreferredUsername.toHashMap().containsKey("era_commons_id"));
    }

    @Test
    public void eraSuffixThatIsNotAtTheEndGivesNoEraCommonsId() {
        UserClaims longerDomainMappingId = claimsOfLogin(
            "\"user_mapping_id\":\"ABC@era.nih.gov.example.org\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport
        );
        UserClaims longerDomainPreferredUsername =
            claimsOfLogin("\"preferred_username\":\"ABC@era.nih.gov.example.org\"", exampleRasPassport);
        UserClaims secondAtSignMappingId = claimsOfLogin(
            "\"user_mapping_id\":\"ABC@era.nih.gov@login.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport
        );
        UserClaims secondAtSignPreferredUsername =
            claimsOfLogin("\"preferred_username\":\"ABC@era.nih.gov@login.gov\"", exampleRasPassport);

        assertFalse(longerDomainMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(longerDomainPreferredUsername.toHashMap().containsKey("era_commons_id"));
        assertFalse(secondAtSignMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(secondAtSignPreferredUsername.toHashMap().containsKey("era_commons_id"));
    }

    @Test
    public void eraIdentityWithAnAtSignOrWhitespaceBeforeTheSuffixGivesNoEraCommonsId() {
        UserClaims extraAtSignMappingId = claimsOfLogin(
            "\"user_mapping_id\":\"foo@login.gov@era.nih.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport
        );
        UserClaims extraAtSignPreferredUsername = claimsOfLogin("\"preferred_username\":\"x@y@era.nih.gov\"", exampleRasPassport);
        UserClaims innerSpaceMappingId =
            claimsOfLogin("\"user_mapping_id\":\"AB C@era.nih.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims innerSpacePreferredUsername = claimsOfLogin("\"preferred_username\":\"AB\\tC@era.nih.gov\"", exampleRasPassport);

        assertFalse(extraAtSignMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(extraAtSignPreferredUsername.toHashMap().containsKey("era_commons_id"));
        assertFalse(innerSpaceMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(innerSpacePreferredUsername.toHashMap().containsKey("era_commons_id"));
    }

    @Test
    public void whitespaceAroundAnEraIdentityIsIgnored() {
        UserClaims fromMappingId =
            claimsOfLogin("\"user_mapping_id\":\"  ABC123@era.nih.gov  \",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims fromPreferredUsername = claimsOfLogin("\"preferred_username\":\"  ABC123@era.nih.gov  \"", exampleRasPassport);

        assertEquals("ABC123", fromMappingId.getEra_commons_id());
        assertEquals("ABC123", fromPreferredUsername.getEra_commons_id());
    }

    @Test
    public void identityThatIsOnlyTheEraSuffixGivesNoEraCommonsId() {
        UserClaims suffixOnlyMappingId =
            claimsOfLogin("\"user_mapping_id\":\"@era.nih.gov\",\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);
        UserClaims suffixOnlyPreferredUsername = claimsOfLogin("\"preferred_username\":\"@era.nih.gov\"", exampleRasPassport);

        assertFalse(suffixOnlyMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(suffixOnlyPreferredUsername.toHashMap().containsKey("era_commons_id"));
    }

    @Test
    public void unusableMappingIdFallsBackToThePreferredUsername() {
        UserClaims suffixOnly =
            claimsOfLogin("\"user_mapping_id\":\"@era.nih.gov\",\"preferred_username\":\"ABC123@era.nih.gov\"", exampleRasPassport);
        UserClaims otherProvider =
            claimsOfLogin("\"user_mapping_id\":\"uuid@login.gov\",\"preferred_username\":\"ABC123@era.nih.gov\"", exampleRasPassport);

        assertEquals("ABC123", suffixOnly.getEra_commons_id());
        assertEquals("ABC123", otherProvider.getEra_commons_id());
    }

    @Test
    public void loginSucceedsWhenTheMappingIdIsAJsonNull() {
        UserClaims eraUser = claimsOfLogin("\"user_mapping_id\":null,\"preferred_username\":\"ABC123@era.nih.gov\"", exampleRasPassport);
        UserClaims loginGovUser = claimsOfLogin("\"user_mapping_id\":null,\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);

        assertEquals("ABC123", eraUser.getEra_commons_id());
        assertNull(eraUser.getUser_mapping_id());
        assertFalse(loginGovUser.toHashMap().containsKey("era_commons_id"));
    }

    @Test
    public void loginSucceedsWhenAnIdentityClaimIsNotText() {
        UserClaims numericMappingId =
            claimsOfLogin("\"user_mapping_id\":42,\"preferred_username\":\"ABC123@era.nih.gov\"", exampleRasPassport);
        UserClaims objectMappingId = claimsOfLogin(
            "\"user_mapping_id\":{\"id\":\"ABC123@era.nih.gov\"},\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport
        );
        UserClaims nullPreferredUsername = claimsOfLogin("\"preferred_username\":null", exampleRasPassport);

        assertEquals("ABC123", numericMappingId.getEra_commons_id());
        assertFalse(objectMappingId.toHashMap().containsKey("era_commons_id"));
        assertFalse(nullPreferredUsername.toHashMap().containsKey("era_commons_id"));
        assertNull(nullPreferredUsername.getPreferred_username());
        assertFalse(nullPreferredUsername.toHashMap().containsKey("preferred_username"));
    }

    @Test
    public void preferredUsernameThatIsNotTextIsLeftOffTheClaims() {
        UserClaims numeric = claimsOfLogin("\"preferred_username\":42", exampleRasPassport);
        UserClaims textual = claimsOfLogin("\"preferred_username\":\"uuid@login.gov\"", exampleRasPassport);

        assertFalse(numeric.toHashMap().containsKey("preferred_username"));
        assertEquals("uuid@login.gov", textual.getPreferred_username());
    }

    @Test
    public void passportWithoutATransactionIdFailsTheLogin() throws JsonProcessingException {
        rasAuthenticationLogger.setLevel(Level.INFO);

        for (String txn : Arrays.asList(null, "", "  ")) {
            String introspectionResponse = "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\","
                + "\"userid\":\"test_userid\",\"preferred_username\":\"ABC123@era.nih.gov\",\"passport_jwt_v11\":\"" + passportWithTxn(txn)
                + "\"}";
            mockTokenAndIntrospectionResponses(introspectionResponse);
            User user = createTestUser();
            user.setSubject("okta-ras|no-txn-subject");
            when(userService.createRasUser(any(), any())).thenReturn(Optional.of(user));

            assertNull(rasAuthenticationService.authenticate(authRequest, testDomain), "txn " + txn);
        }

        assertEquals(3, countLogMessages("PASSPORT HAS NO TRANSACTION ID ___ USER: okta-ras|no-txn-subject"));
        assertNoLogContains(code);
        verify(userService, never()).updateUserConsents(any(), any());
        verify(userService, never()).getUserProfileResponse(any());
    }

    /**
     * Logs a user in through the authorization code flow and returns the claims the PIC-SURE token is built from.
     *
     * @param identityClaims JSON members of the introspection response that identify the user, without surrounding braces
     * @param passport the encoded RAS passport the introspection response carries
     * @return the claims handed to the token builder
     */
    private UserClaims claimsOfLogin(String identityClaims, String passport) {
        String introspectionResponse = "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\","
            + "\"userid\":\"test_userid\"," + identityClaims + ",\"passport_jwt_v11\":\"" + passport + "\"}";
        mockTokenAndIntrospectionResponses(introspectionResponse);
        User user = createTestUser();
        user.setSubject("okta-ras|claims-subject");
        when(userService.createRasUser(any(), any())).thenReturn(Optional.of(user));
        when(userService.ensureBaselineRoles(any(User.class))).thenReturn(user);
        when(userService.updateUserConsents(any(), any())).thenReturn(user);
        ArgumentCaptor<UserClaims> claimsCaptor = ArgumentCaptor.forClass(UserClaims.class);
        when(userService.getUserProfileResponse(claimsCaptor.capture())).thenReturn(new HashMap<>());

        assertNotNull(rasAuthenticationService.authenticate(authRequest, testDomain), "the login has to succeed");
        return claimsCaptor.getValue();
    }

    /**
     * Rebuilds the example passport with a different transaction identifier. The signature is left as it was, since the login reads the
     * payload without verifying it.
     *
     * @param txn the transaction identifier to carry, or null to leave the claim out
     * @return the encoded passport
     */
    private String passportWithTxn(String txn) throws JsonProcessingException {
        String[] parts = exampleRasPassport.split("\\.");
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode payload = (ObjectNode) mapper.readTree(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        if (txn == null) {
            payload.remove("txn");
        } else {
            payload.put("txn", txn);
        }
        String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(payload));
        return parts[0] + "." + encodedPayload + "." + parts[2];
    }

    private Passport acceptPassport() throws JsonProcessingException {
        String introspectionResponse =
            "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\",\"passport_jwt_v11\":\""
                + exampleRasPassport + "\"}";
        JsonNode parsed = new ObjectMapper().readTree(introspectionResponse);
        Passport passport = this.rasPassPortService.extractPassport(parsed).orElseThrow();
        User user = createTestUser();
        user.setSubject(TEST_SUBJECT);
        when(rasPassPortService.ga4ghPassportToRasDbgapPermissions(any())).thenReturn(new HashSet<>());
        when(userService.ensureBaselineRoles(any(User.class))).thenReturn(user);
        when(userService.updateUserConsents(any(), any())).thenReturn(user);

        this.rasAuthenticationService.updateRasUserRoles(code, user, passport);
        return passport;
    }

    private void rejectPassportIssuer() {
        String introspectionResponse = "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\","
            + "\"userid\":\"test_userid\",\"preferred_username\":\"testuser\",\"passport_jwt_v11\":\"" + exampleRasPassport + "\"}";
        mockTokenAndIntrospectionResponses(introspectionResponse);
        User user = createTestUser();
        user.setSubject("okta-ras|mismatch-subject");
        when(userService.createRasUser(any(), any())).thenReturn(Optional.of(user));
        RASAuthenticationService serviceWithWrongIssuer = new RASAuthenticationService(
            userService, restClientUtil, true, "test.com", "", "", "", "https://an-issuer-the-passport-does-not-carry", rasPassPortService,
            connectionService, cacheEvictionService, new SessionService(8 * 60 * 60 * 1000, new ConcurrentMapCacheManager("sessions"), null)
        );
        serviceWithWrongIssuer.setRasConnection(rasConnectionForTest());

        assertNull(serviceWithWrongIssuer.authenticate(authRequest, testDomain));
    }

    private User loginSuccessfully() {
        String introspectionResponse = "{\"active\":true,\"sub\":\"example_email@test.com\",\"client_id\":\"test_client_id\","
            + "\"userid\":\"test_userid\",\"preferred_username\":\"testuser\",\"passport_jwt_v11\":\"" + exampleRasPassport + "\"}";
        mockTokenAndIntrospectionResponses(introspectionResponse);
        User user = createTestUser();
        user.setSubject("okta-ras|success-subject");
        when(userService.createRasUser(any(), any())).thenReturn(Optional.of(user));
        when(userService.ensureBaselineRoles(any(User.class))).thenReturn(user);
        when(userService.updateUserConsents(any(), any())).thenReturn(user);
        when(userService.getUserProfileResponse(any())).thenReturn(new HashMap<>());

        assertNotNull(rasAuthenticationService.authenticate(authRequest, testDomain));
        return user;
    }

    private long countLogMessages(String expectedMessage) {
        return logAppender.list.stream().map(ILoggingEvent::getFormattedMessage).filter(message -> message.contains(expectedMessage))
            .count();
    }

    private void assertNoLogContains(String secret) {
        assertNotNull(secret);
        for (ILoggingEvent event : logAppender.list) {
            assertFalse(
                event.getFormattedMessage().contains(secret),
                "a log line carries a value that belongs at DEBUG only: " + event.getFormattedMessage()
            );
        }
    }

    private Connection rasConnectionForTest() {
        Connection rasConnection = new Connection();
        rasConnection.setSubPrefix("okta-ras|");
        rasConnection.setUuid(UUID.randomUUID());
        rasConnection.setId("okta-ras");
        rasConnection.setLabel("RAS");
        return rasConnection;
    }

    private void mockTokenAndIntrospectionResponses(String introspectionResponse) {
        String tokenResponse = "{\"access_token\":\"" + testAccessToken + "\",\"id_token\":\"SomeRandomToken\"}";
        String payload = "token_type_hint=access_token&token=" + testAccessToken;
        String redirectUri = "https://" + testDomain + "/login/loading";
        String queryString = "grant_type=authorization_code" + "&code=" + code + "&redirect_uri=" + redirectUri;

        when(restClientUtil.retrievePostResponse(anyString(), any(), eq(queryString))).thenReturn(ResponseEntity.ok(tokenResponse));
        when(restClientUtil.retrievePostResponse(anyString(), any(), eq(payload))).thenReturn(ResponseEntity.ok(introspectionResponse));
    }

    private boolean hasLogMessage(String expectedMessage) {
        return logAppender.list.stream().map(ILoggingEvent::getFormattedMessage).anyMatch(message -> message.contains(expectedMessage));
    }

    private User createTestUser() {
        User user = new User();
        user.setUuid(UUID.randomUUID());
        user.setRoles(new HashSet<>(Collections.singleton(createTestRole())));
        user.setSubject("TEST_SUBJECT");
        user.setEmail("test@email.com");
        user.setAcceptedTOS(new Date());
        user.setActive(true);

        return user;
    }

    private Role createTestRole() {
        Role role = new Role();
        role.setName("TEST_ROLE");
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
}
