package edu.harvard.hms.dbmi.avillach.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.model.response.ApiKeyCreationResponse;
import edu.harvard.hms.dbmi.avillach.auth.repository.ApplicationRepository;
import edu.harvard.hms.dbmi.avillach.auth.repository.PrivilegeRepository;
import edu.harvard.hms.dbmi.avillach.auth.repository.RoleRepository;
import edu.harvard.hms.dbmi.avillach.auth.repository.UserRepository;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.ApiKeyService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.ApplicationService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;

/**
 * The leaked-token endpoints through a real request: the servlet context path, the security filter chain with {@code JWTFilter} and the
 * audit filter, method security, the controller, the API key revoker, the services and Hibernate on an in-memory H2 schema. Callers
 * authenticate the way production callers do, with an application token minted by {@code ApplicationService} for a stored application, or a
 * session-bound user token. Only the logging client is replaced, so the audit event each request sends can be read.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {"spring.datasource.url=jdbc:h2:mem:psama-leaked-tokens;MODE=MySQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER,VALUE,KEY",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "APPLICATION_CLIENT_SECRET=leaked-token-endpoints-test-secret-over-32-bytes", "management.endpoints.web.exposure.include=none",
        "application.tos.enabled=false"}
)
@AutoConfigureMockMvc
class LeakedTokenEndpointsTest {

    static final String CONTEXT_PATH = "/auth";
    static final String SUPER_ADMIN_SUBJECT = "test|leaked-tokens-super-admin";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JWTUtil jwtUtil;

    @Autowired
    ApplicationService applicationService;

    @Autowired
    ApplicationRepository applicationRepository;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    UserRepository userRepository;

    @Autowired
    RoleRepository roleRepository;

    @Autowired
    PrivilegeRepository privilegeRepository;

    @Autowired
    SessionService sessionService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @MockitoBean
    LoggingClient loggingClient;

    String secretScanningToken;

    /**
     * Hibernate gives the unannotated {@code application.token} field 255 characters, which no application token fits. The MySQL migrations
     * declare the column as {@code varchar(2000)}, so the generated schema is widened to match before a token is stored.
     */
    @BeforeEach
    void registerTheSecretScanningApplication() {
        jdbcTemplate.execute("ALTER TABLE application ALTER COLUMN token VARCHAR(2000)");
        when(loggingClient.isEnabled()).thenReturn(true);
        secretScanningToken = applicationToken("SECRET_SCANNING");
    }

    @Test
    void theSecretScanningApplicationLooksAKeyUpThenRevokesIt() throws Exception {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey("Jane Doe", "jane@example.org");
        String described = "\"tokenId\":\"" + key.uuid() + "\",\"displayPrefix\":\"" + key.displayPrefix()
            + "\",\"owner\":{\"name\":\"Jane Doe\",\"email\":\"jane@example.org\",\"connectionId\":null}}";

        mockMvc.perform(leakedToken("lookup", key.apiKey(), secretScanningToken)).andExpect(status().isOk())
            .andExpect(content().json("{\"status\":\"found\"," + described, JsonCompareMode.STRICT));
        assertThat(apiKeyService.verifyKey(key.apiKey())).isPresent();

        mockMvc.perform(leakedToken("revoke", key.apiKey(), secretScanningToken)).andExpect(status().isOk())
            .andExpect(content().json("{\"status\":\"revoked\"," + described, JsonCompareMode.STRICT));
        assertThat(apiKeyService.verifyKey(key.apiKey())).isEmpty();

        mockMvc.perform(leakedToken("revoke", key.apiKey(), secretScanningToken)).andExpect(status().isOk())
            .andExpect(content().json("{\"status\":\"inactive\"," + described, JsonCompareMode.STRICT));
    }

    /**
     * The audit event is how a revoke is traced afterwards, and it goes to a log store kept far longer than the key was valid. It must say
     * which key was revoked without ever holding the key.
     */
    @Test
    void theAuditEventOfARevokeNamesTheKeyAndNeverHoldsIt() throws Exception {
        ApiKeyCreationResponse key = apiKeyService.generatePlatformKey("Partner", "partner@example.org", null, false);

        mockMvc.perform(leakedToken("revoke", key.apiKey(), secretScanningToken)).andExpect(status().isOk());

        ArgumentCaptor<LoggingEvent> event = ArgumentCaptor.forClass(LoggingEvent.class);
        ArgumentCaptor<String> authorization = ArgumentCaptor.forClass(String.class);
        verify(loggingClient).send(event.capture(), authorization.capture(), any());
        assertThat(event.getValue().getEventType()).isEqualTo("ADMIN");
        assertThat(event.getValue().getAction()).isEqualTo("leaked_token.revoke");
        assertThat(event.getValue().getMetadata()).containsEntry("leaked_token_type", "api-key")
            .containsEntry("leaked_token_result", "revoked").containsEntry("leaked_token_id", key.uuid().toString())
            .containsEntry("app_name", "SECRET_SCANNING");
        assertThat(new ObjectMapper().writeValueAsString(event.getValue())).doesNotContain(key.apiKey());
        assertThat(event.getValue().toString()).doesNotContain(key.apiKey());
        assertThat(authorization.getValue()).doesNotContain(key.apiKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void anotherApplicationsTokenIsRejected(String action) throws Exception {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey(null, null);

        mockMvc.perform(leakedToken(action, key.apiKey(), applicationToken("PIC-SURE"))).andExpect(status().isUnauthorized());

        assertThat(apiKeyService.verifyKey(key.apiKey())).isPresent();
    }

    /**
     * A super admin can already revoke a key by its identifier. These endpoints take the key itself, and no user may use them, not even one
     * whose role holds a privilege named after the secret scanning application's authority.
     */
    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void aSuperAdminsTokenIsRejected(String action) throws Exception {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey(null, null);

        mockMvc.perform(leakedToken(action, key.apiKey(), superAdminToken())).andExpect(status().isForbidden());

        assertThat(apiKeyService.verifyKey(key.apiKey())).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void aRequestWithoutATokenIsRejected(String action) throws Exception {
        ApiKeyCreationResponse key = apiKeyService.generateUserKey(null, null);

        mockMvc.perform(leakedToken(action, key.apiKey(), null)).andExpect(status().isForbidden());

        assertThat(apiKeyService.verifyKey(key.apiKey())).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lookup", "revoke"})
    void anUnregisteredTypeIs404(String action) throws Exception {
        String key = apiKeyService.generateUserKey(null, null).apiKey();

        mockMvc.perform(
            request(HttpMethod.POST, "/leaked-tokens/long-term-token/" + action, secretScanningToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"" + key + "\"}")
        ).andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value("Unknown token type."));

        assertThat(apiKeyService.verifyKey(key)).isPresent();
    }

    /**
     * The token that revokes leaked keys must open nothing else: not the admin endpoints that list and revoke keys, not a user's profile.
     */
    @ParameterizedTest
    @CsvSource({"GET,/apiKey", "POST,/apiKey/platform", "GET,/application", "GET,/user/me", "GET,/user", "GET,/leaked-tokens"})
    void theSecretScanningTokenIsRejectedEverywhereElse(String method, String path) throws Exception {
        mockMvc
            .perform(request(HttpMethod.valueOf(method), path, secretScanningToken).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isUnauthorized());
    }

    MockHttpServletRequestBuilder leakedToken(String action, String leakedToken, String bearerToken) {
        return request(HttpMethod.POST, "/leaked-tokens/api-key/" + action, bearerToken).contentType(MediaType.APPLICATION_JSON)
            .content("{\"token\":\"" + leakedToken + "\"}");
    }

    /** A request to {@code path} under PSAMA's servlet context path, bearing {@code bearerToken} unless it is null. */
    static MockHttpServletRequestBuilder request(HttpMethod method, String path, String bearerToken) {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.request(method, CONTEXT_PATH + path).contextPath(CONTEXT_PATH);
        return bearerToken == null ? request : request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
    }

    /** The current token of the stored application called {@code name}, registering it first when this is its first use. */
    String applicationToken(String name) {
        Application application = applicationRepository.findByName(name);
        if (application == null) {
            application = new Application();
            application.setName(name);
            application = applicationRepository.save(application);
            application.setToken(applicationService.generateApplicationToken(application));
            application = applicationRepository.save(application);
        }
        return application.getToken();
    }

    /**
     * A session-bound token for a stored user whose role holds the {@code SUPER_ADMIN} privilege and a privilege named
     * {@code LEAKED_TOKEN_REVOKER}.
     */
    String superAdminToken() {
        if (userRepository.findBySubject(SUPER_ADMIN_SUBJECT) == null) {
            Privilege superAdmin = new Privilege();
            superAdmin.setName(AuthNaming.AuthRoleNaming.SUPER_ADMIN);
            superAdmin = privilegeRepository.save(superAdmin);
            Privilege namedAfterTheAuthority = new Privilege();
            namedAfterTheAuthority.setName(AuthNaming.AuthRoleNaming.LEAKED_TOKEN_REVOKER);
            namedAfterTheAuthority = privilegeRepository.save(namedAfterTheAuthority);
            Role role = new Role();
            role.setName("SUPER_ADMIN_ROLE");
            role.setPrivileges(new HashSet<>(Set.of(superAdmin, namedAfterTheAuthority)));
            role = roleRepository.save(role);
            User user = new User().setSubject(SUPER_ADMIN_SUBJECT).setRoles(new HashSet<>(Set.of(role)));
            user.setEmail("super-admin@example.org");
            userRepository.save(user);
        }
        String sessionId = UUID.randomUUID().toString();
        sessionService.startSession(SUPER_ADMIN_SUBJECT, sessionId);
        return jwtUtil.createJwtToken(null, null, new HashMap<>(Map.of("sid", sessionId)), SUPER_ADMIN_SUBJECT, 60_000L);
    }
}
