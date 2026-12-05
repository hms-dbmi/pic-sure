package edu.harvard.hms.dbmi.avillach.auth.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Date;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.CustomUserDetailService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.TokenService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(
    properties = {"spring.datasource.url=jdbc:h2:mem:psama-identity;MODE=MySQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER,VALUE,KEY",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "application.client.secret=identity-test-secret-long-enough-for-hmac-sha-256", "application.client.secret.base64=false",
        "management.endpoints.web.exposure.include=none"}
)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class TokenIdentityControllerTest {
    private static final String SECRET = "identity-test-secret-long-enough-for-hmac-sha-256";
    private static final String SUBJECT = "identity-only-test-subject";
    private static final String REJECTED = "{\"verified\":false,\"expired\":false,\"sub\":null}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper mapper;
    @MockitoBean
    private LoggingClient loggingClient;
    @MockitoBean
    private TokenService tokenService;
    @MockitoBean
    private CustomUserDetailService users;
    @MockitoBean
    private SessionService sessions;

    @BeforeEach
    void enableAuditLogging() {
        when(loggingClient.isEnabled()).thenReturn(true);
    }

    @AfterEach
    void doesNotAuditLookUpUsersOrSessionsOrRefreshTokens() {
        verifyNoInteractions(loggingClient, tokenService, users, sessions);
    }

    @Test
    void verifiesCurrentTokenWithoutAuthorizationOrUserPrivileges(CapturedOutput output) throws Exception {
        String token = signed(SECRET, SUBJECT, 60_000);
        mockMvc.perform(request(body(token))).andExpect(status().isOk())
            .andExpect(content().json("{\"verified\":true,\"expired\":false,\"sub\":\"" + SUBJECT + "\"}", true));
        assertThat(output.getAll()).doesNotContain(token, "parseTokenAllowingExpiration() throws:");
    }

    @Test
    void verifiesExpiredTokenWithoutRefreshingIt() throws Exception {
        mockMvc.perform(request(body(signed(SECRET, SUBJECT, -86_400_000)))).andExpect(status().isOk())
            .andExpect(content().json("{\"verified\":true,\"expired\":true,\"sub\":\"" + SUBJECT + "\"}", true));
    }

    @Test
    void keepsLongTermSubjectUnchanged() throws Exception {
        String subject = AuthNaming.LONG_TERM_TOKEN_PREFIX + "|" + SUBJECT;
        mockMvc.perform(request(body(signed(SECRET, subject, 60_000)))).andExpect(status().isOk())
            .andExpect(content().json(mapper.writeValueAsString(Map.of("verified", true, "expired", false, "sub", subject)), true));
    }

    @Test
    void ignoresAnIncidentalAuthorizationHeader(CapturedOutput output) throws Exception {
        mockMvc.perform(request(body(signed(SECRET, SUBJECT, 60_000))).header("Authorization", "x")).andExpect(status().isOk())
            .andExpect(content().json("{\"verified\":true,\"expired\":false,\"sub\":\"" + SUBJECT + "\"}", true));
        assertThat(output.getAll()).doesNotContain("Failed to parse JWT", "Access denied");
    }

    @Test
    void encodedIdentityPathAlsoSkipsAuthenticationAndAudit() throws Exception {
        mockMvc
            .perform(
                post(URI.create("/auth/token/%69dentity")).contextPath("/auth").header("Authorization", "x")
                    .contentType(MediaType.APPLICATION_JSON).content(body(signed(SECRET, SUBJECT, 60_000)))
            ).andExpect(status().isOk())
            .andExpect(content().json("{\"verified\":true,\"expired\":false,\"sub\":\"" + SUBJECT + "\"}", true));
    }

    @Test
    void rejectsWrongKeyEvenWhenExpired(CapturedOutput output) throws Exception {
        for (long ttl : new long[] {60_000, -60_000}) {
            mockMvc.perform(request(body(signed("different-test-secret-long-enough-for-hmac-sha-256", SUBJECT, ttl))))
                .andExpect(status().isOk()).andExpect(content().json(REJECTED, true));
        }
        assertThat(output.getAll()).doesNotContain("parseTokenAllowingExpiration() throws:");
    }

    @Test
    void rejectsUnsignedToken(CapturedOutput output) throws Exception {
        mockMvc.perform(request(body(Jwts.builder().subject(SUBJECT).compact()))).andExpect(status().isOk())
            .andExpect(content().json(REJECTED, true));
        assertThat(output.getAll()).doesNotContain("parseTokenAllowingExpiration() throws:");
    }

    @Test
    void rejectsGarbageWithoutLoggingIt(CapturedOutput output) throws Exception {
        String token = "identity-sensitive-garbage";
        mockMvc.perform(request(body(token))).andExpect(status().isOk()).andExpect(content().json(REJECTED, true));
        assertThat(output.getAll()).doesNotContain(token, "parseTokenAllowingExpiration() throws:");
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"", "null", "{}", "[]", "{", "{\"token\":null}", "{\"token\":\"\"}", "{\"token\":\"  \"}", "{\"token\":{}}", "{} {}"}
    )
    void rejectsInvalidBody(String body) throws Exception {
        mockMvc.perform(request(body)).andExpect(status().isBadRequest()).andExpect(content().json(REJECTED, true));
    }

    @Test
    void rejectsOversizedDeclaredBody() throws Exception {
        mockMvc.perform(request(body(signed(SECRET, SUBJECT, 60_000))).with(request -> {
            var sized = spy(request);
            doReturn(16385L).when(sized).getContentLengthLong();
            return sized;
        })).andExpect(status().isBadRequest()).andExpect(content().json(REJECTED, true));
    }

    @Test
    void boundsActualBodyEvenWithoutContentLength() throws Exception {
        String body = body(signed(SECRET, SUBJECT, 60_000));
        mockMvc.perform(request(body + " ".repeat(16385 - body.length())).with(request -> {
            var chunked = spy(request);
            doReturn(-1L).when(chunked).getContentLengthLong();
            return chunked;
        })).andExpect(status().isBadRequest()).andExpect(content().json(REJECTED, true));
    }

    @Test
    void acceptsBodyAtTheByteLimit() throws Exception {
        String body = body(signed(SECRET, SUBJECT, 60_000));
        mockMvc.perform(request(body + " ".repeat(16384 - body.length()))).andExpect(status().isOk())
            .andExpect(content().json("{\"verified\":true,\"expired\":false,\"sub\":\"" + SUBJECT + "\"}", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"exp\":{\"unexpected\":1}}", "{\"exp\":\"not-a-date\"}"})
    void rejectsMalformedExpirationWithoutServerError(String claims) throws Exception {
        String token = Jwts.builder().content(claims).signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        mockMvc.perform(request(body(token))).andExpect(status().isOk()).andExpect(content().json(REJECTED, true));
    }

    private MockHttpServletRequestBuilder request(String body) {
        return post("/auth/token/identity").contextPath("/auth").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String body(String token) throws Exception {
        return mapper.writeValueAsString(Map.of("token", token));
    }

    private static String signed(String secret, String subject, long ttl) {
        return Jwts.builder().subject(subject).expiration(new Date(System.currentTimeMillis() + ttl))
            .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }
}
