package edu.harvard.hms.dbmi.avillach.auth.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.CustomUserDetailService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** POST /token/identity through the real filter chain, with no Authorization header. */
@SpringBootTest(
    properties = {"spring.datasource.url=jdbc:h2:mem:psama-identity;MODE=MySQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER,VALUE,KEY",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "application.client.secret=identity-test-secret-long-enough-for-hmac-sha-256", "application.client.secret.base64=false",
        "management.endpoints.web.exposure.include=none"}
)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class TokenIdentityTest {
    private static final String SECRET = "identity-test-secret-long-enough-for-hmac-sha-256";
    private static final String OTHER_SECRET = "different-test-secret-long-enough-for-hmac-sha-256";
    private static final String SUBJECT = "identity-test-subject";
    private static final String UNVERIFIED = "{\"verified\":false,\"sub\":null}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper mapper;
    @MockitoBean
    private LoggingClient loggingClient;
    @MockitoBean
    private CustomUserDetailService users;
    @MockitoBean
    private SessionService sessions;

    @BeforeEach
    void enableAuditLogging() {
        when(loggingClient.isEnabled()).thenReturn(true);
    }

    @AfterEach
    void neverLooksUpUsersOrSessions() {
        verifyNoInteractions(users, sessions);
    }

    @Test
    void verifiesACurrentToken() throws Exception {
        check(signed(SECRET, SUBJECT, 60_000)).andExpect(status().isOk()).andExpect(content().json(verdict(SUBJECT), true));
        assertThat(auditMetadata()).containsEntry("token_identity_verified", true);
    }

    @Test
    void verifiesAnExpiredToken() throws Exception {
        check(signed(SECRET, SUBJECT, -86_400_000)).andExpect(status().isOk()).andExpect(content().json(verdict(SUBJECT), true));
    }

    @Test
    void doesNotVerifyLongTermOrApplicationTokens() throws Exception {
        for (String prefix : List.of(AuthNaming.LONG_TERM_TOKEN_PREFIX, AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX)) {
            check(signed(SECRET, prefix + "|" + SUBJECT, 60_000)).andExpect(status().isOk()).andExpect(content().json(UNVERIFIED, true));
        }
        assertThat(auditMetadata()).containsEntry("token_identity_verified", false);
    }

    @Test
    void doesNotVerifyATokenItDidNotSign(CapturedOutput output) throws Exception {
        String garbage = "identity-test-garbage";
        List<String> tokens = List.of(
            signed(OTHER_SECRET, SUBJECT, 60_000), signed(OTHER_SECRET, SUBJECT, -60_000), Jwts.builder().subject(SUBJECT).compact(),
            Jwts.builder().content("{\"exp\":\"not-a-date\"}").signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact(),
            Jwts.builder().expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact(),
            garbage, " "
        );
        for (String token : tokens) {
            check(token).andExpect(status().isOk()).andExpect(content().json(UNVERIFIED, true));
        }
        assertThat(output.getAll()).doesNotContain(garbage);
    }

    @Test
    void doesNotVerifyAMissingToken() throws Exception {
        send("{}").andExpect(status().isOk()).andExpect(content().json(UNVERIFIED, true));
    }

    @Test
    void answers400ForABodyThatIsNotJson() throws Exception {
        send("{").andExpect(status().isBadRequest());
    }

    private ResultActions check(String token) throws Exception {
        return send(mapper.writeValueAsString(Map.of("token", token)));
    }

    private ResultActions send(String body) throws Exception {
        return mockMvc.perform(post("/auth/token/identity").contextPath("/auth").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String verdict(String subject) throws Exception {
        return mapper.writeValueAsString(Map.of("verified", true, "sub", subject));
    }

    /** Metadata of the last audit event sent. */
    private Map<String, Object> auditMetadata() {
        ArgumentCaptor<LoggingEvent> events = ArgumentCaptor.forClass(LoggingEvent.class);
        verify(loggingClient, atLeastOnce()).send(events.capture());
        return events.getValue().getMetadata();
    }

    private static String signed(String secret, String subject, long ttl) {
        return Jwts.builder().subject(subject).expiration(new Date(System.currentTimeMillis() + ttl))
            .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }
}
