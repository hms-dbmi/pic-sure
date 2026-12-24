package edu.harvard.dbmi.avillach.logging.service;

import edu.harvard.dbmi.avillach.logging.TestJwtBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JwtDecodeServiceTest {

    private static final Map<String, String> DEFAULT_MAPPING =
        Map.of("sub", "subject", "email", "user_email", "name", "user_name", "roles", "roles", "logged_in", "logged_in");

    private JwtDecodeService service;

    @BeforeEach
    void setUp() {
        service = new JwtDecodeService(DEFAULT_MAPPING);
    }

    @Test
    void validTokenExtractsClaims() {
        String token = TestJwtBuilder.buildToken(Map.of("sub", "user123", "email", "user@example.com", "name", "John Doe"));

        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();

        assertEquals("user123", result.get("subject"));
        assertEquals("user@example.com", result.get("user_email"));
        assertEquals("John Doe", result.get("user_name"));
        assertFalse(result.containsKey("logged_in"));
    }

    @Test
    void nullTokenDecodesNothing() {
        assertTrue(service.decodeClaims(null).isEmpty());
    }

    @Test
    void blankTokenDecodesNothing() {
        assertTrue(service.decodeClaims("   ").isEmpty());
    }

    @Test
    void bearerPrefixOnlyDecodesNothing() {
        assertTrue(service.decodeClaims("Bearer ").isEmpty());
    }

    @Test
    void malformedTokenDecodesNothing() {
        assertTrue(service.decodeClaims("Bearer not.a.jwt").isEmpty());
    }

    @Test
    void tokenWithoutBearerPrefix() {
        String token = TestJwtBuilder.buildToken(Map.of("sub", "user123"));
        Map<String, Object> result = service.decodeClaims(token).orElseThrow();
        assertEquals("user123", result.get("subject"));
    }

    @Test
    void missingClaimsAreOmitted() {
        String token = TestJwtBuilder.buildToken(Map.of("sub", "user123"));
        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();

        assertEquals("user123", result.get("subject"));
        assertNull(result.get("user_email"));
        assertNull(result.get("user_name"));
    }

    @Test
    void arrayRolesPreservedAsList() {
        String token = TestJwtBuilder.buildToken(Map.of("roles", List.of("ADMIN", "USER")));

        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();

        Object roles = result.get("roles");
        assertInstanceOf(List.class, roles);
        assertEquals(List.of("ADMIN", "USER"), roles);
    }

    @Test
    void booleanLoggedInPreserved() {
        String token = TestJwtBuilder.buildToken(Map.of("logged_in", true));

        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();
        assertEquals(true, result.get("logged_in"));
    }

    @Test
    void expiredTokenStillDecodes() {
        String token = TestJwtBuilder.buildExpiredToken(Map.of("sub", "user123", "email", "user@example.com"));

        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();
        assertEquals("user123", result.get("subject"));
        assertEquals("user@example.com", result.get("user_email"));
    }

    @Test
    void customClaimMapping() {
        JwtDecodeService customService = new JwtDecodeService(Map.of("custom_id", "my_id", "custom_email", "my_email"));

        String token = TestJwtBuilder.buildToken(Map.of("custom_id", "abc", "custom_email", "test@test.com"));

        Map<String, Object> result = customService.decodeClaims("Bearer " + token).orElseThrow();
        assertEquals("abc", result.get("my_id"));
        assertEquals("test@test.com", result.get("my_email"));
    }

    @Test
    void customLoggedInMappingIsJustAnotherClaim() {
        JwtDecodeService customService = new JwtDecodeService(Map.of("logged_in", "custom_login"));
        String token = TestJwtBuilder.buildToken(Map.of("logged_in", false));

        Map<String, Object> result = customService.decodeClaims("Bearer " + token).orElseThrow();

        assertEquals(Map.of("custom_login", false), result);
    }

    @Test
    void decodableTokenWithNoMappedClaimsGivesEmptyMap() {
        String token = TestJwtBuilder.buildToken(Map.of("unmapped", "x"));

        assertEquals(Map.of(), service.decodeClaims("Bearer " + token).orElseThrow());
    }

    // --- JWT size check tests (Change 4) ---

    @Test
    void oversizedTokenDecodesNothing() {
        assertTrue(service.decodeClaims("Bearer " + "a".repeat(17_000)).isEmpty());
    }

    @Test
    void tokenUnderSizeLimitStillWorks() {
        String token = TestJwtBuilder.buildToken(Map.of("sub", "user123"));
        // Normal tokens are well under 16KB
        assertTrue(token.length() < 16_384);
        Map<String, Object> result = service.decodeClaims("Bearer " + token).orElseThrow();
        assertEquals("user123", result.get("subject"));
    }
}
